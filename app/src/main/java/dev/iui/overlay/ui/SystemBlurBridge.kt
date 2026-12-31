package dev.iui.overlay.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.util.Log
import android.view.View
import android.view.WindowManager
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Method
import java.util.function.Consumer

/**
 * Bridges Android's native SurfaceFlinger cross-window background blur
 * (`ViewRootImpl.createBackgroundBlurDrawable()` / `BackgroundBlurDrawable`)
 * directly into an existing `TYPE_ACCESSIBILITY_OVERLAY` View.
 *
 * Why this instead of `WindowManager.LayoutParams.FLAG_BLUR_BEHIND`?
 * - `FLAG_BLUR_BEHIND` blurs the entire rectangular window bounds and cannot clip
 *   to an animated capsule/pill shape without relayout IPC every frame.
 * - `BackgroundBlurDrawable` submits a rounded `BlurRegion` directly on the
 *   window's `RenderNode` / SurfaceFlinger transaction — 120Hz zero-IPC sync with
 *   exact capsule corner radii and zero rectangular bleed outside the pill.
 *
 * Dynamically observes `WindowManager.isCrossWindowBlurEnabled` and gracefully
 * degrades to a no-op (letting the caller keep its smoked glass fallback tint)
 * whenever the OS disables cross-window blur (e.g. Battery Saver) or an OEM ROM
 * omits the internal drawable.
 */
class SystemBlurBridge(context: Context) {

