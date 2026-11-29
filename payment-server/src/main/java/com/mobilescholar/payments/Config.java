package com.mobilescholar.payments;

/**
 * All settings come from ENVIRONMENT VARIABLES, so no secret is ever written in source code.
 * Sandbox only: the server refuses to start if DARAJA_BASE_URL is not the sandbox host.
 */
final class Config {

    private Config() { }

    static final String DARAJA_BASE_URL =
            env("DARAJA_BASE_URL", "https://sandbox.safaricom.co.ke");
    static final String CONSUMER_KEY = env("DARAJA_CONSUMER_KEY", "");
    static final String CONSUMER_SECRET = env("DARAJA_CONSUMER_SECRET", "");
    static final String SHORTCODE = env("DARAJA_SHORTCODE", "174379");   // sandbox test shortcode
    static final String PASSKEY = env("DARAJA_PASSKEY", "");

    /** Public HTTPS address of THIS server (an ngrok / cloudflared URL while testing). */
    static final String PUBLIC_BASE_URL = stripTrailingSlash(env("PUBLIC_BASE_URL", ""));
    /** Random string placed in the callback path. Daraja does not sign callbacks, so this is the lock. */
    static final String CALLBACK_SECRET = env("CALLBACK_SECRET", "");

    static final int PORT = Integer.parseInt(env("PORT", "8080"));

    /** Default false: a payment is only confirmed by Daraja's CALLBACK (as required). */
    static final boolean RECONCILE_SUCCESS_VIA_QUERY =
            Boolean.parseBoolean(env("RECONCILE_SUCCESS_VIA_QUERY", "false"));
    /** Default false: a phone-number difference in the callback is logged, not rejected. */
    static final boolean STRICT_PHONE_CHECK =
            Boolean.parseBoolean(env("STRICT_PHONE_CHECK", "false"));

    static String callbackUrl() {
        return PUBLIC_BASE_URL + "/mpesa/callback/" + CALLBACK_SECRET;
    }

    static void validateOrExit() {
        StringBuilder problems = new StringBuilder();
        if (!DARAJA_BASE_URL.equals("https://sandbox.safaricom.co.ke")) {
            problems.append("- DARAJA_BASE_URL must be https://sandbox.safaricom.co.ke (sandbox only)\n");
        }
        if (CONSUMER_KEY.isEmpty()) problems.append("- DARAJA_CONSUMER_KEY is not set\n");
        if (CONSUMER_SECRET.isEmpty()) problems.append("- DARAJA_CONSUMER_SECRET is not set\n");
        if (PASSKEY.isEmpty()) problems.append("- DARAJA_PASSKEY is not set\n");
        if (!PUBLIC_BASE_URL.startsWith("https://")) {
            problems.append("- PUBLIC_BASE_URL must be a public https:// address (Daraja only calls HTTPS)\n");
        }
        if (CALLBACK_SECRET.length() < 16) {
            problems.append("- CALLBACK_SECRET must be at least 16 random characters\n");
        }
        if (System.getenv("GOOGLE_APPLICATION_CREDENTIALS") == null) {
            problems.append("- GOOGLE_APPLICATION_CREDENTIALS must point to the service account JSON file\n");
        }
        if (problems.length() > 0) {
            System.err.println("Cannot start. Fix these settings:\n" + problems);
            System.exit(1);
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    private static String stripTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
