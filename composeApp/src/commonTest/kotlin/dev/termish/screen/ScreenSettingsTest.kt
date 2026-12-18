package dev.termish.screen

import androidx.compose.ui.geometry.Offset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenSettingsTest {
    @Test
    fun readBackSettingsAndRejectUnavailableDisplay() {
        val state = ScreenUiState()
        state.readStreamSettings("SCREEN_OS:Darwin\nSCREEN_DISPLAYS:2\nSCREEN_CFG_FPS:60\nSCREEN_CFG_SCALE:960:-2\nSCREEN_CFG_SHARP:1\nSCREEN_CFG_DISPLAY:2")
        assertEquals(ScreenStreamConfig(60, 0, 2, true), state.config)
        assertTrue(state.macDesktop)
        state.readStreamSettings("SCREEN_CFG_DISPLAY:9\nSCREEN_DISPLAYS:0\nSCREEN_CFG_FPS:999")
        assertEquals(ScreenStreamConfig(30, 1, 1, false), state.config)
        assertFalse(state.macDesktop)
    }

    @Test
    fun reconnectPreservesPreferencesWithoutOldTransport() {
        val state = ScreenUiState()
        state.connected = true
        state.controlMode = false
        state.touchpadMode = true
        state.cursorX = 0.25f
        state.zoom.value = 2f
        state.pan.value = Offset(-25f, -100f)
        state.clipboardPush = { true }
        state.pendingConfig = ScreenStreamConfig(60, 2, 1, true)
        val next = state.forReconnect()
        assertFalse(next.controlMode)
        assertTrue(next.touchpadMode)
        assertEquals(0.25f, next.cursorX)
        assertEquals(2f, next.zoom.value)
        assertEquals(state.pan.value, next.pan.value)
        assertFalse(next.connected)
        assertNull(next.clipboardPush)
        assertNull(next.pendingConfig)
    }
}
