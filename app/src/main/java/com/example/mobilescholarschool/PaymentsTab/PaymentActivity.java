package com.example.mobilescholarschool.PaymentsTab;

import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.FragmentManager;
import androidx.lifecycle.ViewModelProvider;

import com.example.mobilescholarschool.Components.AuthGuard;
import com.example.mobilescholarschool.Components.BottomNavHelper;
import com.example.mobilescholarschool.Components.OfflineBanner;           // offline sign-in
import com.example.mobilescholarschool.Components.SessionUser;
import com.example.mobilescholarschool.Components.SwipeNavigator;
import com.example.mobilescholarschool.Data.DbExecutor;
import com.example.mobilescholarschool.Data.ProfileRepository;
import com.example.mobilescholarschool.R;
import com.example.mobilescholarschool.Security.OnlineOnlyGuard;           // offline sign-in
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.ListenerRegistration;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public class PaymentActivity extends AppCompatActivity {

    // Drag-to-switch-tab with spring animation. Null until the screen is set up.
    private SwipeNavigator swipeNavigator;

    private static final String TAG = "PaymentActivity";

    // Firestore location of the student's profile: users/{uid}
    private static final String COLLECTION_USERS = "users";
    private static final String FIELD_REGISTRATION_NO = "registrationNo";

    // Firestore location of payment attempts: payments/{paymentId}
    private static final String COLLECTION_PAYMENTS = "payments";

    // The status words live in PaymentRecord (PaymentRecord.STATUS_PENDING and so on), so the
    // rules, this screen and the dialogs all share ONE definition of them.
    private static final String MODE_SANDBOX = "sandbox";

    // Placeholder stored until Daraja tells us the real CheckoutRequestID.
    private static final String CHECKOUT_AWAITING = "awaiting";

    // How far back we look for a payment whose answer we never received (app closed, rotated...).
    // CHANGED: replaces the old 90-second POLL_TIMEOUT_MS that wrote FAILED all by itself.
    private static final long RESUME_PENDING_MS = 24L * 60 * 60 * 1000;   // pending: up to a day
    private static final long RESUME_TIMEOUT_MS = 10L * 60 * 1000;        // timed out: a late success is only plausible soon
    private static final long AWAITING_GRACE_MS = 10L * 60 * 1000;        // no ticket number after this = not confirmed

    // NEW: while a payment is younger than this and still pending, its PIN prompt may still be open
    // on the phone. A second push now would be refused by Daraja (code 1001, "a transaction is
    // already in process for the current subscriber"), so we do not send one.
    private static final long PROMPT_STILL_OPEN_MS = 3L * 60 * 1000;

    // NEW: a late FAILED/CANCELLED result is only news if the payment is recent. An old payment
    // finishing in the background must not pop a "Payment failed" toast over a new payment.
    private static final long LATE_FAILURE_TOAST_MS = 15L * 60 * 1000;

    // Shown on the customer's M-PESA statement. Daraja allows 13 characters at most.
    private static final String TRANSACTION_DESC = "School fees";

    // Button text while waiting. Move into strings.xml when you next tidy up.
    private static final String LABEL_WAITING = "Waiting for M-PESA...";

    // The three looks of the registration chip (background, text).
    private static final int CHIP_NEUTRAL_BG = 0xFFECEFF1;        // checking: calm grey
    private static final int CHIP_NEUTRAL_TEXT = 0xFF455A64;
    private static final int CHIP_UNREGISTERED_BG = 0xFFFFF3E0;   // unregistered: warm, attention-getting
    private static final int CHIP_UNREGISTERED_TEXT = 0xFFE65100;
    private static final int CHIP_REGISTERED_BG = 0xFFE8F5E9;     // registered: green
    private static final int CHIP_REGISTERED_TEXT = 0xFF1B5E20;

    // Compiled once and reused, instead of being rebuilt on every button tap.
    // Accepts 07xxxxxxxx, 01xxxxxxxx, 2547xxxxxxxx and +2547xxxxxxxx.
    private static final Pattern KENYAN_PHONE =
            Pattern.compile("^(?:\\+?254|0)[17]\\d{8}$");

    private Button btnPayment;
    private EditText editStudentNo, editAmount, editPhone;

    // The "Offline mode" strip above the tab bar (offline sign-in).
    private OfflineBanner offlineBanner;

    // The grey/orange/green "Registration status" pill at the top.
    private TextView txtStatus;

    // The shared payment data (also used by the three dialogs, Home and Profile).
    private PaymentsViewModel paymentsViewModel;

    // Told whenever the payments change, so the chip updates itself the moment a payment
    // succeeds. (A field, not a lambda in onStart, so onStop can remove the SAME object.)
    private final PaymentsViewModel.Listener paymentsListener = this::handlePaymentsChanged;

    // The button's normal text, remembered so we can restore it after a payment.
    private CharSequence payButtonLabel;

    // True from the moment the payment starts until it reaches a final status. Stops double taps
    // from sending the student two prompts for one payment.
    private boolean paymentInFlight = false;

    // Our live "subscription" to one payment document. Must be removed when we are done,
    // or it keeps running (and billing reads) in the background.
    private ListenerRegistration paymentListener;

    // Owns the Daraja calls, the patient polling and the outcome writes (see PaymentTracker).
    // Null when nobody is signed in with a real account.
    private PaymentTracker tracker;

    // The payment this screen started and is waiting on (its result dialog is still owed).
    private String trackedPaymentId;

    // Payments whose outcome the student has already been told about.
    private final Set<String> announced = new HashSet<>();
    private boolean baselineTaken = false;

    // Payments we already asked the tracker to repair, so we ask only once.
    private final Set<String> repairRequested = new HashSet<>();

    /**
     * Every touch on this screen passes through here BEFORE any view sees it. We ask the swipe
     * navigator first: if the user is dragging sideways it takes over (returns true) and the
     * views underneath never see that gesture. Otherwise everything works exactly as before.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (swipeNavigator != null && swipeNavigator.onTouchEvent(ev)) {
            return true;
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Payment screen must never be reachable while signed out.
        if (AuthGuard.redirectIfSignedOut(this)) {
            return;
        }

        setupEdgeToEdge();

        // Bottom navigation: highlight the Payments tab and wire up the other tabs.
        BottomNavHelper.setup(this, R.id.nav_payments);
        // Must come AFTER BottomNavHelper.setup (it reads what setup leaves behind).
        swipeNavigator = new SwipeNavigator(this, R.id.nav_payments);
        offlineBanner = OfflineBanner.standard(this);   // "Offline mode" strip above the tab bar

        bindViews();
        setupRegistrationStatus();
        setupDialogTriggers();
        prefillStudentNumber();

        btnPayment.setOnClickListener(v -> onPayClicked());
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (offlineBanner != null) {
            offlineBanner.start();
        }
        // Only listen while the screen is visible. paymentsViewModel is null when onCreate
        // returned early (signed out), hence the check.
        if (paymentsViewModel != null) {
            paymentsViewModel.addListener(paymentsListener);
            handlePaymentsChanged();   // catch anything that changed while we were away
        }
    }

    @Override
    protected void onStop() {
        if (offlineBanner != null) {
            offlineBanner.stop();
        }
        if (paymentsViewModel != null) {
            paymentsViewModel.removeListener(paymentsListener);
        }
        super.onStop();
    }

    // Clean up everything that could outlive the screen.
    @Override
    protected void onDestroy() {
        if (tracker != null) {
            tracker.stop();   // payments stay as they are in Firestore; reopening resumes them
        }
        stopListeningForResult();
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // Setup
    // ------------------------------------------------------------------

    private void setupEdgeToEdge() {
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_payment);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });
    }

    private void bindViews() {
        btnPayment = findViewById(R.id.btnPayment);
        editStudentNo = findViewById(R.id.editTxtTxtStudentNo);
        editAmount = findViewById(R.id.editTxtNumberAmount);
        editPhone = findViewById(R.id.editTxtNumberPhoneNo);
        txtStatus = findViewById(R.id.txtViewStatus);
        payButtonLabel = btnPayment.getText();
    }

    // ------------------------------------------------------------------
    // Registration status chip
    // ------------------------------------------------------------------

    /** Gets (or re-uses, after a rotation) the shared data and starts it loading. */
    private void setupRegistrationStatus() {
        paymentsViewModel = new ViewModelProvider(this).get(PaymentsViewModel.class);

        FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
        if (user != null) {
            paymentsViewModel.start(user.getUid());
            tracker = new PaymentTracker(user.getUid(), trackerListener);
        } else if (SessionUser.isOfflineSession()) {
            // Signed in offline with the saved password: payments live on the server and there is
            // no Firebase user to ask. Leave the data un-started so the chip keeps saying
            // "Checking..." instead of a false "Unregistered" (ProfileActivity does the same).
        } else {
            paymentsViewModel.startWithoutAccount();   // a waiting sign-up has nothing on the server
        }
        refreshRegistrationStatus();
    }

    /**
     * Unregistered before a successful payment, Registered after. The chip has a third,
     * "Checking...", look so we never claim Unregistered just because data has not arrived yet.
     */
    private void refreshRegistrationStatus() {
        if (paymentsViewModel == null) {
            return;
        }
        if (!paymentsViewModel.isRegistrationKnown()) {
            applyStatusChip(R.string.registration_status_checking, CHIP_NEUTRAL_BG, CHIP_NEUTRAL_TEXT);
        } else if (paymentsViewModel.isRegistered()) {
            applyStatusChip(R.string.registration_status_registered,
                    CHIP_REGISTERED_BG, CHIP_REGISTERED_TEXT);
        } else {
            applyStatusChip(R.string.registration_status_unregistered,
                    CHIP_UNREGISTERED_BG, CHIP_UNREGISTERED_TEXT);
        }
    }

    private void applyStatusChip(@StringRes int labelRes, int backgroundColor, int textColor) {
        // Draw the pill in code so its colour can change. We keep the padding the layout gave it,
        // because swapping a background can reset padding.
        int left = txtStatus.getPaddingLeft();
        int top = txtStatus.getPaddingTop();
        int right = txtStatus.getPaddingRight();
        int bottom = txtStatus.getPaddingBottom();

        GradientDrawable pill = new GradientDrawable();
        pill.setColor(backgroundColor);
        pill.setCornerRadius(dp(100));   // far larger than the chip is tall: gives fully round ends
        txtStatus.setBackground(pill);
        txtStatus.setPadding(left, top, right, bottom);

        txtStatus.setTextColor(textColor);
        txtStatus.setText(getString(R.string.registration_status_format, getString(labelRes)));
    }

    private float dp(int value) {
        return value * getResources().getDisplayMetrics().density;
    }

    // ------------------------------------------------------------------
    // The cards and the bell open the dialogs
    // ------------------------------------------------------------------

    private void setupDialogTriggers() {
        // The card AND its arrow button both open it: a button inside a card swallows the tap
        // before the card sees it, so each needs its own listener.
        View.OnClickListener openHistory = v ->
                showDialogOnce(new TransactionHistoryDialogFragment(), TransactionHistoryDialogFragment.TAG);
        findViewById(R.id.cardTransactions).setOnClickListener(openHistory);
        findViewById(R.id.imgForward).setOnClickListener(openHistory);

        View.OnClickListener openRegistration = v ->
                showDialogOnce(new RegistrationDetailsDialogFragment(), RegistrationDetailsDialogFragment.TAG);
        findViewById(R.id.cardRegistration).setOnClickListener(openRegistration);
        findViewById(R.id.imgForwardPrint).setOnClickListener(openRegistration);

        findViewById(R.id.imgNotifications).setOnClickListener(v ->
                showDialogOnce(new NotificationsDialogFragment(), NotificationsDialogFragment.TAG));
    }

    /** Shows a dialog unless one with this tag is already up (a fast double tap would stack two). */
    private void showDialogOnce(DialogFragment dialog, String tag) {
        FragmentManager fragmentManager = getSupportFragmentManager();
        // isStateSaved(): showing a fragment after onSaveInstanceState throws an exception.
        if (fragmentManager.isStateSaved() || fragmentManager.findFragmentByTag(tag) != null) {
            return;
        }
        dialog.show(fragmentManager, tag);
    }

    // ------------------------------------------------------------------
    // Student number
    // ------------------------------------------------------------------

    /**
     * Asks the LOCAL database first (instant, works offline), and only falls back to
     * Firestore when this phone has no saved copy yet.
     *
     * An offline session or a waiting sign-up has no Firebase user, so there is no server
     * read to fall back on: the student can simply type the number.
     */
    private void prefillStudentNumber() {
        String uid = SessionUser.uid(getApplicationContext());   // real uid OR provisional id
        if (uid == null) {
            return; // AuthGuard already handles signed-out users; this just avoids a crash
        }

        DbExecutor.async(() -> ProfileRepository.get(getApplicationContext(), uid), local -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (local != null && local.registrationNo != null && !local.registrationNo.trim().isEmpty()) {
                fillStudentNumber(local.registrationNo.trim());
            } else {
                FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
                if (user != null) {
                    prefillFromServer(user);
                }
            }
        });
    }

    /** The original Firestore read, now only the fallback. */
    private void prefillFromServer(FirebaseUser user) {
        FirebaseFirestore.getInstance()
                .collection(COLLECTION_USERS)
                .document(user.getUid())
                .get()
                .addOnSuccessListener(this, doc -> {
                    String regNo = doc.getString(FIELD_REGISTRATION_NO);
                    if (regNo != null) {
                        fillStudentNumber(regNo);
                    }
                })
                // Failing quietly is fine here: the student can simply type the number
                .addOnFailureListener(this, e ->
                        Log.e(TAG, "Could not prefill student number", e));
    }

    private void fillStudentNumber(@NonNull String regNo) {
        // Don't overwrite anything the student already typed while we were loading
        boolean boxIsEmpty = editStudentNo.getText().toString().trim().isEmpty();
        if (boxIsEmpty) {
            editStudentNo.setText(regNo);
        }
    }

    // ------------------------------------------------------------------
    // Payment
    // ------------------------------------------------------------------

    private void onPayClicked() {
        // Ignore taps while a payment is already waiting for its result.
        if (paymentInFlight) {
            return;
        }
        if (!MpesaConfig.isConfigured()) {
            Toast.makeText(this, "Add your Daraja sandbox keys to MpesaConfig.java first.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (!inputsAreComplete()) {
            return;
        }
        if (hasPromptStillOpen()) {
            Toast.makeText(this, R.string.toast_payment_already_pending, Toast.LENGTH_LONG).show();
            return;
        }
        // A payment is a SENSITIVE operation. It only goes ahead after the server has just
        // confirmed this student (see OnlineOnlyGuard): an offline sign-in, a waiting sign-up, a
        // disabled account or no connection all stop here with a clear message instead.
        OnlineOnlyGuard.requireServerAuth(this, this::startStkPush);
    }

    // ------------------------------------------------------------------
    // Daraja STK push (SANDBOX, called straight from the app)
    //
    //   1. write payments/{id} as 'pending'      (record the INTENT before touching money)
    //   2. PaymentTracker, in the background:    token -> STK push -> save the CheckoutRequestID
    //   3. PaymentTracker keeps ASKING Daraja:   "has the customer answered?"
    //   4. ONLY when Daraja gives a real answer, ONE Firestore transaction writes the payment's
    //      final status and, for a success, registers the student
    //   5. The listeners below show the result, and the status chip flips by itself
    //
    // Nothing in steps 2-3 can write FAILED just because we were slow or offline: a slow or
    // missing answer simply leaves the payment PENDING.
    //
    // LESSON: OnlineOnlyGuard is a courtesy, not the lock. A modified app can skip any check made
    // on the phone. For real money, a backend must hold the secrets, receive Safaricom's callback
    // and be the only thing allowed to write a payment's result. See the security notes.
    // ------------------------------------------------------------------

    /** Step 1: record the intent, then hand over to the tracker. Runs only AFTER the guard approved. */
    private void startStkPush() {
        // The guard can call back after a delay, so a double tap may have started one already.
        if (paymentInFlight) {
            return;
        }
        FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
        if (user == null || tracker == null) {
            Toast.makeText(this, "Please sign in again.", Toast.LENGTH_LONG).show();
            return;
        }

        String studentNo = removeSpaces(editStudentNo.getText().toString());
        long amount = Long.parseLong(removeSpaces(editAmount.getText().toString())); // validated already
        String phone = toDarajaPhone(removeSpaces(editPhone.getText().toString()));

        setPaymentInFlight(true);

        // document() with no argument asks Firestore for a fresh, unique id (no write yet).
        DocumentReference paymentRef = FirebaseFirestore.getInstance()
                .collection(COLLECTION_PAYMENTS)
                .document();

        Map<String, Object> payment = new HashMap<>();
        payment.put("studentUid", user.getUid());
        payment.put("studentIdNumber", studentNo);
        payment.put("phone", phone);
        payment.put("amount", amount);
        payment.put("status", PaymentRecord.STATUS_PENDING);
        payment.put("mode", MODE_SANDBOX);
        payment.put("checkoutRequestId", CHECKOUT_AWAITING);
        payment.put("createdAt", FieldValue.serverTimestamp());   // rules demand the SERVER's clock

        paymentRef.set(payment)
                .addOnSuccessListener(this, unused -> {
                    listenForResult(paymentRef);
                    tracker.startPayment(paymentRef.getId(), phone, amount, studentNo,
                            TRANSACTION_DESC);
                })
                .addOnFailureListener(this, e -> {
                    Log.e(TAG, "Could not create payment", e);
                    setPaymentInFlight(false);
                    Toast.makeText(this,
                            "Could not start the payment. Check that your student number matches your profile.",
                            Toast.LENGTH_LONG).show();
                });
    }

    /** What the tracker tells us (always on the main thread). */
    private final PaymentTracker.Listener trackerListener = new PaymentTracker.Listener() {
        @Override
        public void onRequestSent(String paymentId) {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            // The same words the bell shows (R.string.toast_check_phone).
            Toast.makeText(PaymentActivity.this, R.string.toast_check_phone, Toast.LENGTH_LONG).show();
        }

        @Override
        public void onWatchEnded(String paymentId) {
            // Our patience for this screen ran out. The payment is STILL PENDING, so we say so,
            // free the button, and leave the result listener running in case it resolves.
            if (isFinishing() || isDestroyed() || !paymentId.equals(trackedPaymentId)) {
                return;
            }
            setPaymentInFlight(false);
            Toast.makeText(PaymentActivity.this, R.string.toast_still_pending, Toast.LENGTH_LONG).show();
        }

        @Override
        public void onCouldNotSaveOutcome(String paymentId) {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            stopListeningForResult();
            setPaymentInFlight(false);
            Toast.makeText(PaymentActivity.this,
                    "Could not save the result. Check your connection and try again.",
                    Toast.LENGTH_LONG).show();
        }
    };

    /**
     * Watches the payment document. Firestore calls us every time it changes.
     * The pending write we made earlier also triggers it, so we ignore 'pending'.
     */
    private void listenForResult(DocumentReference paymentRef) {
        stopListeningForResult();   // never keep two listeners running
        trackedPaymentId = paymentRef.getId();

        // Passing "this" ties the listener to the screen's lifecycle as a safety net.
        paymentListener = paymentRef.addSnapshotListener(this, (snapshot, error) -> {
            if (error != null) {
                Log.e(TAG, "Payment listener failed", error);
                return;
            }
            if (snapshot == null || !snapshot.exists()) {
                return;
            }
            // Firestore shows OUR OWN writes instantly, before the server has accepted them. If
            // the rules then reject the write, it is rolled back. So never announce a result
            // until the server has confirmed it.
            if (snapshot.getMetadata().hasPendingWrites()) {
                return;
            }
            if (PaymentRecord.STATUS_PENDING.equals(snapshot.getString("status"))) {
                return;   // pending (including "delayed") is never announced as a result
            }
            // A final status has arrived: stop listening, free the button, tell the student.
            stopListeningForResult();
            setPaymentInFlight(false);
            showResult(snapshot);
        });
    }

    /**
     * Tells the student how it went. The words come from strings.xml via PaymentFormat, the same
     * source the bell uses, so a result and its notification can never disagree.
     */
    private void showResult(DocumentSnapshot snapshot) {
        PaymentRecord payment = PaymentRecord.from(snapshot);
        announced.add(payment.id);   // so the "late result" toast does not repeat this one

        String title;
        String message;
        if (payment.isSuccess()) {
            title = getString(R.string.payment_success_title);
            message = getString(R.string.payment_success_message, PaymentFormat.money(payment.amount))
                    + "\n" + getString(R.string.payment_sandbox_note);
            editAmount.setText("");   // ready for the next payment
        } else {
            title = PaymentFormat.problemTitle(this, payment);
            message = PaymentFormat.problemMessage(this, payment);
        }

        if (isFinishing() || isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show();
        // The student's registration was already written in the SAME transaction as the success
        // (PaymentTracker.applyOutcome). Nothing more to do here.
    }

    // ------------------------------------------------------------------
    // Reacting to live changes in the payments and the profile
    // ------------------------------------------------------------------

    /** True if an earlier payment is still pending and young enough that its prompt may be open. */
    private boolean hasPromptStillOpen() {
        if (paymentsViewModel == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        for (PaymentRecord payment : paymentsViewModel.getPayments()) {
            if (payment.isPending() && now - payment.createdAt.getTime() <= PROMPT_STILL_OPEN_MS) {
                return true;
            }
        }
        return false;
    }

    /** Runs on EVERY change to the student's payments or profile. */
    private void handlePaymentsChanged() {
        refreshRegistrationStatus();
        announceLateResults();
        resumePendingPayments();
        repairRegistrationIfNeeded();
    }

    /**
     * A payment can finish when this screen did not start it (the app was closed, or the answer
     * arrived after our patience ran out). The student must still hear about it, once.
     */
    private void announceLateResults() {
        if (paymentsViewModel == null || !paymentsViewModel.isLoaded()) {
            return;
        }
        // The first time we look, everything already finished is "old news": remember it silently.
        boolean firstLook = !baselineTaken;
        baselineTaken = true;
        long now = System.currentTimeMillis();

        for (PaymentRecord payment : paymentsViewModel.getPayments()) {
            if (payment.isPending() || payment.isTimeout()) {
                continue;   // not final yet (a timeout may still become a late success)
            }
            if (payment.id.equals(trackedPaymentId)) {
                continue;   // its own listener will show the proper result dialog
            }
            if (!announced.add(payment.id) || firstLook) {
                continue;
            }
            boolean recent = now - payment.createdAt.getTime() <= LATE_FAILURE_TOAST_MS;
            if (!payment.isSuccess() && !recent) {
                continue;   // an old payment settling quietly in the background: the bell has it
            }
            String text = payment.isSuccess()
                    ? getString(R.string.payment_success_title) + ": "
                    + getString(R.string.payment_success_message, PaymentFormat.money(payment.amount))
                    : PaymentFormat.problemTitle(this, payment) + ": "
                    + PaymentFormat.problemMessage(this, payment);
            Toast.makeText(this, text, Toast.LENGTH_LONG).show();
        }
    }

    /**
     * REQUIREMENT "app closed during payment": a payment that is still pending in Firestore gets
     * its polling restarted from the saved CheckoutRequestID, so reopening the app finds the
     * real, up-to-date outcome (and the chip flips if it succeeded).
     */
    private void resumePendingPayments() {
        if (tracker == null || paymentsViewModel == null || !paymentsViewModel.isLoaded()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (PaymentRecord payment : paymentsViewModel.getPayments()) {
            if (!payment.isPending() && !payment.isTimeout()) {
                continue;
            }
            long age = now - payment.createdAt.getTime();
            if (age > (payment.isPending() ? RESUME_PENDING_MS : RESUME_TIMEOUT_MS)) {
                continue;
            }
            if (payment.hasCheckoutRequestId()) {
                tracker.track(payment.id, payment.checkoutRequestId);
            } else if (payment.isPending() && age > AWAITING_GRACE_MS) {
                tracker.giveUpAwaiting(payment.id);   // recorded as "not completed", never "failed"
            }
        }
    }

    /**
     * Old data fix: a payment is confirmed SUCCESS in Firestore but the profile never got
     * registrationStatus = "registered" (the old code never wrote it). Repairs it once.
     */
    private void repairRegistrationIfNeeded() {
        if (tracker == null || paymentsViewModel == null
                || !paymentsViewModel.isProfileKnown()
                || paymentsViewModel.isProfileMarkedRegistered()) {
            return;
        }
        PaymentRecord first = paymentsViewModel.getFirstSuccess();
        if (first != null && repairRequested.add(first.id)) {
            tracker.ensureRegistered(first.id);
        }
    }

    private void stopListeningForResult() {
        if (paymentListener != null) {
            paymentListener.remove();
            paymentListener = null;
        }
        trackedPaymentId = null;
    }

    /** Locks the button and changes its text while we wait; restores it afterwards. */
    private void setPaymentInFlight(boolean inFlight) {
        paymentInFlight = inFlight;
        btnPayment.setEnabled(!inFlight);
        btnPayment.setText(inFlight ? LABEL_WAITING : payButtonLabel);
    }

    /** Daraja wants 2547XXXXXXXX: no "+", no leading 0. Input is already validated. */
    private String toDarajaPhone(String phone) {
        String digits = phone.startsWith("+") ? phone.substring(1) : phone;
        if (digits.startsWith("0")) {
            digits = "254" + digits.substring(1);
        }
        return digits;
    }

    // ------------------------------------------------------------------
    // Validation
    // ------------------------------------------------------------------

    private boolean inputsAreComplete() {
        String studentNo = removeSpaces(editStudentNo.getText().toString());
        String amount = removeSpaces(editAmount.getText().toString());
        String phone = removeSpaces(editPhone.getText().toString());

        // Each failed check calls requestFocus(), and the LAST call wins. So we check
        // from the bottom field up: the cursor ends on the TOPMOST field with a problem.
        // The results go into variables first so that every field shows its own error
        // (using && directly would stop at the first failure and hide the rest).
        boolean phoneOk = check(editPhone, phoneError(phone));
        boolean amountOk = check(editAmount, amountError(amount));
        boolean studentNoOk = check(editStudentNo, studentNoError(studentNo));

        return phoneOk && amountOk && studentNoOk;
    }

    /**
     * If error is null the field is fine. Otherwise show the error on the field,
     * move focus to it, and return false.
     */
    private boolean check(EditText field, String error) {
        if (error == null) {
            return true;
        }
        field.setError(error);
        field.requestFocus();
        return false;
    }

    /** Phone: required, no letters, and must look like a Kenyan number. */
    private String phoneError(String phone) {
        if (phone.isEmpty()) {
            return getString(R.string.error_phone_required);
        }
        if (containsLetters(phone)) {
            return getString(R.string.error_phone_letters);
        }
        if (!KENYAN_PHONE.matcher(phone).matches()) {
            // Catches numbers that are too short or too long before they reach M-PESA
            return getString(R.string.error_phone_format);
        }
        return null;
    }

    /** Amount: required, and must be a whole number of at least 1. */
    private String amountError(String amount) {
        if (amount.isEmpty()) {
            return getString(R.string.error_amount_required);
        }
        if (!isAtLeastOne(amount)) {
            return getString(R.string.error_amount_invalid);
        }
        return null;
    }

    /** Student number: required. */
    private String studentNoError(String studentNo) {
        return studentNo.isEmpty() ? getString(R.string.error_student_no_required) : null;
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    /** Removes every space, tab and newline: "07xx xxx xxx " becomes "07xxxxxxxx". */
    private String removeSpaces(String text) {
        return text.replaceAll("\\s+", "");
    }

    /** True if the text has at least one alphabetical character. */
    private boolean containsLetters(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetter(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** True if the text is a whole number that is 1 or more. */
    private boolean isAtLeastOne(String text) {
        try {
            return Long.parseLong(text) >= 1;
        } catch (NumberFormatException e) {
            // Not a valid number, or too big to store
            return false;
        }
    }
}