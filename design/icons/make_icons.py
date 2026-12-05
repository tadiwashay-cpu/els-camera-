#!/usr/bin/env python3
"""ELS Camera icon set.

Every button icon in the app is drawn here as SVG (on a 48 x 48 grid, white rounded lines)
and rendered to PNG at each screen density, replacing the icons the app inherited. PNGs are
used rather than vector drawables because parts of the app load icons with
BitmapFactory.decodeResource, which only reads bitmaps.

Run from the repository root:  python3 design/icons/make_icons.py
Needs: pip install cairosvg pillow
Also writes design/icons/contact_sheet.png showing every icon.
"""
import math
import os
import sys

import cairosvg
from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
RES = os.path.join(ROOT, "app", "src", "main", "res")
LOGO = os.path.join(ROOT, "design", "logo", "els_logo.png")

WHITE = "#FFFFFF"
ACCENT = "#FFC83D"  # ELS gold: a feature that's switched on
SW = 3.4  # stroke width on the 48 grid
DENSITIES = {"mdpi": 1.0, "hdpi": 1.5, "xhdpi": 2.0, "xxhdpi": 3.0, "xxxhdpi": 4.0}
FONT = "DejaVu Sans"


def svg(body, c=WHITE, sw=SW):
    return ('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 48 48" width="48" height="48">'
            '<g fill="none" stroke="{c}" stroke-width="{sw}" stroke-linecap="round" stroke-linejoin="round">'
            .format(c=c, sw=sw) + body.replace("{c}", c) + "</g></svg>")


def fill(d):
    return '<path d="%s" fill="{c}" stroke="none"/>' % d


def dot(x, y, r):
    return '<circle cx="%g" cy="%g" r="%g" fill="{c}" stroke="none"/>' % (x, y, r)


def text(s, x=24, y=24, size=18, weight="bold"):
    # y is the vertical centre
    return ('<text x="%g" y="%g" font-family="%s" font-weight="%s" font-size="%g" text-anchor="middle" '
            'fill="{c}" stroke="none">%s</text>' % (x, y + size * 0.36, FONT, weight, size, s))


def group(body, s, tx, ty):
    """body scaled by s and moved; stroke width kept the same as the rest of the icon."""
    return '<g transform="translate(%g %g) scale(%g)" stroke-width="%g">%s</g>' % (tx, ty, s, SW / s, body)


def arc_pts(cx, cy, r, a0, a1, n=40):
    pts = []
    for i in range(n + 1):
        a = math.radians(a0 + (a1 - a0) * i / n)
        pts.append((cx + r * math.cos(a), cy + r * math.sin(a)))
    return pts


def poly(pts, close=False):
    d = "M%.2f %.2f " % pts[0] + " ".join("L%.2f %.2f" % p for p in pts[1:])
    return d + (" Z" if close else "")


def arc_arrow(cx, cy, r, a0, a1, head=5.5):
    """Arc from angle a0 to a1 (degrees, y down) with an arrowhead at a1."""
    pts = arc_pts(cx, cy, r, a0, a1)
    (x1, y1), (x0, y0) = pts[-1], pts[-2]
    ang = math.atan2(y1 - y0, x1 - x0)
    h1 = (x1 - head * math.cos(ang - 0.6), y1 - head * math.sin(ang - 0.6))
    h2 = (x1 - head * math.cos(ang + 0.6), y1 - head * math.sin(ang + 0.6))
    return '<path d="%s"/><path d="%s"/>' % (poly(pts), poly([h1, (x1, y1), h2]))


SLASH = '<path d="M8 8 L40 40"/>'

# --- shared glyphs ---
CAMERA = ('<path d="M6 17 a3 3 0 0 1 3-3 h6 l3-5 h12 l3 5 h6 a3 3 0 0 1 3 3 v19 a3 3 0 0 1 -3 3 H9 a3 3 0 0 1 -3-3 Z"/>'
          '<circle cx="24" cy="26" r="7"/>')
