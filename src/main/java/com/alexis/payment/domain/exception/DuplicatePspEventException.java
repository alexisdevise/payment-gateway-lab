package com.alexis.payment.domain.exception;

/** A PSP event id already recorded as processed (concurrent redelivery): it must not be applied again. */
public class DuplicatePspEventException extends DomainException {
    public DuplicatePspEventException(String pspCode, String eventId) {
        super("duplicate_psp_event", "PSP event " + pspCode + "/" + eventId + " already processed");
    }
}
