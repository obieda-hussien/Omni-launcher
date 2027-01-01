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

import android.graphics.Path
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator

/**
 * Runtime animation profiles for Omni Launcher-owned transitions.
 *
 * The profile is cached in memory so animation frames never read preferences or allocate
 * interpolators.
 *
 * Motion is a spring, not an easing curve. Material replaced easing plus duration with a spring
 * physics system in the M3 Expressive update, and a spring is the only way to get the settle that
 * makes a transition read as current: a monotonic ease-out can slow down, but it cannot arrive.
 * Each direction in [OmniDirections] therefore carries a spring per surface and the profile
 * exposes it through the same [Interpolator] the call sites already use, so no call site had to
 * change shape.
 *
 * Durations stay where AOSP puts them for now (the call sites still set their own), and the spring
 * is evaluated on that clock: [SpringInterpolator] maps the animator's 0..1 progress onto the
 * spring, so a 500 ms app launch and a 250 ms close both read correctly with the same spring.
 */
object OmniMotionProfile {
    const val STYLE_FUSION = "fusion"
    const val STYLE_PIXEL = "pixel"
    const val STYLE_IOS = "ios"
    const val STYLE_SAMSUNG = "samsung"

    /** Direction ids double as style names, so a stored style keeps working across the change. */
    private val STYLE_TO_DIRECTION = mapOf(
        STYLE_FUSION to OmniDirections.LIQUID.id,
        STYLE_PIXEL to OmniDirections.QUIET.id,
        STYLE_IOS to OmniDirections.LIQUID.id,
        STYLE_SAMSUNG to OmniDirections.KINETIC.id,
    )

    @Volatile
    private var activeStyle = STYLE_FUSION

    @Volatile
    private var activeDirection = OmniDirections.LIQUID

    // The exact curves 15-dev's folder ran: cubic 0.32, 0.72, 0, 1 for the reveal and
    // 0.40, 0, 1, 1 for the close.
    private val legacyHomeReveal = PathInterpolator(0.32f, 0.72f, 0.0f, 1.0f)
    private val legacyFolderClose = PathInterpolator(0.40f, 0.0f, 1.0f, 1.0f)

    // Curve retained for the surface the direction does not own yet, so nothing regresses there.
    private val legacyRadial = PathInterpolator(
        Path().apply {
            moveTo(0f, 0f)
            cubicTo(0.045f, 0.0356f, 0.0975f, 0.2055f, 0.15f, 0.3952f)
            cubicTo(0.235f, 0.6855f, 0.235f, 1f, 1f, 1f)
        },
    )

    @JvmStatic
    fun setStyle(style: String?) {
        activeStyle = when (style) {
            STYLE_PIXEL -> STYLE_PIXEL
            STYLE_IOS -> STYLE_IOS
            STYLE_SAMSUNG -> STYLE_SAMSUNG
            else -> STYLE_FUSION
        }
        activeDirection = OmniDirections.byId(STYLE_TO_DIRECTION[activeStyle])
    }

    @JvmStatic
    fun getStyle(): String {
        return activeStyle
    }

    @JvmStatic
    fun getDirection(): OmniDirection {
        return activeDirection
    }

    /**
     * Home reveal geometry. AOSP runs this at CONTENT_SCALE_DURATION (350 ms); the spring is
     * evaluated on that clock so the settle lands where the constant says it should.
     */
    @JvmStatic
    fun getHomeRevealInterpolator(): Interpolator {
        return activeDirection.spatialInterpolator(OmniSurface.HOME_REVEAL)
    }

    /**
     * App-window launches, run at APP_LAUNCH_DURATION (500 ms) on the way in and
     * CLOSING_TRANSITION_DURATION_MS (250 ms) on the way out. Kept separate from the workspace
     * reveal so each surface can settle differently without adding work to the frame loop.
     */
    @JvmStatic
    fun getAppLaunchInterpolator(): Interpolator {
        return activeDirection.spatialInterpolator(OmniSurface.APP_OPEN)
    }

    @JvmStatic
    fun getAppCloseInterpolator(): Interpolator {
        return activeDirection.spatialInterpolator(OmniSurface.APP_CLOSE)
    }

    /** The app drawer settling after a gesture, not while the finger is down (that stays linear). */
    @JvmStatic
    fun getAppDrawerSettleInterpolator(): Interpolator {
        return activeDirection.spatialInterpolator(OmniSurface.DRAWER_OPEN)
    }

    @JvmStatic
    fun getDrawerCloseInterpolator(): Interpolator {
        return activeDirection.spatialInterpolator(OmniSurface.DRAWER_CLOSE)
    }

    /** Closing motion is tuned independently from opening motion, and is always shorter. */
    @JvmStatic
    fun getFolderCloseInterpolator(): Interpolator {
        return activeDirection.spatialInterpolator(OmniSurface.FOLDER_CLOSE)
    }

    @JvmStatic
    fun getFolderOpenInterpolator(): Interpolator {
        return activeDirection.spatialInterpolator(OmniSurface.FOLDER_OPEN)
    }

    /** Colour and opacity ride the effects clock, which always finishes before geometry. */
    @JvmStatic
    fun getEffectsInterpolator(): Interpolator {
        return activeDirection.effectsInterpolator()
    }

    /** The duration this direction wants for a surface, so a call site can stop guessing. */
    @JvmStatic
    fun durationFor(surface: OmniSurface): Int {
        return activeDirection.spatialMs(surface)
    }

    /** Milliseconds the effects clock should take: 150-300 ms, never longer than geometry. */
    @JvmStatic
    fun effectsDurationMs(): Int {
        return activeDirection.effectsMs
    }

    /**
     * Give each profile a subtle duration character while keeping Fusion's existing timing.
     * Clamp short transitions to avoid making label/fade animations effectively disappear.
     */
    @JvmStatic
    fun scaleFolderDuration(baseDurationMs: Int): Int {
        val factor = when (activeStyle) {
            STYLE_PIXEL -> 0.96f
            STYLE_IOS -> 0.92f
            STYLE_SAMSUNG -> 1.04f
            else -> 1.0f
        }
        return (baseDurationMs * factor).toInt().coerceAtLeast(120)
    }

    /**
     * The curves the folder ran before the spring profile, kept for one reason: the folder is the
     * one surface whose transition is being bisected against the base fork, and it must be able to
     * run the old curve while the rest of the launcher runs the new one. Nothing else calls these.
     */
    @JvmStatic
    fun getLegacyHomeRevealInterpolator(): Interpolator {
        return legacyHomeReveal
    }

    @JvmStatic
    fun getLegacyFolderCloseInterpolator(): Interpolator {
        return legacyFolderClose
    }

    /** Radial reveal is not spring-owned yet; keep the legacy curve so nothing regresses here. */
    @JvmStatic
    fun getRadialScaleInterpolator(): Interpolator {
        return legacyRadial
    }
}
