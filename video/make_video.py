"""Render the 30s Don & Joe's Meats holiday promo (Ken Burns) to MP4.

Usage: python3 make_video.py <uploads_dir> <out.mp4>
"""
import subprocess, sys, math
from PIL import Image, ImageDraw, ImageFont, ImageFilter, ImageEnhance

SRC, OUT = sys.argv[1], sys.argv[2]
W, H, FPS = 1920, 1080, 30
XF = 0.8  # crossfade seconds
SERIF = "/usr/share/fonts/truetype/liberation/LiberationSerif-Regular.ttf"
SERIF_I = "/usr/share/fonts/truetype/liberation/LiberationSerif-Italic.ttf"
SERIF_B = "/usr/share/fonts/truetype/liberation/LiberationSerif-Bold.ttf"
CREAM, GOLD, RED = (246, 236, 216), (214, 178, 106), (190, 40, 40)

def load(name, box):
    return Image.open(f"{SRC}/{name}").convert("RGB").crop(box)

# (image, start rect, end rect, duration, lines). Rects are (cx, cy, width) in
# cropped-image pixels; height follows 16:9.
SHOTS = [
    (load("eb99afce-image.jpg", (0, 0, 1488, 1244)),
     (1150, 260, 640), (744, 620, 1488), 5.6,
     [("Since the early days of", SERIF_I, 54), ("Pike Place Market", SERIF_B, 86)]),
    (load("e5c40449-image.png", (12, 100, 1270, 858)),
     (629, 379, 1258), (560, 230, 820), 5.4,
     [("Seattle families have trusted", SERIF_I, 54), ("their butcher", SERIF_B, 86)]),
    (load("9192bd87-image.png", (22, 30, 1462, 1170)),
     (720, 570, 1440), (880, 450, 1120), 5.4,
     [("with the holiday table.", SERIF_I, 60), ("Turkeys · Geese · Roasts", SERIF_B, 78)]),
    (load("34c4f4c0-image.png", (50, 45, 1102, 1605)),
     (526, 520, 1052), (560, 1040, 760), 5.4,
     [("Hand-cut. Fresh.", SERIF_B, 86), ("Ready for your family's feast.", SERIF_I, 54)]),
    (load("8cb88d7c-image.jpg", (880, 0, 2900, 1560)),
     (1010, 770, 2020), (1440, 1140, 900), 5.4,
     [("Butchers who know your name", SERIF_B, 76), ("— and your recipe.", SERIF_I, 54)]),
    (load("b459bd98-image.jpg", (0, 0, 4000, 1638)),
     (2000, 819, 2900), (1700, 760, 2300), 6.8, "CTA"),
]
TOTAL = sum(s[3] for s in SHOTS) - XF * (len(SHOTS) - 1)

def ease(t):
    return t * t * (3 - 2 * t)

def frame_of(img, a, b, t):
    k = ease(t)
    cx, cy, w = (a[i] + (b[i] - a[i]) * k for i in range(3))
    h = w * 9 / 16
    x0, y0 = cx - w / 2, cy - h / 2
    x0 = min(max(x0, 0), img.width - w)
    y0 = min(max(y0, 0), img.height - h)
    return img.transform((W, H), Image.EXTENT, (x0, y0, x0 + w, y0 + h), Image.BICUBIC)

# Overlays: bottom gradient + vignette, built once.
shade = Image.new("L", (W, H), 0)
d = ImageDraw.Draw(shade)
for y in range(H):
    v = max(0, (y - H * 0.5) / (H * 0.5)) ** 1.6 * 215
    d.line([(0, y), (W, y)], fill=int(v))
vig = Image.new("L", (W, H), 0)
ImageDraw.Draw(vig).ellipse((-W * 0.25, -H * 0.35, W * 1.25, H * 1.35), fill=255)
vig = vig.filter(ImageFilter.GaussianBlur(220))
mask_bottom = shade
mask_vig = Image.eval(vig, lambda p: int((255 - p) * 0.65))
BLACK = Image.new("RGB", (W, H), (0, 0, 0))

