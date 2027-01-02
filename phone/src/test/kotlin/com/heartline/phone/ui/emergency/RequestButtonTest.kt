// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.emergency

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import com.heartline.phone.ui.theme.HeartlineTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RequestButtonTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun singleClickActivatesAndExposesStandardButtonSemantics() {
        var confirms = 0
        compose.setContent {
            HeartlineTheme(darkTheme = false) {
                RequestButton(enabled = true) { confirms++ }
            }
        }
        val node = compose.onNodeWithText("Request help")
        node.assertIsEnabled()

        val semantics = node.fetchSemanticsNode().config
        assertEquals(Role.Button, semantics.getOrNull(SemanticsProperties.Role))
        assertTrue(semantics.contains(SemanticsActions.OnClick))
        assertNull(semantics.getOrNull(SemanticsProperties.ProgressBarRangeInfo))
        assertNull(semantics.getOrNull(SemanticsActions.CustomActions))

        val bounds = node.getUnclippedBoundsInRoot()
        assertTrue("expected height >= 56.dp, was ${bounds.bottom - bounds.top}", bounds.bottom - bounds.top >= 56.dp)

        node.performClick()
        compose.waitForIdle()
        assertEquals(1, confirms)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun keyboardActivationInvokesConfirm() {
        var confirms = 0
        compose.setContent {
            HeartlineTheme(darkTheme = false) {
                RequestButton(enabled = true) { confirms++ }
            }
        }
        val node = compose.onNodeWithText("Request help")
        node.requestFocus()
        compose.waitForIdle()
        node.assertIsFocused()

        val keys = listOf(Key.Enter, Key.Spacebar, Key.DirectionCenter, Key.NumPadEnter)
        keys.forEachIndexed { index, key ->
            node.performKeyInput { pressKey(key) }
            compose.waitForIdle()
            assertEquals("key $key should trigger confirm", index + 1, confirms)
        }
    }

    @Test
    fun disabledButtonBlocksActivation() {
        var confirms = 0
        compose.setContent {
            HeartlineTheme(darkTheme = false) {
                RequestButton(enabled = false) { confirms++ }
            }
        }
        val node = compose.onNodeWithText("Request help")
        node.assertIsNotEnabled()
        node.performClick()
        compose.waitForIdle()
        assertEquals(0, confirms)
    }

    @Test
    fun canRequestHelpRejectsAnyActiveOverlayOrBusyState() {
        assertTrue(canRequestHelp(busy = false, pending = false, confirm = false, manual = false))
        assertFalse(canRequestHelp(busy = true, pending = false, confirm = false, manual = false))
        assertFalse(canRequestHelp(busy = false, pending = true, confirm = false, manual = false))
        assertFalse(canRequestHelp(busy = false, pending = false, confirm = true, manual = false))
        assertFalse(canRequestHelp(busy = false, pending = false, confirm = false, manual = true))
    }

    @Test
    fun shouldDismissConfirmDialogHandlesManualAndOptOutStates() {
        assertTrue(shouldDismissConfirmDialog(manualActive = true, confirmingId = null, ready = true))
        assertTrue(shouldDismissConfirmDialog(manualActive = true, confirmingId = "ep-1", ready = true))
        assertTrue(shouldDismissConfirmDialog(manualActive = false, confirmingId = null, ready = false))
        assertFalse(shouldDismissConfirmDialog(manualActive = false, confirmingId = "ep-1", ready = false))
        assertFalse(shouldDismissConfirmDialog(manualActive = false, confirmingId = null, ready = true))
    }
}
