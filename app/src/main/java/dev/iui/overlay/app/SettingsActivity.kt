package dev.iui.overlay.app

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.iui.overlay.BuildConfig
import dev.iui.overlay.R
import dev.iui.overlay.core.IUIAccessibilityService
import dev.iui.overlay.core.PermissionsHelper
import dev.iui.overlay.core.RichTapHapticPlayer
import dev.iui.overlay.ui.SystemBlurBridge
import java.util.Locale

/**
 * Settings screen opened via the long-press app icon shortcut ("设置").
 * Currently hosts an About placeholder along with compact live status lines
 * helpful during on-device GitHub Actions debugging.
 */
class SettingsActivity : Activity() {

    private var statusTextView: TextView? = null
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val bgColor = if (isNight) Color.parseColor("#FF0B0D12") else Color.parseColor("#FFF4F5F8")
        val cardColor = if (isNight) Color.parseColor("#FF171A23") else Color.WHITE
        val primaryText = if (isNight) Color.parseColor("#FFF3F4F6") else Color.parseColor("#FF111827")
        val secondaryText = if (isNight) Color.parseColor("#FF9CA3AF") else Color.parseColor("#FF6B7280")
        val accent = Color.parseColor("#FF3B82F6")

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(48), dp(20), dp(36))
        }

        container.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 30f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(primaryText)
        })

        container.addView(TextView(this).apply {
            text = getString(R.string.shortcut_settings_short)
            textSize = 14f
            setTextColor(secondaryText)
            setPadding(0, dp(2), 0, dp(24))
        })

        // Placeholder "关于" card
        container.addView(buildCard(cardColor).apply {
            addView(TextView(this@SettingsActivity).apply {
                text = getString(R.string.settings_about_title)
                textSize = 13f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(accent)
            })
            addView(TextView(this@SettingsActivity).apply {
                text = "iUI  v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
                textSize = 18f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(primaryText)
                setPadding(0, dp(8), 0, dp(6))
            })
            addView(TextView(this@SettingsActivity).apply {
                text = getString(R.string.settings_about_tagline)
                textSize = 13.5f
                setTextColor(secondaryText)
                setLineSpacing(dp(2).toFloat(), 1.0f)
            })
        })

        container.addView(spacer(14))

        // Compact live debug status card
        val statusCard = buildCard(cardColor)
        statusCard.addView(TextView(this).apply {
            text = "运行状态"
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(accent)
        })
        val sText = TextView(this).apply {
            textSize = 13f
            setTextColor(secondaryText)
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(dp(4).toFloat(), 1.0f)
        }
        statusTextView = sText
        statusCard.addView(sText)
        container.addView(statusCard)

        container.addView(spacer(14))

        // Quick permission links
        val actionsCard = buildCard(cardColor)
        actionsCard.addView(buildActionLink("管理悬浮窗权限", primaryText) {
            PermissionsHelper.openOverlaySettings(this)
        })
        actionsCard.addView(divider(isNight))
        actionsCard.addView(buildActionLink("管理无障碍服务", primaryText) {
            PermissionsHelper.openAccessibilitySettings(this)
        })
        actionsCard.addView(divider(isNight))
        actionsCard.addView(buildActionLink("测试常规步进 tick（RichTap 瞬态 / 兜底 2ms）", accent) {
            runHapticDiagnostic(isBoundary = false)
        })
        actionsCard.addView(divider(isNight))
        actionsCard.addView(buildActionLink("测试到达边界 tick（RichTap 瞬态 / 兜底 5ms）", accent) {
            runHapticDiagnostic(isBoundary = true)
        })
        container.addView(actionsCard)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgColor)
            addView(container)
        }
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val overlayOk = PermissionsHelper.hasOverlayPermission(this)
        val a11yOk = PermissionsHelper.hasAccessibilityPermission(this)
        val running = IUIAccessibilityService.isRunning
        val silenced = IUIAccessibilityService.isSilenced
        val pkg = IUIAccessibilityService.currentForegroundPackage.ifEmpty { "—" }
        val lum = String.format(Locale.US, "%.2f", IUIAccessibilityService.lastLuminance)
        val barStyle = if (IUIAccessibilityService.isLightBackground) "深色条（浅底）" else "浅色条（深底）"

        val vib = getSystemService(VibratorManager::class.java)?.defaultVibrator
        val hasVib = vib?.hasVibrator() == true
        val hasAmp = vib?.hasAmplitudeControl() == true
        val hasTickPrim = vib?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK) == true

        val hasRichTap = RichTapHapticPlayer.isAvailable()

        statusTextView?.text = buildString {
            appendLine("悬浮窗权限：${if (overlayOk) "已授权" else "未授权"}")
            appendLine("无障碍服务：${if (a11yOk) "已开启" else "未开启"}（运行中：${if (running) "是" else "否"}）")
            appendLine("当前前台包：$pkg")
            appendLine("iDroid 静默：${if (silenced) "静默中" else "接管中"}")
            appendLine("小白条反色：$barStyle（亮度 $lum）")
            appendLine("背景模糊：${SystemBlurBridge.lastStatus}")
            append("马达能力：vib=$hasVib amp=$hasAmp primTick=$hasTickPrim richTap=$hasRichTap")
        }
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

    private fun divider(isNight: Boolean): View {
        return View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
            setBackgroundColor(if (isNight) Color.parseColor("#22FFFFFF") else Color.parseColor("#14000000"))
        }
    }

    private fun buildCard(cardColor: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(cardColor)
            }
        }
    }

    private fun buildActionLink(label: String, textColor: Int, onClick: (View) -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(textColor)
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener { view -> onClick(view) }
        }
    }

    private fun spacer(heightDp: Int): View {
        return View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(heightDp)
            )
        }
    }
}