def draw_lines(canvas, lines, alpha, rise):
    layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    dr = ImageDraw.Draw(layer)
    y = H - 110
    sizes = []
    for text, font, size in reversed(lines):
        f = ImageFont.truetype(font, size)
        bb = dr.textbbox((0, 0), text, font=f)
        y -= bb[3] - bb[1] + 18
        sizes.append((text, f, y, bb))
    for text, f, yy, bb in sizes:
        x = (W - (bb[2] - bb[0])) / 2 - bb[0]
        col = CREAM if f.path != SERIF_I else GOLD
        dr.text((x + 3, yy + rise + 3 - bb[1]), text, font=f, fill=(0, 0, 0, int(160 * alpha)))
        dr.text((x, yy + rise - bb[1]), text, font=f, fill=col + (int(255 * alpha),))
    canvas.alpha_composite(layer)

def draw_cta(canvas, t):
    layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    dr = ImageDraw.Draw(layer)
    def a(start, dur=0.7):
        return max(0.0, min(1.0, (t - start) / dur))
    # darken
    dr.rectangle((0, 0, W, H), fill=(10, 6, 4, int(150 * a(0.6, 1.0))))
    def center(text, font, y, col, al):
        bb = dr.textbbox((0, 0), text, font=font)
        x = (W - (bb[2] - bb[0])) / 2 - bb[0]
        dr.text((x + 3, y + 3), text, font=font, fill=(0, 0, 0, int(170 * al)))
        dr.text((x, y), text, font=font, fill=col + (int(255 * al),))
        return bb
    al = a(1.0)
    center("This holiday season", ImageFont.truetype(SERIF_I, 58), 250, GOLD, al)
    al = a(1.5)
    center("DON & JOE'S MEATS", ImageFont.truetype(SERIF_B, 132), 335, CREAM, al)
    dr.line((W / 2 - 330, 505, W / 2 + 330, 505), fill=GOLD + (int(255 * al),), width=3)
    center("Pike Place Market  ·  Seattle", ImageFont.truetype(SERIF, 50), 530, CREAM, al)
    al = a(2.6)
    center("Holiday turkeys · Prime rib · Hams · Roasts", ImageFont.truetype(SERIF, 54), 680, CREAM, al)
    al = a(3.3)
    f = ImageFont.truetype(SERIF_B, 56)
    bb = dr.textbbox((0, 0), "Reserve your holiday order today", font=f)
    bw = bb[2] - bb[0] + 90
    dr.rounded_rectangle((W / 2 - bw / 2, 790, W / 2 + bw / 2, 885), radius=12,
                         fill=RED + (int(235 * al),))
    center("Reserve your holiday order today", f, 806, CREAM, al)
    canvas.alpha_composite(layer)

def shot_frame(i, local_t):
    img, a, b, dur, lines = SHOTS[i]
    fr = frame_of(img, a, b, local_t / dur)
    fr = Image.composite(BLACK, fr, mask_vig)
    if lines != "CTA":
        fr = Image.composite(BLACK, fr, mask_bottom)
    canvas = fr.convert("RGBA")
    if lines == "CTA":
        draw_cta(canvas, local_t)
    else:
        al = max(0.0, min(1.0, (local_t - 0.5) / 0.7)) * max(0.0, min(1.0, (dur - 0.4 - local_t) / 0.5))
        rise = (1 - ease(min(1.0, max(0.0, (local_t - 0.5) / 0.9)))) * 24
        draw_lines(canvas, lines, al, rise)
    return canvas.convert("RGB")

starts, t = [], 0.0
for s in SHOTS:
    starts.append(t)
    t += s[3] - XF

n = int(round(TOTAL * FPS))
ff = subprocess.Popen(["ffmpeg", "-y", "-loglevel", "error", "-f", "rawvideo", "-pix_fmt", "rgb24",
                       "-s", f"{W}x{H}", "-r", str(FPS), "-i", "-",
                       "-c:v", "libx264", "-preset", "slow", "-crf", "18", "-pix_fmt", "yuv420p",
                       "-movflags", "+faststart", OUT], stdin=subprocess.PIPE)
for k in range(n):
    tt = k / FPS
    active = [i for i, st in enumerate(starts) if st <= tt < st + SHOTS[i][3]]
    i = active[-1]
    fr = shot_frame(i, tt - starts[i])
    if len(active) > 1:
        j = active[0]
        prev = shot_frame(j, tt - starts[j])
        fr = Image.blend(prev, fr, ease((tt - starts[i]) / XF))
    # fade in from / out to black
    fade = min(1.0, tt / 0.6, (TOTAL - tt) / 0.8)
    if fade < 1:
        fr = Image.blend(BLACK, fr, max(0.0, fade))
    ff.stdin.write(fr.tobytes())
ff.stdin.close()
ff.wait()
print(f"{n} frames, {TOTAL:.1f}s")