VIDEO = '<rect x="4" y="13" width="28" height="22" rx="4"/><path d="M32 21 L44 14 V34 L32 27"/>'
BOLT = '<path d="M27 4 L12 27 H23 L20 44 L36 19 H25 Z"/>'
MIC = ('<rect x="18" y="5" width="12" height="23" rx="6"/><path d="M11 22 a13 13 0 0 0 26 0"/>'
       '<path d="M24 35 V43"/><path d="M17 43 H31"/>')
FACE = ('<circle cx="24" cy="24" r="17"/>' + dot(18.5, 21, 2.4) + dot(29.5, 21, 2.4) +
        '<path d="M17 29 q7 7 14 0"/>')
PIN = '<path d="M24 43 C14 32 10 26 10 19 a14 14 0 0 1 28 0 c0 7 -4 13 -14 24 Z"/><circle cx="24" cy="19" r="5"/>'
BRACKETS = '<path d="M7 16 V7 H16 M32 7 H41 V16 M41 32 V41 H32 M16 41 H7 V32"/>'
EV = '<rect x="7" y="7" width="34" height="34" rx="6"/><path d="M41 7 L7 41"/><path d="M12 17 H22 M17 12 V22"/><path d="M27 32 H36"/>'
CIRCLE = '<circle cx="24" cy="24" r="18"/>'


def lock(closed):
    body = '<rect x="27" y="29" width="16" height="13" rx="2.5"/>'
    body += '<path d="M30 29 V24 a5 5 0 0 1 10 0 V29"/>' if closed else '<path d="M30 29 V24 a5 5 0 0 1 10 0 V25"/>'
    if not closed:
        body = body.replace("V25", "")
    return body


def gear():
    pts = []
    teeth = 8
    for i in range(teeth * 4):
        a = 2 * math.pi * i / (teeth * 4) - math.pi / 2
        r = 18 if (i % 4) in (0, 1) else 13.5
        pts.append((24 + r * math.cos(a), 24 + r * math.sin(a)))
    return '<path d="%s"/><circle cx="24" cy="24" r="5.5"/>' % poly(pts, True)


def crescent():
    # big circle A minus circle B
    ax, ay, ar = 22.0, 26.0, 16.0
    bx, by, br = 32.0, 16.0, 12.5
    d = math.hypot(bx - ax, by - ay)
    a = (ar * ar - br * br + d * d) / (2 * d)
    h = math.sqrt(ar * ar - a * a)
    mx, my = ax + a * (bx - ax) / d, ay + a * (by - ay) / d
    p1 = (mx + h * (by - ay) / d, my - h * (bx - ax) / d)
    p2 = (mx - h * (by - ay) / d, my + h * (bx - ax) / d)
    # along A the long way round (away from B), then back along B inside A
    return ('<path d="M%.2f %.2f A%g %g 0 1 0 %.2f %.2f A%g %g 0 0 1 %.2f %.2f Z" fill="{c}" stroke="none"/>'
            % (p1[0], p1[1], ar, ar, p2[0], p2[1], br, br, p1[0], p1[1]))


def sparkle(x, y, r):
    return fill("M%g %g Q%g %g %g %g Q%g %g %g %g Q%g %g %g %g Q%g %g %g %g Z" % (
        x, y - r, x, y, x + r, y, x, y, x, y + r, x, y, x - r, y, x, y, x, y - r))


def aperture():
    body = '<circle cx="24" cy="24" r="18"/>'
    for k in range(6):
        a = math.radians(60 * k)
        p = (24 + 18 * math.cos(a), 24 + 18 * math.sin(a))
        b = math.radians(60 * k + 120)
        q = (24 + 8 * math.cos(b - math.radians(60)), 24 + 8 * math.sin(b - math.radians(60)))
        body += '<path d="M%.2f %.2f L%.2f %.2f"/>' % (p[0], p[1], q[0], q[1])
    return body


def stopwatch(hand=True):
    b = '<circle cx="24" cy="27" r="16"/><path d="M19 5 H29 M24 5 V11 M37 13 L40 10"/>'
    if hand:
        b += '<path d="M24 27 L30 20"/>'
    return b


