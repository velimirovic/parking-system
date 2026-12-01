package com.sep.bank.ips;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class Mod97Test {

    @Test
    void demoAccountsHaveValidControlNumbers() {
        assertTrue(Mod97.validAccount("160-0000000123456-54"));
        assertTrue(Mod97.validAccount("160-0000000654321-05"));
        assertTrue(Mod97.validAccount("160-0000000111111-35"));
        assertFalse(Mod97.validAccount("160-0000000123456-55"));
    }

    @Test
    void shortAccountIsPaddedToEighteenDigits() {
        assertEquals("160000000012345654", Mod97.normalizeAccount("160-123456-54"));
        assertEquals("160-0000000123456-54", Mod97.formatAccount("160000000012345654"));
        assertNull(Mod97.normalizeAccount("160-12345-6789-54"));
    }

    @Test
    void controlDigitsMatchKnownAccount() {
        assertEquals("54", Mod97.controlDigits("1600000000123456"));
    }

    @Test
    void model97ReferenceRoundTrip() {
        String reference = Mod97.model97Reference("2026111700042");
        assertTrue(Mod97.validModel97(reference));
        assertTrue(Mod97.validModel97(reference.substring(0, 4) + "-" + reference.substring(4)));
        assertFalse(Mod97.validModel97("00" + reference.substring(2)));
    }
}
