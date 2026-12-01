package com.sep.bank.ips;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generator i validator sadržaja IPS QR koda po standardu NBS ("IPS Skeniraj").
 *
 * <p>Sadržaj je niz polja {@code OZNAKA:vrednost} razdvojenih znakom {@code |}, u propisanom redosledu:
 * <pre>
 *   K:PR|V:01|C:1|R:160000000012345654|N:Maluvufy Parking d.o.o.|I:RSD1405,80|SF:221|S:Kupovina PAY-...|RO:97...
 * </pre>
 * <ul>
 *   <li>K - identifikacioni kod (PR = QR kod na računu/nalogu, PT/PK/EK - prodajno mesto, kupac, e-commerce)</li>
 *   <li>V - verzija (01), C - znakovni skup (1 = UTF-8)</li>
 *   <li>R - račun primaoca, 18 cifara sa ispravnim kontrolnim brojem (mod 97)</li>
 *   <li>N - naziv (i adresa) primaoca, najviše 70 znakova</li>
 *   <li>I - valuta i iznos: samo RSD, decimalni zarez, najviše 2 decimale</li>
 *   <li>P - platilac (opciono), SF - šifra plaćanja (3 cifre, počinje sa 1 ili 2), S - svrha (do 35 znakova)</li>
 *   <li>RO - model i poziv na broj odobrenja; za model 97 proverava se kontrolni broj</li>
 * </ul>
 */
public final class IpsQrCode {

    /** Propisan redosled svih poznatih oznaka. */
    static final List<String> TAG_ORDER = List.of("K", "V", "C", "R", "N", "I", "P", "SF", "S", "M", "JS", "RO",
            "RL", "RP");
    private static final Set<String> KINDS = Set.of("PR", "PT", "PK", "EK");
    private static final Pattern AMOUNT = Pattern.compile("^RSD(\\d{1,15}),(\\d{0,2})$");
    private static final Pattern REFERENCE = Pattern.compile("^(\\d{2})([0-9A-Za-z-]{1,23})$");
    private static final int MAX_PAYLOAD = 1000;

    /** Šifra plaćanja 221 - promet robe i usluga (finalna potrošnja). */
    public static final String PAYMENT_CODE_PURCHASE = "221";

    private IpsQrCode() {
    }

    /** Podaci za generisanje QR koda koji prikazuje prodavac (K:PR). */
    public record PaymentData(String account, String payeeName, BigDecimal amountRsd, String paymentCode,
                              String purpose, String reference) {
    }

    /** Pročitan sadržaj QR koda: polja po oznaci (u redosledu iz koda) i spisak grešaka. */
    public record Parsed(Map<String, String> fields, List<String> errors) {

        public boolean valid() {
            return errors.isEmpty();
        }

        public String get(String tag) {
            return fields.get(tag);
        }

        /** Račun primaoca kao 18 cifara (null ako polje nije ispravno). */
        public String account() {
            return Mod97.normalizeAccount(fields.get("R"));
        }

        /** Iznos u dinarima iz polja I (null ako polje nije ispravno). */
        public BigDecimal amountRsd() {
            return parseAmount(fields.get("I"));
        }

        /** Poziv na broj bez modela (null ako polje RO ne postoji). */
        public String referenceModel() {
            String ro = fields.get("RO");
            return ro == null || ro.length() < 2 ? null : ro.substring(0, 2);
        }
    }

    // ------------------------------------------------------------------ generator

