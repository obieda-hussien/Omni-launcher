#!/usr/bin/env python3
"""Validate Omni motion directions without Android dependencies.

Run from the repository root:
    python3 tools/validate_omni_motion_profiles.py

Motion is a spring, not a cubic-bezier easing curve. Material replaced easing plus duration with a
spring physics system (M3 Expressive, May 2025); a spring is what gives a transition its settle, and
the settle is what makes it read as current. A monotonic ease-out can slow down but cannot arrive.

So this guard checks the properties that make a direction safe to ship, using the same analytic
damped-oscillator solution the Kotlin runtime uses:

  * full-screen geometry overshoots by at most 6% (an app window that bounces past the screen edge
    reads as a bug, not as physics);
  * full-screen geometry settles between 300 and 550 ms (shorter is abrupt, longer is sluggish);
  * element springs may overshoot more, but never past 20%;
  * the effects clock (colour and opacity) finishes in 300 ms or less;
  * closing is shorter than opening, as AOSP does (250 ms vs 500 ms for an app launch);
  * entry stagger stays at 20 ms or less.

The reported numbers are analytic curve properties, not device frame-time measurements.
"""

from __future__ import annotations

import argparse
import math
import re
import sys
from pathlib import Path
from typing import Dict, List, Tuple

DIRECTION_RE = re.compile(r"val\s+([A-Z_]+)\s*=\s*OmniDirection\((.*?)\n\s{4}\)", re.S)
SPRING_RE = re.compile(r"OmniSpring\(\s*([0-9.]+)f?\s*,\s*([0-9.]+)f?\s*(?:,\s*([0-9.]+)f?\s*)?\)")
ID_RE = re.compile(r'id\s*=\s*"([a-z]+)"')
INT_RE = r"\b{}\s*=\s*([0-9]+)"
FLOAT_RE = r"\b{}\s*=\s*([0-9.]+)f?"

SCREEN_MAX_OVERSHOOT = 0.06
ELEMENT_MAX_OVERSHOOT = 0.20
SPATIAL_MIN_MS = 300
SPATIAL_MAX_MS = 550
EFFECTS_MAX_MS = 300
STAGGER_MAX_MS = 20
SETTLE_FRACTION = 0.995


def spring_value(t_seconds: float, stiffness: float, damping: float, mass: float = 1.0) -> float:
    """Analytic damped harmonic oscillator, 0 -> 1. Mirrors OmniSpring.valueAt in Kotlin."""
    if t_seconds <= 0:
        return 0.0
    w0 = math.sqrt(stiffness / mass)
    zeta = damping / (2.0 * math.sqrt(stiffness * mass))
    if zeta < 1.0:
        wd = w0 * math.sqrt(1.0 - zeta * zeta)
        return 1.0 - math.exp(-zeta * w0 * t_seconds) * (
            math.cos(wd * t_seconds) + (zeta * w0 / wd) * math.sin(wd * t_seconds)
        )
    return 1.0 - math.exp(-w0 * t_seconds) * (1.0 + w0 * t_seconds)


def settle_ms(stiffness: float, damping: float, fraction: float = SETTLE_FRACTION) -> int:
    """Last time the motion is outside the settle band. Scanned: a spring crosses its target."""
    last = 0
    for ms in range(0, 2501):
        if abs(1.0 - spring_value(ms / 1000.0, stiffness, damping)) > 1.0 - fraction:
            last = ms
    return last + 10


def peak(stiffness: float, damping: float) -> float:
    return max(spring_value(ms / 1000.0, stiffness, damping) for ms in range(0, 2000, 2))


