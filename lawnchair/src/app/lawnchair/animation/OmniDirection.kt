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
package app.lawnchair.animation

import android.view.animation.Interpolator

/** The six surfaces Omni owns motion for. Each maps to an existing call site; see OmniMotionProfile. */
enum class OmniSurface {
    HOME_REVEAL,
    APP_OPEN,
    APP_CLOSE,
    DRAWER_OPEN,
    DRAWER_CLOSE,
    FOLDER_OPEN,
    FOLDER_CLOSE,
}

/**
 * One motion direction: the whole character of the launcher in nine numbers.
 *
 * A direction is coherent across every surface by construction: geometry always runs on a spring,
 * colour/alpha always runs on the effects clock, and closing is always shorter than opening. What
 * changes between directions is the settle, the depth (blur, parallax, dim) and the stagger.
 *
 * These are the three directions rendered in the motion studio. Only one ships; the others stay
 * here as data so a direction can be swapped by changing [OmniMotionProfile.activeDirection].
 */
data class OmniDirection(
    val id: String,
    /** Spring for full-screen geometry (app window, home reveal). Must stay at or under ~6% overshoot. */
    val screen: OmniSpring,
    /** Spring for elements that may settle visibly (drawer, folder panel). */
    val element: OmniSpring,
    /** Spatial clock is the spring's own settle time; this is the colour/alpha clock. */
    val effectsMs: Int,
    /** Closing is deliberately shorter than opening, as AOSP does (250 ms vs 500 ms). */
    val closeMs: Int,
    /** Backdrop blur ramp for the layer being left, in px at 1080-wide. */
    val blurPx: Float,
    /** Wallpaper parallax at full depth: the background moves a fraction of the foreground. */
    val wallpaperZoom: Float,
    /** Entry stagger between rows, ms. Exits are grouped. */
    val staggerMs: Int,
    /** Drawer entry scale. */
    val drawerStartScale: Float,
    /** Scrim over the leaving layer. */
    val dim: Float,
) {
    fun spatialMs(surface: OmniSurface): Int {
        return when (surface) {
            OmniSurface.APP_CLOSE -> closeMs
            OmniSurface.DRAWER_CLOSE -> closeMs
            OmniSurface.FOLDER_CLOSE -> closeMs
            else -> screen.settleMs()
        }
    }

    /**
     * The interpolator a call site asks for. Geometry only; colour uses [effectsInterpolator].
     *
     * Two rules, and getting either wrong is visible on a device:
     *
     * 1. The spring is always sampled over **its own settle time**, never over a hand-picked
     *    duration. A spring sampled over a shorter window than it needs has not converged: the
     *    animation ends at whatever the spring had reached, which for the closing springs was 9%
     *    past the target, and the end-of-animation reset then snapped the surface back.
     * 2. Closing geometry is full-screen geometry, so it uses [screen], not the bouncier [element]
     *    spring. A surface that leaves the screen has no business overshooting by 12-15%.
     *
     * The animator's own duration decides how fast the spring is played; that is the call site's
     * business, not the curve's.
     */
    /**
     * Built once per surface. Each build costs a settle scan (900 analytic evaluations); that is
     * cheap but it does not belong at the start of a transition on a slow phone, and the result
     * never changes for a direction.
     */
    private val interpolatorCache = HashMap<OmniSurface, Interpolator>()

    fun spatialInterpolator(surface: OmniSurface): Interpolator {
        return interpolatorCache.getOrPut(surface) {
            val spring = springFor(surface)
            SpringInterpolator(spring.settleMs(), spring)
        }
    }

    /**
     * The drawer's own spring. It is deliberately not [element]: the drawer is a full-screen
     * surface, so it lands rather than bounces, and it must be the same spring the finger-driven
     * release uses (`OmniGestureSpring.forDrawer`, stiffness 260 / damping 26), or a tap and a
     * flick would settle differently on the same surface. Settles 469 ms at 1.4% overshoot.
     */
    private val drawerSpring: OmniSpring = OmniSpring(260f, 26f)

    /**
     * Per-surface mass, as an explicit spring per surface rather than one curve for everything.
     * The drawer is heavy and lands; a folder is lighter and may settle visibly; a window is the
     * lightest thing that moves and answers fastest.
     */
    fun springFor(surface: OmniSurface): OmniSpring {
        return when (surface) {
            OmniSurface.DRAWER_OPEN, OmniSurface.DRAWER_CLOSE -> drawerSpring
            OmniSurface.FOLDER_OPEN, OmniSurface.FOLDER_CLOSE -> element
            OmniSurface.APP_CLOSE -> closeSpring
            OmniSurface.APP_OPEN, OmniSurface.HOME_REVEAL -> screen
        }
    }

    fun effectsInterpolator(): Interpolator {
        return SpringInterpolator(effectsMs, element)
    }

    /**
     * Closing geometry: stiffer and better damped than [screen], so it settles in roughly 270-300 ms
     * and lands without a visible bounce. Closing is the fastest thing the launcher does and the
     * one where a stray overshoot is most obvious, because the surface is leaving the screen.
     */
    private val closeSpring: OmniSpring =
        OmniSpring(screen.stiffness * 1.9f, screen.damping * 1.7f)

    fun closeInterpolator(): Interpolator = interpolatorCache.getOrPut(OmniSurface.APP_CLOSE) {
        SpringInterpolator(closeSpring.settleMs(), closeSpring)
    }

    /**
     * The checks from the motion principles, as code. A direction that fails these is not shipped;
     * the failure names the number so the fix is obvious.
     */
    fun violations(): List<String> {
        return buildList {
            val overshoot = screen.peak() - 1f
            if (overshoot > 0.06f) add("screen overshoot ${(overshoot * 100).toInt()}% > 6%")
            if (effectsMs > 300) add("effects clock ${effectsMs}ms > 300ms")
            val spatial = screen.settleMs()
            if (spatial < 300) add("spatial settle ${spatial}ms < 300ms")
            if (spatial > 550) add("spatial settle ${spatial}ms > 550ms")
            if (closeMs >= spatial) add("closing ${closeMs}ms is not shorter than opening ${spatial}ms")
            if (staggerMs > 20) add("stagger ${staggerMs}ms > 20ms")
        }
    }
}

