package io.github.iamr0s.carvex.sessioncore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairSetupInputTest {
    @Test fun acceptsFourToEightDigitsWithDisplaySeparatorsOnly() {
        assertEquals("3939",normalizePairSetupCode(" 3939 "))
        assertEquals("12345678",normalizePairSetupCode("123-45-678"))
        assertEquals("12345678",normalizePairSetupCode("1234 5678"))
        assertNull(normalizePairSetupCode("12x4"))
        assertNull(normalizePairSetupCode("123"))
        assertNull(normalizePairSetupCode("123456789"))
    }
}
