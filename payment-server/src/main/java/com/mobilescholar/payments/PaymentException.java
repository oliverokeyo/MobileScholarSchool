package com.mobilescholar.payments;

/** An error with an HTTP status, safe to show to the app. */
final class PaymentException extends Exception {
    final int httpStatus;

    /** true: the request may have reached Daraja, so we do NOT know whether it was acted on. */
    final boolean outcomeUnknown;

    PaymentException(int httpStatus, String message) {
        this(httpStatus, message, false);
    }

    PaymentException(int httpStatus, String message, boolean outcomeUnknown) {
        super(message);
        this.httpStatus = httpStatus;
        this.outcomeUnknown = outcomeUnknown;
    }
}
