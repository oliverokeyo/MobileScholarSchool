
package com.example.mobilescholarschool.PaymentsTab;

/**
 * Public configuration for the MobileScholarSchool payment server.
 * Daraja credentials remain exclusively on the Java server.
 */
public final class MpesaConfig {

    private MpesaConfig() {
    }

    public static final String SERVER_BASE_URL =
            "https://washhouse-fifteen-plaything.ngrok-free.dev";

    public static boolean isConfigured() {
        return SERVER_BASE_URL != null
                && SERVER_BASE_URL.startsWith("https://")
                && !SERVER_BASE_URL.contains("PASTE_YOUR_SERVER")
                && !SERVER_BASE_URL.endsWith("/");
    }
}
