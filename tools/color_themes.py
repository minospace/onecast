#!/usr/bin/env python3
"""Generates the app's colour themes (Settings → "Colour theme").

    python3 tools/color_themes.py            # writes the resource files
    python3 tools/color_themes.py --check    # contrast report only

Each theme is one (hue, chroma) in HCT, Material 3's colour space. From it come
  - the One UI accent: a fill for switches and buttons, and a text colour, in the tones the
    hand-picked blue uses (so white on the fill, and the text on every surface, keep 4.5:1);
  - the full set of Material 3 colour roles, for the Material 3 theme.
To add a colour, add it to THEMES, run this, then add it to ui/ColorTheme.kt.
"""
import math
import os
import sys

# name: (hue, chroma). Blue's One UI accent is the design system's own (app_primary), so only its
# Material 3 roles are generated.
THEMES = {
    "blue": (268, 76),
    "indigo": (285, 72),
    "purple": (312, 70),
    "pink": (358, 76),
    "red": (25, 88),
    "orange": (48, 88),
    "green": (145, 60),
    "teal": (195, 44),
}
HAND_PICKED_ACCENT = {"blue"}

# ── HCT (CAM16 hue and chroma, L* tone), default sRGB viewing conditions ─────────────────────────

XYZ = ((0.41233895, 0.35762064, 0.18051042), (0.2126, 0.7152, 0.0722), (0.01932141, 0.11916382, 0.95034478))
CAT = ((0.401288, 0.650173, -0.051461), (-0.250268, 1.204414, 0.045854), (-0.002079, 0.048952, 0.953127))
WHITE = (95.047, 100.0, 108.883)


def mul(m, v):
    return tuple(sum(a * b for a, b in zip(row, v)) for row in m)


def y_from_tone(tone):
    f = (tone + 16) / 116
    return 100 * (f ** 3 if f ** 3 > 216 / 24389 else (116 * f - 16) / (24389 / 27))


def tone_from_y(y):
    y /= 100
    f = y ** (1 / 3) if y > 216 / 24389 else (24389 / 27 * y + 16) / 116
    return 116 * f - 16


LA = 200 / math.pi * y_from_tone(50) / 100
_k = 1 / (5 * LA + 1)
FL = 0.2 * _k ** 4 * 5 * LA + 0.1 * (1 - _k ** 4) ** 2 * (5 * LA) ** (1 / 3)
N = y_from_tone(50) / 100
Z = 1.48 + math.sqrt(N)
NBB = 0.725 / N ** 0.2
C_, NC = 0.69, 1.0
_rgb_w = mul(CAT, WHITE)
_d = min(1, max(0, 1 - 1 / 3.6 * math.exp((-LA - 42) / 92)))
D = tuple(_d * 100 / w + 1 - _d for w in _rgb_w)


def adapt(c):
    f = (FL * abs(c) / 100) ** 0.42
    return math.copysign(400 * f / (f + 27.13), c)


_aw = [adapt(d * w) for d, w in zip(D, _rgb_w)]
AW = (2 * _aw[0] + _aw[1] + 0.05 * _aw[2]) * NBB


def linear(c):
    c /= 255
    return 100 * (c / 12.92 if c <= 0.040449936 else ((c + 0.055) / 1.055) ** 2.4)


def encode(c):
    c /= 100
    return 255 * (12.92 * c if c <= 0.0031308 else 1.055 * c ** (1 / 2.4) - 0.055)


def hct(rgb):
    xyz = mul(XYZ, [linear(c) for c in rgb])
    r, g, b = (adapt(d * c) for d, c in zip(D, mul(CAT, xyz)))
    a = (11 * r - 12 * g + b) / 11
    bb = (r + g - 2 * b) / 9
    u = (20 * r + 20 * g + 21 * b) / 20
    hue = math.degrees(math.atan2(bb, a)) % 360
    j = 100 * ((40 * r + 20 * g + b) / 20 * NBB / AW) ** (C_ * Z)
    hp = hue + 360 if hue < 20.14 else hue
    et = 0.25 * (math.cos(math.radians(hp) + 2) + 3.8)
    t = 50000 / 13 * et * NC * NBB * math.hypot(a, bb) / (u + 0.305)
    chroma = t ** 0.9 * (1.64 - 0.29 ** N) ** 0.73 * math.sqrt(j / 100)
    return hue, chroma, tone_from_y(xyz[1])


