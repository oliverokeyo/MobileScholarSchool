package com.example.mobilescholarschool.PaymentsTab;

import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Talks to OUR Java payment server (never to Daraja). The app holds NO Daraja credentials.
 * The student's Firebase ID token proves who is asking; the server takes the uid from it.
 *
 * Every method BLOCKS: call from a background thread only.
 */
final class PaymentServerClient {

    private static final String TAG = "PaymentServerClient";
    private static final int TIMEOUT_MS = 30_000;

    private PaymentServerClient() { }

    /** reachedServer=false means no answer at all (offline, wrong URL, server down). */
    static final class StartResult {
        final boolean reachedServer;
        final boolean accepted;          // the server sent the STK push
        final String checkoutRequestId;  // null unless accepted
        final String message;            // for the student when something went wrong

        StartResult(boolean reachedServer, boolean accepted, String checkoutRequestId, String message) {
            this.reachedServer = reachedServer;
            this.accepted = accepted;
            this.checkoutRequestId = checkoutRequestId;
            this.message = message;
        }
    }

    static final class QueryResult {
        final boolean ok;
        final String status;   // pending | success | failed | cancelled
        QueryResult(boolean ok, String status) {
            this.ok = ok;
            this.status = status;
        }
        boolean isFinal() {
            return ok && !PaymentRecord.STATUS_PENDING.equals(status);
        }
    }

    /**
     * Wakes the connection to the server (DNS, TLS, the tunnel) BEFORE the student taps Pay, so
     * the real request is not the one that pays for it. Fire and forget; never throws.
     */
    static void warmUp() {
        long t0 = System.currentTimeMillis();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(MpesaConfig.SERVER_BASE_URL + "/health").openConnection();
            c.setConnectTimeout(10_000);
            c.setReadTimeout(10_000);
            int code = c.getResponseCode();
            Log.d(TAG, "Server warm-up -> HTTP " + code + " in " + (System.currentTimeMillis() - t0) + " ms");
        } catch (IOException e) {
            Log.w(TAG, "Server warm-up -> failed (" + e.getClass().getSimpleName() + ")");
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    static StartResult startStkPush(String idToken, String paymentId) {
        try {
            long t0 = System.currentTimeMillis();
            Response r = post("/api/stkpush", idToken, paymentId);
            Log.d(TAG, "STK push -> HTTP " + r.code + " in " + (System.currentTimeMillis() - t0)
                    + " ms " + r.body);   // no secrets in this body
            JSONObject json = parse(r.body);
            if (r.code == 200 && json.optBoolean("ok", false)) {
                String checkout = json.optString("checkoutRequestId", "");
                Log.d(TAG, "CheckoutRequestID -> " + checkout);
                return new StartResult(true, true, checkout, null);
            }
            String message = json.optString("message", json.optString("error", "Payment could not be started."));
            return new StartResult(true, false, null, message);
        } catch (IOException e) {
            Log.e(TAG, "STK push -> could not reach the payment server", e);
            return new StartResult(false, false, null, "Could not reach the payment server.");
        }
    }

    /** Asks the server to check with Daraja if the callback is late. The server owns the answer. */
    static QueryResult query(String idToken, String paymentId) {
        try {
            Response r = post("/api/stkquery", idToken, paymentId);
            Log.d(TAG, "STK query -> HTTP " + r.code + " " + r.body);
            JSONObject json = parse(r.body);
            if (r.code == 200 && json.optBoolean("ok", false)) {
                return new QueryResult(true, json.optString("status", PaymentRecord.STATUS_PENDING));
            }
        } catch (IOException e) {
            Log.w(TAG, "STK query -> failed, will retry", e);
        }
        return new QueryResult(false, PaymentRecord.STATUS_PENDING);
    }

    // ------------------------------------------------------------------

    private static final class Response {
        final int code;
        final String body;
        Response(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static Response post(String path, String idToken, String paymentId) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(MpesaConfig.SERVER_BASE_URL + path).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Authorization", "Bearer " + idToken);   // never logged
            JSONObject body = new JSONObject();
            try {
                body.put("paymentId", paymentId);
            } catch (JSONException e) {
                throw new IOException(e);
            }
            try (OutputStream out = c.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            return new Response(code, in == null ? "" : readAll(in));
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    private static JSONObject parse(String text) {
        try {
            return new JSONObject(text);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }
}