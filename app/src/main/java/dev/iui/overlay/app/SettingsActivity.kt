package dev.iui.overlay.app

import android.os.Bundle
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.iui.overlay.BuildConfig
import dev.iui.overlay.R
import dev.iui.overlay.core.IUIAccessibilityService
import dev.iui.overlay.core.PermissionsHelper
import dev.iui.overlay.core.RichTapHapticPlayer
import dev.iui.overlay.ui.SystemBlurBridge
import java.util.Locale

@Immutable
private data class SettingsRuntimeStatus(
    val overlayGranted: Boolean = false,
    val accessibilityEnabled: Boolean = false,
    val serviceRunning: Boolean = false,
    val silenced: Boolean = false,
    val foregroundPackage: String = "—",
    val luminanceText: String = "0.00",
    val barStyle: String = "—",
    val blurStatus: String = "—",
    val hasVibrator: Boolean = false,
    val hasAmplitude: Boolean = false,
    val hasTickPrimitive: Boolean = false,
    val hasRichTap: Boolean = false,
)

/**
 * Clean iOS Settings-style screen using Kyant0/AndroidLiquidGlass
 * (`com.kyant.backdrop`): full-width frosted navigation bar on scroll
 * and a lightweight circular Liquid Glass back button.
 */
class SettingsActivity : ComponentActivity() {

    private var runtimeStatus by mutableStateOf(SettingsRuntimeStatus())

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        runtimeStatus = readRuntimeStatus()

        setContent {
            SettingsScreen(
                status = runtimeStatus,
                onBack = { finish() },
                onOpenOverlaySettings = { PermissionsHelper.openOverlaySettings(this) },
                onOpenAccessibilitySettings = { PermissionsHelper.openAccessibilitySettings(this) },
                onTestTick = { isBoundary -> runHapticDiagnostic(isBoundary) },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        runtimeStatus = readRuntimeStatus()
    }

    private fun readRuntimeStatus(): SettingsRuntimeStatus {
        val vib = getSystemService(VibratorManager::class.java)?.defaultVibrator
        val hasVib = vib?.hasVibrator() == true
        val hasAmp = vib?.hasAmplitudeControl() == true
        val hasTickPrim = vib?.areAllPrimitivesSupported(
            VibrationEffect.Composition.PRIMITIVE_TICK,
        ) == true

        return SettingsRuntimeStatus(
            overlayGranted = PermissionsHelper.hasOverlayPermission(this),
            accessibilityEnabled = PermissionsHelper.hasAccessibilityPermission(this),
            serviceRunning = IUIAccessibilityService.isRunning,
            silenced = IUIAccessibilityService.isSilenced,
            foregroundPackage = IUIAccessibilityService.currentForegroundPackage.ifEmpty { "—" },
            luminanceText = String.format(Locale.US, "%.2f", IUIAccessibilityService.lastLuminance),
            barStyle = if (IUIAccessibilityService.isLightBackground) "深色条（浅底）" else "浅色条（深底）",
            blurStatus = SystemBlurBridge.lastStatus,
            hasVibrator = hasVib,
            hasAmplitude = hasAmp,
            hasTickPrimitive = hasTickPrim,
            hasRichTap = RichTapHapticPlayer.isAvailable(),
        )
    }

    private fun runHapticDiagnostic(isBoundary: Boolean) {
        val vm = getSystemService(VibratorManager::class.java) ?: return
        val vib = vm.defaultVibrator
        if (!vib.hasVibrator()) return
        val attrs = VibrationAttributes.Builder()
            .setUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)
            .build()
        val ok = if (isBoundary) {
            RichTapHapticPlayer.playTransient(vm, vib, attrs, intensity = 60, frequency = 40)
        } else {
            RichTapHapticPlayer.playTransient(vm, vib, attrs, intensity = 40, frequency = 46)
        }
        if (ok) return
        val effect = if (isBoundary) {
            VibrationEffect.createOneShot(5L, 75)
        } else {
            VibrationEffect.createOneShot(2L, 32)
        }
        runCatching { vib.vibrate(effect, attrs) }
    }
}

