package com.threefingerscreenshot.xposed

import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SwipeDown
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.threefingerscreenshot.xposed.ui.theme.ThreeFingerScreenshotTheme
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedService.OnScopeEventListener
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class ModuleHookState {
    INACTIVE,
    SERVICE_ONLY,
    SCOPE_MISSING,
    HOOKED_SYSTEM_SERVER,
    HOOK_ERROR,
}

private data class ModuleStatusUi(
    val hookState: ModuleHookState = ModuleHookState.INACTIVE,
    val frameworkSummary: String = "LSPosed service not bound",
    val detailSummary: String = "Enable the module in LSPosed/Vector Manager for System Framework (system) and reboot.",
    val hookError: String? = null,
)

class MainActivity : ComponentActivity(), App.ServiceStateListener {

    private var xposedService by mutableStateOf<XposedService?>(null)
    private var remotePrefs by mutableStateOf<SharedPreferences?>(null)
    private var config by mutableStateOf(GestureConfig())
    private var moduleStatus by mutableStateOf(ModuleStatusUi())
    private var scopeMessage by mutableStateOf<String?>(null)

    private val prefsChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        runOnUiThread {
            loadConfigFromPrefs(prefs)
            if (key == PrefsContract.KEY_HOOK_ACTIVE || key == PrefsContract.KEY_HOOK_ERROR) {
                refreshModuleStatus(xposedService)
            }
        }
    }

    private val scopeCallback = object : OnScopeEventListener {
        override fun onScopeRequestApproved(approved: List<String>) {
            runOnUiThread {
                scopeMessage = "Scope approved: $approved. Reboot to activate system_server hook."
                refreshModuleStatus(xposedService)
            }
        }

        override fun onScopeRequestFailed(message: String) {
            runOnUiThread {
                scopeMessage = "Scope request failed: $message"
                refreshModuleStatus(xposedService)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        setContent {
            ThreeFingerScreenshotTheme {
                SettingsScreen(
                    config = config,
                    status = moduleStatus,
                    scopeNotice = scopeMessage,
                    canEditRemotePrefs = remotePrefs != null,
                    onRefreshStatus = { refreshModuleStatus(xposedService) },
                    onRequestScope = {
                        xposedService?.requestScope(listOf(SYSTEM_SCOPE_PKG), scopeCallback)
                    },
                    onUpdateConfig = { updated ->
                        config = updated
                        persistConfig(updated)
                    },
                    onTestScreenshot = { triggerRemoteTestScreenshot() },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        App.addServiceStateListener(this, notifyImmediately = true)
    }

    override fun onStop() {
        App.removeServiceStateListener(this)
        super.onStop()
    }

    override fun onDestroy() {
        remotePrefs?.unregisterOnSharedPreferenceChangeListener(prefsChangeListener)
        super.onDestroy()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        runOnUiThread {
            xposedService = service
            if (service != null) {
                runCatching {
                    remotePrefs?.unregisterOnSharedPreferenceChangeListener(prefsChangeListener)
                    val prefs = service.getRemotePreferences(PrefsContract.PREFS_GROUP)
                    remotePrefs = prefs
                    prefs.registerOnSharedPreferenceChangeListener(prefsChangeListener)
                    loadConfigFromPrefs(prefs)
                }
            } else {
                remotePrefs?.unregisterOnSharedPreferenceChangeListener(prefsChangeListener)
                remotePrefs = null
            }
            refreshModuleStatus(service)
        }
    }

    private fun loadConfigFromPrefs(prefs: SharedPreferences) {
        config = GestureConfig(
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

    private fun persistConfig(updated: GestureConfig) {
        val prefs = remotePrefs ?: return
        prefs.edit()
            .putBoolean(PrefsContract.KEY_GESTURE_ENABLED, updated.gestureEnabled)
            .putFloat(PrefsContract.KEY_SWIPE_THRESHOLD_DP, updated.swipeThresholdDp)
            .putBoolean(PrefsContract.KEY_HAPTIC_ENABLED, updated.hapticEnabled)
            .putBoolean(PrefsContract.KEY_DISABLE_LANDSCAPE, updated.disableLandscape)
            .putBoolean(PrefsContract.KEY_PARTIAL_SCREENSHOT_ENABLED, updated.partialScreenshotEnabled)
            .putFloat(PrefsContract.KEY_PARTIAL_HOLD_MS, updated.partialHoldMs)
            .apply()
    }

    private fun triggerRemoteTestScreenshot(): Boolean {
        val prefs = remotePrefs ?: return false
        prefs.edit()
            .putLong(PrefsContract.KEY_TEST_TRIGGER_NONCE, System.currentTimeMillis())
            .apply()
        return true
    }

    private fun refreshModuleStatus(service: XposedService?) {
        if (service == null) {
            moduleStatus = ModuleStatusUi()
            return
        }

        val prefs = remotePrefs
        val hookActivePref = prefs?.getBoolean(PrefsContract.KEY_HOOK_ACTIVE, false) == true
        val hookErrorPref = prefs?.getString(PrefsContract.KEY_HOOK_ERROR, null)?.takeIf { it.isNotBlank() }

        val scopeList = runCatching { service.scope }.getOrDefault(emptyList())
        val hasSystemScope = scopeList.any { it in SYSTEM_SCOPE_ALIASES }
        val targets = if (service.apiVersion >= 102) {
            runCatching { service.runningTargets }.getOrNull()
        } else {
            null
        }
        val systemTarget = targets?.firstOrNull { target ->
            target.uid == 1000 || target.processName in SYSTEM_SCOPE_ALIASES
        }

        val frameworkLabel = "${service.frameworkName} ${service.frameworkVersion} (API ${service.apiVersion})"
        moduleStatus = when {
            hookErrorPref != null -> {
                ModuleStatusUi(
                    hookState = ModuleHookState.HOOK_ERROR,
                    frameworkSummary = frameworkLabel,
                    detailSummary = "system_server hook reported an error:",
                    hookError = hookErrorPref,
                )
            }

            !hasSystemScope -> {
                ModuleStatusUi(
                    hookState = ModuleHookState.SCOPE_MISSING,
                    frameworkSummary = frameworkLabel,
                    detailSummary = "System Framework (system) scope is not granted. Request scope and reboot.",
                )
            }

            hookActivePref -> {
                val pidSuffix = systemTarget?.let { " (PID ${it.pid})" }.orEmpty()
                ModuleStatusUi(
                    hookState = ModuleHookState.HOOKED_SYSTEM_SERVER,
                    frameworkSummary = frameworkLabel,
                    detailSummary = "Active & hooked into system_server$pidSuffix",
                )
            }

            systemTarget != null && systemTarget.state == HookedTarget.State.UP_TO_DATE -> {
                ModuleStatusUi(
                    hookState = ModuleHookState.HOOKED_SYSTEM_SERVER,
                    frameworkSummary = frameworkLabel,
                    detailSummary = "Active & hooked into ${systemTarget.processName} (PID ${systemTarget.pid})",
                )
            }

            systemTarget != null -> {
                ModuleStatusUi(
                    hookState = ModuleHookState.SERVICE_ONLY,
                    frameworkSummary = frameworkLabel,
                    detailSummary = "system_server state: ${systemTarget.state.name}. Reboot to reload module.",
                )
            }

            service.apiVersion < 102 -> {
                ModuleStatusUi(
                    hookState = ModuleHookState.HOOKED_SYSTEM_SERVER,
                    frameworkSummary = frameworkLabel,
                    detailSummary = "Active with System Framework (system) scope.",
                )
            }

            else -> {
                ModuleStatusUi(
                    hookState = ModuleHookState.SERVICE_ONLY,
                    frameworkSummary = frameworkLabel,
                    detailSummary = "Scoped to system, waiting for system_server hook (reboot required).",
                )
            }
        }
    }

    companion object {
        private const val SYSTEM_SCOPE_PKG = "system"
        private val SYSTEM_SCOPE_ALIASES = setOf("system", "system_server", "android")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    config: GestureConfig,
    status: ModuleStatusUi,
    scopeNotice: String?,
    canEditRemotePrefs: Boolean,
    onRefreshStatus: () -> Unit,
    onRequestScope: () -> Unit,
    onUpdateConfig: (GestureConfig) -> Unit,
    onTestScreenshot: () -> Boolean,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            LargeTopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Three-Finger Screenshot",
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "LineageOS system_server gesture hook",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.largeTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                ModuleStatusCard(
                    status = status,
                    scopeNotice = scopeNotice,
                    canTest = canEditRemotePrefs && status.hookState == ModuleHookState.HOOKED_SYSTEM_SERVER,
                    onRefreshStatus = onRefreshStatus,
                    onRequestScope = onRequestScope,
                    onTestScreenshot = {
                        val dispatched = onTestScreenshot()
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar(
                                if (dispatched) {
                                    "Test screenshot dispatched to system_server"
                                } else {
                                    "Module is not hooked into system_server yet"
                                },
                            )
                        }
                    },
                )
            }

            item {
                MasterToggleCard(
                    enabled = config.gestureEnabled,
                    controlsInteractive = canEditRemotePrefs,
                    onToggle = { checked ->
                        onUpdateConfig(config.copy(gestureEnabled = checked))
                    },
                )
            }

            item {
                GestureTuningCard(
                    config = config,
                    controlsInteractive = canEditRemotePrefs && config.gestureEnabled,
                    onThresholdChanged = { newDp ->
                        onUpdateConfig(config.copy(swipeThresholdDp = newDp))
                    },
                    onPartialToggle = { checked ->
                        onUpdateConfig(config.copy(partialScreenshotEnabled = checked))
                    },
                    onPartialHoldMsChanged = { newMs ->
                        onUpdateConfig(config.copy(partialHoldMs = newMs))
                    },
                    onHapticToggle = { checked ->
                        onUpdateConfig(config.copy(hapticEnabled = checked))
                    },
                    onDisableLandscapeToggle = { checked ->
                        onUpdateConfig(config.copy(disableLandscape = checked))
                    },
                )
            }

            item {
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun ModuleStatusCard(
    status: ModuleStatusUi,
    scopeNotice: String?,
    canTest: Boolean,
    onRefreshStatus: () -> Unit,
    onRequestScope: () -> Unit,
    onTestScreenshot: () -> Unit,
) {
    val containerColor by animateColorAsState(
        targetValue = when (status.hookState) {
            ModuleHookState.HOOKED_SYSTEM_SERVER -> MaterialTheme.colorScheme.tertiaryContainer
            ModuleHookState.SERVICE_ONLY, ModuleHookState.SCOPE_MISSING ->
                MaterialTheme.colorScheme.secondaryContainer
            ModuleHookState.INACTIVE, ModuleHookState.HOOK_ERROR -> MaterialTheme.colorScheme.errorContainer
        },
        label = "statusContainer",
    )
    val contentColor by animateColorAsState(
        targetValue = when (status.hookState) {
            ModuleHookState.HOOKED_SYSTEM_SERVER -> MaterialTheme.colorScheme.onTertiaryContainer
            ModuleHookState.SERVICE_ONLY, ModuleHookState.SCOPE_MISSING ->
                MaterialTheme.colorScheme.onSecondaryContainer
            ModuleHookState.INACTIVE, ModuleHookState.HOOK_ERROR -> MaterialTheme.colorScheme.onErrorContainer
        },
        label = "statusContent",
    )

    val statusIcon = when (status.hookState) {
        ModuleHookState.HOOKED_SYSTEM_SERVER -> Icons.Rounded.CheckCircle
        ModuleHookState.SERVICE_ONLY -> Icons.Rounded.HourglassTop
        ModuleHookState.SCOPE_MISSING -> Icons.Rounded.Security
        ModuleHookState.INACTIVE, ModuleHookState.HOOK_ERROR -> Icons.Rounded.ErrorOutline
    }

    val statusHeadline = when (status.hookState) {
        ModuleHookState.HOOKED_SYSTEM_SERVER -> "Module Active"
        ModuleHookState.SERVICE_ONLY -> "Pending Hook"
        ModuleHookState.SCOPE_MISSING -> "Scope Missing"
        ModuleHookState.HOOK_ERROR -> "Hook Error"
        ModuleHookState.INACTIVE -> "Module Inactive"
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = statusIcon,
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = statusHeadline,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = status.frameworkSummary,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                IconButton(onClick = onRefreshStatus) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Refresh module status",
                    )
                }
            }

            Text(
                text = scopeNotice ?: status.detailSummary,
                style = MaterialTheme.typography.bodyMedium,
            )

            if (status.hookError != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = status.hookError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            if (status.hookState == ModuleHookState.SCOPE_MISSING) {
                OutlinedButton(
                    onClick = onRequestScope,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Security,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Grant System Framework Scope")
                }
            }

            Button(
                onClick = onTestScreenshot,
                enabled = canTest,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
            ) {
                Icon(
                    imageVector = Icons.Rounded.PhotoCamera,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Test Screenshot Trigger",
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun MasterToggleCard(
    enabled: Boolean,
    controlsInteractive: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(
                alpha = if (enabled) 0.9f else 0.35f,
            ),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.TouchApp,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(26.dp),
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Enable Three-Finger Gesture",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Text(
                    text = "Swipe down or touch & hold with 3 fingers anywhere",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                enabled = controlsInteractive,
            )
        }
    }
}

@Composable
private fun GestureTuningCard(
    config: GestureConfig,
    controlsInteractive: Boolean,
    onThresholdChanged: (Float) -> Unit,
    onPartialToggle: (Boolean) -> Unit,
    onPartialHoldMsChanged: (Float) -> Unit,
    onHapticToggle: (Boolean) -> Unit,
    onDisableLandscapeToggle: (Boolean) -> Unit,
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SwipeDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Swipe Distance Sensitivity",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Minimum downward travel for all 3 fingers",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface,
                    ) {
                        Text(
                            text = "${config.swipeThresholdDp.roundToInt()} dp",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }

                Slider(
                    value = config.swipeThresholdDp,
                    onValueChange = { raw ->
                        onThresholdChanged(raw.roundToInt().toFloat())
                    },
                    valueRange = PrefsContract.MIN_SWIPE_THRESHOLD_DP..PrefsContract.MAX_SWIPE_THRESHOLD_DP,
                    enabled = controlsInteractive,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            SettingSwitchRow(
                icon = Icons.Rounded.Crop,
                title = "Three-Finger Hold for Partial Screenshot",
                subtitle = "Touch & hold with 3 fingers to select and crop a region",
                checked = config.partialScreenshotEnabled,
                enabled = controlsInteractive,
                onCheckedChange = onPartialToggle,
            )

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Timer,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Hold Duration",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Time to hold 3 fingers before partial capture triggers",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface,
                    ) {
                        Text(
                            text = "${config.partialHoldMs.roundToInt()} ms",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }

                Slider(
                    value = config.partialHoldMs,
                    onValueChange = { raw ->
                        onPartialHoldMsChanged((raw / 10f).roundToInt() * 10f)
                    },
                    valueRange = PrefsContract.MIN_PARTIAL_HOLD_MS..PrefsContract.MAX_PARTIAL_HOLD_MS,
                    enabled = controlsInteractive && config.partialScreenshotEnabled,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            SettingSwitchRow(
                icon = Icons.Rounded.Vibration,
                title = "Haptic Feedback",
                subtitle = "Play a crisp click tick when gesture triggers",
                checked = config.hapticEnabled,
                enabled = controlsInteractive,
                onCheckedChange = onHapticToggle,
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            SettingSwitchRow(
                icon = Icons.Rounded.ScreenRotation,
                title = "Disable in Landscape",
                subtitle = "Ignore three-finger gestures while screen is horizontal",
                checked = config.disableLandscape,
                enabled = controlsInteractive,
                onCheckedChange = onDisableLandscapeToggle,
            )
        }
    }
}

@Composable
private fun SettingSwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}
