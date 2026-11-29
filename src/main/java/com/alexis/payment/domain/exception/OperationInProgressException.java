package com.alexis.payment.domain.exception;

import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentId;

/** Another capture / void / refund of this payment is in flight (or its PSP outcome is still unknown). */
public class OperationInProgressException extends DomainException {
    public OperationInProgressException(PaymentId id, OperationType inProgress) {
        super("operation_in_progress", "Payment " + id + " has a " + inProgress + " in progress; retry later");
    }
}
