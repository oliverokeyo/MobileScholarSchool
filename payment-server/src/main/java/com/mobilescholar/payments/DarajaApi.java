package com.mobilescholar.payments;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Locale;

/** Daraja SANDBOX: OAuth token, STK push, STK query. Secrets are never logged. */
final class DarajaApi {

    private static final String TAG = "Daraja";
    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneId.of("Africa/Nairobi"));

    record StkPushResponse(String merchantRequestId, String checkoutRequestId, String description) { }

    /** processing = customer has not answered yet. */
    record StkQueryResponse(boolean processing, int resultCode, String resultDesc) { }

    private record Http(int code, String body) { }

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15)).build();

    private String cachedToken;
    private Instant tokenExpiry = Instant.EPOCH;

    /** Fetches the OAuth token now so the first real payment does not pay for it. Never throws. */
    void warmUp() {
        long t0 = System.currentTimeMillis();
        try {
            token(true);
            Log.i(TAG, "Warm-up: OAuth token ready in " + (System.currentTimeMillis() - t0) + " ms");
        } catch (PaymentException e) {
            Log.w(TAG, "Warm-up could not get a token: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- OAuth

    private synchronized String token(boolean forceRefresh) throws PaymentException {
        if (!forceRefresh && cachedToken != null && Instant.now().isBefore(tokenExpiry)) {
            return cachedToken;
        }
        String basic = Base64.getEncoder().encodeToString(
                (Config.CONSUMER_KEY + ":" + Config.CONSUMER_SECRET).getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create(
                        Config.DARAJA_BASE_URL + "/oauth/v1/generate?grant_type=client_credentials"))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Basic " + basic)
                .GET().build();
        Http response = send(request, true);   // a GET: safe to retry
        JsonObject json = parse(response.body());
        // The body holds the token, so ONLY the status and expiry are logged.
        Log.i(TAG, "OAuth response -> HTTP " + response.code()
                + " expires_in=" + (json.has("expires_in") ? json.get("expires_in").getAsString() : "?"));
        if (response.code() != 200 || !json.has("access_token")) {
            throw new PaymentException(502, "Could not sign in to M-PESA sandbox (HTTP " + response.code() + ").");
        }
        long seconds = Long.parseLong(json.get("expires_in").getAsString());
        cachedToken = json.get("access_token").getAsString();
        tokenExpiry = Instant.now().plusSeconds(Math.max(seconds - 60, 30));
        return cachedToken;
    }

    // ---------------------------------------------------------------- STK push

    StkPushResponse stkPush(String phone, long amount, String accountReference, String description)
            throws PaymentException {
        String timestamp = TS.format(Instant.now());
        JsonObject body = new JsonObject();
        body.addProperty("BusinessShortCode", Config.SHORTCODE);
        body.addProperty("Password", password(timestamp));
        body.addProperty("Timestamp", timestamp);
        body.addProperty("TransactionType", "CustomerPayBillOnline");
        body.addProperty("Amount", amount);
        body.addProperty("PartyA", phone);
        body.addProperty("PartyB", Config.SHORTCODE);
        body.addProperty("PhoneNumber", phone);
        body.addProperty("CallBackURL", Config.callbackUrl());
        body.addProperty("AccountReference", truncate(accountReference, 12));
        body.addProperty("TransactionDesc", truncate(description, 13));

        // Log the request WITHOUT password / callback secret.
        Log.i(TAG, "STK push request -> phone=" + Log.maskPhone(phone) + " amount=" + amount
                + " shortcode=" + Config.SHORTCODE + " ref=" + truncate(accountReference, 12));

        long t0 = System.currentTimeMillis();
        // NOT idempotent: a blind retry could send the customer TWO prompts.
        Http response = authorizedPost("/mpesa/stkpush/v1/processrequest", body.toString(), false);
        Log.i(TAG, "STK push response -> HTTP " + response.code() + " in "
                + (System.currentTimeMillis() - t0) + " ms: " + response.body());

        JsonObject json = parse(response.body());
        if (response.code() == 200 && "0".equals(str(json, "ResponseCode"))) {
            return new StkPushResponse(str(json, "MerchantRequestID"),
                    str(json, "CheckoutRequestID"), str(json, "ResponseDescription"));
        }
        String reason = json.has("errorMessage") ? str(json, "errorMessage")
                : json.has("ResponseDescription") ? str(json, "ResponseDescription")
                : "HTTP " + response.code();
        throw new PaymentException(502, "M-PESA refused the request: " + reason);
    }

    // ---------------------------------------------------------------- STK query

    StkQueryResponse stkQuery(String checkoutRequestId) throws PaymentException {
        String timestamp = TS.format(Instant.now());
        JsonObject body = new JsonObject();
        body.addProperty("BusinessShortCode", Config.SHORTCODE);
        body.addProperty("Password", password(timestamp));
        body.addProperty("Timestamp", timestamp);
        body.addProperty("CheckoutRequestID", checkoutRequestId);

        Http response = authorizedPost("/mpesa/stkpushquery/v1/query", body.toString(), true);
        Log.i(TAG, "STK query -> checkout=" + checkoutRequestId + " HTTP " + response.code()
                + " " + response.body());

        JsonObject json = parse(response.body());
        if (response.code() == 200 && json.has("ResultCode")) {
            return new StkQueryResponse(false, parseInt(str(json, "ResultCode")), str(json, "ResultDesc"));
        }
        String message = str(json, "errorMessage");
        if (message.toLowerCase(Locale.ROOT).contains("being processed")) {
            return new StkQueryResponse(true, -1, message);
        }
        throw new PaymentException(502, "Could not query M-PESA (HTTP " + response.code() + "). " + message);
    }

    // ---------------------------------------------------------------- helpers

    private String password(String timestamp) {
        String raw = Config.SHORTCODE + Config.PASSKEY + timestamp;
        return Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** POST with the bearer token; refreshes the token once on 401; retries once on a network blip. */
    private Http authorizedPost(String path, String json, boolean idempotent) throws PaymentException {
        Http response = post(path, json, token(false), idempotent);
        if (response.code() == 401) {
            response = post(path, json, token(true), idempotent);
        }
        return response;
    }

    private Http post(String path, String json, String bearer, boolean idempotent) throws PaymentException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(Config.DARAJA_BASE_URL + path))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + bearer)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        return send(request, idempotent);
    }

    private Http send(HttpRequest request, boolean idempotent) throws PaymentException {
        for (int attempt = 1; ; attempt++) {
            try {
                HttpResponse<String> r = http.send(request, HttpResponse.BodyHandlers.ofString());
                return new Http(r.statusCode(), r.body() == null ? "" : r.body());
            } catch (IOException e) {
                // Retry only when the request certainly did NOT reach Daraja (could not connect),
                // or when repeating it is harmless (GET / query). Never blindly repeat a push.
                boolean notSent = e instanceof java.net.ConnectException
                        || e instanceof java.net.http.HttpConnectTimeoutException;
                if (attempt >= 2 || !(idempotent || notSent)) {
                    throw new PaymentException(502, "Could not reach M-PESA sandbox: " + e.getClass().getSimpleName());
                }
                Log.w(TAG, "Network error talking to Daraja, retrying once: " + e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new PaymentException(503, "Interrupted");
            }
        }
    }

    private static JsonObject parse(String text) {
        try {
            return JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException e) {
            return new JsonObject();   // e.g. an HTML error page
        }
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return -1; }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}