@Composable
private fun SettingsScreen(
    status: SettingsRuntimeStatus,
    onBack: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onTestTick: (isBoundary: Boolean) -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val palette = rememberIOSSettingsPalette(isDark)
    val scrollState = rememberScrollState()
    val density = LocalDensity.current

    val navFadeEndPx = with(density) { 44.dp.toPx() }
    val titleFadeStartPx = with(density) { 26.dp.toPx() }
    val titleFadeEndPx = with(density) { 62.dp.toPx() }

    val backdrop = rememberLayerBackdrop {
        drawRect(palette.groupedBackground)
        drawContent()
    }

    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val headerHeight = statusBarTop + 52.dp

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.groupedBackground),
    ) {
        // Viewport-bounded LayerBackdrop wrapping the scrollable list for optimal GPU cost
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(backdrop),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(
                        start = 16.dp,
                        end = 16.dp,
                        top = headerHeight + 4.dp,
                        bottom = navBarBottom + 48.dp,
                    ),
            ) {
                // Classic iOS Large Title
                BasicText(
                    text = stringResource(R.string.shortcut_settings_short),
                    modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 16.dp),
                    style = TextStyle(
                        color = palette.primaryText,
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.6).sp,
                    ),
                )

                // Top App / About cell
                SettingsGroupCard(palette = palette) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppProfileIcon(modifier = Modifier.size(54.dp))
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            BasicText(
                                text = stringResource(R.string.app_name),
                                style = TextStyle(
                                    color = palette.primaryText,
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = (-0.3).sp,
                                ),
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            BasicText(
                                text = "版本 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · 与 iDroid 配合使用",
                                style = TextStyle(
                                    color = palette.secondaryText,
                                    fontSize = 13.sp,
                                ),
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                // Permissions section
                SettingsSectionHeader(text = "权限", palette = palette)
                SettingsGroupCard(palette = palette) {
                    SettingsRow(
                        title = "悬浮窗权限",
                        value = if (status.overlayGranted) "已授权" else "未授权",
                        valueColor = if (status.overlayGranted) palette.secondaryText else palette.orange,
                        iconBackground = palette.blue,
                        icon = { LayersIcon(color = Color.White, modifier = Modifier.size(17.dp)) },
                        showChevron = true,
                        palette = palette,
                        onClick = onOpenOverlaySettings,
                    )
                    SettingsSeparator(palette = palette, startIndent = 57.dp)
                    SettingsRow(
                        title = "无障碍服务",
                        value = when {
                            status.accessibilityEnabled && status.serviceRunning -> "运行中"
                            status.accessibilityEnabled -> "已开启"
                            else -> "未开启"
                        },
                        valueColor = when {
                            status.accessibilityEnabled && status.serviceRunning -> palette.secondaryText
                            status.accessibilityEnabled -> palette.blue
                            else -> palette.orange
                        },
                        iconBackground = palette.green,
                        icon = { AccessibilityIcon(color = Color.White, modifier = Modifier.size(17.dp)) },
                        showChevron = true,
                        palette = palette,
                        onClick = onOpenAccessibilitySettings,
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))

                // Runtime status section
                SettingsSectionHeader(text = "运行状态", palette = palette)
                SettingsGroupCard(palette = palette) {
                    SettingsRow(
                        title = "iDroid 静默",
                        value = if (status.silenced) "静默中" else "接管中",
                        valueColor = if (status.silenced) palette.orange else palette.secondaryText,
                        palette = palette,
                    )
                    SettingsSeparator(palette = palette)
                    SettingsRow(
                        title = "当前前台包",
                        value = status.foregroundPackage,
                        palette = palette,
                    )
                    SettingsSeparator(palette = palette)
                    SettingsRow(
                        title = "小白条反色",
                        value = "${status.barStyle}（${status.luminanceText}）",
                        palette = palette,
                    )
                    SettingsSeparator(palette = palette)
                    SettingsRow(
                        title = "背景模糊",
                        value = status.blurStatus,
                        palette = palette,
                    )
                    SettingsSeparator(palette = palette)
                    SettingsRow(
                        title = "马达能力",
                        value = "vib=${status.hasVibrator} · amp=${status.hasAmplitude}",
                        palette = palette,
                    )
                    SettingsSeparator(palette = palette)
                    SettingsRow(
                        title = "瞬态触感",
                        value = "primTick=${status.hasTickPrimitive} · richTap=${status.hasRichTap}",
                        palette = palette,
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))

                // Haptics diagnostic section
                SettingsSectionHeader(text = "震动诊断", palette = palette)
                SettingsGroupCard(palette = palette) {
                    SettingsRow(
                        title = "测试常规步进 tick",
                        value = "2ms 兜底",
                        iconBackground = palette.indigo,
                        icon = { HapticWaveIcon(color = Color.White, modifier = Modifier.size(16.dp)) },
                        showChevron = true,
                        palette = palette,
                        onClick = { onTestTick(false) },
                    )
                    SettingsSeparator(palette = palette, startIndent = 57.dp)
                    SettingsRow(
                        title = "测试到达边界 tick",
                        value = "5ms 兜底",
                        iconBackground = palette.orange,
                        icon = { HapticWaveIcon(color = Color.White, modifier = Modifier.size(16.dp)) },
                        showChevron = true,
                        palette = palette,
                        onClick = { onTestTick(true) },
                    )
                }
                SettingsSectionFooter(
                    text = "优先调用 RichTap 瞬态波形；不可用时回退至对应时长短震。",
                    palette = palette,
                )

                Spacer(modifier = Modifier.height(28.dp))

                BasicText(
                    text = stringResource(R.string.settings_about_tagline).replace("\n", " · "),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    style = TextStyle(
                        color = palette.sectionHeaderText,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                    ),
                )
            }
        }

        // Full-width frosted iOS navigation bar (always mounted, alpha animated in graphicsLayer only)
        FrostedNavBarSurface(
            backdrop = backdrop,
            palette = palette,
            modifier = Modifier
                .height(headerHeight)
                .graphicsLayer {
                    alpha = (scrollState.value / navFadeEndPx).coerceIn(0f, 1f)
                },
        )

        // Foreground header controls: left Liquid Glass back button + centered plain title
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = statusBarTop)
                .height(52.dp)
                .padding(horizontal = 16.dp),
        ) {
            LiquidGlassBackButton(
                backdrop = backdrop,
                palette = palette,
                onClick = onBack,
                modifier = Modifier.align(Alignment.CenterStart),
            )

            BasicText(
                text = stringResource(R.string.shortcut_settings_short),
                modifier = Modifier
                    .align(Alignment.Center)
                    .graphicsLayer {
                        alpha = ((scrollState.value - titleFadeStartPx) / (titleFadeEndPx - titleFadeStartPx))
                            .coerceIn(0f, 1f)
                    },
                style = TextStyle(
                    color = palette.primaryText,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.2).sp,
                ),
            )
        }
    }
}