def phone(landscape):
    return ('<rect x="5" y="15" width="38" height="18" rx="3.5"/>' if landscape
            else '<rect x="15" y="5" width="18" height="38" rx="3.5"/>')


def text_box(label, size, filled=False):
    if filled:
        return ('<rect x="3" y="11" width="42" height="26" rx="5" fill="{c}" stroke="none"/>'
                '<text x="24" y="%g" font-family="%s" font-weight="bold" font-size="%g" text-anchor="middle" '
                'fill="#000000" stroke="none">%s</text>' % (24 + size * 0.36, FONT, size, label))
    return '<rect x="3" y="11" width="42" height="26" rx="5" stroke-width="2.6"/>' + text(label, size=size)


def stabilize():
    # a steady frame with a centre point, the shake it removes shown as marks either side
    return ('<rect x="10" y="12" width="28" height="24" rx="3"/>'
            '<path d="M15 24 H19 M29 24 H33"/>' + dot(24, 24, 3) +
            '<path d="M5 17 Q2 24 5 31 M43 17 Q46 24 43 31" stroke-width="2.6"/>')


LEVEL = ('<rect x="4" y="17" width="40" height="14" rx="7"/><path d="M17 17 V31 M31 17 V31"/>' + dot(24, 24, 4))


ICONS = {
    # --- camera controls on the main screen ---
    "settings": gear(),
    "popup": ('<path d="M7 13 H41 M7 24 H41 M7 35 H41"/>' + dot(30, 13, 4.5) + dot(16, 24, 4.5) + dot(26, 35, 4.5)),
    "switch_camera": (arc_arrow(24, 24, 16, 200, 340) + arc_arrow(24, 24, 16, 20, 160) + '<circle cx="24" cy="24" r="5"/>'),
    "baseline_add_a_photo_white_48": CAMERA.replace('<circle cx="24" cy="26" r="7"/>', '<path d="M24 20 V32 M18 26 H30"/>'),
    "take_photo": CAMERA,
    "take_photo_pref": CAMERA,
    "take_video": VIDEO,
    "take_video_pref": VIDEO,
    "ic_photo_camera_white_48dp": CAMERA,
    "ic_videocam_white_48dp": VIDEO,
    "baseline_photo_library_white_48": ('<path d="M6 14 V38 a4 4 0 0 0 4 4 H34"/><rect x="12" y="6" width="30" height="30" rx="4"/>'
                                        '<path d="M12 30 L21 21 L28 28 L32 24 L42 34"/>' + dot(34, 14, 3)),
    "share": ('<circle cx="34" cy="11" r="5"/><circle cx="13" cy="24" r="5"/><circle cx="34" cy="37" r="5"/>'
              '<path d="M17.5 21.5 L29.5 13.5 M17.5 26.5 L29.5 34.5"/>'),
    "baseline_delete_white_48": ('<path d="M9 13 H39 M19 13 V8 H29 V13 M13 13 L15 41 H33 L35 13 M21 20 V34 M27 20 V34"/>'),
    "ic_pause_circle_outline_white_48dp": CIRCLE + '<path d="M19 16 V32 M29 16 V32"/>',
    "ic_play_circle_outline_white_48dp": CIRCLE + '<path d="M20 15 L33 24 L20 33 Z"/>',
    "baseline_close_white_48": '<path d="M12 12 L36 36 M36 12 L12 36"/>',
    "baseline_check_white_48": '<path d="M9 25 L19 35 L39 14"/>',
    "ic_more_horiz_white_48dp": dot(11, 24, 4) + dot(24, 24, 4) + dot(37, 24, 4),

    # --- flash ---
    "flash_on": BOLT,
    "popup_flash_on": BOLT,
    "flash_off": BOLT + SLASH,
    "popup_flash_off": BOLT + SLASH,
    "flash_auto": group(BOLT, 0.85, 0, 2) + text("A", 37, 37, 17),
    "popup_flash_auto": group(BOLT, 0.85, 0, 2) + text("A", 37, 37, 17),
    "popup_flash_red_eye": group(BOLT, 0.7, 0, 0) + group('<path d="M4 24 Q24 6 44 24 Q24 42 4 24 Z"/>' + dot(24, 24, 6), 0.5, 22, 26),
    "popup_flash_torch": ('<path d="M15 5 H33 V13 L29 19 V43 H19 V19 L15 13 Z"/><path d="M15 13 H33"/><path d="M24 25 V31"/>'),
    "baseline_highlight_white_48": ('<path d="M15 5 H33 V13 L29 19 V43 H19 V19 L15 13 Z"/><path d="M15 13 H33"/><path d="M24 25 V31"/>'),

    # --- focus ---
    "focus_mode_auto": BRACKETS + text("AF", size=15),
    "focus_mode_continuous_picture": BRACKETS + arc_arrow(24, 24, 8, 300, 600, 4.5),
    "focus_mode_continuous_video": BRACKETS + group(VIDEO, 0.5, 12, 12),
    "focus_mode_edof": BRACKETS + text("EDOF", size=10),
    "focus_mode_fixed": BRACKETS + dot(24, 24, 5),
    "focus_mode_infinity": BRACKETS + ('<path d="M24 24 C20 17 12 17 12 24 C12 31 20 31 24 24 C28 17 36 17 36 24 C36 31 28 31 24 24 Z"/>'),
    "focus_mode_locked": BRACKETS + group(lock(True), 0.75, -2.25, 2),
    "focus_mode_manual": BRACKETS + text("MF", size=15),

    # --- exposure and colour ---
    "ic_exposure_white_48dp": EV,
    "ic_exposure_red_48dp": EV,
    "exposure_unlocked": group(EV, 0.62, 2, 2) + lock(False),
    "exposure_locked": group(EV, 0.62, 2, 2) + lock(True),
    "white_balance_unlocked": text("WB", 16, 15, 14) + lock(False),
    "white_balance_locked": text("WB", 16, 15, 14) + lock(True),
    "ic_colorize_white_48dp": ('<path d="M29 9 L39 19"/><path d="M33 5 L43 15 L37 21 L27 11 Z"/>'
                               '<path d="M30 18 L13 35 L11 41 L17 39 L34 22"/>'),
    "baseline_shutter_speed_white_48": aperture(),
    "iso_icon": text_box("ISO", 16),
    "baseline_filter_vintage_white_48": ('<circle cx="24" cy="17" r="10"/><circle cx="17" cy="29" r="10"/><circle cx="31" cy="29" r="10"/>'),

    # --- photo modes and on-screen status ---
    "dro_icon": text_box("DRO", 15),
    "ic_hdr_on_white_48dp": text_box("HDR", 15),
    "nr_icon": text_box("NR", 17),
    "expo_icon": ('<rect x="5" y="13" width="22" height="22" rx="3"/><rect x="13" y="9" width="22" height="22" rx="3"/>'
                  '<rect x="21" y="5" width="22" height="22" rx="3" fill="{c}"/>'),
    "raw_icon": text_box("RAW", 14),
    "raw_off_icon": text_box("RAW", 14) + SLASH,
    "raw_only_icon": text_box("RAW", 14, filled=True),
    "ic_burst_mode_white_48dp": ('<rect x="16" y="9" width="27" height="27" rx="3"/><path d="M10 14 V40 a2 2 0 0 0 2 2 H37"/>'
                                 '<path d="M4 20 V44"/>'),
    "baseline_panorama_horizontal_white_48": '<path d="M5 12 Q24 18 43 12 V36 Q24 30 5 36 Z"/>',
    "baseline_bedtime_white_48": crescent() + sparkle(38, 9, 5),
    "baseline_portrait_white_48": ('<circle cx="24" cy="18" r="7"/><path d="M11 41 a13 12 0 0 1 26 0"/>'
                                   + dot(8, 9, 2.2) + dot(40, 12, 3) + dot(41, 29, 1.8) + dot(7, 30, 2.5)),
    "baseline_face_retouching_natural_white_48": group(FACE, 0.85, 0, 7) + sparkle(38, 9, 7),
    "auto_stabilise_icon": LEVEL,
    "auto_stabilise_icon_red": LEVEL,
    "ic_fast_forward_white_48dp": fill("M5 12 L23 24 L5 36 Z M24 12 L42 24 L24 36 Z"),
    "ic_slow_motion_video_white_48dp": ('<circle cx="24" cy="24" r="18" stroke-dasharray="4.5 5"/><path d="M20 16 L32 24 L20 32 Z"/>'),
    "ic_timelapse_white_48dp": CIRCLE + fill("M24 24 V12 A12 12 0 0 1 34.4 30 Z"),
    "ic_timer_white_48dp": stopwatch(),
    "ic_touch_app_white_48dp": dot(24, 24, 5) + '<circle cx="24" cy="24" r="11"/><circle cx="24" cy="24" r="18" stroke-dasharray="3 5"/>',
    "ic_photo_size_select_large_white_48dp": ('<rect x="5" y="9" width="38" height="30" rx="3"/><path d="M15 31 L33 17"/>'
                                              '<path d="M25 17 H33 V25"/><path d="M15 23 V31 H23"/>'),

    "els_mode_focus_bracketing": (group(BRACKETS, 0.62, 0, 0) + group(BRACKETS, 0.62, 18, 18) + dot(15, 15, 3) + dot(33, 33, 3)),
    "els_mode_x_auto": CAMERA.replace('<circle cx="24" cy="26" r="7"/>', '') + text("A", 24, 27, 15),
    "els_mode_x_hdr": text_box("HDR", 15) + sparkle(41, 8, 6),

    # --- feature toggles (gold when on) ---
    "ic_face_white_48dp": FACE,
    "ic_face_red_48dp": FACE,
    "ic_gps_fixed_white_48dp": PIN,
    "ic_gps_fixed_red_48dp": PIN,
    "ic_gps_off_white_48dp": PIN + SLASH,
    "ic_mic_white_48dp": MIC,
    "ic_mic_red_48dp": MIC,
    "ic_mic_off_white_48dp": MIC + SLASH,
    "ic_text_format_white_48dp": text("A", 24, 21, 30) + '<path d="M10 41 H38"/>',
    "ic_text_format_red_48dp": text("A", 24, 21, 30) + '<path d="M10 41 H38"/>',
    "baseline_text_fields_white_48": text("T", 18, 24, 32) + text("t", 35, 28, 22),
    "baseline_text_fields_red_48": text("T", 18, 24, 32) + text("t", 35, 28, 22),
    "key_visualizer": ('<path d="M4 39 L17 21 L25 31 L31 23 L44 39"/>' + sparkle(17, 12, 5) + sparkle(31, 14, 4) + sparkle(40, 24, 3)),
    "key_visualizer_red": ('<path d="M4 39 L17 21 L25 31 L31 23 L44 39"/>' + sparkle(17, 12, 5) + sparkle(31, 14, 4) + sparkle(40, 24, 3)),
    "mobile_unlock_48px": phone(False) + arc_arrow(24, 24, 20, 290, 340, 4.5) + arc_arrow(24, 24, 20, 110, 160, 4.5),
    "mobile_lock_portrait_48px_red": group(phone(False), 0.9, -3, 0) + lock(True),
    "mobile_lock_landscape_48px_red": group(phone(True), 0.8, 0, -3) + lock(True),
    "motion_photos_on_48px": '<circle cx="24" cy="24" r="18" stroke-dasharray="6 4"/>' + dot(24, 24, 8),
    "motion_photos_on_48px_red": '<circle cx="24" cy="24" r="18" stroke-dasharray="6 4"/>' + dot(24, 24, 8),
    "els_stabilize_on": stabilize(),
    "els_stabilize_off": stabilize() + SLASH,

    # --- other ---
    "baseline_bluetooth_white_48": '<path d="M13 15 L33 33 L24 41 V7 L33 15 L13 33"/>',
    "baseline_folder_open_white_48": '<path d="M5 13 a3 3 0 0 1 3-3 H18 L22 15 H40 a3 3 0 0 1 3 3 V36 a3 3 0 0 1 -3 3 H8 a3 3 0 0 1 -3-3 Z"/>',
    "baseline_remove_red_eye_white_48": '<path d="M3 24 Q24 4 45 24 Q24 44 3 24 Z"/><circle cx="24" cy="24" r="7"/>' + dot(24, 24, 3),
    "baseline_rotate_left_white_48": arc_arrow(24, 26, 14, 20, -200, 6),
    "baseline_rotate_right_white_48": arc_arrow(24, 26, 14, 160, 380, 6),
    "ic_help_outline_white_48dp": CIRCLE + '<path d="M18 19 a6 6 0 1 1 9 5 c-2 1 -3 2 -3 4 V29"/>' + dot(24, 35, 2.3),
    "ic_info_outline_white_48dp": CIRCLE + '<path d="M24 22 V34"/>' + dot(24, 15, 2.3),
    "ic_power_settings_new_white_48dp": '<path d="M24 5 V22"/><path d="M15 11 A16 16 0 1 0 33 11"/>',
    "ic_save_white_48dp": '<path d="M24 6 V29 M15 20 L24 29 L33 20 M7 31 V40 H41 V31"/>',
    "ic_stat_notify_take_photo": None,  # filled camera, made below
    "ic_launcher_take_photo": None,  # from the logo, made below
}