    public static String build(PaymentData data) {
        String account = Mod97.normalizeAccount(data.account());
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("K", "PR");
        fields.put("V", "01");
        fields.put("C", "1");
        fields.put("R", account == null ? String.valueOf(data.account()) : account);
        fields.put("N", truncate(clean(data.payeeName()), 70));
        fields.put("I", formatAmount(data.amountRsd()));
        fields.put("SF", data.paymentCode());
        if (data.purpose() != null && !data.purpose().isBlank()) {
            fields.put("S", truncate(clean(data.purpose()), 35));
        }
        if (data.reference() != null && !data.reference().isBlank()) {
            fields.put("RO", data.reference());
        }
        String payload = join(fields);
        Parsed check = parse(payload);
        if (!check.valid()) {
            // generator nikad ne sme da izda kod koji validator ne prihvata
            throw new IllegalArgumentException("Neispravan IPS QR kod: " + String.join("; ", check.errors()));
        }
        return payload;
    }

    /** RSD + iznos sa decimalnim zarezom i dve decimale, npr. RSD1405,80. */
    public static String formatAmount(BigDecimal amount) {
        return "RSD" + amount.setScale(2, RoundingMode.HALF_UP).toPlainString().replace('.', ',');
    }

    // ------------------------------------------------------------------ validator

    public static Parsed parse(String payload) {
        Map<String, String> fields = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        if (payload == null || payload.isBlank()) {
            errors.add("QR kod je prazan");
            return new Parsed(fields, errors);
        }
        // skeneri ponekad dodaju prazan red na kraj; sam sadržaj se ne menja
        String text = payload.strip();
        if (text.length() > MAX_PAYLOAD) {
            errors.add("QR kod je predugačak");
            return new Parsed(fields, errors);
        }
        int lastIndex = -1;
        for (String part : text.split("\\|", -1)) {
            int colon = part.indexOf(':');
            if (colon <= 0) {
                errors.add("Neispravno polje \"" + abbreviate(part) + "\" (očekuje se OZNAKA:vrednost)");
                continue;
            }
            String tag = part.substring(0, colon);
            String value = part.substring(colon + 1);
            int index = TAG_ORDER.indexOf(tag);
            if (index < 0) {
                errors.add("Nepoznata oznaka " + tag);
                continue;
            }
            if (fields.containsKey(tag)) {
                errors.add("Oznaka " + tag + " se ponavlja");
                continue;
            }
            if (index < lastIndex) {
                errors.add("Oznaka " + tag + " nije na propisanom mestu");
            }
            lastIndex = Math.max(lastIndex, index);
            fields.put(tag, value);
        }
        validateFields(fields, errors);
        return new Parsed(fields, errors);
    }

    private static void validateFields(Map<String, String> f, List<String> errors) {
        String k = f.get("K");
        if (k == null) {
            errors.add("Nedostaje obavezno polje K (identifikacioni kod)");
        } else if (!KINDS.contains(k)) {
            errors.add("K mora biti PR, PT, PK ili EK");
        }
        require(f, "V", "verzija", errors);
        if (f.containsKey("V") && !"01".equals(f.get("V"))) {
            errors.add("V (verzija) mora biti 01");
        }
        require(f, "C", "znakovni skup", errors);
        if (f.containsKey("C") && !"1".equals(f.get("C"))) {
            errors.add("C (znakovni skup) mora biti 1 (UTF-8)");
        }

        String r = f.get("R");
        if (r == null) {
            errors.add("Nedostaje obavezno polje R (račun primaoca)");
        } else if (!r.matches("\\d{18}")) {
            errors.add("R (račun primaoca) mora imati tačno 18 cifara");
        } else if (!Mod97.validWithTrailingControl(r)) {
            errors.add("R (račun primaoca) nema ispravan kontrolni broj");
        }

        String n = f.get("N");
        if (n == null) {
            errors.add("Nedostaje obavezno polje N (naziv primaoca)");
        } else {
            text(n, "N (naziv primaoca)", 70, 3, errors);
        }

        String i = f.get("I");
        if (i == null) {
            if ("PR".equals(k)) {
                errors.add("Nedostaje obavezno polje I (valuta i iznos)");
            }
        } else if (!AMOUNT.matcher(i).matches()) {
            errors.add("I mora biti u formatu RSD + iznos sa decimalnim zarezom (npr. RSD1405,80)");
        } else if (parseAmount(i).signum() <= 0) {
            errors.add("I (iznos) mora biti veći od nule");
        }

        if (f.containsKey("P")) {
            text(f.get("P"), "P (platilac)", 70, 3, errors);
        }

        String sf = f.get("SF");
        if (sf == null) {
            errors.add("Nedostaje obavezno polje SF (šifra plaćanja)");
        } else if (!sf.matches("[12]\\d{2}")) {
            errors.add("SF (šifra plaćanja) mora imati 3 cifre i počinjati sa 1 ili 2");
        }

        if (f.containsKey("S")) {
            text(f.get("S"), "S (svrha plaćanja)", 35, 1, errors);
        }
        if (f.containsKey("M") && !f.get("M").matches("\\d{4}")) {
            errors.add("M (šifra delatnosti) mora imati 4 cifre");
        }
        if (f.containsKey("JS") && !f.get("JS").matches("\\d{5}")) {
            errors.add("JS (jednokratna šifra) mora imati 5 cifara");
        }
        if (f.containsKey("RO")) {
            reference(f.get("RO"), errors);
        }
        if (f.containsKey("RL")) {
            text(f.get("RL"), "RL (referenca primaoca)", 140, 1, errors);
        }
        if (f.containsKey("RP")) {
            text(f.get("RP"), "RP (referenca prodajnog mesta)", 140, 1, errors);
        }
    }

