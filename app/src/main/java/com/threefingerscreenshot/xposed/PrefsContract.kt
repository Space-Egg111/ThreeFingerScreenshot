package com.threefingerscreenshot.xposed

object PrefsContract {
    const val PREFS_GROUP = "three_finger_prefs"

    const val KEY_GESTURE_ENABLED = "gesture_enabled"
    const val KEY_SWIPE_THRESHOLD_DP = "swipe_threshold_dp"
    const val KEY_HAPTIC_ENABLED = "haptic_enabled"
    const val KEY_DISABLE_LANDSCAPE = "disable_landscape"
    const val KEY_PARTIAL_SCREENSHOT_ENABLED = "partial_screenshot_enabled"
    const val KEY_PARTIAL_HOLD_MS = "partial_hold_ms"
    const val KEY_TEST_TRIGGER_NONCE = "test_trigger_nonce"
    const val KEY_HOOK_ACTIVE = "hook_active"
    const val KEY_HOOK_ERROR = "hook_error"

    const val DEFAULT_GESTURE_ENABLED = true
    const val DEFAULT_SWIPE_THRESHOLD_DP = 120f
    const val MIN_SWIPE_THRESHOLD_DP = 70f
    const val MAX_SWIPE_THRESHOLD_DP = 200f
    const val DEFAULT_HAPTIC_ENABLED = true
    const val DEFAULT_DISABLE_LANDSCAPE = false
    const val DEFAULT_PARTIAL_SCREENSHOT_ENABLED = true
    const val DEFAULT_PARTIAL_HOLD_MS = 450f
    const val MIN_PARTIAL_HOLD_MS = 300f
    const val MAX_PARTIAL_HOLD_MS = 800f
}

data class GestureConfig(
    val gestureEnabled: Boolean = PrefsContract.DEFAULT_GESTURE_ENABLED,
    val swipeThresholdDp: Float = PrefsContract.DEFAULT_SWIPE_THRESHOLD_DP,
    val hapticEnabled: Boolean = PrefsContract.DEFAULT_HAPTIC_ENABLED,
    val disableLandscape: Boolean = PrefsContract.DEFAULT_DISABLE_LANDSCAPE,
    val partialScreenshotEnabled: Boolean = PrefsContract.DEFAULT_PARTIAL_SCREENSHOT_ENABLED,
    val partialHoldMs: Float = PrefsContract.DEFAULT_PARTIAL_HOLD_MS,
)
