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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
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

private const val AUTHOR_HANDLE = "zhangtony239"
private const val AUTHOR_URL = "https://github.com/zhangtony239"
private const val IDROID_NAME = "iDroid"
private const val IDROID_URL = "https://github.com/tiann/iDroid"

@Immutable
private data class SettingsRuntimeStatus(
    val overlayGranted: Boolean = false,
    val accessibilityEnabled: Boolean = false,
    val serviceRunning: Boolean = false,
    val silenced: Boolean = false,
    val foregroundPackage: String = "—",
    val luminanceText: String = "0.00",
    val isLightBackground: Boolean = false,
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
            isLightBackground = IUIAccessibilityService.isLightBackground,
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

    val barStyleLabel = stringResource(
        if (status.isLightBackground) {
            R.string.settings_bar_dark_on_light
        } else {
            R.string.settings_bar_light_on_dark
        },
    )

    val versionSummaryRaw = stringResource(
        R.string.settings_version_summary,
        BuildConfig.VERSION_NAME,
    )
    val versionSummaryText = remember(versionSummaryRaw, palette.secondaryText) {
        val start = versionSummaryRaw.indexOf(IDROID_NAME)
        buildAnnotatedString {
            if (start >= 0) {
                append(versionSummaryRaw.substring(0, start))
                withLink(
                    LinkAnnotation.Url(
                        url = IDROID_URL,
                        styles = TextLinkStyles(
                            style = SpanStyle(
                                color = palette.secondaryText,
                                textDecoration = TextDecoration.Underline,
                            ),
                        ),
                    ),
                ) {
                    append(IDROID_NAME)
                }
                append(versionSummaryRaw.substring(start + IDROID_NAME.length))
            } else {
                append(versionSummaryRaw)
            }
        }
    }

    val footerText = remember(palette.sectionHeaderText) {
        buildAnnotatedString {
            withLink(
                LinkAnnotation.Url(
                    url = AUTHOR_URL,
                    styles = TextLinkStyles(
                        style = SpanStyle(
                            color = palette.sectionHeaderText,
                            textDecoration = TextDecoration.Underline,
                        ),
                    ),
                ),
            ) {
                append(AUTHOR_HANDLE)
            }
            append(" · Apache 2.0")
        }
    }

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
                                text = versionSummaryText,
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
                SettingsSectionHeader(
                    text = stringResource(R.string.settings_section_permissions),
                    palette = palette,
                )
                SettingsGroupCard(palette = palette) {
                    SettingsRow(
                        title = stringResource(R.string.settings_perm_overlay),
                        value = stringResource(
                            if (status.overlayGranted) {
                                R.string.settings_state_granted
                            } else {
                                R.string.settings_state_missing
                            },
                        ),
                        valueColor = if (status.overlayGranted) palette.secondaryText else palette.orange,
                        iconBackground = palette.blue,
                        icon = { LayersIcon(color = Color.White, modifier = Modifier.size(17.dp)) },
                        showChevron = true,
                        palette = palette,
                        onClick = onOpenOverlaySettings,
                    )
                    SettingsSeparator(palette = palette, startIndent = 57.dp)
                    SettingsRow(
                        title = stringResource(R.string.settings_perm_accessibility),
                        value = stringResource(
                            when {
                                status.accessibilityEnabled && status.serviceRunning -> R.string.settings_state_running
                                status.accessibilityEnabled -> R.string.settings_state_enabled
                                else -> R.string.settings_state_disabled
                            },
                        ),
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
                SettingsSectionHeader(
                    text = stringResource(R.string.settings_section_status),
                    palette = palette,
                )
                SettingsGroupCard(palette = palette) {
                    SettingsRow(
                        title = stringResource(R.string.settings_status_idroid_silence),
                        value = stringResource(
                            if (status.silenced) {
                                R.string.settings_status_silenced
                            } else {
                                R.string.settings_status_active
                            },
                        ),
                        valueColor = if (status.silenced) palette.orange else palette.secondaryText,
                        palette = palette,
                    )
                    SettingsSeparator(palette = palette)
                    SettingsRow(
                        title = stringResource(R.string.settings_status_foreground_pkg),
                        value = status.foregroundPackage,
                        palette = palette,
                    )
                    SettingsSeparator(palette = palette)
                    SettingsRow(
                        title = stringResource(R.string.settings_status_bar_style),
                        value = stringResource(
                            R.string.settings_status_bar_value,
                            barStyleLabel,
                            status.luminanceText,
                        ),
                        palette = palette,
                    )
                    SettingsSeparator(palette = palette)
                    SettingsRow(
                        title = stringResource(R.string.settings_status_blur),
                        value = status.blurStatus,
                        palette = palette,
                    )
                    SettingsSeparator(palette = palette)
                    SettingsRow(
                        title = stringResource(R.string.settings_status_motor),
                        value = "vib=${status.hasVibrator} · amp=${status.hasAmplitude}",
                        palette = palette,
                    )
                    SettingsSeparator(palette = palette)
                    SettingsRow(
                        title = stringResource(R.string.settings_status_transient),
                        value = "primTick=${status.hasTickPrimitive} · richTap=${status.hasRichTap}",
                        palette = palette,
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))

                // Haptics diagnostic section
                SettingsSectionHeader(
                    text = stringResource(R.string.settings_section_haptics),
                    palette = palette,
                )
                SettingsGroupCard(palette = palette) {
                    SettingsRow(
                        title = stringResource(R.string.settings_haptics_step),
                        value = stringResource(R.string.settings_haptics_step_value),
                        iconBackground = palette.indigo,
                        icon = { HapticWaveIcon(color = Color.White, modifier = Modifier.size(16.dp)) },
                        showChevron = true,
                        palette = palette,
                        onClick = { onTestTick(false) },
                    )
                    SettingsSeparator(palette = palette, startIndent = 57.dp)
                    SettingsRow(
                        title = stringResource(R.string.settings_haptics_boundary),
                        value = stringResource(R.string.settings_haptics_boundary_value),
                        iconBackground = palette.orange,
                        icon = { HapticWaveIcon(color = Color.White, modifier = Modifier.size(16.dp)) },
                        showChevron = true,
                        palette = palette,
                        onClick = { onTestTick(true) },
                    )
                }
                SettingsSectionFooter(
                    text = stringResource(R.string.settings_haptics_footer),
                    palette = palette,
                )

                Spacer(modifier = Modifier.height(28.dp))

                BasicText(
                    text = footerText,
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
