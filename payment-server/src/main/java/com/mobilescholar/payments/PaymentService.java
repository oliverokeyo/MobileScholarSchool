package com.mobilescholar.payments;

import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.FieldValue;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.math.BigDecimal;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutionException;

/**
 * The money logic. The ONLY place that ever writes "success" or registrationStatus.
 *
 * Firestore layout it uses (Spark plan, Admin SDK bypasses the security rules):
 *   payments/{paymentId}   created by the app as 'pending'; finished here
 *   users/{uid}            registrationStatus etc. updated here, in the SAME transaction
 *   unmatchedCallbacks/*   callbacks that match no payment (for manual review)
 */
final class PaymentService {

    private static final String TAG = "PaymentService";

    static final String PENDING = "pending";
    static final String SUCCESS = "success";
    static final String FAILED = "failed";
    static final String CANCELLED = "cancelled";
    private static final String AWAITING = "awaiting";

    private static final long AWAITING_STALE_MS = 3 * 60_000;   // push never left the server
    private static final long RECONCILE_AFTER_MS = 60_000;      // give the callback a minute first

    /**
     * Query result codes we trust as FINAL. Anything else (for example 4999, "still under
     * processing") leaves the payment pending, so we wait for the callback or ask again.
     */
    private static final Set<Integer> FINAL_QUERY_CODES = Set.of(0, 1, 1001, 1019, 1025, 1032, 1037, 2001);

    /** What Daraja (callback or query) told us. amount/receipt/phone are null when unknown. */
    record DarajaResult(String checkoutRequestId, String merchantRequestId, int resultCode,
                        String resultDesc, Long amount, String receipt, String phone,
                        Date transactionDate, String source) { }

    enum Outcome { SUCCESS_RECORDED, FAILURE_RECORDED, DUPLICATE, REJECTED }

    private final Firestore db;
    private final DarajaApi daraja;

    PaymentService(Firestore db, DarajaApi daraja) {
        this.db = db;
        this.daraja = daraja;
    }

    // =====================================================================
    // 1. App asks us to start the STK push
    // =====================================================================

    /** @param uid taken from the verified Firebase ID token, NEVER from the request body */
    JsonObject startStkPush(String uid, String paymentId) throws PaymentException {
        DocumentReference ref = db.collection("payments").document(paymentId);
        Claim claim = claim(ref, uid);

        JsonObject out = new JsonObject();
        if (claim.alreadyStarted) {   // double tap / retry: answer the same, send nothing new
            Log.i(TAG, "STK push already started for payment=" + paymentId + " checkout=" + claim.checkoutRequestId);
            out.addProperty("ok", true);
            out.addProperty("status", PENDING);
            out.addProperty("checkoutRequestId", claim.checkoutRequestId);
            return out;
        }

        DarajaApi.StkPushResponse push;
        try {
            push = daraja.stkPush(claim.phone, claim.amount, claim.studentIdNumber, "School fees");
        } catch (PaymentException e) {
            Log.w(TAG, "STK push failed for payment=" + paymentId + " : " + e.getMessage());
            // If the request may have reached Daraja, the student MAY have been prompted. Without a
            // CheckoutRequestID we cannot follow it up, so close it and flag it for a person.
            String message = e.outcomeUnknown
                    ? "We could not confirm the M-PESA request. If you entered your PIN, do not pay "
                            + "again: contact the school office."
                    : e.getMessage();
            markFailedIfPending(ref, -1, message, e.outcomeUnknown);
            out.addProperty("ok", false);
            out.addProperty("status", FAILED);
            out.addProperty("message", message);
            return out;
        }

        Log.i(TAG, "CheckoutRequestID=" + push.checkoutRequestId() + " MerchantRequestID="
                + push.merchantRequestId() + " payment=" + paymentId + " studentUid=" + uid);

        Map<String, Object> ids = new HashMap<>();
        ids.put("checkoutRequestId", push.checkoutRequestId());
        ids.put("merchantRequestId", push.merchantRequestId());
        ids.put("updatedAt", FieldValue.serverTimestamp());
        try {
            retry("attach Daraja ids", () -> { ref.update(ids).get(); return null; });
        } catch (Exception e) {
            // The student was prompted but we could not save the ids. The payment stays pending
            // (never successful); an unmatched callback would be saved for manual review.
            Log.e(TAG, "Could not save Daraja ids for payment=" + paymentId, e);
            throw new PaymentException(500, "Payment started but could not be saved. Please wait or try again.");
        }

        out.addProperty("ok", true);
        out.addProperty("status", PENDING);
        out.addProperty("checkoutRequestId", push.checkoutRequestId());
        out.addProperty("merchantRequestId", push.merchantRequestId());
        return out;
    }

