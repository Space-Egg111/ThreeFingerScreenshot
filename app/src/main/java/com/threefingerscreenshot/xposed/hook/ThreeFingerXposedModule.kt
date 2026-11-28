package com.threefingerscreenshot.xposed.hook

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.UserHandle
import android.os.VibrationEffect
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import com.threefingerscreenshot.xposed.GestureConfig
import com.threefingerscreenshot.xposed.PrefsContract
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

class ThreeFingerXposedModule : XposedModule() {

    private val listenerRegistered = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val monitorToken = Binder()
    private val monitorInitLock = Any()

    @Volatile
    private var currentConfig = GestureConfig()

    @Volatile
    private var screenshotTrigger: ScreenshotTrigger? = null

    @Volatile
    private var remotePrefs: SharedPreferences? = null
    private var lastTestNonce: Long = 0L

    @Volatile
    private var gestureInputMonitor: Any? = null

    @Volatile
    private var pilferPointersMethod: Method? = null

    @Volatile
    private var drainDispatcher: Any? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        try {
            refreshConfig(prefs)
            if (key == PrefsContract.KEY_TEST_TRIGGER_NONCE) {
                val nonce = prefs.getLong(PrefsContract.KEY_TEST_TRIGGER_NONCE, 0L)
                if (nonce != 0L && nonce != lastTestNonce) {
                    lastTestNonce = nonce
                    logBoth(Log.INFO, "Received test screenshot trigger request from companion app")
                    screenshotTrigger?.trigger(currentConfig.hapticEnabled)
                }
            }
        } catch (t: Throwable) {
            logBoth(Log.ERROR, "Error handling RemotePreferences change", t)
        }
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        logBoth(
            Log.INFO,
            "onModuleLoaded: process=${param.processName}, isSystemServer=${param.isSystemServer}, api=$apiVersion",
        )
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        logBoth(Log.INFO, "onSystemServerStarting: hooking WindowManagerService")
        initRemotePreferences()
        hookWindowManagerService(param.classLoader)
    }

    private fun initRemotePreferences() {
        if ((frameworkProperties and XposedInterface.PROP_CAP_REMOTE) == 0L) {
            logBoth(Log.WARN, "Framework does not advertise PROP_CAP_REMOTE; using default settings")
            return
        }

        try {
            val prefs = getRemotePreferences(PrefsContract.PREFS_GROUP)
            remotePrefs = prefs
            lastTestNonce = prefs.getLong(PrefsContract.KEY_TEST_TRIGGER_NONCE, 0L)
            refreshConfig(prefs)
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
            logBoth(Log.INFO, "Subscribed to RemotePreferences(${PrefsContract.PREFS_GROUP})")
        } catch (t: Throwable) {
            logBoth(Log.ERROR, "Failed to initialize RemotePreferences", t)
        }
    }

    private fun refreshConfig(prefs: SharedPreferences) {
        currentConfig = GestureConfig(
            gestureEnabled = prefs.getBoolean(
                PrefsContract.KEY_GESTURE_ENABLED,
                PrefsContract.DEFAULT_GESTURE_ENABLED,
            ),
            swipeThresholdDp = prefs.getFloat(
                PrefsContract.KEY_SWIPE_THRESHOLD_DP,
                PrefsContract.DEFAULT_SWIPE_THRESHOLD_DP,
            ).coerceIn(PrefsContract.MIN_SWIPE_THRESHOLD_DP, PrefsContract.MAX_SWIPE_THRESHOLD_DP),
            hapticEnabled = prefs.getBoolean(
                PrefsContract.KEY_HAPTIC_ENABLED,
                PrefsContract.DEFAULT_HAPTIC_ENABLED,
            ),
            disableLandscape = prefs.getBoolean(
                PrefsContract.KEY_DISABLE_LANDSCAPE,
                PrefsContract.DEFAULT_DISABLE_LANDSCAPE,
            ),
            partialScreenshotEnabled = prefs.getBoolean(
                PrefsContract.KEY_PARTIAL_SCREENSHOT_ENABLED,
                PrefsContract.DEFAULT_PARTIAL_SCREENSHOT_ENABLED,
            ),
            partialHoldMs = prefs.getFloat(
                PrefsContract.KEY_PARTIAL_HOLD_MS,
                PrefsContract.DEFAULT_PARTIAL_HOLD_MS,
            ).coerceIn(PrefsContract.MIN_PARTIAL_HOLD_MS, PrefsContract.MAX_PARTIAL_HOLD_MS),
        )
    }

    private fun hookWindowManagerService(classLoader: ClassLoader) {
        try {
            val wmsClass = Class.forName(WMS_CLASS, false, classLoader)
            val targetMethods = wmsClass.declaredMethods.filter { it.name == "systemReady" }
                .ifEmpty { wmsClass.declaredMethods.filter { it.name == "onInitReady" } }

            if (targetMethods.isEmpty()) {
                val msg = "Could not locate systemReady() or onInitReady() on WindowManagerService"
                logBoth(Log.ERROR, msg)
                recordHookStatus(active = false, error = msg)
                return
            }

            targetMethods.forEach { method ->
                hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val wmsInstance = chain.thisObject
                    if (wmsInstance != null && listenerRegistered.compareAndSet(false, true)) {
                        registerPointerListener(wmsInstance, classLoader)
                    }
                    result
                }
            }
            logBoth(Log.INFO, "Hooked WindowManagerService.${targetMethods.first().name}()")
        } catch (t: Throwable) {
            val msg = "Failed to hook WindowManagerService: ${t.javaClass.simpleName}: ${t.message}"
            logBoth(Log.ERROR, msg, t)
            recordHookStatus(active = false, error = msg)
        }
    }

    private fun registerPointerListener(wmsInstance: Any, classLoader: ClassLoader) {
        try {
            val context = extractField<Context>(wmsInstance, "mContext")
                ?: error("Unable to extract mContext from WindowManagerService")

            val logger: (Int, String, Throwable?) -> Unit = { priority, msg, tr ->
                logBoth(priority, msg, tr)
            }

            val trigger = ScreenshotTrigger(context, logger)
            screenshotTrigger = trigger

            // Attempt InputMonitor setup now and retry once after boot settles if display overlay isn't ready yet.
            ensureInputMonitor(wmsInstance, classLoader)
            if (gestureInputMonitor == null) {
                mainHandler.postDelayed({ ensureInputMonitor(wmsInstance, classLoader) }, 4000L)
            }

            val detector = ThreeFingerGestureDetector(
                context = context,
                configProvider = { currentConfig },
                onThreeFingersDown = {
                    ensureInputMonitor(wmsInstance, classLoader)
                    pilferActivePointers()
                },
                onSwipeTriggered = {
                    try {
                        pilferActivePointers()
                        trigger.trigger(currentConfig.hapticEnabled)
                    } catch (t: Throwable) {
                        logBoth(Log.ERROR, "Swipe screenshot trigger failed", t)
                    }
                },
                onHoldTriggered = {
                    try {
                        pilferActivePointers()
                        if (currentConfig.partialScreenshotEnabled) {
                            if (currentConfig.hapticEnabled) {
                                trigger.playHaptic(VibrationEffect.EFFECT_HEAVY_CLICK)
                            }
                            launchPartialCropActivity(context)
                        }
                    } catch (t: Throwable) {
                        logBoth(Log.ERROR, "Hold partial screenshot launch failed", t)
                    }
                },
                onError = { msg, tr -> logBoth(Log.ERROR, msg, tr) },
            )

            val listenerInterface = Class.forName(POINTER_LISTENER_CLASS, false, classLoader)
            val listenerProxy = Proxy.newProxyInstance(
                classLoader,
                arrayOf(listenerInterface),
            ) { proxy, method, args ->
                when (method.name) {
                    "onPointerEvent" -> {
                        try {
                            val event = args?.firstOrNull() as? MotionEvent
                            if (event != null) {
                                detector.onPointerEvent(event)
                            }
                        } catch (t: Throwable) {
                            logBoth(Log.ERROR, "Unhandled exception in onPointerEvent", t)
                        }
                        null
                    }
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "ThreeFingerPointerEventListener"
                    else -> null
                }
            }

            val registrationPath = registerListenerCompat(wmsInstance, listenerInterface, listenerProxy)
            recordHookStatus(active = true, error = null)
            logBoth(Log.INFO, "Registered ThreeFingerPointerEventListener via $registrationPath")
        } catch (t: Throwable) {
            listenerRegistered.set(false)
            val msg = "Failed to register PointerEventListener: ${t.javaClass.simpleName}: ${t.message}"
            logBoth(Log.ERROR, msg, t)
            recordHookStatus(active = false, error = msg)
        }
    }

    private fun ensureInputMonitor(wmsInstance: Any, classLoader: ClassLoader) {
        if (gestureInputMonitor != null) return
        synchronized(monitorInitLock) {
            if (gestureInputMonitor != null) return
            try {
                val inputManagerService = extractField<Any>(wmsInstance, "mInputManager") ?: return
                val monitorMethod = inputManagerService.javaClass.getMethod(
                    "monitorGestureInput",
                    IBinder::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType!!,
                ).apply { isAccessible = true }

                val identity = Binder.clearCallingIdentity()
                val monitor = try {
                    monitorMethod.invoke(
                        inputManagerService,
                        monitorToken,
                        "ThreeFingerScreenshot",
                        Display.DEFAULT_DISPLAY,
                    )
                } finally {
                    Binder.restoreCallingIdentity(identity)
                } ?: return

                // Drain the InputMonitor's InputChannel with PointerEventDispatcher so its socket never fills.
                val inputChannelClass = Class.forName("android.view.InputChannel", false, classLoader)
                val inputChannel = monitor.javaClass.getMethod("getInputChannel")
                    .apply { isAccessible = true }
                    .invoke(monitor)
                    ?: error("InputMonitor.getInputChannel() returned null")

                val dispatcherClass = Class.forName(POINTER_EVENT_DISPATCHER_CLASS, false, classLoader)
                drainDispatcher = dispatcherClass.getConstructor(inputChannelClass)
                    .apply { isAccessible = true }
                    .newInstance(inputChannel)

                pilferPointersMethod = monitor.javaClass.getMethod("pilferPointers").apply {
                    isAccessible = true
                }
                gestureInputMonitor = monitor
                logBoth(Log.INFO, "[3FingerPilfer] Initialized InputMonitor for instant touch pilfering")
            } catch (t: Throwable) {
                logBoth(Log.WARN, "[3FingerPilfer] Failed to initialize InputMonitor: ${t.message}", t)
            }
        }
    }

    private fun pilferActivePointers() {
        val monitor = gestureInputMonitor ?: run {
            logBoth(Log.WARN, "[3FingerPilfer] InputMonitor not ready yet; cannot pilfer")
            return
        }
        val method = pilferPointersMethod ?: return
        try {
            method.invoke(monitor)
            logBoth(Log.INFO, "[3FingerPilfer] Pilfered active pointers")
        } catch (t: Throwable) {
            logBoth(Log.WARN, "[3FingerPilfer] pilferPointers failed", t)
        }
    }

    @Suppress("DEPRECATION")
    private fun launchPartialCropActivity(context: Context) {
        mainHandler.post {
            val identity = Binder.clearCallingIdentity()
            try {
                val intent = Intent().apply {
                    component = ComponentName(APP_PACKAGE, PARTIAL_CROP_ACTIVITY_CLASS)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION,
                    )
                }

                val optionsBundle: Bundle = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                    )
                    .toBundle()

                val launchedAsUser = runCatching {
                    val currentUser = UserHandle::class.java.getField("CURRENT").get(null) as UserHandle
                    val startAsUserMethod = context.javaClass.getMethod(
                        "startActivityAsUser",
                        Intent::class.java,
                        Bundle::class.java,
                        UserHandle::class.java,
                    )
                    startAsUserMethod.invoke(context, intent, optionsBundle, currentUser)
                }.onFailure { tr ->
                    logBoth(
                        Log.WARN,
                        "[3FingerHold] startActivityAsUser failed, falling back to startActivity",
                        tr,
                    )
                }.isSuccess

                if (!launchedAsUser) {
                    context.startActivity(intent, optionsBundle)
                    logBoth(Log.INFO, "[3FingerHold] Launched PartialCropActivity via startActivity")
                } else {
                    logBoth(
                        Log.INFO,
                        "[3FingerHold] Launched PartialCropActivity via startActivityAsUser(CURRENT)",
                    )
                }
            } catch (t: Throwable) {
                logBoth(Log.ERROR, "[3FingerHold] Failed to launch PartialCropActivity", t)
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    private fun registerListenerCompat(
        wmsInstance: Any,
        listenerInterface: Class<*>,
        listenerProxy: Any,
    ): String {
        val wmsClass = wmsInstance.javaClass

        // Android 15–16: WindowManagerService.registerPointerEventListener(listener, displayId)
        val wmsTwoArg = runCatching {
            wmsClass.getMethod(
                "registerPointerEventListener",
                listenerInterface,
                Int::class.javaPrimitiveType!!,
            ).apply { isAccessible = true }
        }.getOrNull()
        if (wmsTwoArg != null) {
            wmsTwoArg.invoke(wmsInstance, listenerProxy, Display.DEFAULT_DISPLAY)
            return "WindowManagerService.registerPointerEventListener(listener, DEFAULT_DISPLAY)"
        }

        // Android 17+: WindowManagerService wrapper was removed; register directly on DisplayContent
        val globalLock = extractField<Any>(wmsInstance, "mGlobalLock")
        val registerOnDisplayContent: () -> String? = {
            val displayContent = resolveDefaultDisplayContent(wmsInstance)
            if (displayContent != null) {
                val dcRegister = displayContent.javaClass.getMethod(
                    "registerPointerEventListener",
                    listenerInterface,
                ).apply { isAccessible = true }
                dcRegister.invoke(displayContent, listenerProxy)
                "DisplayContent.registerPointerEventListener(listener)"
            } else {
                null
            }
        }

        val dcResult = if (globalLock != null) {
            synchronized(globalLock) { registerOnDisplayContent() }
        } else {
            registerOnDisplayContent()
        }
        if (dcResult != null) return dcResult

        // Legacy 1-arg WindowManagerService fallback
        val wmsOneArg = wmsClass.getMethod(
            "registerPointerEventListener",
            listenerInterface,
        ).apply { isAccessible = true }
        wmsOneArg.invoke(wmsInstance, listenerProxy)
        return "WindowManagerService.registerPointerEventListener(listener)"
    }

    private fun resolveDefaultDisplayContent(wmsInstance: Any): Any? {
        val root = extractField<Any>(wmsInstance, "mRoot")
        if (root != null) {
            val dc = runCatching {
                root.javaClass.getMethod("getDisplayContent", Int::class.javaPrimitiveType!!)
                    .apply { isAccessible = true }
                    .invoke(root, Display.DEFAULT_DISPLAY)
            }.getOrNull()
            if (dc != null) return dc
        }

        return runCatching {
            wmsInstance.javaClass.getMethod("getDefaultDisplayContentLocked")
                .apply { isAccessible = true }
                .invoke(wmsInstance)
        }.getOrNull()
    }

    private fun recordHookStatus(active: Boolean, error: String?) {
        val prefs = remotePrefs ?: return
        try {
            prefs.edit()
                .putBoolean(PrefsContract.KEY_HOOK_ACTIVE, active)
                .apply {
                    if (error != null) {
                        putString(PrefsContract.KEY_HOOK_ERROR, error)
                    } else {
                        remove(PrefsContract.KEY_HOOK_ERROR)
                    }
                }
                .apply()
        } catch (t: UnsupportedOperationException) {
            logBoth(Log.DEBUG, "RemotePreferences are read-only in system_server: ${t.message}")
        } catch (t: Throwable) {
            logBoth(Log.WARN, "Unable to write hook status to RemotePreferences", t)
        }
    }

    private fun logBoth(priority: Int, msg: String, tr: Throwable? = null) {
        if (tr != null) {
            Log.println(priority, TAG, "$msg\n${Log.getStackTraceString(tr)}")
            log(priority, TAG, msg, tr)
        } else {
            Log.println(priority, TAG, msg)
            log(priority, TAG, msg)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> extractField(instance: Any, fieldName: String): T? {
        var clazz: Class<*>? = instance.javaClass
        while (clazz != null) {
            val field = runCatching { clazz.getDeclaredField(fieldName) }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return field.get(instance) as? T
            }
            clazz = clazz.superclass
        }
        return null
    }

    companion object {
        private const val TAG = "ThreeFingerXposed"
        private const val WMS_CLASS = "com.android.server.wm.WindowManagerService"
        private const val POINTER_EVENT_DISPATCHER_CLASS = "com.android.server.wm.PointerEventDispatcher"
        private const val POINTER_LISTENER_CLASS =
            "android.view.WindowManagerPolicyConstants\$PointerEventListener"
        private const val APP_PACKAGE = "com.threefingerscreenshot.xposed"
        private const val PARTIAL_CROP_ACTIVITY_CLASS =
            "com.threefingerscreenshot.xposed.PartialCropActivity"
    }
}
