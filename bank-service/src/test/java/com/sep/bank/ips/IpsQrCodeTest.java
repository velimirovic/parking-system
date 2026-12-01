package com.sep.bank.ips;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

class IpsQrCodeTest {

    private static final String REFERENCE = "97" + Mod97.model97Reference("123456789012345678");

    private static String sample() {
        return IpsQrCode.build(new IpsQrCode.PaymentData("160-0000000123456-54", "Maluvufy Parking d.o.o.",
                new BigDecimal("1405.8"), "221", "Kupovina PAY-ABCD-EFGH-JKLM-NPQR", REFERENCE));
    }

    @Test
    void generatesPayloadInNbsOrderAndFormat() {
        assertEquals("K:PR|V:01|C:1|R:160000000012345654|N:Maluvufy Parking d.o.o.|I:RSD1405,80|SF:221"
                + "|S:Kupovina PAY-ABCD-EFGH-JKLM-NPQR|RO:" + REFERENCE, sample());
    }

    @Test
    void generatedPayloadPassesValidator() {
        IpsQrCode.Parsed parsed = IpsQrCode.parse(sample());
        assertTrue(parsed.valid(), parsed.errors().toString());
        assertEquals("160000000012345654", parsed.account());
        assertEquals(new BigDecimal("1405.80"), parsed.amountRsd());
        assertEquals("97", parsed.referenceModel());
    }

    @Test
    void amountUsesDecimalCommaAndTwoDecimals() {
        assertEquals("RSD100,00", IpsQrCode.formatAmount(new BigDecimal("100")));
        assertEquals("RSD0,01", IpsQrCode.formatAmount(new BigDecimal("0.01")));
        assertEquals("RSD1405,81", IpsQrCode.formatAmount(new BigDecimal("1405.805")));
    }

    @Test
    void acceptsAmountWithoutDecimals() {
        IpsQrCode.Parsed parsed = IpsQrCode.parse("K:PR|V:01|C:1|R:160000000012345654|N:Prodavac|I:RSD350,|SF:221");
        assertTrue(parsed.valid(), parsed.errors().toString());
        assertEquals(new BigDecimal("350.00"), parsed.amountRsd());
    }

    @Test
    void rejectsWrongAccountControlNumber() {
        String tampered = sample().replace("R:160000000012345654", "R:160000000012345655");
        assertFalse(IpsQrCode.parse(tampered).valid());
    }

    @Test
    void rejectsAmountWithDotOrForeignCurrency() {
        assertFalse(IpsQrCode.parse(sample().replace("I:RSD1405,80", "I:RSD1405.80")).valid());
        assertFalse(IpsQrCode.parse(sample().replace("I:RSD1405,80", "I:EUR12,00")).valid());
        assertFalse(IpsQrCode.parse(sample().replace("I:RSD1405,80", "I:RSD0,00")).valid());
    }

    @Test
    void rejectsMissingMandatoryFields() {
        IpsQrCode.Parsed parsed = IpsQrCode.parse("K:PR|V:01|C:1|N:Prodavac|I:RSD10,00");
        assertFalse(parsed.valid());
        assertTrue(parsed.errors().stream().anyMatch(e -> e.contains("R (")));
        assertTrue(parsed.errors().stream().anyMatch(e -> e.contains("SF")));
    }

    @Test
    void rejectsWrongOrderDuplicatesAndUnknownTags() {
        assertFalse(IpsQrCode.parse("V:01|K:PR|C:1|R:160000000012345654|N:P|I:RSD1,00|SF:221").valid());
        assertFalse(IpsQrCode.parse("K:PR|V:01|C:1|R:160000000012345654|N:P|N:Q|I:RSD1,00|SF:221").valid());
        assertFalse(IpsQrCode.parse("K:PR|V:01|C:1|R:160000000012345654|N:P|I:RSD1,00|SF:221|X:1").valid());
        assertFalse(IpsQrCode.parse(sample() + "|").valid());
    }

    @Test
    void rejectsBadPaymentCodePurposeAndReference() {
        assertFalse(IpsQrCode.parse(sample().replace("SF:221", "SF:321")).valid());
        assertFalse(IpsQrCode.parse(sample().replace("S:Kupovina PAY-ABCD-EFGH-JKLM-NPQR",
                "S:Svrha placanja koja je duza od trideset pet znakova")).valid());
        String badReference = REFERENCE.substring(0, REFERENCE.length() - 1)
                + (REFERENCE.endsWith("0") ? "1" : "0");
        assertFalse(IpsQrCode.parse(sample().replace("RO:" + REFERENCE, "RO:" + badReference)).valid());
    }

    @Test
    void rejectsEmptyAndGarbage() {
        assertFalse(IpsQrCode.parse("").valid());
        assertFalse(IpsQrCode.parse(null).valid());
        assertFalse(IpsQrCode.parse("https://example.com").valid());
        assertNull(IpsQrCode.parse("K:PR").amountRsd());
    }

    @Test
    void generatorRemovesSeparatorFromNames() {
        String payload = IpsQrCode.build(new IpsQrCode.PaymentData("160-0000000123456-54", "A|B d.o.o.",
                BigDecimal.TEN, "221", null, null));
        assertTrue(payload.contains("N:A B d.o.o."));
        assertTrue(IpsQrCode.parse(payload).valid());
    }

    @Test
    void generatorRefusesInvalidAccount() {
        assertThrows(IllegalArgumentException.class, () -> IpsQrCode.build(new IpsQrCode.PaymentData(
                "160-0000000123456-55", "Prodavac", BigDecimal.TEN, "221", null, null)));
    }
}
