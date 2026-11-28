package com.threefingerscreenshot.xposed.hook

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import java.lang.reflect.Method
import java.util.function.Consumer

/**
 * Triggers optional haptic feedback and invokes LineageOS / AOSP
 * `com.android.internal.util.ScreenshotHelper` from `system_server` via reflection.
 */
internal class ScreenshotTrigger(
    private val context: Context,
    private val log: (priority: Int, msg: String, tr: Throwable?) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var cachedHelper: Any? = null

    fun trigger(hapticEnabled: Boolean) {
        mainHandler.post {
            try {
                if (hapticEnabled) {
                    playHaptic(VibrationEffect.EFFECT_CLICK)
                }
                invokeScreenshotHelper()
            } catch (t: Throwable) {
                log(Log.ERROR, "Unhandled error triggering screenshot", t)
            }
        }
    }

    fun playHaptic(effectId: Int) {
        try {
            val vibrator = context.getSystemService(VibratorManager::class.java)?.defaultVibrator
                ?: context.getSystemService(Vibrator::class.java)
            vibrator?.vibrate(VibrationEffect.createPredefined(effectId))
        } catch (t: Throwable) {
            log(Log.WARN, "Failed to play haptic feedback (effect=$effectId)", t)
        }
    }

    private fun invokeScreenshotHelper() {
        runCatching {
            val helper = getOrCreateHelper()
            val helperClass = helper.javaClass

            // 1) Preferred signature: takeScreenshot(int type, int source, Handler, Consumer)
            findMethodOrNull(
                helperClass,
                "takeScreenshot",
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Handler::class.java,
                Consumer::class.java,
            )?.let { method ->
                method.invoke(helper, TAKE_SCREENSHOT_FULLSCREEN, SCREENSHOT_VENDOR_GESTURE, mainHandler, null)
                return
            }

            // 2) Android 14+ 3-arg overload: takeScreenshot(int source, Handler, Consumer)
            findMethodOrNull(
                helperClass,
                "takeScreenshot",
                Int::class.javaPrimitiveType!!,
                Handler::class.java,
                Consumer::class.java,
            )?.let { method ->
                method.invoke(helper, SCREENSHOT_VENDOR_GESTURE, mainHandler, null)
                return
            }

            // 3) Android 14–17 ScreenshotRequest overload: takeScreenshot(ScreenshotRequest, Handler, Consumer)
            val requestClass = runCatching {
                Class.forName(SCREENSHOT_REQUEST_CLASS, false, context.classLoader)
            }.getOrNull()
            if (requestClass != null) {
                val requestMethod = findMethodOrNull(
                    helperClass,
                    "takeScreenshot",
                    requestClass,
                    Handler::class.java,
                    Consumer::class.java,
                )
                if (requestMethod != null) {
                    val request = buildScreenshotRequest(context.classLoader)
                    requestMethod.invoke(helper, request, mainHandler, null)
                    return
                }
            }

            // 4) Last-resort signature scan across takeScreenshot overloads
            for (method in helperClass.methods) {
                if (method.name != "takeScreenshot") continue
                val params = method.parameterTypes
                when {
                    params.size == 4 &&
                        params[0] == Int::class.javaPrimitiveType &&
                        params[1] == Int::class.javaPrimitiveType &&
                        Handler::class.java.isAssignableFrom(params[2]) -> {
                        method.isAccessible = true
                        method.invoke(helper, TAKE_SCREENSHOT_FULLSCREEN, SCREENSHOT_VENDOR_GESTURE, mainHandler, null)
                        return
                    }

                    params.size == 3 &&
                        params[0] == Int::class.javaPrimitiveType &&
                        Handler::class.java.isAssignableFrom(params[1]) -> {
                        method.isAccessible = true
                        method.invoke(helper, SCREENSHOT_VENDOR_GESTURE, mainHandler, null)
                        return
                    }
                }
            }

            error("No compatible ScreenshotHelper.takeScreenshot overload found")
        }.onFailure { tr ->
            log(Log.ERROR, "Failed to trigger system screenshot via ScreenshotHelper", tr)
        }
    }

    private fun getOrCreateHelper(): Any {
        cachedHelper?.let { return it }
        synchronized(this) {
            cachedHelper?.let { return it }
            val helperClass = Class.forName(SCREENSHOT_HELPER_CLASS, false, context.classLoader)
            val ctor = helperClass.getDeclaredConstructor(Context::class.java).apply {
                isAccessible = true
            }
            return ctor.newInstance(context).also { cachedHelper = it }
        }
    }

    private fun buildScreenshotRequest(classLoader: ClassLoader): Any {
        val builderClass = Class.forName(SCREENSHOT_REQUEST_BUILDER_CLASS, false, classLoader)
        val builderCtor = builderClass.getDeclaredConstructor(
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        ).apply { isAccessible = true }
        val builder = builderCtor.newInstance(TAKE_SCREENSHOT_FULLSCREEN, SCREENSHOT_VENDOR_GESTURE)
        val buildMethod = builderClass.getMethod("build").apply { isAccessible = true }
        return requireNotNull(buildMethod.invoke(builder)) {
            "ScreenshotRequest.Builder.build() returned null"
        }
    }

    private fun findMethodOrNull(
        clazz: Class<*>,
        name: String,
        vararg paramTypes: Class<*>,
    ): Method? {
        return runCatching {
            clazz.getMethod(name, *paramTypes).apply { isAccessible = true }
        }.getOrNull()
    }

    companion object {
        private const val SCREENSHOT_HELPER_CLASS = "com.android.internal.util.ScreenshotHelper"
        private const val SCREENSHOT_REQUEST_CLASS = "com.android.internal.util.ScreenshotRequest"
        private const val SCREENSHOT_REQUEST_BUILDER_CLASS =
            "com.android.internal.util.ScreenshotRequest\$Builder"

        private const val TAKE_SCREENSHOT_FULLSCREEN = 1
        private const val SCREENSHOT_VENDOR_GESTURE = 5
    }
}