def parse_directions(source: str) -> Dict[str, dict]:
    directions: Dict[str, dict] = {}
    for name, body in DIRECTION_RE.findall(source):
        spring_match = SPRING_RE.search(body)
        screen = SPRING_RE.search(body)
        element = None
        # screen= and element= are separate fields; take them positionally
        springs = SPRING_RE.findall(body)
        if len(springs) < 2:
            raise ValueError("{}: expected a screen and an element spring".format(name))
        screen = (float(springs[0][0]), float(springs[0][1]))
        element = (float(springs[1][0]), float(springs[1][1]))
        ident = ID_RE.search(body)
        if not ident:
            raise ValueError("{}: missing id".format(name))
        fields = {}
        for field, pattern in (
            ("effectsMs", INT_RE),
            ("closeMs", INT_RE),
            ("staggerMs", INT_RE),
            ("blurPx", FLOAT_RE),
            ("wallpaperZoom", FLOAT_RE),
        ):
            match = re.search(pattern.format(field), body)
            if not match:
                raise ValueError("{}: missing {}".format(name, field))
            fields[field] = float(match.group(1)) if pattern is FLOAT_RE else int(match.group(1))
        directions[ident.group(1)] = {
            "kotlin": name,
            "screen": screen,
            "element": element,
            **fields,
        }
    return directions


def check_direction(ident: str, d: dict) -> Tuple[List[str], List[str]]:
    failures: List[str] = []
    lines: List[str] = []

    s_k, s_c = d["screen"]
    e_k, e_c = d["element"]
    s_settle = settle_ms(s_k, s_c)
    e_settle = settle_ms(e_k, e_c)
    s_over = peak(s_k, s_c) - 1.0
    e_over = peak(e_k, e_c) - 1.0

    lines.append(
        "{:<9} screen k={:<5.0f} c={:<4.0f} settle={:>4}ms overshoot={:>5.1f}%   "
        "element k={:<5.0f} c={:<4.0f} settle={:>4}ms overshoot={:>5.1f}%   "
        "effects={:>3}ms close={:>3}ms stagger={:>2}ms".format(
            ident, s_k, s_c, s_settle, s_over * 100,
            e_k, e_c, e_settle, e_over * 100,
            d["effectsMs"], d["closeMs"], d["staggerMs"],
        )
    )

    if s_over > SCREEN_MAX_OVERSHOOT:
        failures.append("{}: screen overshoot {:.1f}% exceeds {:.0f}%".format(
            ident, s_over * 100, SCREEN_MAX_OVERSHOOT * 100))
    if not SPATIAL_MIN_MS <= s_settle <= SPATIAL_MAX_MS:
        failures.append("{}: screen settle {}ms outside {}..{}ms".format(
            ident, s_settle, SPATIAL_MIN_MS, SPATIAL_MAX_MS))
    if e_over > ELEMENT_MAX_OVERSHOOT:
        failures.append("{}: element overshoot {:.1f}% exceeds {:.0f}%".format(
            ident, e_over * 100, ELEMENT_MAX_OVERSHOOT * 100))
    if d["effectsMs"] > EFFECTS_MAX_MS:
        failures.append("{}: effects clock {}ms exceeds {}ms".format(
            ident, d["effectsMs"], EFFECTS_MAX_MS))
    if d["closeMs"] >= s_settle:
        failures.append("{}: closing {}ms is not shorter than opening {}ms".format(
            ident, d["closeMs"], s_settle))
    if d["staggerMs"] > STAGGER_MAX_MS:
        failures.append("{}: stagger {}ms exceeds {}ms".format(
            ident, d["staggerMs"], STAGGER_MAX_MS))
    if d["wallpaperZoom"] < 1.0:
        failures.append("{}: wallpaper zoom {} is below 1.0".format(ident, d["wallpaperZoom"]))
    return failures, lines


def check_wiring(profile_source: str) -> List[str]:
    failures = []
    for member in ("fun getHomeRevealInterpolator", "fun getAppDrawerSettleInterpolator",
                   "fun getFolderCloseInterpolator", "fun durationFor", "fun effectsDurationMs"):
        if member not in profile_source:
            failures.append("OmniMotionProfile is missing {}".format(member.split()[-1]))
    return failures



GESTURE_CONST_RE = r"private const val {}\s*=\s*(-?[0-9.]+)f?"


