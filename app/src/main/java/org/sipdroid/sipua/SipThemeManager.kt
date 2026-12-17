package org.sipdroid.sipua

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator

/**
 * Manages the toggleable Material 3 Expressive theme and physics-inspired motion
 * while preserving the default PenguinOS Liquid Glass theme when disabled.
 */
object SipThemeManager {

    private const val PREFS_NAME = "sipdroid_native"
    private const val KEY_EXPRESSIVE_ENABLED = "material_expressive_enabled"

    private val pressInterpolator = DecelerateInterpolator(1.5f)
    private val releaseInterpolator = OvershootInterpolator(1.6f)

    fun isExpressiveEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_EXPRESSIVE_ENABLED, false)
    }

    fun setExpressiveEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_EXPRESSIVE_ENABLED, enabled)
            .apply()
    }

    /**
     * Applies the active theme to [activity] before setContentView().
     * Returns true when Material 3 Expressive is active.
     */
    fun applyTheme(activity: Activity): Boolean {
        val expressive = isExpressiveEnabled(activity)
        activity.setTheme(
            if (expressive) {
                R.style.Theme_Sipdroid_Expressive_NoActionBar
            } else {
                R.style.Theme_Sipdroid_NoActionBar
            },
        )
        return expressive
    }

    fun resolveColor(context: Context, attrRes: Int, fallback: Int = Color.WHITE): Int {
        val tv = TypedValue()
        if (context.theme.resolveAttribute(attrRes, tv, true)) {
            return if (tv.resourceId != 0 &&
                tv.type >= TypedValue.TYPE_FIRST_COLOR_INT &&
                tv.type <= TypedValue.TYPE_LAST_COLOR_INT
            ) {
                tv.data
            } else if (tv.resourceId != 0) {
                context.getColor(tv.resourceId)
            } else {
                tv.data
            }
        }
        return fallback
    }

    fun resolveResourceId(context: Context, attrRes: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attrRes, tv, true)) tv.resourceId else 0
    }

    fun resolveColorStateList(context: Context, attrRes: Int, fallback: Int = Color.WHITE): ColorStateList {
        return ColorStateList.valueOf(resolveColor(context, attrRes, fallback))
    }

    fun areAnimationsEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ValueAnimator.areAnimatorsEnabled()) {
            return false
        }
        val scale = try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
        } catch (_: Exception) {
            1f
        }
        return scale > 0f
    }

    /**
     * Attaches spring-like press/release scale motion when Material 3 Expressive is enabled
     * and system animations are not reduced. Does not consume touch events.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachExpressivePressMotion(view: View, scaleDown: Float = 0.92f) {
        if (!isExpressiveEnabled(view.context) || !areAnimationsEnabled(view.context)) return
        view.setOnTouchListener { v, event ->
            if (!areAnimationsEnabled(v.context)) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(scaleDown)
                        .scaleY(scaleDown)
                        .setDuration(90L)
                        .setInterpolator(pressInterpolator)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(220L)
                        .setInterpolator(releaseInterpolator)
                        .start()
                }
            }
            false
        }
    }

    /**
     * Subtle spring settle for expressive tab/chip selection changes.
     */
    fun pulseSpring(view: View, startScale: Float = 0.94f) {
        if (!isExpressiveEnabled(view.context) || !areAnimationsEnabled(view.context)) return
        view.animate().cancel()
        view.scaleX = startScale
        view.scaleY = startScale
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(240L)
            .setInterpolator(releaseInterpolator)
            .start()
    }
}
