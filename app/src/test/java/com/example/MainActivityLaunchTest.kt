package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp-xxhdpi")
class MainActivityLaunchTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun mainActivity_rendersCalculatorAndRespondsToClicks() {
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("display_expression").assertIsDisplayed()
        composeRule.onNodeWithTag("key_ac").assertIsDisplayed()
        composeRule.onNodeWithTag("key_7").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("key_plus").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("key_3").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("key_equals").assertIsDisplayed().performClick()

        composeRule.onNodeWithTag("sci_expand_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sci_sin").assertIsDisplayed()
        composeRule.onNodeWithTag("sci_expand_button").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("toggle_convert_mode_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("currency_selector_top").assertIsDisplayed()
        composeRule.onNodeWithTag("currency_selector_bottom").assertIsDisplayed()
        composeRule.onNodeWithTag("swap_currencies_button").assertIsDisplayed().performClick()
    }
}
