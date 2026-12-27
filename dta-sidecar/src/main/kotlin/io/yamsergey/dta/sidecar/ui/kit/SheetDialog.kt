package io.yamsergey.dta.sidecar.ui.kit

import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.yamsergey.dta.sidecar.ui.Ui

/** How a sheet built again asks for the keyboard: as it was, so that one the person put away stays away. */
fun restoredSoftInput(shown: Boolean): Int = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
    if (shown) WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE else WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN

/**
 * The Material 3 modal bottom sheet on a platform Dialog: surface colour, 28 dp top corners only, a 32x4 dp drag handle, a
 * 32 % scrim, at most 640 dp wide, slides up, and is dragged down to dismiss (also by a drag that starts in its content when
 * that is scrolled to the top). A tap on the scrim dismisses it. Use as a Dialog: `setContentView(content)` then `show()`.
 */
class SheetDialog(context: Context) : Dialog(context) {
    private val ui = Ui(context)
    private val sheet = SheetLayout(context)
    private val host = FrameLayout(context)

    /**
     * Opens this sheet anew over a screen built again, for one that holds all it shows; null for one its screen keeps.
     * It must hold no view and no context of the sheet it was set on.
     */
    var again: ((Context) -> Unit)? = null

    /** Whether the keyboard is on the screen with this sheet. Before API 30 the platform does not say: taken as shown. */
    val keyboardShown: Boolean
        get() = Build.VERSION.SDK_INT < 30 || window?.decorView?.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true

    /** The focus on [field] again and the keyboard as it was on the screen before, open or put away ([shown]); after [show]. */
    fun keyboardFor(field: android.widget.EditText, shown: Boolean) {
        window?.setSoftInputMode(restoredSoftInput(shown))
        field.requestFocus()
        if (shown) field.post { context.getSystemService(android.view.inputmethod.InputMethodManager::class.java).showSoftInput(field, 0) }
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        sheet.orientation = LinearLayout.VERTICAL
        val shape = GradientDrawable().apply {
            setColor(ui.surface)
            val r = ui.dp(28).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        sheet.background = shape
        sheet.isClickable = true
        sheet.addView(View(context).apply {
            background = GradientDrawable().apply { setColor(ui.outline); cornerRadius = ui.dp(2).toFloat() }
        }, LinearLayout.LayoutParams(ui.dp(32), ui.dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = ui.dp(12); bottomMargin = ui.dp(12) })
        host.setOnClickListener { dismissSheet() }
        sheet.dismiss = ::dismissSheet
        val width = minOf(context.resources.displayMetrics.widthPixels, ui.dp(640))
        host.addView(sheet, FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        super.setContentView(host)
        // A window drawn edge to edge is not resized for the keyboard: lift the sheet by what the keyboard covers.
        if (Build.VERSION.SDK_INT >= 30) host.setOnApplyWindowInsetsListener { _, insets ->
            host.post { liftAboveKeyboard() }
            insets
        }
    }

    @android.annotation.TargetApi(30)
    private fun liftAboveKeyboard() {
        val keyboard = host.rootWindowInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: return
        val screen = context.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        val at = IntArray(2)
        host.getLocationOnScreen(at)
        host.setPadding(0, 0, 0, keyboardOverlap(at[1] + host.height, screen.bottom, keyboard))
    }

    override fun setContentView(view: View) {
        // A column the screen drew keeps its own padding but not its own background: the sheet is the surface.
        view.background = null
        (view.parent as? ViewGroup)?.removeView(view)
        sheet.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override fun onStart() {
        super.onStart()
        OpenDialogs.add(this)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setGravity(Gravity.BOTTOM)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.32f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            // The gesture area below the sheet is the sheet's own surface.
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            navigationBarColor = ui.surface
        }
        sheet.post {
            sheet.translationY = sheet.height.toFloat()
            sheet.animate().translationY(0f).setDuration(220).start()
        }
    }

    private fun dismissSheet() {
        sheet.animate().translationY(sheet.height.toFloat()).setDuration(180).withEndAction { super.dismiss() }.start()
    }

    /** Where the sheet lets a drag down take over from its content. */
    private class SheetLayout(context: Context) : LinearLayout(context) {
        var dismiss: () -> Unit = {}
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downY = 0f
        private var dragging = false
        private var velocity: VelocityTracker? = null

        private fun scrolledDown(): Boolean {
            fun find(v: View): ScrollView? = if (v is ScrollView) v else if (v is ViewGroup) (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it)) } else null
            return find(this)?.canScrollVertically(-1) == true
        }

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; dragging = false; velocity?.recycle(); velocity = VelocityTracker.obtain().also { it.addMovement(e) } }
                MotionEvent.ACTION_MOVE -> {
                    velocity?.addMovement(e)
                    if (!dragging && e.rawY - downY > slop && !scrolledDown()) { dragging = true; return true }
                }
            }
            return false
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            velocity?.addMovement(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; return true }
                MotionEvent.ACTION_MOVE -> { translationY = maxOf(0f, e.rawY - downY) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    velocity?.computeCurrentVelocity(1000)
                    val fast = (velocity?.yVelocity ?: 0f) > 1200f
                    if (translationY > height / 3f || fast) dismiss() else animate().translationY(0f).setDuration(160).start()
                    velocity?.recycle(); velocity = null; dragging = false
                }
            }
            return true
        }
    }
}
