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
import com.google.android.gms.tasks.Task;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.GetTokenResult;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.ListenerRegistration;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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

    // How long this screen keeps nudging the server ("any news from Daraja?"). The Firestore
    // listener is what actually updates the screen; this only helps a late callback along.
    private static final long QUERY_INTERVAL_MS = 8_000;
    private static final long QUERY_WINDOW_MS = 120_000;

    // Shown on the customer's M-PESA statement. Daraja allows 13 characters at most.
    private static final String TRANSACTION_DESC = "School fees";

    // Button text while waiting. Move into strings.xml when you next tidy up.
    private static final String LABEL_SENDING = "Sending request...";
    private static final String LABEL_WAITING = "Waiting for M-PESA...";
    private static final String LABEL_PENDING_TOAST =
            "Still waiting for M-PESA to confirm. Your status will update by itself.";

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
    private final PaymentsViewModel.Listener paymentsListener = this::refreshRegistrationStatus;

    // The button's normal text, remembered so we can restore it after a payment.
    private CharSequence payButtonLabel;

    // True from the moment the payment starts until it reaches a final status. Stops double taps
    // from sending the student two prompts for one payment.
    // CHANGED: volatile, because the polling loop now reads it from a background thread.
    // "volatile" makes every thread see the latest value instead of a stale cached copy.
    private volatile boolean paymentInFlight = false;

    // NEW: the id of the payment this screen is currently waiting for. A polling loop compares
    // its own payment id with this one and stops itself when they no longer match (a newer
    // payment replaced it), so an old loop can never keep working for a payment we left behind.
    private volatile String activePaymentId;

    // NEW: the moment the student tapped Pay. Only used to print timing lines in Logcat, so we
    // can SEE which step is slow instead of guessing.
    private volatile long payTappedAt;

    // Our live "subscription" to one payment document. Must be removed when we are done,
    // or it keeps running (and billing reads) in the background.
    private ListenerRegistration paymentListener;

    // Background threads for all Daraja calls. Network calls on the main thread freeze the
    // screen (and Android throws NetworkOnMainThreadException), so they all go here.
    //
    // CHANGED: this used to be Executors.newSingleThreadExecutor(): ONE thread, one job at a
    // time. The 2-minute polling loop sat on that thread, so the NEXT payment request had to
    // wait in the queue behind it. A cached pool gives each job its own thread and reuses
    // threads that have finished, so the payment request never waits for anything else.
    private final ExecutorService networkExecutor = Executors.newCachedThreadPool();

    // Set to false when the screen closes so the polling loop knows to stop.
    private volatile boolean screenAlive = true;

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

        prewarmServer();
    }

    /**
     * Speeds up the FIRST tap: while the student is still typing, fetch their sign-in token
     * (it is cached) and wake the connection to the payment server (DNS, TLS, tunnel).
     */
    private void prewarmServer() {
        if (!MpesaConfig.isConfigured()) {
            return;
        }
        FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
        if (user != null) {
            user.getIdToken(false);
        }
        networkExecutor.execute(PaymentServerClient::warmUp);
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
            refreshRegistrationStatus();   // catch anything that changed while we were away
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
        screenAlive = false;
        networkExecutor.shutdownNow();   // also wakes the polling loop if it is sleeping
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
        } else if (paymentsViewModel.hasPendingPayment()) {
            applyStatusChip(R.string.registration_status_pending,
                    CHIP_NEUTRAL_BG, CHIP_NEUTRAL_TEXT);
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
            Toast.makeText(this, "Set SERVER_BASE_URL in MpesaConfig.java to your payment server first.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (!inputsAreComplete()) {
            return;
        }
        // NEW: start the stopwatch. Every "Timing ->" line below counts from this moment.
        payTappedAt = System.currentTimeMillis();
        Log.d(TAG, "Timing -> Pay tapped (stopwatch starts)");

        // A payment is a SENSITIVE operation. It only goes ahead after the server has just
        // confirmed this student (see OnlineOnlyGuard): an offline sign-in, a waiting sign-up, a
        // disabled account or no connection all stop here with a clear message instead.
        OnlineOnlyGuard.requireServerAuth(this, this::startStkPush);
    }

    // NEW: milliseconds since the student tapped Pay.
    private long sinceTap() {
        return System.currentTimeMillis() - payTappedAt;
    }

    // ------------------------------------------------------------------
    // STK push (Daraja SANDBOX, driven by the Java payment server)
    //
    //   1. app writes payments/{id} as 'pending'      (record the INTENT; rules force 'pending')
    //   2. app sends the id + Firebase ID token to the Java server
    //   3. server validates, calls Daraja, stores CheckoutRequestID on the document
    //   4. Daraja calls the SERVER's callback; the server verifies ResultCode 0, then updates
    //      payments/{id} AND users/{uid}.registrationStatus in one transaction
    //   5. this screen only LISTENS to Firestore (below). It never declares success itself.
    // ------------------------------------------------------------------

    /** Step 1: record the intent, then ask the server to start the push. */
    private void startStkPush() {
        if (paymentInFlight) {
            return;
        }
        FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
        if (user == null) {
            Toast.makeText(this, "Please sign in again.", Toast.LENGTH_LONG).show();
            return;
        }

        // NEW: how long did OnlineOnlyGuard take to approve the payment?
        Log.d(TAG, "Timing -> guard approved at +" + sinceTap() + " ms");

        String studentNo = removeSpaces(editStudentNo.getText().toString());
        long amount = Long.parseLong(removeSpaces(editAmount.getText().toString())); // validated already
        String phone = toDarajaPhone(removeSpaces(editPhone.getText().toString()));

        setPaymentInFlight(true);
        Toast.makeText(this, "Sending request to M-PESA...", Toast.LENGTH_SHORT).show();

        // Start fetching the sign-in token NOW, in parallel with saving the payment, instead of
        // one after the other. (Usually it is already cached, so this is instant.)
        Task<GetTokenResult> tokenTask = user.getIdToken(false);

        DocumentReference paymentRef = FirebaseFirestore.getInstance()
                .collection(COLLECTION_PAYMENTS)
                .document();

        // NEW: remember WHICH payment this screen is now waiting for.
        activePaymentId = paymentRef.getId();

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
                    Log.d(TAG, "Payment record created -> " + paymentRef.getId() + " (pending)");
                    Log.d(TAG, "Timing -> Firestore confirmed the write at +" + sinceTap() + " ms");
                    listenForResult(paymentRef);
                    requestStkPush(tokenTask, paymentRef);
                })
                .addOnFailureListener(this, e -> {
                    Log.e(TAG, "Could not create payment", e);
                    setPaymentInFlight(false);
                    Toast.makeText(this,
                            "Could not start the payment. Check that your student number matches your profile.",
                            Toast.LENGTH_LONG).show();
                });
    }

    /** Step 2: get a fresh ID token, then talk to the server on the background thread. */
    private void requestStkPush(Task<GetTokenResult> tokenTask, DocumentReference paymentRef) {
        tokenTask
                .addOnSuccessListener(this, tokenResult -> {
                    String idToken = tokenResult.getToken();
                    if (idToken == null) {
                        onServerUnreachable("Could not verify your sign-in.");
                        return;
                    }
                    networkExecutor.execute(() -> {
                        // NEW: if this number is big, the request sat in a queue before it left.
                        Log.d(TAG, "Timing -> request leaves the phone at +" + sinceTap() + " ms");
                        PaymentServerClient.StartResult result =
                                PaymentServerClient.startStkPush(idToken, paymentRef.getId());
                        Log.d(TAG, "Timing -> server answered at +" + sinceTap() + " ms (accepted="
                                + result.accepted + ")");
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            if (result.accepted) {
                                btnPayment.setText(LABEL_WAITING);   // "Sending..." -> "Waiting..."
                                Toast.makeText(this, R.string.toast_check_phone, Toast.LENGTH_LONG).show();
                            } else if (!result.reachedServer) {
                                onServerUnreachable(result.message);
                            }
                            // else: the server reached Daraja and it refused. The server already marked
                            // the payment 'failed' in Firestore and the listener shows the reason.
                        });
                        if (result.accepted) {
                            nudgeServerUntilResolved(idToken, paymentRef.getId());
                        }
                    });
                })
                .addOnFailureListener(this, e -> {
                    Log.e(TAG, "Could not get an ID token", e);
                    onServerUnreachable("Could not verify your sign-in.");
                });
    }

    private void onServerUnreachable(String message) {
        stopListeningForResult();
        setPaymentInFlight(false);
        Toast.makeText(this, message == null ? "Could not reach the payment server." : message,
                Toast.LENGTH_LONG).show();
    }

    /**
     * BACKGROUND thread. If Daraja's callback is late, ask the server to check with Daraja.
     * The server decides; this loop never writes anything and never decides success.
     * If the window ends and it is still pending, the payment stays pending: the Firestore
     * listener (and the server's own sweep) will deliver the result whenever it arrives.
     *
     * CHANGED: the loop now also stops when
     *   - the payment already reached a final status (paymentInFlight became false), or
     *   - a newer payment replaced this one (activePaymentId no longer matches).
     * Before, it ran for the full two minutes no matter what.
     */
    private void nudgeServerUntilResolved(String idToken, String paymentId) {
        long deadline = System.currentTimeMillis() + QUERY_WINDOW_MS;
        while (screenAlive && stillWaitingFor(paymentId) && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(QUERY_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            // Things can change while we sleep, so check again before bothering the server.
            if (!stillWaitingFor(paymentId)) {
                return;
            }
            PaymentServerClient.QueryResult answer = PaymentServerClient.query(idToken, paymentId);
            if (answer.isFinal()) {
                return;   // the Firestore listener shows the result
            }
        }
        if (screenAlive && stillWaitingFor(paymentId)) {
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !stillWaitingFor(paymentId)) {
                    return;
                }
                setPaymentInFlight(false);   // free the button; the payment stays pending, listener stays on
                Toast.makeText(this, LABEL_PENDING_TOAST, Toast.LENGTH_LONG).show();
            });
        }
    }

    // NEW: true while THIS payment is still the one the screen is waiting on.
    private boolean stillWaitingFor(String paymentId) {
        return paymentInFlight && paymentId.equals(activePaymentId);
    }

    /**
     * Watches the payment document. Firestore calls us every time it changes.
     * The pending write we made earlier also triggers it, so we ignore 'pending'.
     */
    private void listenForResult(DocumentReference paymentRef) {
        stopListeningForResult();   // never keep two listeners running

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
                return;
            }
            // A final status has arrived: stop listening, free the button, tell the student.
            stopListeningForResult();
            setPaymentInFlight(false);
            showResult(snapshot);
        });
    }

    /**
     * Tells the student how it went. The words come from strings.xml, the same strings the bell
     * uses, so a result and its notification can never disagree.
     */
    private void showResult(DocumentSnapshot payment) {
        String status = payment.getString("status");
        String description = payment.getString("resultDesc");
        Long amount = payment.getLong("amount");

        String title;
        String message;
        if (PaymentRecord.STATUS_SUCCESS.equals(status)) {
            title = getString(R.string.payment_success_title);
            message = getString(R.string.payment_success_message,
                    PaymentFormat.money(amount == null ? 0 : amount))
                    + "\n" + getString(R.string.payment_sandbox_note);
            editAmount.setText("");   // ready for the next payment
        } else if (PaymentRecord.STATUS_CANCELLED.equals(status)) {
            title = getString(R.string.payment_cancelled_title);
            message = getString(R.string.payment_cancelled_message);
        } else {
            title = getString(R.string.payment_failed_title);
            message = description != null && !description.isEmpty()
                    ? description : getString(R.string.payment_failed_default);
        }

        if (isFinishing() || isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show();

        // The registration chip is NOT changed here. It follows users/{uid}.registrationStatus,
        // which only the Java server writes after Daraja's callback reported ResultCode 0.
    }

    private void stopListeningForResult() {
        if (paymentListener != null) {
            paymentListener.remove();
            paymentListener = null;
        }
    }

    /** Locks the button and changes its text while we wait; restores it afterwards. */
    private void setPaymentInFlight(boolean inFlight) {
        paymentInFlight = inFlight;
        btnPayment.setEnabled(!inFlight);
        btnPayment.setText(inFlight ? LABEL_SENDING : payButtonLabel);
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