    private record Claim(boolean alreadyStarted, String checkoutRequestId, String phone,
                         long amount, String studentIdNumber) { }

    /** Validates the payment belongs to this student and marks it "starting" so two taps send one push. */
    private Claim claim(DocumentReference ref, String uid) throws PaymentException {
        try {
            return db.runTransaction(tx -> {
                DocumentSnapshot p = tx.get(ref).get();
                DocumentSnapshot u = tx.get(db.collection("users").document(uid)).get();

                if (!p.exists()) throw new PaymentException(404, "Payment not found.");
                if (!uid.equals(p.getString("studentUid"))) throw new PaymentException(403, "Not your payment.");
                if (!"sandbox".equals(p.getString("mode"))) throw new PaymentException(400, "Sandbox payments only.");
                if (!PENDING.equals(p.getString("status"))) throw new PaymentException(409, "Payment is not pending.");
                if (!u.exists()) throw new PaymentException(403, "Student profile not found.");
                if (!"active".equals(u.contains("accountStatus") ? u.getString("accountStatus") : "active")) {
                    throw new PaymentException(403, "Account is not active.");
                }
                String studentNo = p.getString("studentIdNumber");
                if (studentNo == null || !studentNo.equals(u.getString("registrationNo"))) {
                    throw new PaymentException(403, "Student number does not match your profile.");
                }
                Long amount = p.getLong("amount");
                String phone = p.getString("phone");
                if (amount == null || amount < 1 || amount > 250000 || phone == null
                        || !phone.matches("254[17][0-9]{8}")) {
                    throw new PaymentException(400, "Invalid amount or phone.");
                }

                String checkout = p.getString("checkoutRequestId");
                if (checkout != null && !AWAITING.equals(checkout)) {
                    return new Claim(true, checkout, phone, amount, studentNo);
                }
                if (p.get("initiatedAt") != null) {
                    throw new PaymentException(409, "Payment is already being started.");
                }
                tx.update(ref, "initiatedAt", FieldValue.serverTimestamp());
                return new Claim(false, null, phone, amount, studentNo);
            }).get();
        } catch (Exception e) {
            throw unwrap(e);
        }
    }

    // =====================================================================
    // 2. Daraja's callback arrives
    // =====================================================================

