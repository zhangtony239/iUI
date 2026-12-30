package dev.iui.overlay.app

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.iui.overlay.R
import dev.iui.overlay.core.PermissionsHelper

/**
 * Launcher entry ("打开即运行"):
 * - If both Overlay + Accessibility are already granted, exits immediately with
 *   no transition so iUI stays invisibly running.
 * - Otherwise displays a minimal two-item permission checklist that jumps
 *   directly to system settings and auto-closes once both are granted.
 */
class LaunchActivity : Activity() {

    private var overlayBadge: TextView? = null
    private var accessibilityBadge: TextView? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (PermissionsHelper.hasAllPermissions(this)) {
            finishSilently()
            return
        }

        // Remove translucent theme look once we actually show the permission prompt
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val bgColor = if (isNight) Color.parseColor("#FF0B0D12") else Color.parseColor("#FFF4F5F8")
        val cardColor = if (isNight) Color.parseColor("#FF171A23") else Color.WHITE
        val primaryText = if (isNight) Color.parseColor("#FFF3F4F6") else Color.parseColor("#FF111827")
        val secondaryText = if (isNight) Color.parseColor("#FF9CA3AF") else Color.parseColor("#FF6B7280")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(bgColor)
            setPadding(dp(24), dp(48), dp(24), dp(48))
        }

        root.addView(TextView(this).apply {
            text = getString(R.string.perm_title)
            textSize = 28f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(primaryText)
        })

        root.addView(TextView(this).apply {
            text = getString(R.string.perm_subtitle)
            textSize = 14f
            setTextColor(secondaryText)
            setPadding(0, dp(8), 0, dp(28))
        })

        val (overlayRow, oBadge) = buildPermissionRow(
            title = getString(R.string.perm_overlay),
            description = getString(R.string.perm_overlay_desc),
            cardColor = cardColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onClick = { PermissionsHelper.openOverlaySettings(this) }
        )
        overlayBadge = oBadge
        root.addView(overlayRow)

        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(12))
        })

        val (a11yRow, aBadge) = buildPermissionRow(
            title = getString(R.string.perm_accessibility),
            description = getString(R.string.perm_accessibility_desc),
            cardColor = cardColor,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onClick = { PermissionsHelper.openAccessibilitySettings(this) }
        )
        accessibilityBadge = aBadge
        root.addView(a11yRow)

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        if (PermissionsHelper.hasAllPermissions(this)) {
            finishSilently()
            return
        }
        updateBadges()
    }

    private fun updateBadges() {
        val hasOverlay = PermissionsHelper.hasOverlayPermission(this)
        val hasA11y = PermissionsHelper.hasAccessibilityPermission(this)
        applyBadge(overlayBadge, hasOverlay)
        applyBadge(accessibilityBadge, hasA11y)
    }

    private fun applyBadge(badge: TextView?, granted: Boolean) {
        if (badge == null) return
        badge.text = getString(if (granted) R.string.status_granted else R.string.status_missing)
        badge.setTextColor(
            if (granted) Color.parseColor("#FF10B981") else Color.parseColor("#FF3B82F6")
        )
        badge.background = GradientDrawable().apply {
            cornerRadius = dp(99).toFloat()
            setColor(
                if (granted) Color.parseColor("#1F10B981") else Color.parseColor("#1F3B82F6")
            )
        }
    }

    private fun buildPermissionRow(
        title: String,
        description: String,
        cardColor: Int,
        primaryText: Int,
        secondaryText: Int,
        onClick: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val badge = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
            addView(TextView(this@LaunchActivity).apply {
                text = title
                textSize = 16f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(primaryText)
            })
            addView(TextView(this@LaunchActivity).apply {
                text = description
                textSize = 12.5f
                setTextColor(secondaryText)
                setPadding(0, dp(4), 0, 0)
            })
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(16), dp(16), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(cardColor)
            }
            addView(textCol)
            addView(badge)
            setOnClickListener { onClick() }
        }

        return row to badge
    }

    @Suppress("DEPRECATION")
    private fun finishSilently() {
        finish()
        overridePendingTransition(0, 0)
    }
}