def _gesture_value_at(t_ms, stiffness, damping, mass, v0):
    """The Kotlin OmniGestureSpring.valueAt, term for term, for the underdamped case."""
    if t_ms <= 0:
        return 0.0
    t = t_ms / 1000.0
    w0 = math.sqrt(stiffness / mass)
    zeta = damping / (2.0 * math.sqrt(stiffness * mass))
    if zeta < 1.0:
        wd = w0 * math.sqrt(1.0 - zeta * zeta)
        decay = math.exp(-zeta * w0 * t)
        return 1.0 - decay * (
            math.cos(wd * t) - ((v0 - zeta * w0) / wd) * math.sin(wd * t)
        )
    if abs(zeta - 1.0) < 1e-4:
        return 1.0 + (-1.0 + (v0 - w0) * t) * math.exp(-w0 * t)
    s = w0 * math.sqrt(zeta * zeta - 1.0)
    r1 = -zeta * w0 + s
    r2 = -zeta * w0 - s
    c1 = (v0 + r2) / (r1 - r2)
    c2 = -1.0 - c1
    return 1.0 + c1 * math.exp(r1 * t) + c2 * math.exp(r2 * t)


def check_gesture_spring(spring_file: Path) -> List[str]:
    """Re-solve OmniGestureSpring's constants and fail if the motion it produces is wrong.

    This exists because the first version of that file had a sign error in the underdamped term:
    a drawer released at rest overshot 17.8% instead of 1.4%, and the overshoot cap then damped
    every release to almost no velocity, which silently removed the feature. Reading the code did
    not catch it; solving the equations did.
    """
    if not spring_file.is_file():
        return ["gesture spring file not found: {}".format(spring_file)]
    source = spring_file.read_text(encoding="utf-8")

    def const(name: str) -> float:
        match = re.search(GESTURE_CONST_RE.format(name), source)
        if not match:
            raise ValueError("OmniGestureSpring is missing {}".format(name))
        return float(match.group(1))

    failures: List[str] = []
    tolerance = const("TOLERANCE")
    frame_pad = const("FRAME_PAD_MS")
    max_scan = const("MAX_SCAN_MS")
    max_settle = const("MAX_SETTLE_MS")
    max_velocity = const("MAX_START_VELOCITY")

    def settle(stiffness, damping, mass, v0) -> int:
        last = 0
        t = 0
        while t <= max_scan:
            if abs(1.0 - _gesture_value_at(t, stiffness, damping, mass, v0)) > tolerance:
                last = t
            t += 1
        return last + int(frame_pad)

    def peak(stiffness, damping, mass, v0) -> float:
        highest = 1.0
        t = 0.0
        while t <= max_scan:
            highest = max(highest, _gesture_value_at(t, stiffness, damping, mass, v0))
            t += 1
        return highest

    for surface in ("DRAWER", "FOLDER"):
        stiffness = const(surface + "_STIFFNESS")
        damping = const(surface + "_DAMPING")
        overshoot_cap = const(surface + "_OVERSHOOT")
        mass_match = re.search(
            r"for{}\b.*?build\(.*?,\s*([0-9.]+)f,\s*\n?\s*[A-Z_]+OVERSHOOT".format(
                surface.capitalize()), source, re.S)
        mass = float(mass_match.group(1)) if mass_match else 1.0
        previous = None
        for v0 in (0.0, 0.5, 1.0, 2.0, 3.0, max_velocity):
            measured = peak(stiffness, damping, mass, v0) - 1.0
            if measured > overshoot_cap + 1e-6:
                failures.append(
                    "{} spring overshoots {:.2f}% at v0={:.2f}, cap is {:.2f}%".format(
                        surface, measured * 100, v0, overshoot_cap * 100))
            settled = settle(stiffness, damping, mass, v0)
            if settled > max_settle:
                failures.append(
                    "{} spring settles in {}ms at v0={:.2f}, ceiling is {}ms".format(
                        surface, settled, v0, int(max_settle)))
            if previous is not None and settled > previous + 2:
                failures.append(
                    "{} spring settles slower ({}ms) when released faster (v0={:.2f}); "
                    "velocity is not reaching the motion".format(surface, settled, v0))
            previous = settled
        print("  {} spring: settle {:.0f}..{:.0f}ms, overshoot {:.2f}% (cap {:.2f}%)".format(
            surface.lower(), settle(stiffness, damping, mass, max_velocity),
            settle(stiffness, damping, mass, 0.0),
            (peak(stiffness, damping, mass, max_velocity) - 1.0) * 100, overshoot_cap * 100))

    if "startVelocity - zeta * w0" not in source:
        failures.append(
            "OmniGestureSpring's underdamped term must be (v0 - zeta*w0)/wd; "
            "the opposite sign overshoots by 17.8% from rest and kills the velocity handoff")
    return failures


