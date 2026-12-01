package com.example.mobilescholarschool.PaymentsTab;

import android.content.Context;
import android.text.format.DateUtils;

import com.example.mobilescholarschool.R;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Turns payment data into text and colours, so the three dialogs all say things the same way. */
final class PaymentFormat {

    private static final int COLOR_SUCCESS = 0xFF1B5E20;    // dark green
    private static final int COLOR_PENDING = 0xFFE65100;    // dark orange
    private static final int COLOR_CANCELLED = 0xFF616161;  // grey
    private static final int COLOR_FAILED = 0xFFB71C1C;     // dark red
    private static final int COLOR_TIMEOUT = 0xFF6D4C41;    // brown: "not completed", not an error

    private PaymentFormat() { }

    /** 12500 becomes "12,500". */
    static String money(long amount) {
        return String.format(Locale.US, "%,d", amount);
    }

    /** "22 Nov 2026, 3:09 PM" */
    static String dateTime(Date date) {
        // SimpleDateFormat is not thread-safe, so we make a fresh one each time.
        return new SimpleDateFormat("d MMM yyyy, h:mm a", Locale.getDefault()).format(date);
    }

    /** "5 minutes ago". The clamp stops a slightly-fast clock from saying "in 1 minute". */
    static String timeAgo(Date date) {
        long now = System.currentTimeMillis();
        long then = Math.min(date.getTime(), now);
        return DateUtils.getRelativeTimeSpanString(then, now, DateUtils.MINUTE_IN_MILLIS).toString();
    }

    static String statusLabel(Context context, String status) {
        if (PaymentRecord.STATUS_SUCCESS.equals(status)) {
            return context.getString(R.string.tx_status_success);
        }
        if (PaymentRecord.STATUS_CANCELLED.equals(status)) {
            return context.getString(R.string.tx_status_cancelled);
        }
        if (PaymentRecord.STATUS_FAILED.equals(status)) {
            return context.getString(R.string.tx_status_failed);
        }
        if (PaymentRecord.STATUS_TIMEOUT.equals(status)) {
            return context.getString(R.string.tx_status_timeout);
        }
        return context.getString(R.string.tx_status_pending);
    }

    static int statusColor(String status) {
        if (PaymentRecord.STATUS_SUCCESS.equals(status)) {
            return COLOR_SUCCESS;
        }
        if (PaymentRecord.STATUS_CANCELLED.equals(status)) {
            return COLOR_CANCELLED;
        }
        if (PaymentRecord.STATUS_FAILED.equals(status)) {
            return COLOR_FAILED;
        }
        if (PaymentRecord.STATUS_TIMEOUT.equals(status)) {
            return COLOR_TIMEOUT;
        }
        return COLOR_PENDING;
    }

    /**
     * Title and message for every outcome that is NOT a success. The result dialog, the bell and
     * the late-result toast all call these, so they can never word the same event differently.
     * Note the careful split: only a real FAILED is called "failed".
     */
    static String problemTitle(Context context, PaymentRecord record) {
        if (PaymentRecord.STATUS_CANCELLED.equals(record.status)) {
            return context.getString(R.string.payment_cancelled_title);
        }
        if (record.isTimeout()) {
            return context.getString(R.string.payment_timeout_title);
        }
        if (record.hasResultCode(PaymentRecord.RESULT_COULD_NOT_START)) {
            return context.getString(R.string.payment_not_started_title);
        }
        return context.getString(R.string.payment_failed_title);
    }

    static String problemMessage(Context context, PaymentRecord record) {
        if (PaymentRecord.STATUS_CANCELLED.equals(record.status)) {
            return context.getString(R.string.payment_cancelled_message);
        }
        if (record.isTimeout()) {
            return context.getString(record.hasResultCode(PaymentRecord.RESULT_NOT_CONFIRMED)
                    ? R.string.payment_not_confirmed_message
                    : R.string.payment_timeout_message);
        }
        if (record.hasResultCode(PaymentRecord.RESULT_COULD_NOT_START)) {
            return context.getString(R.string.payment_not_started_message);
        }
        // Plain-language wording for the Daraja failures students meet most often.
        if (record.hasResultCode(1001)) {
            return context.getString(R.string.payment_busy_message);
        }
        if (record.hasResultCode(1)) {
            return context.getString(R.string.payment_insufficient_message);
        }
        if (record.hasResultCode(2001)) {
            return context.getString(R.string.payment_wrong_pin_message);
        }
        String base = record.resultDesc == null || record.resultDesc.isEmpty()
                ? context.getString(R.string.payment_failed_default) : record.resultDesc;
        // Show the real M-PESA code too. While you are testing, this tells you exactly why.
        return record.resultCode == null
                ? base : context.getString(R.string.payment_code_format, base, record.resultCode.intValue());
    }

    /** The small grey line under a transaction: a reference for a success, the reason otherwise. */
    static String detail(Context context, PaymentRecord record) {
        if (record.isSuccess()) {
            String reference = record.reference();
            return reference == null ? "" : context.getString(R.string.tx_reference_format, reference);
        }
        if (PaymentRecord.STATUS_PENDING.equals(record.status)) {
            return "";
        }
        return record.resultDesc == null ? "" : record.resultDesc;
    }
}