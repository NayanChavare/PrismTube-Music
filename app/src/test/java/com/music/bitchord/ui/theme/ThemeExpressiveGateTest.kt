package com.music.bitchord.ui.theme

import com.music.bitchord.ui.components.AndroidSwitchStyle
import com.music.bitchord.ui.components.androidSwitchStyle
import org.junit.Assert.assertEquals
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

    @Test
    fun `switch style matches Android version`() {
        assertEquals(AndroidSwitchStyle.LEGACY, androidSwitchStyle(26))
        assertEquals(AndroidSwitchStyle.LEGACY, androidSwitchStyle(30))
        assertEquals(AndroidSwitchStyle.ANDROID_12, androidSwitchStyle(31))
        assertEquals(AndroidSwitchStyle.ANDROID_12, androidSwitchStyle(35))
        assertEquals(AndroidSwitchStyle.EXPRESSIVE, androidSwitchStyle(36))
        assertEquals(AndroidSwitchStyle.EXPRESSIVE, androidSwitchStyle(37))
    }
}
