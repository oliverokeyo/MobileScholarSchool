package com.example.mobilescholarschool.PaymentsTab;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.SetOptions;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Owns the life of a payment AFTER the student taps Pay: sends the STK push, keeps asking Daraja
 * how it went, and records the outcome.
 *
 * ---------------------------------------------------------------------------------------------
 * THE GOLDEN RULE OF THIS CLASS
 *
 *   We write FAILED / CANCELLED / SUCCESS / TIMEOUT only when DARAJA ITSELF told us the outcome
 *   (or when we can PROVE the request never left the phone).
 *   Being slow, being offline, or a request timing out is NEVER an outcome. It just means
 *   "we don't know yet", so we leave the payment PENDING and ask again.
 * ---------------------------------------------------------------------------------------------
 *
 * HOW THIS WORKS WITHOUT A SERVER
 * Safaricom's normal way to report a result is a CALLBACK: it POSTs to a public URL. An Android
 * phone has no public URL, and Cloud Functions (the usual free-looking receiver) needs the paid
 * Blaze plan. So the only thing a phone CAN do is ask Daraja "what happened to ticket X?"
 * (the STK Query endpoint) again and again. That is "polling", and it is what watch() does.
 *
 * SECURITY LIMIT (please read): the phone decides what to write. Firestore only checks the
 * WRITER, not the TRUTH. A tampered app could write "success" without paying. See the notes in
 * the answer: this design is fine for a sandbox/demo, NOT for real money.
 *
 * All the methods here block on the network, so they run on a small background thread pool.
 * Results reach the screen through the Listener (always on the main thread) and, more
 * importantly, through Firestore itself: the screens already listen to it live.
 */
final class PaymentTracker {

    /** Callbacks, always delivered on the main thread. */
    interface Listener {
        /** Daraja accepted the push: the PIN prompt is on the customer's phone. */
        void onRequestSent(String paymentId);

        /** We stopped actively watching. The payment is STILL PENDING: this is not a failure. */
        void onWatchEnded(String paymentId);

        /** Daraja gave an answer (or we proved the push never left) but Firestore was unreachable. */
        void onCouldNotSaveOutcome(String paymentId);
    }

    private static final String TAG = "PaymentTracker";

    private static final String COLLECTION_PAYMENTS = "payments";
    private static final String COLLECTION_USERS = "users";

    // Daraja ResultCodes (the real callback and the Query endpoint use these same numbers).
    private static final int RESULT_SUCCESS = 0;
    private static final int RESULT_CANCELLED_BY_USER = 1032;
    private static final int RESULT_TIMEOUT = 1037;   // "DS timeout": the phone never answered

    // How we ask Daraja "has the customer answered yet?"
    private static final long FAST_POLL_MS = 5_000;        // first two minutes: the PIN is usually quick
    private static final long SLOW_POLL_MS = 15_000;       // after that: be gentle
    private static final long FAST_PHASE_MS = 2 * 60_000;
    private static final long WATCH_LIMIT_MS = 5 * 60_000; // then we stop WATCHING (not: stop believing)

    private static final int WRITE_ATTEMPTS = 3;           // for outcomes we MUST save
    private static final long WRITE_WAIT_SECONDS = 30;

    // Where a recorded outcome came from. Stored on the document so the data is honest about
    // how (un)verified it is.
    private static final String SOURCE_DARAJA_QUERY = "client_stk_query";
    private static final String SOURCE_CLIENT = "client_local";

    private final FirebaseFirestore db = FirebaseFirestore.getInstance();
    private final String uid;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // Three threads: each watcher spends most of its life sleeping between polls.
    private final ExecutorService executor = Executors.newFixedThreadPool(3);

    // A payment is watched at most once per tracker, so a screen that keeps refreshing can
    // never start a second polling loop for the same payment.
    private final Set<String> attempted = ConcurrentHashMap.newKeySet();

    private volatile boolean stopped = false;

    PaymentTracker(@NonNull String uid, @NonNull Listener listener) {
        this.uid = uid;
        this.listener = listener;
    }

    // ------------------------------------------------------------------
    // Starting and resuming
    // ------------------------------------------------------------------

