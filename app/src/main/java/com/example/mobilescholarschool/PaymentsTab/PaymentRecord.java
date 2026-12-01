package com.example.mobilescholarschool.PaymentsTab;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.firebase.firestore.DocumentSnapshot;

import java.util.Date;

/**
 * One payment, copied out of a Firestore document into a plain Java object.
 *
 * Why not use the DocumentSnapshot everywhere? A snapshot is tied to Firestore and returns
 * things by field NAME (typos compile fine). A record has real fields, so a typo is a compile
 * error, and the screens don't need to know Firestore exists.
 *
 * THE FIVE PAYMENT STATES (a tiny "state machine"):
 *
 *     PENDING  --Daraja says paid-------------> SUCCESS      (final)
 *     PENDING  --Daraja says failed-----------> FAILED       (final)
 *     PENDING  --customer pressed cancel------> CANCELLED    (final)
 *     PENDING  --Daraja says "no response"----> TIMEOUT      (NOT a failure: "not completed")
 *     TIMEOUT  --a late success is found------> SUCCESS      (allowed: late confirmations)
 *
 * SUCCESS, FAILED and CANCELLED never change again. That one rule is what makes duplicate
 * notifications harmless: the second "success" finds the payment already SUCCESS and does nothing.
 */
final class PaymentRecord {

    // These must match the values the Firestore rules allow (see the rules in the explanation).
    // Stored lower-case in Firestore, exactly as before, so old documents keep working.
    static final String STATUS_PENDING = "pending";
    static final String STATUS_SUCCESS = "success";
    static final String STATUS_FAILED = "failed";
    static final String STATUS_CANCELLED = "cancelled";
    static final String STATUS_TIMEOUT = "timeout";     // NEW

    // Result codes that are OURS (Daraja's own codes are 0, 1, 1032, 1037 and so on).
    static final int RESULT_COULD_NOT_START = -1;   // the request provably never reached the customer
    static final int RESULT_NOT_CONFIRMED = -2;     // we sent it but never learned whether it arrived

    private static final String CHECKOUT_AWAITING = "awaiting";

    final String id;
    final long amount;
    final String status;              // already "safe": see from()
    final String checkoutRequestId;   // may be null or "awaiting"
    final String resultDesc;          // may be null
    final Long resultCode;            // NEW: may be null while pending
    final String mpesaReceipt;        // may be null (the Query endpoint gives none)
    final Date createdAt;             // never null
    final Date updatedAt;             // may be null until a result is recorded

    private PaymentRecord(String id, long amount, String status, String checkoutRequestId,
                          String resultDesc, Long resultCode, String mpesaReceipt,
                          Date createdAt, Date updatedAt) {
        this.id = id;
        this.amount = amount;
        this.status = status;
        this.checkoutRequestId = checkoutRequestId;
        this.resultDesc = resultDesc;
        this.resultCode = resultCode;
        this.mpesaReceipt = mpesaReceipt;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    static PaymentRecord from(@NonNull DocumentSnapshot doc) {
        Long amount = doc.getLong("amount");
        String rawStatus = doc.getString("status");

        // CHANGED: only the five known words are accepted. Anything else (a typo, a future value)
        // is treated as PENDING, the safe choice, because "pending" never claims money moved.
        String status = isKnownStatus(rawStatus) ? rawStatus : STATUS_PENDING;

        // Firestore shows OUR OWN writes before the server has accepted them, and the server
        // can still reject one (rolling it back). So a "success" that the server has not
        // confirmed yet is treated as still pending. Otherwise the student could briefly be
        // shown as Registered for a payment the rules then refuse.
        boolean confirmed = !doc.getMetadata().hasPendingWrites();
        if (STATUS_SUCCESS.equals(status) && !confirmed) {
            status = STATUS_PENDING;
        }

        // A server timestamp is empty until the server stamps it. ESTIMATE substitutes this
        // phone's clock for that moment, so we never get null for a payment made just now.
        Date created = doc.getDate("createdAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE);
        Date updated = doc.getDate("updatedAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE);

        return new PaymentRecord(
                doc.getId(),
                amount == null ? 0 : amount,
                status,
                doc.getString("checkoutRequestId"),
                doc.getString("resultDesc"),
                doc.getLong("resultCode"),
                doc.getString("mpesaReceipt"),
                created == null ? new Date() : created,
                updated);
    }

    private static boolean isKnownStatus(@Nullable String status) {
        return STATUS_PENDING.equals(status)
                || STATUS_SUCCESS.equals(status)
                || STATUS_FAILED.equals(status)
                || STATUS_CANCELLED.equals(status)
                || STATUS_TIMEOUT.equals(status);
    }

    /**
     * THE RULE BOOK for status changes. Used inside a Firestore transaction, so two racing
     * updates (a duplicate notification, a resumed poll) cannot both "win".
     *
     * @return true if moving from {@code current} to {@code next} is allowed
     */
    static boolean canTransition(@Nullable String current, @NonNull String next) {
        String from = isKnownStatus(current) ? current : STATUS_PENDING;
        if (from.equals(next)) {
            return false;   // a duplicate: nothing to do
        }
        if (STATUS_PENDING.equals(from)) {
            return true;    // a pending payment may become anything
        }
        if (STATUS_TIMEOUT.equals(from)) {
            // "Late confirmations": a timed-out payment may still turn out to have succeeded.
            return STATUS_SUCCESS.equals(next)
                    || STATUS_FAILED.equals(next)
                    || STATUS_CANCELLED.equals(next);
        }
        return false;       // SUCCESS, FAILED and CANCELLED are final
    }

    boolean isSuccess() {
        return STATUS_SUCCESS.equals(status);
    }

    boolean isPending() {
        return STATUS_PENDING.equals(status);
    }

    boolean isTimeout() {
        return STATUS_TIMEOUT.equals(status);
    }

    boolean hasResultCode(int code) {
        return resultCode != null && resultCode == code;
    }

    /** True once Daraja has given us a real ticket number we can ask about. */
    boolean hasCheckoutRequestId() {
        return checkoutRequestId != null && !checkoutRequestId.isEmpty()
                && !CHECKOUT_AWAITING.equals(checkoutRequestId);
    }

    /** When the interesting thing happened: the result time if there is one, else the start. */
    Date eventDate() {
        return updatedAt != null ? updatedAt : createdAt;
    }

    /** The receipt if we have one, otherwise Daraja's request id, otherwise nothing. */
    String reference() {
        if (mpesaReceipt != null && !mpesaReceipt.isEmpty()) {
            return mpesaReceipt;
        }
        return hasCheckoutRequestId() ? checkoutRequestId : null;
    }
}