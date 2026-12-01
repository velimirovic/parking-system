package com.sep.bank.transaction;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** GLOBAL_TRANSACTION_ID banke: GTX-yyMMdd-XXXXXXXXXXXX (isti format za karticu i IPS QR). */
public final class GlobalTransactionIds {

    private static final String CHARS = "0123456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyMMdd")
            .withZone(ZoneId.of("Europe/Belgrade"));
    private static final SecureRandom RANDOM = new SecureRandom();

    private GlobalTransactionIds() {
    }

    public static String next() {
        StringBuilder sb = new StringBuilder("GTX-").append(DATE.format(Instant.now())).append('-');
        for (int i = 0; i < 12; i++) {
            sb.append(CHARS.charAt(RANDOM.nextInt(CHARS.length())));
        }
        return sb.toString();
    }
}