    /** A brand-new payment: token, then push, then watch. Everything runs in the background. */
    void startPayment(String paymentId, String phone, long amount, String studentNo,
                      String description) {
        if (stopped || !attempted.add(paymentId)) {
            return;
        }
        executor.execute(() -> {
            // 1. Token. If this fails NOTHING was sent to the customer: provably not started.
            String token;
            try {
                token = DarajaClient.getAccessToken();
            } catch (Exception e) {
                Log.e(TAG, "No token, so nothing was sent to the customer", e);
                finishWithoutWatching(paymentId, PaymentRecord.STATUS_FAILED,
                        PaymentRecord.RESULT_COULD_NOT_START, reasonFor(e));
                return;
            }

            // 2. The push itself.
            DarajaClient.StkPushResult push;
            try {
                push = DarajaClient.stkPush(token, phone, amount, studentNo, description);
            } catch (DarajaClient.DarajaException e) {
                Log.e(TAG, "STK push refused or unclear", e);
                if (e.requestMaybeSent) {
                    // A server-side hiccup: the prompt MAY be on the phone. Do not say "failed".
                    finishWithoutWatching(paymentId, PaymentRecord.STATUS_TIMEOUT,
                            PaymentRecord.RESULT_NOT_CONFIRMED, e.getMessage());
                } else {
                    // Daraja clearly said no: no prompt exists. A real, established failure.
                    finishWithoutWatching(paymentId, PaymentRecord.STATUS_FAILED,
                            PaymentRecord.RESULT_COULD_NOT_START, e.getMessage());
                }
                return;
            } catch (Exception e) {
                // Timeout / connection dropped / unreadable answer AFTER we sent the request.
                // The prompt may well be on the phone, and we have no ticket number to ask about.
                // That is "unknown", never "failed".
                Log.e(TAG, "STK push outcome unknown", e);
                finishWithoutWatching(paymentId, PaymentRecord.STATUS_TIMEOUT,
                        PaymentRecord.RESULT_NOT_CONFIRMED, reasonFor(e));
                return;
            }

            // 3. Remember the ticket number (so a reopened app can keep asking), then watch.
            attachIds(paymentId, push);
            post(() -> listener.onRequestSent(paymentId));
            watch(paymentId, push.checkoutRequestId);
        });
    }

    /**
     * Keep asking Daraja about a payment we already have a ticket number for: used when the app
     * was closed or rotated while the payment was pending.
     */
    void track(String paymentId, String checkoutRequestId) {
        if (stopped || !attempted.add(paymentId)) {
            return;
        }
        executor.execute(() -> watch(paymentId, checkoutRequestId));
    }

    /**
     * A payment that stayed "awaiting" (we never got a ticket number, probably because the app
     * died mid-request). We cannot ask Daraja about it, so we record the honest answer:
     * "not completed / not confirmed", which is NOT the same as FAILED.
     */
    void giveUpAwaiting(String paymentId) {
        if (stopped || !attempted.add(paymentId)) {
            return;
        }
        executor.execute(() -> applyOutcome(paymentId, PaymentRecord.STATUS_TIMEOUT,
                PaymentRecord.RESULT_NOT_CONFIRMED,
                "The request was never confirmed by M-PESA.", SOURCE_CLIENT));
    }

