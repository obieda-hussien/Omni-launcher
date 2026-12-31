/*
 * Copyright (C) 2026 Abdelrahman Hussein (عبدالرحمن حسين)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package app.lawnchair.omni

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import com.android.launcher3.BuildConfig
import com.android.launcher3.LauncherPrefs
import java.util.Arrays
import java.util.Locale
import kotlin.math.max

/**
 * A frame-time readout for measuring the launcher on a real phone.
 *
 * A render proves an idea; only the device proves the launcher. This measures what the device
 * actually draws: the interval between consecutive frames, sampled from the Choreographer, kept in
 * a rolling window of the last [WINDOW] frames, and reduced to p50, p95, the worst frame and the
 * share of frames that missed the display's budget.
 *
 * It is off by default, it only ever exists in a measurement build ([BuildConfig.OMNI_MEASUREMENT], built
 * with -PomniMeasurement=true), and it is
 * turned on from Home settings > Debug menu, so nothing has to be rebuilt to switch it on or off
 * and nothing can ship with it. Tap the strip to reset the window.
 *
 * The measurement is deliberately the raw frame interval rather than a per-animation timer: it
 * includes everything the phone did to get that frame on screen, which is the number that matters.
 */
object OmniFrameStats {

    /** Five seconds of frames at 60 Hz, long enough to cover a drawer swipe and its settle. */
    private const val WINDOW = 300

    /** Redraw the text every this many frames, so the readout itself costs almost nothing. */
    private const val REFRESH_EVERY = 12

    /** A frame that misses the budget by more than this share of it counts as jank. */
    private const val JANK_FACTOR = 1.5f

    /** 60 Hz for the budget: the launcher's transitions are judged against the display's frame. */
    private const val FRAME_BUDGET_NANOS = 16_666_667L

    private var view: TextView? = null
    private var running = false
    private val intervals = LongArray(WINDOW)
    private var count = 0
    private var cursor = 0
    private var lastFrameNanos = 0L
    private var framesSinceRefresh = 0

    // Totals since the last reset. A rolling window mixes idle frames with a transition, so the
    // worst frame of a swipe can scroll out of it before the screenshot; these cannot.
    private var totalFrames = 0
    private var totalJank = 0
    private var worstSinceReset = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (lastFrameNanos != 0L) {
                intervals[cursor] = frameTimeNanos - lastFrameNanos
                cursor = (cursor + 1) % WINDOW
                count = minOf(count + 1, WINDOW)
                framesSinceRefresh++
                val interval = frameTimeNanos - lastFrameNanos
                totalFrames++
                if (interval > worstSinceReset) worstSinceReset = interval
                if (interval > FRAME_BUDGET_NANOS * JANK_FACTOR) totalJank++
                if (framesSinceRefresh >= REFRESH_EVERY) {
                    framesSinceRefresh = 0
                    update()
                }
            }
            lastFrameNanos = frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** Attaches the readout if this build may show it and the user has switched it on. */
    @JvmStatic
    fun attachIfEnabled(activity: Activity) {
        if (!BuildConfig.OMNI_MEASUREMENT) return
        if (!LauncherPrefs.get(activity).get(LauncherPrefs.OMNI_FRAME_STATS)) return
        attach(activity)
    }

    /** Removes the readout and stops sampling. Safe to call when nothing is attached. */
    @JvmStatic
    fun detach() {
        running = false
        view?.let { parent ->
            (parent.parent as? FrameLayout)?.removeView(parent)
        }
        view = null
        count = 0
        cursor = 0
        lastFrameNanos = 0L
    }

    private fun attach(activity: Activity) {
        if (view != null) return
        val root = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        val text = TextView(activity).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setPadding(24, 12, 24, 12)
            gravity = Gravity.CENTER_HORIZONTAL
            text = "measuring..."
            setOnClickListener { reset() }
        }
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        )
        root.addView(text, params)
        view = text
        running = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun reset() {
        count = 0
        cursor = 0
        framesSinceRefresh = 0
        totalFrames = 0
        totalJank = 0
        worstSinceReset = 0L
        view?.text = "measuring..."
    }

    private fun update() {
        val text = view ?: return
        if (count < 20) return
        val sorted = LongArray(count)
        for (i in 0 until count) {
            sorted[i] = intervals[i]
        }
        Arrays.sort(sorted)
        val p50 = sorted[(count * 0.50).toInt()] / 1_000_000f
        val p95 = sorted[(count * 0.95).toInt().coerceAtMost(count - 1)] / 1_000_000f
        val worst = sorted[count - 1] / 1_000_000f
        var janky = 0
        for (i in 0 until count) {
            if (intervals[i] > FRAME_BUDGET_NANOS * JANK_FACTOR) janky++
        }
        val jankPct = janky * 100f / count
        val fps = if (p50 > 0f) 1000f / p50 else 0f
        val sinceResetMax = worstSinceReset / 1_000_000f
        val sinceResetPct = if (totalFrames > 0) totalJank * 100f / totalFrames else 0f
        text.text = String.format(
            Locale.US,
            "last %d frames: p50 %.1f  p95 %.1f  max %.0f  jank %.1f%%  %.0f fps\n" +
                "since reset: %d frames, max %.0f ms, jank %d (%.1f%%)",
            count,
            p50,
            p95,
            max(worst, 0f),
            jankPct,
            fps,
            totalFrames,
            sinceResetMax,
            totalJank,
            sinceResetPct,
        )
    }

    /** Exposed so a call site can decide whether to show its own hint without reading prefs twice. */
    @JvmStatic
    fun isAttached(): Boolean = view != null

    /** Kept for the settings screen: the preference key the overlay reads. */
    @JvmStatic
    fun isEnabled(activity: Activity): Boolean {
        return BuildConfig.OMNI_MEASUREMENT &&
            LauncherPrefs.get(activity).get(LauncherPrefs.OMNI_FRAME_STATS)
    }
}