ACCENT_ICONS = {n for n in ICONS if n.endswith("_red") or "_red_48" in n}


def existing_sizes():
    """dp size of each PNG icon, from the highest-density copy in the app now."""
    sizes = {}
    for dens, scale in sorted(DENSITIES.items(), key=lambda kv: kv[1]):
        d = os.path.join(RES, "drawable-" + dens)
        if not os.path.isdir(d):
            continue
        for f in os.listdir(d):
            if f.endswith(".png"):
                w, _ = Image.open(os.path.join(d, f)).size
                sizes[f[:-4]] = w / scale
    return sizes


def render(svg_text, px):
    from io import BytesIO
    png = cairosvg.svg2png(bytestring=svg_text.encode(), output_width=px, output_height=px)
    return Image.open(BytesIO(png)).convert("RGBA")


def notify_icon(px):
    body = ('<path d="M6 17 a3 3 0 0 1 3-3 h6 l3-5 h12 l3 5 h6 a3 3 0 0 1 3 3 v19 a3 3 0 0 1 -3 3 H9 a3 3 0 0 1 -3-3 Z" '
            'fill="#FFFFFF" stroke="none"/><circle cx="24" cy="26" r="8.5" fill="#000000" stroke="none"/>')
    img = render(svg(body), px)
    # punch the lens out: black -> transparent
    r, g, b, a = img.split()
    alpha = Image.eval(Image.merge("RGB", (r, g, b)).convert("L"), lambda v: v)
    a2 = Image.composite(alpha, Image.new("L", img.size, 0), a)
    white = Image.new("RGBA", img.size, (255, 255, 255, 0))
    white.putalpha(a2)
    return white