    private static void reference(String ro, List<String> errors) {
        Matcher m = REFERENCE.matcher(ro);
        if (!m.matches()) {
            errors.add("RO mora sadržati model (2 cifre) i poziv na broj (do 23 znaka)");
            return;
        }
        if ("97".equals(m.group(1)) && !Mod97.validModel97(m.group(2))) {
            errors.add("RO: poziv na broj po modelu 97 nema ispravan kontrolni broj");
        }
    }

    private static void text(String value, String name, int max, int maxLines, List<String> errors) {
        if (value.isBlank()) {
            errors.add(name + " ne sme biti prazno");
            return;
        }
        if (value.codePointCount(0, value.length()) > max) {
            errors.add(name + " može imati najviše " + max + " znakova");
        }
        String[] lines = value.split("\r\n|\n", -1);
        if (lines.length > maxLines) {
            errors.add(name + (maxLines == 1 ? " mora biti u jednom redu" : " može imati najviše " + maxLines + " reda"));
        }
    }

    private static void require(Map<String, String> f, String tag, String name, List<String> errors) {
        if (!f.containsKey(tag)) {
            errors.add("Nedostaje obavezno polje " + tag + " (" + name + ")");
        }
    }

    static BigDecimal parseAmount(String value) {
        if (value == null) {
            return null;
        }
        Matcher m = AMOUNT.matcher(value);
        if (!m.matches()) {
            return null;
        }
        String decimals = m.group(2).isEmpty() ? "0" : m.group(2);
        return new BigDecimal(m.group(1) + "." + decimals).setScale(2, RoundingMode.UNNECESSARY);
    }

    private static String join(Map<String, String> fields) {
        StringBuilder sb = new StringBuilder();
        fields.forEach((tag, value) -> {
            if (!sb.isEmpty()) {
                sb.append('|');
            }
            sb.append(tag).append(':').append(value);
        });
        return sb.toString();
    }

    /** Znak | razdvaja polja i ne sme se pojaviti u vrednosti. */
    private static String clean(String value) {
        return value == null ? "" : value.replace('|', ' ').replaceAll("[\\r\\n]+", " ").trim();
    }

    private static String truncate(String value, int max) {
        return value.codePointCount(0, value.length()) <= max ? value
                : value.substring(0, value.offsetByCodePoints(0, max)).trim();
    }

    private static String abbreviate(String value) {
        return value.length() <= 20 ? value : value.substring(0, 20) + "…";
    }
}