    /** @return false if Firestore could not be updated (the endpoint then answers HTTP 500). */
    boolean handleCallback(JsonObject root) {
        JsonObject cb;
        try {
            cb = root.getAsJsonObject("Body").getAsJsonObject("stkCallback");
        } catch (RuntimeException e) {
            Log.w(TAG, "Callback ignored: not an stkCallback payload");
            return true;
        }
        String checkoutId = text(cb, "CheckoutRequestID");
        String merchantId = text(cb, "MerchantRequestID");
        String rawCode = text(cb, "ResultCode");
        if (checkoutId.isEmpty() || !rawCode.matches("-?[0-9]{1,9}")) {
            // Without both we cannot tell what happened, so we must not close any payment.
            Log.w(TAG, "Callback ignored: missing or invalid CheckoutRequestID / ResultCode");
            return true;
        }
        int resultCode = Integer.parseInt(rawCode);
        String resultDesc = text(cb, "ResultDesc");

        Long amount = null;
        String receipt = null, phone = null;
        Date txDate = null;
        if (cb.has("CallbackMetadata") && cb.getAsJsonObject("CallbackMetadata").has("Item")) {
            JsonArray items = cb.getAsJsonObject("CallbackMetadata").getAsJsonArray("Item");
            for (JsonElement el : items) {
                JsonObject item = el.getAsJsonObject();
                if (!item.has("Value")) continue;
                String name = text(item, "Name");
                String value = item.get("Value").getAsString();
                switch (name) {
                    // longValueExact() refuses fractions: 99.6 must never be rounded up to match 100.
                    case "Amount" -> amount = new BigDecimal(value).longValueExact();
                    case "MpesaReceiptNumber" -> receipt = value;
                    case "PhoneNumber" -> phone = new BigDecimal(value).toBigInteger().toString();
                    case "TransactionDate" -> txDate = parseTxDate(new BigDecimal(value).toBigInteger().toString());
                    default -> { }
                }
            }
        }

        Log.i(TAG, "Callback received -> CheckoutRequestID=" + checkoutId + " MerchantRequestID=" + merchantId
                + " ResultCode=" + resultCode + " ResultDesc=" + resultDesc
                + " receipt=" + (receipt == null ? "-" : receipt)
                + " amount=" + (amount == null ? "-" : amount) + " phone=" + Log.maskPhone(phone));

        DocumentReference ref;
        try {
            ref = findPaymentByCheckoutId(checkoutId);
        } catch (Exception e) {
            Log.e(TAG, "Firestore lookup failed for checkout=" + checkoutId, e);
            return false;
        }
        if (ref == null) {
            Log.w(TAG, "UNMATCHED callback checkout=" + checkoutId + " (saved for manual review)");
            saveUnmatched(checkoutId, merchantId, resultCode, resultDesc, receipt, amount);
            return true;   // nothing we can ever do with it: do not make Daraja retry
        }

        try {
            applyResult(ref, new DarajaResult(checkoutId, merchantId, resultCode, resultDesc,
                    amount, receipt, phone, txDate, "callback"));
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Firestore update FAILED for checkout=" + checkoutId
                    + ". Payment stays PENDING and is NOT marked successful.", e);
            return false;
        }
    }

    /** The app writes the ids a moment AFTER Daraja answers, so give a very early callback a few tries. */
    private DocumentReference findPaymentByCheckoutId(String checkoutId) throws Exception {
        for (int attempt = 1; attempt <= 4; attempt++) {
            List<QueryDocumentSnapshot> docs = db.collection("payments")
                    .whereEqualTo("checkoutRequestId", checkoutId).limit(2).get().get().getDocuments();
            if (docs.size() == 1) return docs.get(0).getReference();
            if (docs.size() > 1) {
                Log.e(TAG, "More than one payment has checkout=" + checkoutId + ": refusing to guess", null);
                return null;
            }
            Thread.sleep(1000);
        }
        return null;
    }

    private void saveUnmatched(String checkoutId, String merchantId, int code, String desc,
                               String receipt, Long amount) {
        try {
            Map<String, Object> m = new HashMap<>();
            m.put("checkoutRequestId", checkoutId);
            m.put("merchantRequestId", merchantId);
            m.put("resultCode", code);
            m.put("resultDesc", desc);
            m.put("mpesaReceipt", receipt);
            m.put("amount", amount);
            m.put("receivedAt", FieldValue.serverTimestamp());
            db.collection("unmatchedCallbacks").add(m).get();
        } catch (Exception e) {
            Log.e(TAG, "Could not save unmatched callback", e);
        }
    }

    // =====================================================================
    // 3. THE one place a result is applied (callback AND query use it)
    // =====================================================================

    /**
     * Idempotent: runs in one Firestore transaction and only acts while the payment is 'pending'.
     * A duplicate callback finds a finished payment and changes nothing.
     * For a success the payment AND the student are updated TOGETHER: both or neither. If Firestore
     * fails the exception propagates, so nobody is ever told "successful" without it being saved.
     */
    Outcome applyResult(DocumentReference payRef, DarajaResult r) throws Exception {
        Outcome outcome = retry("apply result", () -> db.runTransaction(tx -> {
            DocumentSnapshot p = tx.get(payRef).get();
            if (!p.exists()) return Outcome.REJECTED;

            // A success CALLBACK may correct a payment that was closed as failed or cancelled
            // (for example by an early query). Payments flagged for review are left to a person.
            String current = p.getString("status");
            boolean lateSuccess = r.resultCode() == 0 && "callback".equals(r.source())
                    && (FAILED.equals(current) || CANCELLED.equals(current))
                    && !Boolean.TRUE.equals(p.getBoolean("needsReview"));
            if (!PENDING.equals(current) && !lateSuccess) {
                return Outcome.DUPLICATE;
            }
            String expectedCheckout = p.getString("checkoutRequestId");
            if (r.checkoutRequestId() == null || !r.checkoutRequestId().equals(expectedCheckout)) {
                return Outcome.REJECTED;
            }

            String uid = p.getString("studentUid");
            Long expectedAmount = p.getLong("amount");

            Map<String, Object> pay = new HashMap<>();
            pay.put("resultCode", r.resultCode());
            pay.put("resultDesc", r.resultDesc());
            pay.put("processedVia", r.source());
            pay.put("updatedAt", FieldValue.serverTimestamp());

            if (r.resultCode() != 0) {
                pay.put("status", r.resultCode() == 1032 ? CANCELLED : FAILED);
                tx.update(payRef, pay);
                return Outcome.FAILURE_RECORDED;
            }

            // ---- ResultCode 0: verify before registering anyone ----
            DocumentSnapshot u = tx.get(db.collection("users").document(uid)).get();
            String problem = null;
            if (!u.exists()) {
                problem = "Student profile missing";
            } else if (p.getString("studentIdNumber") == null
                    || !p.getString("studentIdNumber").equals(u.getString("registrationNo"))) {
                problem = "Student number no longer matches the profile";
            } else if (expectedAmount == null) {
                problem = "Requested amount is missing";
            } else if ("callback".equals(r.source()) && r.amount() == null) {
                problem = "M-PESA did not report the amount paid";
            } else if (r.amount() != null && !r.amount().equals(expectedAmount)) {
                problem = "Amount mismatch: M-PESA " + r.amount() + " vs requested " + expectedAmount;
            } else if (r.phone() != null && !samePhone(r.phone(), p.getString("phone"))) {
                if (Config.STRICT_PHONE_CHECK) {
                    problem = "Phone mismatch";
                } else {
                    Log.w(TAG, "Phone in callback differs from the request (expected in sandbox): callback="
                            + Log.maskPhone(r.phone()) + " request=" + Log.maskPhone(p.getString("phone")));
                }
            }
            if (problem != null) {
                // Money may have moved, but we cannot tie it safely to this student: do NOT register.
                pay.put("status", FAILED);
                pay.put("resultDesc", problem + " (M-PESA said: " + r.resultDesc() + ")");
                pay.put("needsReview", true);
                if (r.receipt() != null) pay.put("mpesaReceipt", r.receipt());
                tx.update(payRef, pay);
                Log.e(TAG, "REJECTED success for payment=" + payRef.getId() + " : " + problem, null);
                return Outcome.REJECTED;
            }

            long paid = r.amount() != null ? r.amount() : expectedAmount;
            Timestamp when = Timestamp.of(r.transactionDate() != null ? r.transactionDate() : new Date());

            pay.put("status", SUCCESS);
            pay.put("amountPaid", paid);
            pay.put("paymentDate", when);
            if (r.receipt() != null) pay.put("mpesaReceipt", r.receipt());
            if (r.merchantRequestId() != null && !r.merchantRequestId().isEmpty()) {
                pay.put("merchantRequestId", r.merchantRequestId());
            }
            tx.update(payRef, pay);

            Map<String, Object> student = new HashMap<>();
            student.put("registrationStatus", "registered");
            student.put("paymentStatus", "successful");
            student.put("amountPaid", FieldValue.increment(paid));
            student.put("mpesaReceiptNumber", r.receipt());
            student.put("checkoutRequestID", r.checkoutRequestId());
            student.put("merchantRequestID", r.merchantRequestId() != null && !r.merchantRequestId().isEmpty()
                    ? r.merchantRequestId() : p.getString("merchantRequestId"));
            student.put("paymentDate", when);
            student.put("studentUid", uid);
            // update() touches ONLY these fields: name, reg number, etc. are left alone.
            tx.update(db.collection("users").document(uid), student);
            return Outcome.SUCCESS_RECORDED;
        }).get());

        Log.i(TAG, "Firestore update result -> " + outcome + " payment=" + payRef.getId()
                + " checkout=" + r.checkoutRequestId() + " via=" + r.source()
                + " ResultCode=" + r.resultCode());
        return outcome;
    }

    // =====================================================================
    // 4. Asking Daraja when the callback is late (app button + background sweep)
    // =====================================================================

    /** Used by POST /api/stkquery. uid == null means "called by the sweeper". */
    JsonObject queryAndReconcile(String uid, String paymentId) throws PaymentException {
        DocumentReference ref = db.collection("payments").document(paymentId);
        DocumentSnapshot p;
        try {
            p = ref.get().get();
        } catch (Exception e) {
            throw unwrap(e);
        }
        if (!p.exists()) throw new PaymentException(404, "Payment not found.");
        if (uid != null && !uid.equals(p.getString("studentUid"))) throw new PaymentException(403, "Not your payment.");

        if (PENDING.equals(p.getString("status"))) {
            String checkout = p.getString("checkoutRequestId");
            if (checkout != null && !AWAITING.equals(checkout)) {
                DarajaApi.StkQueryResponse q = daraja.stkQuery(checkout);
                if (q.processing() || !FINAL_QUERY_CODES.contains(q.resultCode())) {
                    Log.i(TAG, "No final result yet: checkout=" + checkout + " ResultCode=" + q.resultCode());
                } else if (q.resultCode() == 0 && !Config.RECONCILE_SUCCESS_VIA_QUERY) {
                    Log.i(TAG, "Query says PAID but we wait for the callback (RECONCILE_SUCCESS_VIA_QUERY=false): checkout=" + checkout);
                } else {
                    try {
                        applyResult(ref, new DarajaResult(checkout, p.getString("merchantRequestId"),
                                q.resultCode(), q.resultDesc(), null, null, null, null, "query"));
                    } catch (Exception e) {
                        Log.e(TAG, "Could not apply query result", e);
                    }
                }
            }
            try { p = ref.get().get(); } catch (Exception e) { throw unwrap(e); }
        }

        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("status", p.getString("status"));
        out.addProperty("resultCode", p.getLong("resultCode") == null ? -999 : p.getLong("resultCode"));
        out.addProperty("resultDesc", p.getString("resultDesc") == null ? "" : p.getString("resultDesc"));
        return out;
    }

    /** Runs every 30 seconds: asks Daraja about payments whose callback is late, retires dead ones. */
    void sweepPending() {
        try {
            List<QueryDocumentSnapshot> docs = db.collection("payments")
                    .whereEqualTo("status", PENDING).get().get().getDocuments();
            long now = System.currentTimeMillis();
            for (QueryDocumentSnapshot d : docs) {
                Timestamp created = d.getTimestamp("createdAt");
                long age = created == null ? 0 : now - created.toDate().getTime();
                String checkout = d.getString("checkoutRequestId");
                try {
                    if (checkout == null || AWAITING.equals(checkout)) {
                        // initiatedAt set = we began a push, so the student MAY have been prompted.
                        Timestamp initiated = d.getTimestamp("initiatedAt");
                        long idle = initiated == null ? age : now - initiated.toDate().getTime();
                        if (idle > AWAITING_STALE_MS) {
                            markFailedIfPending(d.getReference(), -1, initiated == null
                                    ? "The payment was never started."
                                    : "We could not confirm the M-PESA request. If you entered your PIN, "
                                            + "do not pay again: contact the school office.",
                                    initiated != null);
                        }
                    } else if (age > RECONCILE_AFTER_MS) {
                        queryAndReconcile(null, d.getId());
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Sweep skipped payment=" + d.getId() + " : " + e.getMessage());
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Sweep failed", e);
        }
    }

    // =====================================================================
    // helpers
    // =====================================================================

    private void markFailedIfPending(DocumentReference ref, int code, String desc, boolean needsReview) {
        try {
            db.runTransaction(tx -> {
                DocumentSnapshot p = tx.get(ref).get();
                if (p.exists() && PENDING.equals(p.getString("status"))) {
                    Map<String, Object> m = new HashMap<>();
                    m.put("status", FAILED);
                    m.put("resultCode", code);
                    m.put("resultDesc", desc);
                    if (needsReview) m.put("needsReview", true);
                    m.put("updatedAt", FieldValue.serverTimestamp());
                    tx.update(ref, m);
                }
                return null;
            }).get();
        } catch (Exception e) {
            Log.e(TAG, "Could not mark payment failed: " + ref.getId(), e);
        }
    }

    private interface Action<T> { T run() throws Exception; }

    /** Temporary network failures: try up to 3 times, 1s then 2s apart. */
    private <T> T retry(String what, Action<T> action) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return action.run();
            } catch (Exception e) {
                last = e;
                Log.w(TAG, what + " failed (attempt " + attempt + "/3): " + e);
                if (attempt < 3) Thread.sleep(1000L * attempt);
            }
        }
        throw last;
    }

    private static boolean samePhone(String a, String b) {
        if (a == null || b == null) return true;
        String x = a.length() >= 9 ? a.substring(a.length() - 9) : a;
        String y = b.length() >= 9 ? b.substring(b.length() - 9) : b;
        return x.equals(y);
    }

    private static Date parseTxDate(String yyyyMMddHHmmss) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyyMMddHHmmss");
            f.setTimeZone(TimeZone.getTimeZone("Africa/Nairobi"));
            return f.parse(yyyyMMddHHmmss);
        } catch (ParseException e) {
            return null;
        }
    }

    private static String text(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    private static PaymentException unwrap(Exception e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof PaymentException pe) return pe;
            t = t.getCause();
        }
        Log.e(TAG, "Unexpected error", e);
        return new PaymentException(500, "Server error. Please try again.");
    }
}