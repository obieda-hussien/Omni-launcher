# What makes a launcher transition read as *current* (2026)

Sourced, checkable rules for the Omni Launcher motion work. Every rule below has a number and a
test, so a spec can be checked against it instead of argued about.

## The four things

**1. Spring, not easing.** Material replaced its easing+duration system with springs in the M3
Expressive motion update (May 2025): "The physics system is replacing the previous system based on
easing and duration" (m3.material.io/styles/motion/overview). Apple states springs are the default
for launching an app from its icon on iOS. M3 publishes curve equivalents that show the shape:
`standard fast spatial 0.27, 1.06, 0.18, 1.00` and `expressive fast spatial 0.42, 1.67, 0.21, 0.90`
— note the second control value is **above 1**: the motion passes its target and settles back.
A monotonic ease-out (which is what Omni's current `0.24, 0.12, 0.18, 1.00` is) cannot do that, and
that is the single biggest reason it reads as older than it is.
*Check:* every transition is expressible as stiffness/damping/initial velocity; it accepts a new
target mid-flight without restarting; full-screen geometry overshoots by at most ~6%, small
elements may overshoot more.

**2. Spatial and effects are separate clocks.** M3 splits geometry from colour/opacity:
spatial 350 / 500 / 650 ms, effects 150 / 200 / 300 ms (m3.material.io/styles/motion/overview/specs).
The feel of speed comes from the effects clock finishing early while geometry is still settling.
Omni currently runs one curve at one duration for everything.
*Check:* nothing that only changes alpha or colour takes longer than 300 ms; full-screen geometry
lands between 300 and 550 ms; content appears when geometry is ~35% through, not at the end.

**3. Continuity: the icon becomes the window.** Apple's iOS 18 zoom transition "morphs" the tapped
cell into the incoming view, and it is continuously interactive — you can grab and drag it during
the transition (WWDC24, "Enhance your UI animations and transitions"). AOSP does the same thing in
`FloatingIconView` + a window clip. The point is that one object travels; a second surface never
appears where the icon was.
*Check:* at t=0 the window rect equals the icon rect and its radius equals the icon mask radius;
no frame shows two separate surfaces in the icon's place.

**4. Depth, not just dimming.** The layers behind a surface have to move *less* and soften, so the
stack reads as depth: wallpaper parallax (1.00 → ~1.04–1.06), a real backdrop blur ramp on the layer
being left (iOS 26 liquid glass, HyperOS 2), and a shadow that tightens as the surface lifts.
*Check:* the leaving layer reaches its blur radius before the incoming surface finishes; wallpaper
moves a fraction of the foreground's distance; the shadow's radius shrinks as its offset grows.

## What current motion deliberately does NOT do
- No icon bounce, no elastic full-screen surfaces.
- No long staggers: modern entry stagger is 10–20 ms, and exits are grouped, not staggered.
- No colour flash: the surface's tint interpolates from the icon's colour, so there is no white pop.
- No 500 ms alpha ramps; a fade longer than 300 ms reads as lag, not as smoothness.
- Nothing animates that the user did not act on (no ambient pulsing, no auto-scrolling).

## Reference numbers already inside this repo (AOSP `QuickstepTransitionManager`)
`APP_LAUNCH_DURATION 500`, `RECENTS_LAUNCH_DURATION 336`, `CLOSING_TRANSITION_DURATION_MS 250`,
`CONTENT_ALPHA_DURATION 217`, `CONTENT_SCALE_DURATION 350`, `STATUS_BAR_TRANSITION_DURATION 120`.
Omni's own `OmniMotionProfile` app-launch curve is `0.24, 0.12, 0.18, 1.00` — monotonic, no
overshoot, and the spec that shipped in the last strip ran everything at 520 ms.

## The three directions offered
- **A. Quiet precision** — M3 expressive geometry (350 ms, y1 1.06), effects 150 ms, no blur, no
  wallpaper move, no stagger. Closest to current stock Android, least risk, reads as "fast".
- **B. Liquid depth** — spring with visible settle (350 ms, y1 1.67 on geometry), effects 150 ms,
  backdrop blur 0→18 px, wallpaper zoom 1.06, shadow tightening. iOS 26 / HyperOS 2 lineage.
- **C. Kinetic** — punchier and shorter (280 ms geometry, y1 1.35), 20 ms entry stagger, surface
  starts at 0.9 scale, blur 24 px, drawer rises 28 px. Nothing OS / Niagara energy; the most
  "designed", the most work per frame if it is ever built carelessly.

All three keep the frame-budget rule: one animator per transition, no allocation per frame, blur
done as a cached backdrop layer, not per-frame.
