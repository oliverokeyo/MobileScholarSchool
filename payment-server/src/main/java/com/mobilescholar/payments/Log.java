package com.mobilescholar.payments;

import java.time.Instant;

/** Tiny logger. RULE: never pass a token, secret, passkey or private key to it. */
final class Log {
    private Log() { }

    static void i(String tag, String message) {
        System.out.println(Instant.now() + " INFO  [" + tag + "] " + message);
    }

    static void w(String tag, String message) {
        System.out.println(Instant.now() + " WARN  [" + tag + "] " + message);
    }

    static void e(String tag, String message, Throwable t) {
        System.out.println(Instant.now() + " ERROR [" + tag + "] " + message
                + (t == null ? "" : " :: " + t));
    }

    /** 254708374149 becomes 2547****4149 so phone numbers are not fully written to logs. */
    static String maskPhone(String phone) {
        if (phone == null || phone.length() < 8) return "****";
        return phone.substring(0, 4) + "****" + phone.substring(phone.length() - 4);
    }
}
