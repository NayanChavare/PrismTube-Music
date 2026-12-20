package com.music.bitchord.ui.theme

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeExpressiveGateTest {

    @Test
    fun `expressive theme requires Android 12 or higher`() {
        assertFalse(isMaterialExpressiveSupported(29))
        assertFalse(isMaterialExpressiveSupported(30))
        assertTrue(isMaterialExpressiveSupported(31))
        assertTrue(isMaterialExpressiveSupported(36))
        assertTrue(isMaterialExpressiveSupported(37))
    }
}
