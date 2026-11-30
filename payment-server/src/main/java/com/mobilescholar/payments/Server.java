package com.mobilescholar.payments;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.cloud.firestore.Firestore;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.cloud.FirestoreClient;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Standalone payment server (no Cloud Functions, no Blaze).
 *
 *   POST /api/stkpush                  app -> start the STK push   (Firebase ID token required)
 *   POST /api/stkquery                 app -> "any news?"          (Firebase ID token required)
 *   POST /mpesa/callback/{SECRET}      Safaricom Daraja SANDBOX -> payment result
 *   GET  /health
 */
public final class Server {

    private static final String TAG = "Server";
    private static final int MAX_BODY = 64 * 1024;

    public static void main(String[] args) throws Exception {
        Config.validateOrExit();

        // Credentials come from GOOGLE_APPLICATION_CREDENTIALS (a file path). They are never logged.
        FirebaseApp.initializeApp(FirebaseOptions.builder()
                .setCredentials(GoogleCredentials.getApplicationDefault()).build());
        Firestore db = FirestoreClient.getFirestore();

        DarajaApi daraja = new DarajaApi();
        PaymentService service = new PaymentService(db, daraja);

        HttpServer server = HttpServer.create(new InetSocketAddress(Config.PORT), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));

        server.createContext("/health", ex -> reply(ex, 200, json("ok", true)));

        server.createContext("/api/stkpush", ex -> {
            try {
                String uid = authenticate(ex);
                String paymentId = paymentIdFrom(ex);
                Log.i(TAG, "POST /api/stkpush uid=" + uid + " payment=" + paymentId);
                reply(ex, 200, service.startStkPush(uid, paymentId));
            } catch (PaymentException e) {
                replyError(ex, e);
            }
        });

        server.createContext("/api/stkquery", ex -> {
            try {
                String uid = authenticate(ex);
                String paymentId = paymentIdFrom(ex);
                Log.i(TAG, "POST /api/stkquery uid=" + uid + " payment=" + paymentId);
                reply(ex, 200, service.queryAndReconcile(uid, paymentId));
            } catch (PaymentException e) {
                replyError(ex, e);
            }
        });

        final String callbackPath = "/mpesa/callback/";
        server.createContext(callbackPath, ex -> {
            String path = ex.getRequestURI().getPath();
            String given = path.length() > callbackPath.length() ? path.substring(callbackPath.length()) : "";
            if (!"POST".equals(ex.getRequestMethod()) || !constantTimeEquals(given, Config.CALLBACK_SECRET)) {
                reply(ex, 404, json("error", "not found"));
                return;
            }
            JsonObject body;
            try {
                body = JsonParser.parseString(readBody(ex)).getAsJsonObject();
            } catch (RuntimeException e) {
                reply(ex, 400, json("error", "bad json"));
                return;
            }
            boolean saved = service.handleCallback(body);
            if (saved) {
                JsonObject ack = new JsonObject();
                ack.addProperty("ResultCode", 0);
                ack.addProperty("ResultDesc", "Accepted");
                reply(ex, 200, ack);
            } else {
                reply(ex, 500, json("error", "could not record result"));
            }
        });

        // Delayed-callback safety net.
        ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor();
        sweeper.scheduleWithFixedDelay(service::sweepPending, 30, 30, TimeUnit.SECONDS);

        // Warm-up: open the Firestore connection and fetch the Daraja token NOW, so the first
        // payment is not the one that pays for them. Then keep the token fresh (it lasts ~1 hour).
        Executors.newSingleThreadExecutor().execute(() -> {
            long t0 = System.currentTimeMillis();
            try {
                db.collection("payments").limit(1).get().get();
                Log.i(TAG, "Warm-up: Firestore connection ready in " + (System.currentTimeMillis() - t0) + " ms");
            } catch (Exception e) {
                Log.w(TAG, "Warm-up: Firestore not ready yet: " + e);
            }
            daraja.warmUp();
        });
        sweeper.scheduleWithFixedDelay(daraja::warmUp, 50, 50, TimeUnit.MINUTES);

        server.start();
        Log.i(TAG, "Payment server (SANDBOX) listening on port " + Config.PORT);
        Log.i(TAG, "Daraja base URL: " + Config.DARAJA_BASE_URL + "  shortcode: " + Config.SHORTCODE);
        Log.i(TAG, "Callback endpoint: " + Config.PUBLIC_BASE_URL + "/mpesa/callback/<secret>");
        Log.i(TAG, "Success via query allowed: " + Config.RECONCILE_SUCCESS_VIA_QUERY);
    }

    // ------------------------------------------------------------------ helpers

    /** Verifies the Firebase ID token and returns the REAL uid. The uid is never read from the body. */
    private static String authenticate(HttpExchange ex) throws PaymentException {
        if (!"POST".equals(ex.getRequestMethod())) throw new PaymentException(405, "POST only");
        String header = ex.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) throw new PaymentException(401, "Sign in required.");
        try {
            return FirebaseAuth.getInstance().verifyIdToken(header.substring(7)).getUid();
        } catch (Exception e) {
            throw new PaymentException(401, "Invalid or expired sign-in.");
        }
    }

    private static String paymentIdFrom(HttpExchange ex) throws PaymentException {
        try {
            JsonObject body = JsonParser.parseString(readBody(ex)).getAsJsonObject();
            String id = body.get("paymentId").getAsString();
            if (id.isEmpty() || id.length() > 100 || id.contains("/")) throw new RuntimeException();
            return id;
        } catch (IOException | RuntimeException e) {
            throw new PaymentException(400, "paymentId is required.");
        }
    }

    private static String readBody(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] data = in.readNBytes(MAX_BODY + 1);
            if (data.length > MAX_BODY) throw new IOException("body too large");
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static JsonObject json(String key, Object value) {
        JsonObject o = new JsonObject();
        if (value instanceof Boolean b) o.addProperty(key, b); else o.addProperty(key, String.valueOf(value));
        return o;
    }

    private static void replyError(HttpExchange ex, PaymentException e) throws IOException {
        reply(ex, e.httpStatus, json("error", e.getMessage()));
    }

    private static void reply(HttpExchange ex, int status, JsonObject body) throws IOException {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}