def logo_mark():
    """The logo as a black mark on transparency (white parts see through)."""
    src = Image.open(LOGO).convert("L")
    # crop to the camera's bounding box
    inv = Image.eval(src, lambda v: 255 - v)
    box = inv.point(lambda v: 255 if v > 60 else 0).getbbox()
    inv = inv.crop(box)
    # alpha from darkness, with a gentle curve to keep edges clean
    alpha = inv.point(lambda v: max(0, min(255, int((v - 40) * 255 / 175))))
    mark = Image.new("RGBA", inv.size, (0, 0, 0, 255))
    mark.putalpha(alpha)
    return mark


def place(mark, canvas_px, frac, bg):
    """mark centred on a canvas, its larger side frac of the canvas."""
    canvas = Image.new("RGBA", (canvas_px, canvas_px), bg)
    w, h = mark.size
    s = frac * canvas_px / max(w, h)
    m = mark.resize((max(1, round(w * s)), max(1, round(h * s))), Image.LANCZOS)
    canvas.alpha_composite(m, ((canvas_px - m.size[0]) // 2, (canvas_px - m.size[1]) // 2))
    return canvas


def round_mask(px, radius_frac):
    big = px * 4
    m = Image.new("L", (big, big), 0)
    ImageDraw.Draw(m).rounded_rectangle((0, 0, big - 1, big - 1), radius=int(big * radius_frac), fill=255)
    return m.resize((px, px), Image.LANCZOS)


def write(img, dens, name):
    d = os.path.join(RES, "drawable-" + dens)
    os.makedirs(d, exist_ok=True)
    img.save(os.path.join(d, name + ".png"), optimize=True)


def remove_old(name):
    for sub in os.listdir(RES):
        if sub.startswith("drawable"):
            for ext in (".png", ".xml", ".webp"):
                p = os.path.join(RES, sub, name + ext)
                if os.path.exists(p):
                    os.remove(p)


def make_launcher(mark):
    # adaptive icon: 108dp layers; the mark sits inside the 66dp safe zone
    for dens, scale in DENSITIES.items():
        d = os.path.join(RES, "mipmap-" + dens)
        os.makedirs(d, exist_ok=True)
        layer = round(108 * scale)
        place(mark, layer, 0.52, (0, 0, 0, 0)).save(os.path.join(d, "ic_launcher_foreground.png"), optimize=True)
        Image.new("RGBA", (layer, layer), (255, 255, 255, 255)).save(os.path.join(d, "ic_launcher_background.png"), optimize=True)
        # legacy icon (before Android 8): white rounded square
        px = round(48 * scale)
        legacy = place(mark, px, 0.74, (255, 255, 255, 255))
        out = Image.new("RGBA", (px, px), (0, 0, 0, 0))
        out.paste(legacy, (0, 0), round_mask(px, 0.22))
        out.save(os.path.join(d, "ic_launcher.png"), optimize=True)


def main():
    if not os.path.exists(LOGO):
        sys.exit("missing " + LOGO)
    sizes = existing_sizes()
    mark = logo_mark()
    sheet = []
    for name, body in ICONS.items():
        dp = sizes.get(name, 48)
        if name in ("els_stabilize_on", "els_stabilize_off", "key_visualizer", "key_visualizer_red",
                    "mobile_unlock_48px", "mobile_lock_portrait_48px_red", "mobile_lock_landscape_48px_red",
                    "motion_photos_on_48px", "motion_photos_on_48px_red"):
            dp = 48
        remove_old(name)
        for dens, scale in DENSITIES.items():
            px = round(dp * scale)
            if name == "ic_stat_notify_take_photo":
                img = notify_icon(px)
            elif name == "ic_launcher_take_photo":
                img = place(mark, px, 0.62, (255, 255, 255, 255))
                circ = Image.new("L", (px * 4, px * 4), 0)
                ImageDraw.Draw(circ).ellipse((0, 0, px * 4 - 1, px * 4 - 1), fill=255)
                out = Image.new("RGBA", (px, px), (0, 0, 0, 0))
                out.paste(img, (0, 0), circ.resize((px, px), Image.LANCZOS))
                img = out
            else:
                img = render(svg(body, ACCENT if name in ACCENT_ICONS else WHITE), px)
            write(img, dens, name)
            if dens == "xhdpi":
                sheet.append((name, img.resize((96, 96), Image.LANCZOS)))
    make_launcher(mark)

    # contact sheet for review
    cols = 8
    cell_w, cell_h = 150, 130
    rows = (len(sheet) + cols - 1) // cols
    cs = Image.new("RGBA", (cols * cell_w, rows * cell_h), (40, 40, 44, 255))
    draw = ImageDraw.Draw(cs)
    try:
        font = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf", 9)
    except OSError:
        font = ImageFont.load_default()
    for i, (name, img) in enumerate(sheet):
        x, y = (i % cols) * cell_w, (i // cols) * cell_h
        cs.alpha_composite(img, (x + (cell_w - 96) // 2, y + 6))
        draw.text((x + 4, y + 108), name[:28], fill=(200, 200, 200, 255), font=font)
    cs.save(os.path.join(ROOT, "design", "icons", "contact_sheet.png"))
    print("wrote %d icons" % len(sheet))


if __name__ == "__main__":
    main()