    companion object {
        private const val TAG = "iUI_BLUR"
        private const val VIEW_ROOT_IMPL_CLASS = "android.view.ViewRootImpl"

        @Volatile
        private var exemptionsInitialized = false

        @Volatile
        var lastStatus: String = "未初始化"
            private set

        @Synchronized
        private fun ensureHiddenApiExemptions() {
            if (exemptionsInitialized) return
            exemptionsInitialized = true
            runCatching {
                HiddenApiBypass.addHiddenApiExemptions(
                    "Landroid/view/View;",
                    "Landroid/view/ViewRootImpl;",
                    "Lcom/android/internal/graphics/drawable/BackgroundBlurDrawable;"
                )
            }.onFailure { t ->
                Log.w(TAG, "HiddenApiBypass init failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private val appContext = context.applicationContext
    private val windowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainExecutor = appContext.mainExecutor

    private var attachedView: View? = null
    private var listenerRegistered = false
    private var crossWindowBlurEnabled = false

    private var blurDrawable: Drawable? = null
    private var initFailed = false
    private var setBlurRadiusMethod: Method? = null
    private var setCornerRadiusMethod: Method? = null
    private var setColorMethod: Method? = null

    private var lastVisible = false
    private var lastRadius = -1
    private var lastCornerRadius = -1f
    private var lastAlpha = -1
    private var lastLeft = Int.MIN_VALUE
    private var lastTop = Int.MIN_VALUE
    private var lastRight = Int.MIN_VALUE
    private var lastBottom = Int.MIN_VALUE

    private val blurEnabledListener = Consumer<Boolean> { enabled ->
        crossWindowBlurEnabled = enabled
        if (!enabled) {
            clear()
        }
        updateStatusSummary()
        attachedView?.invalidate()
    }

    val isCrossWindowBlurEnabled: Boolean
        get() = crossWindowBlurEnabled

    val isAvailable: Boolean
        get() = blurDrawable != null

    val isActive: Boolean
        get() = crossWindowBlurEnabled && blurDrawable != null

    fun attach(view: View) {
        attachedView = view
        if (!listenerRegistered) {
            crossWindowBlurEnabled = runCatching {
                windowManager.isCrossWindowBlurEnabled
            }.getOrDefault(false)
            runCatching {
                windowManager.addCrossWindowBlurEnabledListener(mainExecutor, blurEnabledListener)
                listenerRegistered = true
            }.onFailure { t ->
                Log.w(TAG, "addCrossWindowBlurEnabledListener failed: ${t.message}")
            }
        }
        ensureDrawable(view)
        updateStatusSummary()
    }

    fun detach() {
        clear()
        if (listenerRegistered) {
            runCatching {
                windowManager.removeCrossWindowBlurEnabledListener(blurEnabledListener)
            }
            listenerRegistered = false
        }
        blurDrawable = null
        setBlurRadiusMethod = null
        setCornerRadiusMethod = null
        setColorMethod = null
        initFailed = false
        attachedView = null
        resetCache()
    }

    /**
     * Updates the rounded capsule blur region and records its `RenderNode` onto
     * the hardware-accelerated [canvas]. Returns `true` when system blur is
     * actively rendering for this frame, or `false` if the caller should use its
     * non-blurred fallback tint.
     */
    fun draw(
        canvas: Canvas,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        cornerRadius: Float,
        blurRadiusPx: Int,
        alpha: Int
    ): Boolean {
        if (!crossWindowBlurEnabled || !canvas.isHardwareAccelerated) {
            clear()
            return false
        }
        val view = attachedView
        if (blurDrawable == null && view != null && !initFailed) {
            ensureDrawable(view)
            updateStatusSummary()
        }
        val drawable = blurDrawable ?: return false

        val clampedAlpha = alpha.coerceIn(0, 255)
        val clampedRadius = blurRadiusPx.coerceAtLeast(0)
        val clampedCorner = cornerRadius.coerceAtLeast(0f)

        val offscreen = view != null && (
            right <= 0 || left >= view.width || bottom <= 0 || top >= view.height
        )
        if (left >= right || top >= bottom || offscreen || clampedAlpha <= 0 || clampedRadius <= 0) {
            clear()
            return false
        }

        return try {
            if (!lastVisible) {
                drawable.setVisible(true, false)
                lastVisible = true
            }
            if (clampedRadius != lastRadius) {
                setBlurRadiusMethod?.invoke(drawable, clampedRadius)
                lastRadius = clampedRadius
            }
            if (clampedCorner != lastCornerRadius) {
                setCornerRadiusMethod?.invoke(drawable, clampedCorner)
                lastCornerRadius = clampedCorner
            }
            if (clampedAlpha != lastAlpha) {
                drawable.alpha = clampedAlpha
                lastAlpha = clampedAlpha
            }
            if (left != lastLeft || top != lastTop || right != lastRight || bottom != lastBottom) {
                drawable.setBounds(left, top, right, bottom)
                lastLeft = left
                lastTop = top
                lastRight = right
                lastBottom = bottom
            }
            drawable.draw(canvas)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "BackgroundBlurDrawable draw failed: ${t.javaClass.simpleName}: ${t.message}")
            initFailed = true
            blurDrawable = null
            resetCache()
            updateStatusSummary()
            false
        }
    }

    /**
     * Immediately removes the blur region from `ViewRootImpl`'s aggregator so
     * SurfaceFlinger clears it on the next frame with zero lingering artifact.
     */
    fun clear() {
        val drawable = blurDrawable ?: return
        if (!lastVisible && lastAlpha == 0 && lastRadius == 0) return
        runCatching {
            if (lastRadius != 0) {
                setBlurRadiusMethod?.invoke(drawable, 0)
                lastRadius = 0
            }
            if (lastAlpha != 0) {
                drawable.alpha = 0
                lastAlpha = 0
            }
            if (lastVisible) {
                drawable.setVisible(false, false)
                lastVisible = false
            }
            if (lastLeft != 0 || lastTop != 0 || lastRight != 0 || lastBottom != 0) {
                drawable.setBounds(0, 0, 0, 0)
                lastLeft = 0
                lastTop = 0
                lastRight = 0
                lastBottom = 0
            }
        }
    }

    private fun ensureDrawable(view: View) {
        if (blurDrawable != null || initFailed) return
        ensureHiddenApiExemptions()
        try {
            val viewRoot = resolveViewRootImpl(view) ?: return
            val createMethod = viewRoot.javaClass.getMethod("createBackgroundBlurDrawable")
            val drawable = createMethod.invoke(viewRoot) as? Drawable ?: run {
                initFailed = true
                return
            }

            val cls = drawable.javaClass
            val setRadius = cls.getMethod("setBlurRadius", Int::class.javaPrimitiveType)
            val setCorner = cls.getMethod("setCornerRadius", Float::class.javaPrimitiveType)
            val setColor = runCatching {
                cls.getMethod("setColor", Int::class.javaPrimitiveType)
            }.getOrNull()

            setColor?.invoke(drawable, Color.TRANSPARENT)
            drawable.alpha = 0
            drawable.setVisible(false, false)
            drawable.setBounds(0, 0, 0, 0)

            blurDrawable = drawable
            setBlurRadiusMethod = setRadius
            setCornerRadiusMethod = setCorner
            setColorMethod = setColor
            resetCache()
            lastVisible = false
            lastAlpha = 0
            lastRadius = 0
            lastLeft = 0
            lastTop = 0
            lastRight = 0
            lastBottom = 0

            Log.i(TAG, "System BackgroundBlurDrawable initialized: ${cls.name}")
        } catch (t: Throwable) {
            initFailed = true
            Log.w(TAG, "System blur unavailable: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun resolveViewRootImpl(view: View): Any? {
        val parent = view.parent
        if (parent != null && parent.javaClass.name == VIEW_ROOT_IMPL_CLASS) {
            return parent
        }
        return runCatching {
            val method = View::class.java.getMethod("getViewRootImpl")
            method.invoke(view)
        }.getOrNull()
    }

    private fun resetCache() {
        lastVisible = false
        lastRadius = -1
        lastCornerRadius = -1f
        lastAlpha = -1
        lastLeft = Int.MIN_VALUE
        lastTop = Int.MIN_VALUE
        lastRight = Int.MIN_VALUE
        lastBottom = Int.MIN_VALUE
    }

    private fun updateStatusSummary() {
        lastStatus = when {
            initFailed -> "接口不可用（回退纯着色）"
            blurDrawable != null && crossWindowBlurEnabled -> "系统模糊已启用"
            blurDrawable != null && !crossWindowBlurEnabled -> "系统已禁用跨窗模糊（回退纯着色）"
            !crossWindowBlurEnabled -> "等待开启跨窗模糊"
            else -> "初始化中"
        }
    }
}