def cam_to_xyz(hue, chroma, j):
    if j <= 0:
        return 0, 0, 0
    t = (chroma / math.sqrt(j / 100) / (1.64 - 0.29 ** N) ** 0.73) ** (1 / 0.9)
    h = math.radians(hue)
    et = 0.25 * (math.cos(h + 2) + 3.8)
    p2 = AW * (j / 100) ** (1 / C_ / Z) / NBB
    p1 = et * 50000 / 13 * NC * NBB
    g = 23 * (p2 + 0.305) * t / (23 * p1 + 11 * t * math.cos(h) + 108 * t * math.sin(h))
    a, b = g * math.cos(h), g * math.sin(h)
    adapted = ((460 * p2 + 451 * a + 288 * b) / 1403, (460 * p2 - 891 * a - 261 * b) / 1403,
               (460 * p2 - 220 * a - 6300 * b) / 1403)
    out = []
    for c, d in zip(adapted, D):
        base = max(0, 27.13 * abs(c) / (400 - abs(c)))
        out.append(math.copysign(100 / FL * base ** (1 / 0.42), c) / d)
    return mul(invert(CAT), out)


def invert(m):
    (a, b, c), (d, e, f), (g, h, i) = m
    det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
    return (((e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det),
            ((f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det),
            ((d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det))


def at(hue, chroma, tone):
    """The sRGB colour at this hue and tone, with as much of [chroma] as the gamut allows."""
    if tone >= 99.99:
        return 255, 255, 255
    target = y_from_tone(tone)
    lo_c, hi_c, best = 0.0, chroma, None
    for step in range(26):
        c = chroma if step == 0 else (lo_c + hi_c) / 2
        lo, hi = 0.0, 100.0
        for _ in range(40):
            j = (lo + hi) / 2
            if cam_to_xyz(hue, c, j)[1] < target:
                lo = j
            else:
                hi = j
        rgb = [encode(max(v, 0)) if v > -0.02 else -9 for v in mul(invert(XYZ), cam_to_xyz(hue, c, (lo + hi) / 2))]
        if all(-0.5 <= v <= 255.5 for v in rgb):
            best, lo_c = tuple(min(255, max(0, round(v))) for v in rgb), c
            if step == 0:
                break
        else:
            hi_c = c
    return best or (round(encode(target)),) * 3


# ── Schemes ──────────────────────────────────────────────────────────────────────────────────────

# role: (palette, light tone, dark tone). Material 3's standard tones; the palettes follow M3's
# original scheme, which keeps the seed's own chroma for primary: a theme called Red should be red.
ROLES = {
    "surface": ("n", 98, 6),
    "surface_container_low": ("n", 96, 10),
    "surface_container": ("n", 94, 12),
    "surface_container_high": ("n", 92, 17),
    "surface_container_highest": ("n", 90, 22),
    "outline": ("nv", 50, 60),
    "outline_variant": ("nv", 80, 30),
    "on_surface": ("n", 10, 90),
    "on_surface_variant": ("nv", 30, 80),
    "primary": ("p", 40, 80),
    "on_primary": ("p", 100, 20),
    "primary_container": ("p", 90, 30),
    "on_primary_container": ("p", 10, 90),
    "secondary_container": ("s", 90, 30),
    "on_secondary_container": ("s", 10, 90),
    "inverse_surface": ("n", 20, 90),
    "inverse_on_surface": ("n", 95, 20),
    "inverse_primary": ("p", 80, 40),
    "tertiary_fixed_dim": ("t", 80, 80),
    "on_tertiary_fixed": ("t", 10, 10),
}
ACCENT_FILL = (48, 48)
ACCENT_TEXT = (43, 72)


def scheme(hue, chroma, night):
    palettes = {"p": (hue, max(48, chroma)), "s": (hue, 16), "t": ((hue + 60) % 360, 24), "n": (hue, 6), "nv": (hue, 8)}
    return {role: at(*palettes[p], dark if night else light) for role, (p, light, dark) in ROLES.items()}


def accent(hue, chroma, night):
    return at(hue, chroma, ACCENT_FILL[night]), at(hue, chroma, ACCENT_TEXT[night])


def hexed(rgb):
    return "#FF%02X%02X%02X" % rgb


def camel(role):
    return "m3" + "".join(part.capitalize() for part in role.split("_"))


HEADER = """<?xml version="1.0" encoding="utf-8"?>
<!-- Generated by tools/color_themes.py: edit the colours there, not here. -->
<resources>
"""


def colors_xml(night):
    out = [HEADER]
    for name, seed in THEMES.items():
        if name not in HAND_PICKED_ACCENT:
            fill, text = accent(*seed, night)
            out.append(f'    <color name="theme_{name}">{hexed(fill)}</color>\n')
            out.append(f'    <color name="theme_{name}_text">{hexed(text)}</color>\n')
        for role, rgb in scheme(*seed, night).items():
            out.append(f'    <color name="theme_{name}_m3_{role}">{hexed(rgb)}</color>\n')
        out.append("\n")
    out[-1] = "</resources>\n"
    return "".join(out)


def themes_xml():
    out = [HEADER, """    <!-- One pair of overlays per colour, layered on by ui/ExpressiveTheme: the One UI accent, and the
         Material 3 roles for when the Material 3 theme is on. -->
"""]
    for name in THEMES:
        title = name.capitalize()
        if name not in HAND_PICKED_ACCENT:
            out.append(f'    <style name="ThemeOverlay.Onecast.Color.{title}" parent="">\n'
                       f'        <item name="appAccent">@color/theme_{name}</item>\n'
                       f'        <item name="appPrimaryText">@color/theme_{name}_text</item>\n    </style>\n\n')
        out.append(f'    <style name="ThemeOverlay.Onecast.Material3.Color.{title}" parent="">\n')
        out += [f'        <item name="{camel(role)}">@color/theme_{name}_m3_{role}</item>\n' for role in ROLES]
        out.append(f'        <item name="m3StateLayer">@color/theme_{name}_m3_state_layer</item>\n'
                   f'        <item name="android:textColorPrimary">@color/theme_{name}_m3_text_primary</item>\n'
                   f'        <item name="android:textColorSecondary">@color/theme_{name}_m3_text_secondary</item>\n')
        out.append("    </style>\n\n")
    out[-1] = "    </style>\n</resources>\n"
    return "".join(out)


def state_lists():
    """The colours with states or an opacity, one file each. They name the theme's own colours and not
    ?attr/m3*: SESL's preferences load text colours without a theme, where an attribute is magenta."""
    disabled = '    <item android:alpha="0.38" android:color="@color/{0}" android:state_enabled="false" />\n'
    plain = '    <item android:color="@color/{0}" />\n'
    kinds = {"text_primary": ("on_surface", disabled + plain), "text_secondary": ("on_surface_variant", disabled + plain),
             "state_layer": ("on_surface", '    <item android:alpha="0.12" android:color="@color/{0}" />\n')}
    opening = HEADER.replace("<resources>", '<selector xmlns:android="http://schemas.android.com/apk/res/android">')
    return [(f"color/theme_{name}_m3_{kind}.xml", opening + items.format(f"theme_{name}_m3_{role}") + "</selector>\n")
            for name in THEMES for kind, (role, items) in kinds.items()]


# ── Checks ───────────────────────────────────────────────────────────────────────────────────────

def contrast(a, b):
    ya, yb = (mul(XYZ, [linear(c) for c in x])[1] / 100 for x in (a, b))
    return (max(ya, yb) + 0.05) / (min(ya, yb) + 0.05)


def parse(h):
    return tuple(int(h[i:i + 2], 16) for i in (1, 3, 5))


def check():
    surfaces = (("#FFFFFF", "#F2F2F2", "#E9E9EB"), ("#000000", "#171717", "#242424", "#2B2B2B"))
    ok = True
    for name, seed in THEMES.items():
        for night in (0, 1):
            tests = []
            if name not in HAND_PICKED_ACCENT:
                fill, text = accent(*seed, night)
                tests.append(("white on fill", contrast((255, 255, 255), fill), 4.5))
                tests.append(("fill on surfaces", min(contrast(fill, parse(s)) for s in surfaces[night][:3]), 3))
                tests.append(("text on surfaces", min(contrast(text, parse(s)) for s in surfaces[night]), 4.5))
            m = scheme(*seed, night)
            for fg, bg in (("primary", "surface_container_high"), ("on_primary", "primary"),
                           ("on_primary_container", "primary_container"),
                           ("on_secondary_container", "secondary_container"),
                           ("on_surface_variant", "surface_container_highest"),
                           ("inverse_primary", "inverse_surface"), ("on_tertiary_fixed", "tertiary_fixed_dim")):
                tests.append((f"{fg} on {bg}", contrast(m[fg], m[bg]), 4.5))
            bad = [f"{n} {v:.2f}" for n, v, need in tests if v < need]
            ok &= not bad
            a = "" if name in HAND_PICKED_ACCENT else "fill %s text %s " % tuple(map(hexed, accent(*seed, night)))
            print(f"{name:7} {'dark ' if night else 'light'} {a}m3 primary {hexed(m['primary'])}  {'; '.join(bad) or 'ok'}")
    return ok


if __name__ == "__main__":
    passed = check()
    if "--check" not in sys.argv:
        res = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "res")
        for path, text in (("values/colors_themes.xml", colors_xml(0)), ("values-night/colors_themes.xml", colors_xml(1)),
                           ("values/themes_colors.xml", themes_xml()), *state_lists()):
            with open(os.path.join(res, path), "w") as f:
                f.write(text)
    sys.exit(0 if passed else 1)
