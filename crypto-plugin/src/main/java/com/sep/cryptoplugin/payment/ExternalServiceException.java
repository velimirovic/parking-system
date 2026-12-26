package com.sep.cryptoplugin.payment;

/** Kurs, blockchain API ili PSP Core trenutno nije dostupan - poziv treba ponoviti. */
public class ExternalServiceException extends RuntimeException {

    public ExternalServiceException(String message, Throwable cause) {
        super(message, cause);
    }
}
