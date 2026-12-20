package com.music.bitchord.ui.theme

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeExpressiveGateTest {

    @Test
    fun `expressive theme requires Android 16 or higher`() {
        assertFalse(isMaterialExpressiveSupported(34))
        assertFalse(isMaterialExpressiveSupported(35))
        assertTrue(isMaterialExpressiveSupported(36))
        assertTrue(isMaterialExpressiveSupported(37))
    }
}