def check_drawer_spring_matches_gesture(direction_file: Path, spring_file: Path) -> List[str]:
    """A tap and a flick must settle on the same spring, or the drawer behaves two ways."""
    if not direction_file.is_file() or not spring_file.is_file():
        return []
    direction_source = direction_file.read_text(encoding="utf-8")
    gesture_source = spring_file.read_text(encoding="utf-8")
    tap = re.search(r"drawerSpring:\s*OmniSpring\s*=\s*OmniSpring\(\s*([0-9.]+)f?\s*,\s*([0-9.]+)f?\s*\)",
                    direction_source)
    gesture_k = re.search(r"DRAWER_STIFFNESS\s*=\s*([0-9.]+)f?", gesture_source)
    gesture_c = re.search(r"DRAWER_DAMPING\s*=\s*([0-9.]+)f?", gesture_source)
    if not (tap and gesture_k and gesture_c):
        return ["could not read both drawer springs (tap: {}, gesture: {}/{})".format(
            bool(tap), bool(gesture_k), bool(gesture_c))]
    failures = []
    if float(tap.group(1)) != float(gesture_k.group(1)):
        failures.append("drawer tap stiffness {} does not match the gesture spring {}".format(
            tap.group(1), gesture_k.group(1)))
    if float(tap.group(2)) != float(gesture_c.group(1)):
        failures.append("drawer tap damping {} does not match the gesture spring {}".format(
            tap.group(2), gesture_c.group(1)))
    return failures


def main() -> int:
    repo_root = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "direction_file",
        nargs="?",
        type=Path,
        default=repo_root / "lawnchair/src/app/lawnchair/animation/OmniDirection.kt",
        help="path to OmniDirection.kt (default: repository source path)",
    )
    parser.add_argument(
        "--spring-file",
        type=Path,
        default=repo_root / "lawnchair/src/app/lawnchair/animation/OmniGestureSpring.kt",
        help="path to OmniGestureSpring.kt for the velocity spring check",
    )
    parser.add_argument(
        "--profile-file",
        type=Path,
        default=repo_root / "lawnchair/src/app/lawnchair/animation/OmniMotionProfile.kt",
        help="path to OmniMotionProfile.kt for the wiring check",
    )
    args = parser.parse_args()

    if not args.direction_file.is_file():
        print("ERROR: direction file not found: {}".format(args.direction_file), file=sys.stderr)
        return 2

    source = args.direction_file.read_text(encoding="utf-8")
    try:
        directions = parse_directions(source)
    except ValueError as error:
        print("ERROR: {}".format(error), file=sys.stderr)
        return 2

    if not directions:
        print("ERROR: no OmniDirection definitions found", file=sys.stderr)
        return 2

    print("Omni motion direction validation (analytic springs; not device frame measurements)")
    failures: List[str] = []
    for ident in sorted(directions):
        direction_failures, lines = check_direction(ident, directions[ident])
        failures.extend(direction_failures)
        for line in lines:
            print(line)

    print("\nLimits: screen overshoot <= {:.0f}%, screen settle {}..{}ms, element overshoot <= {:.0f}%, "
          "effects <= {}ms, closing < opening, stagger <= {}ms".format(
              SCREEN_MAX_OVERSHOOT * 100, SPATIAL_MIN_MS, SPATIAL_MAX_MS,
              ELEMENT_MAX_OVERSHOOT * 100, EFFECTS_MAX_MS, STAGGER_MAX_MS))

    if args.profile_file.is_file():
        failures.extend(check_wiring(args.profile_file.read_text(encoding="utf-8")))
    else:
        print("WARNING: profile file not found, skipping the wiring check", file=sys.stderr)

    failures.extend(check_drawer_spring_matches_gesture(args.direction_file, args.spring_file))

    try:
        failures.extend(check_gesture_spring(args.spring_file))
    except ValueError as error:
        failures.append(str(error))

    if failures:
        print("\nFAIL: {} issue(s)".format(len(failures)), file=sys.stderr)
        for failure in failures:
            print(" - " + failure, file=sys.stderr)
        return 1
    print("\nPASS: every direction settles inside its budget with a bounded overshoot.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
