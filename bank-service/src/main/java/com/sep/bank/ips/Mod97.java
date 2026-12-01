package com.sep.bank.ips;

/**
 * Kontrolni broj po ISO 7064 MOD 97-10, kako ga koriste NBS za broj računa (3-13-2) i poziv na broj
 * po modelu 97.
 */
public final class Mod97 {

    private Mod97() {
    }

    /** Ostatak deljenja broja zapisanog ciframa sa 97 (broj može biti duži od long-a). */
    static int remainder(String digits) {
        int r = 0;
        for (int i = 0; i < digits.length(); i++) {
            char ch = digits.charAt(i);
            if (ch < '0' || ch > '9') {
                throw new IllegalArgumentException("Dozvoljene su samo cifre");
            }
            r = (r * 10 + (ch - '0')) % 97;
        }
        return r;
    }

    /** Dve kontrolne cifre za osnovu: 98 - (osnova * 100 mod 97). */
    public static String controlDigits(String base) {
        return String.format("%02d", 98 - remainder(base + "00"));
    }

    /** Broj sa kontrolnim ciframa na kraju je ispravan ako je ostatak pri deljenju sa 97 jednak 1. */
    public static boolean validWithTrailingControl(String digits) {
        return digits != null && digits.matches("\\d{3,}") && remainder(digits) == 1;
    }

    /**
     * Broj računa u formatu banka(3) - partija(do 13) - kontrolni broj(2), sa ili bez crtica.
     *
     * @return 18 cifara (partija dopunjena nulama sleva) ili null ako zapis nije ispravan
     */
    public static String normalizeAccount(String account) {
        if (account == null) {
            return null;
        }
        String value = account.trim();
        if (value.matches("\\d{3}-\\d{1,13}-\\d{2}")) {
            String[] parts = value.split("-");
            return parts[0] + "0".repeat(13 - parts[1].length()) + parts[1] + parts[2];
        }
        return value.matches("\\d{18}") ? value : null;
    }

    public static boolean validAccount(String account) {
        String digits = normalizeAccount(account);
        return digits != null && validWithTrailingControl(digits);
    }

    /** 18 cifara -> 160-0000000123456-54. */
    public static String formatAccount(String digits) {
        return digits.substring(0, 3) + "-" + digits.substring(3, 16) + "-" + digits.substring(16);
    }

    /** Poziv na broj po modelu 97: kontrolne cifre su na početku (97 CC osnova). */
    public static String model97Reference(String base) {
        return controlDigits(base) + base;
    }

    /** Provera poziva na broj po modelu 97 (bez oznake modela), crtice su dozvoljene. */
    public static boolean validModel97(String reference) {
        if (reference == null) {
            return false;
        }
        String digits = reference.replace("-", "");
        if (!digits.matches("\\d{3,22}")) {
            return false;
        }
        return remainder(digits.substring(2) + digits.substring(0, 2)) == 1;
    }
}
