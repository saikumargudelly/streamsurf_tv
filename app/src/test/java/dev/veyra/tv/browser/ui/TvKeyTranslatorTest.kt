package dev.veyra.tv.browser.ui

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvKeyTranslatorTest {

    @Test
    fun testIsActionBack() {
        assertTrue(TvKeyTranslator.isActionBack(KeyEvent.KEYCODE_BACK))
        assertTrue(TvKeyTranslator.isActionBack(KeyEvent.KEYCODE_BUTTON_B))
        assertTrue(TvKeyTranslator.isActionBack(KeyEvent.KEYCODE_ESCAPE))

        assertFalse(TvKeyTranslator.isActionBack(KeyEvent.KEYCODE_DPAD_CENTER))
        assertFalse(TvKeyTranslator.isActionBack(KeyEvent.KEYCODE_ENTER))
        assertFalse(TvKeyTranslator.isActionBack(KeyEvent.KEYCODE_BUTTON_A))
    }

    @Test
    fun testIsActionConfirm() {
        assertTrue(TvKeyTranslator.isActionConfirm(KeyEvent.KEYCODE_DPAD_CENTER))
        assertTrue(TvKeyTranslator.isActionConfirm(KeyEvent.KEYCODE_ENTER))
        assertTrue(TvKeyTranslator.isActionConfirm(KeyEvent.KEYCODE_NUMPAD_ENTER))
        assertTrue(TvKeyTranslator.isActionConfirm(KeyEvent.KEYCODE_BUTTON_A))
        assertTrue(TvKeyTranslator.isActionConfirm(KeyEvent.KEYCODE_BUTTON_C))

        assertFalse(TvKeyTranslator.isActionConfirm(KeyEvent.KEYCODE_BACK))
        assertFalse(TvKeyTranslator.isActionConfirm(KeyEvent.KEYCODE_BUTTON_B))
        assertFalse(TvKeyTranslator.isActionConfirm(KeyEvent.KEYCODE_DPAD_LEFT))
    }

    @Test
    fun testIsActionPageDown() {
        assertTrue(TvKeyTranslator.isActionPageDown(KeyEvent.KEYCODE_PAGE_DOWN))
        assertTrue(TvKeyTranslator.isActionPageDown(KeyEvent.KEYCODE_CHANNEL_DOWN))
        assertFalse(TvKeyTranslator.isActionPageDown(KeyEvent.KEYCODE_PAGE_UP))
        assertFalse(TvKeyTranslator.isActionPageDown(KeyEvent.KEYCODE_DPAD_DOWN))
    }

    @Test
    fun testIsActionPageUp() {
        assertTrue(TvKeyTranslator.isActionPageUp(KeyEvent.KEYCODE_PAGE_UP))
        assertTrue(TvKeyTranslator.isActionPageUp(KeyEvent.KEYCODE_CHANNEL_UP))
        assertFalse(TvKeyTranslator.isActionPageUp(KeyEvent.KEYCODE_PAGE_DOWN))
        assertFalse(TvKeyTranslator.isActionPageUp(KeyEvent.KEYCODE_DPAD_UP))
    }

    @Test
    fun testIsActionPointerToggle() {
        assertTrue(TvKeyTranslator.isActionPointerToggle(KeyEvent.KEYCODE_PROG_RED))
        assertTrue(TvKeyTranslator.isActionPointerToggle(KeyEvent.KEYCODE_PROG_GREEN))
        assertTrue(TvKeyTranslator.isActionPointerToggle(KeyEvent.KEYCODE_PROG_YELLOW))
        assertTrue(TvKeyTranslator.isActionPointerToggle(KeyEvent.KEYCODE_PROG_BLUE))
        assertTrue(TvKeyTranslator.isActionPointerToggle(KeyEvent.KEYCODE_GUIDE))
        assertTrue(TvKeyTranslator.isActionPointerToggle(KeyEvent.KEYCODE_INFO))
        assertTrue(TvKeyTranslator.isActionPointerToggle(KeyEvent.KEYCODE_CAPTIONS))
        assertFalse(TvKeyTranslator.isActionPointerToggle(KeyEvent.KEYCODE_WINDOW))
        assertTrue(TvKeyTranslator.isActionPointerToggle(KeyEvent.KEYCODE_HELP))

        assertFalse(TvKeyTranslator.isActionPointerToggle(KeyEvent.KEYCODE_DPAD_CENTER))
        assertFalse(TvKeyTranslator.isActionPointerToggle(KeyEvent.KEYCODE_BACK))
    }

    @Test
    fun testTranslateButtonBToBack() {
        assertEquals(KeyEvent.KEYCODE_BACK, TvKeyTranslator.translateKeyCode(KeyEvent.KEYCODE_BUTTON_B))
    }

    @Test
    fun testTranslateEscapeToBack() {
        assertEquals(KeyEvent.KEYCODE_BACK, TvKeyTranslator.translateKeyCode(KeyEvent.KEYCODE_ESCAPE))
    }

    @Test
    fun testTranslateButtonAToDpadCenter() {
        assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, TvKeyTranslator.translateKeyCode(KeyEvent.KEYCODE_BUTTON_A))
    }

    @Test
    fun testTranslateButtonCToDpadCenter() {
        assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, TvKeyTranslator.translateKeyCode(KeyEvent.KEYCODE_BUTTON_C))
    }

    @Test
    fun testTranslatePassThroughUnchanged() {
        assertEquals(KeyEvent.KEYCODE_DPAD_UP, TvKeyTranslator.translateKeyCode(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(KeyEvent.KEYCODE_DPAD_DOWN, TvKeyTranslator.translateKeyCode(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, TvKeyTranslator.translateKeyCode(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(KeyEvent.KEYCODE_DPAD_RIGHT, TvKeyTranslator.translateKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(KeyEvent.KEYCODE_MENU, TvKeyTranslator.translateKeyCode(KeyEvent.KEYCODE_MENU))
        assertEquals(KeyEvent.KEYCODE_ENTER, TvKeyTranslator.translateKeyCode(KeyEvent.KEYCODE_ENTER))
    }
}