object OmniDirections {
    /** A. Stock-Android correct: crisp, quiet, no depth. */
    val QUIET = OmniDirection(
        id = "quiet",
        screen = OmniSpring(280f, 26f),
        element = OmniSpring(300f, 24f),
        effectsMs = 150,
        closeMs = 250,
        blurPx = 0f,
        wallpaperZoom = 1f,
        staggerMs = 0,
        drawerStartScale = 1f,
        dim = 0.20f,
    )

    /** B. Depth: visible settle, backdrop blur, wallpaper parallax. */
    val LIQUID = OmniDirection(
        id = "liquid",
        screen = OmniSpring(200f, 20f),
        element = OmniSpring(240f, 17f),
        effectsMs = 150,
        closeMs = 300,
        blurPx = 22f,
        wallpaperZoom = 1.06f,
        staggerMs = 12,
        drawerStartScale = 1f,
        dim = 0.24f,
    )

    /** C. Kinetic: shortest, punchiest, deepest blur, row stagger. */
    val KINETIC = OmniDirection(
        id = "kinetic",
        screen = OmniSpring(300f, 24f),
        element = OmniSpring(280f, 17f),
        effectsMs = 160,
        closeMs = 240,
        blurPx = 30f,
        wallpaperZoom = 1.08f,
        staggerMs = 20,
        drawerStartScale = 0.92f,
        dim = 0.30f,
    )

    val all = listOf(QUIET, LIQUID, KINETIC)

    fun byId(id: String?): OmniDirection {
        return all.firstOrNull { it.id == id } ?: LIQUID
    }
}