    /**
     * Repairs old data: a payment is SUCCESS but the student's profile never got
     * registrationStatus = "registered". Checks first, writes only if still needed.
     */
    void ensureRegistered(String paymentId) {
        if (stopped) {
            return;
        }
        executor.execute(() -> {
            DocumentReference paymentRef = db.collection(COLLECTION_PAYMENTS).document(paymentId);
            DocumentReference userRef = db.collection(COLLECTION_USERS).document(uid);
            try {
                Tasks.await(db.runTransaction(tx -> {
                    // RULE OF TRANSACTIONS: all reads first, then the writes.
                    DocumentSnapshot payment = tx.get(paymentRef);
                    DocumentSnapshot user = tx.get(userRef);
                    boolean paid = payment.exists()
                            && PaymentRecord.STATUS_SUCCESS.equals(payment.getString("status"));
                    if (paid && !isRegistered(user)) {
                        tx.set(userRef, registrationFields(paymentId), SetOptions.merge());
                    }
                    return null;
                }), WRITE_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                Log.w(TAG, "Could not repair the registration status", e);
            }
        });
    }

    /** Stops everything. Safe to call twice. Payments stay as they are in Firestore. */
    void stop() {
        stopped = true;
        executor.shutdownNow();               // wakes any sleeping watcher
        mainHandler.removeCallbacksAndMessages(null);
    }

    // ------------------------------------------------------------------
    // Watching (our substitute for Safaricom's callback)
    // ------------------------------------------------------------------

    /**
     * Asks Daraja until it gives a REAL answer or our patience for this screen runs out.
     *
     * Look at what each situation does:
     *  - Daraja says "still being processed" ........ ask again later.
     *  - Network blip / HTTP error / unreadable ...... ask again later (never a failure).
     *  - Daraja gives a final ResultCode ............. record it, done.
     *  - Final answer but Firestore is unreachable ... keep the answer's loop going and retry.
     *  - Our patience runs out ....................... payment stays PENDING. We do NOT write.
     */
    private void watch(String paymentId, String checkoutRequestId) {
        long startedAt = System.currentTimeMillis();
        String token = null;

        while (!stopped && System.currentTimeMillis() - startedAt < WATCH_LIMIT_MS) {
            long elapsed = System.currentTimeMillis() - startedAt;
            if (!sleep(elapsed < FAST_PHASE_MS ? FAST_POLL_MS : SLOW_POLL_MS)) {
                return;   // the screen closed
            }

            try {
                if (token == null) {
                    token = DarajaClient.getAccessToken();
                }
                DarajaClient.StkQueryResult answer =
                        DarajaClient.stkQuery(token, checkoutRequestId);

                if (!answer.stillProcessing) {
                    // Visible in Logcat (filter: PaymentTracker) so you can see EXACTLY what Daraja said.
                    Log.i(TAG, "Daraja answer for " + paymentId + ": code=" + answer.resultCode
                            + " desc=" + answer.resultDesc);
                    boolean saved = applyOutcome(paymentId, statusForCode(answer.resultCode),
                            answer.resultCode, answer.resultDesc, SOURCE_DARAJA_QUERY);
                    if (saved) {
                        return;   // done: the Firestore listeners tell the student
                    }
                    // Not saved (offline?). Daraja's answer is not lost: ask again and retry.
                }
            } catch (Exception e) {
                // One failed check is not the end. Maybe the token expired: fetch a fresh one.
                Log.w(TAG, "Status check failed, will retry", e);
                token = null;
            }
        }

        if (!stopped) {
            // Out of patience for NOW. Deliberately writes NOTHING: the payment stays PENDING.
            post(() -> listener.onWatchEnded(paymentId));
        }
    }

    /** Daraja's number to our status word. Only called with a REAL ResultCode from Daraja. */
    private static String statusForCode(int resultCode) {
        if (resultCode == RESULT_SUCCESS) {
            return PaymentRecord.STATUS_SUCCESS;
        }
        if (resultCode == RESULT_CANCELLED_BY_USER) {
            return PaymentRecord.STATUS_CANCELLED;
        }
        if (resultCode == RESULT_TIMEOUT) {
            return PaymentRecord.STATUS_TIMEOUT;   // "no response": not completed, not a failure
        }
        return PaymentRecord.STATUS_FAILED;        // 1 (insufficient balance), 2001 (wrong PIN)...
    }

    // ------------------------------------------------------------------
    // Writing the outcome: ONE transaction
    // ------------------------------------------------------------------

    /**
     * Records an outcome and, for a success, registers the student, in ONE atomic step.
     *
     * WHY A TRANSACTION? A transaction reads, decides, then writes, and Firestore re-runs it if
     * anyone changed the data in between. That gives us:
     *   - NO DUPLICATES: if the payment is already SUCCESS the transition is refused and nothing
     *     is written, so registration can never be applied twice.
     *   - NO HALF-DONE STATE: payment and registration change together or not at all, so the two
     *     documents can never disagree.
     *   - LATE SUCCESS: TIMEOUT -> SUCCESS is allowed by PaymentRecord.canTransition.
     *
     * Blocks, so call it from a background thread only.
     *
     * @return true if the answer is now safely in Firestore (including "already recorded")
     */
    private boolean applyOutcome(String paymentId, String newStatus, int resultCode,
                                 String resultDesc, String source) {
        DocumentReference paymentRef = db.collection(COLLECTION_PAYMENTS).document(paymentId);
        DocumentReference userRef = db.collection(COLLECTION_USERS).document(uid);
        boolean success = PaymentRecord.STATUS_SUCCESS.equals(newStatus);

        try {
            Tasks.await(db.runTransaction(tx -> {
                // ---- reads first ----
                DocumentSnapshot payment = tx.get(paymentRef);
                DocumentSnapshot user = success ? tx.get(userRef) : null;

                if (!payment.exists()) {
                    return null;
                }
                if (!PaymentRecord.canTransition(payment.getString("status"), newStatus)) {
                    return null;   // duplicate or already final: change nothing
                }

                // ---- then writes ----
                Map<String, Object> result = new HashMap<>();
                result.put("status", newStatus);
                result.put("resultCode", resultCode);
                result.put("resultDesc", resultDesc);
                result.put("updatedAt", FieldValue.serverTimestamp());
                result.put("verification", source);   // honest label: see the security notes
                tx.update(paymentRef, result);

                if (success && !isRegistered(user)) {
                    tx.set(userRef, registrationFields(paymentId), SetOptions.merge());
                }
                return null;
            }), WRITE_WAIT_SECONDS, TimeUnit.SECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            // Typically: offline, or the Firestore rules refused the write.
            Log.w(TAG, "Could not record the outcome (will retry if we can)", e);
            return false;
        }
    }

    /** For outcomes that have no polling loop behind them, so we retry the write a few times. */
    private void finishWithoutWatching(String paymentId, String status, int code, String desc) {
        if (stopped) {
            return;   // the screen closed mid-request: leave it PENDING; reopening will sort it out
        }
        for (int attempt = 1; attempt <= WRITE_ATTEMPTS; attempt++) {
            if (applyOutcome(paymentId, status, code, desc, SOURCE_CLIENT)) {
                return;
            }
            if (!sleep(2_000)) {
                return;
            }
        }
        post(() -> listener.onCouldNotSaveOutcome(paymentId));
    }

    /** Saves Daraja's ticket numbers on the payment so a reopened app can keep asking about it. */
    private void attachIds(String paymentId, DarajaClient.StkPushResult push) {
        DocumentReference paymentRef = db.collection(COLLECTION_PAYMENTS).document(paymentId);
        for (int attempt = 1; attempt <= WRITE_ATTEMPTS; attempt++) {
            try {
                Tasks.await(paymentRef.update(
                                "checkoutRequestId", push.checkoutRequestId,
                                "merchantRequestId", push.merchantRequestId),
                        WRITE_WAIT_SECONDS, TimeUnit.SECONDS);
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                Log.w(TAG, "Could not save the Daraja ids (attempt " + attempt + ")", e);
                if (!sleep(2_000)) {
                    return;
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private static boolean isRegistered(DocumentSnapshot user) {
        return user != null && user.exists()
                && "registered".equalsIgnoreCase(user.getString("registrationStatus"));
    }

    /** The fields that make a student Registered, and which payment did it. */
    private static Map<String, Object> registrationFields(String paymentId) {
        Map<String, Object> fields = new HashMap<>();
        fields.put("registrationStatus", "registered");
        fields.put("registeredAt", FieldValue.serverTimestamp());
        fields.put("registeredByPaymentId", paymentId);
        return fields;
    }

    private static String reasonFor(Exception e) {
        return e.getMessage() != null ? e.getMessage() : "Could not reach M-PESA.";
    }

    /** @return false if the thread was interrupted (the screen closed) and we should stop. */
    private boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return !stopped;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void post(Runnable action) {
        if (!stopped) {
            mainHandler.post(action);
        }
    }
}