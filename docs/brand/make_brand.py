"""Generate Money Redux logo, icon and favicon files from the chosen canvas design.

Text is converted to outlines from Space Grotesk Bold and Oswald Bold (SIL OFL), so the files need no fonts.
Measurements mirror the design canvas (CSS px).
"""
import io
import math
import sys
from pathlib import Path
from typing import Any

import cairosvg
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.ttLib import TTFont
from PIL import Image

FONTS = Path(sys.argv[1])
OUT = Path(sys.argv[2])
OUT.mkdir(parents=True, exist_ok=True)


class Face:
    def __init__(self, path, weight):
        # fontTools tables are dynamically typed, so type the font as Any for static checkers.
        self.font: Any = TTFont(path)
        self.gs = self.font.getGlyphSet(location={"wght": weight})
        self.cmap = self.font.getBestCmap() or {}
        self.upm = self.font["head"].unitsPerEm
        os2, hhea = self.font["OS/2"], self.font["hhea"]
        if os2.fsSelection & (1 << 7):
            self.asc, self.desc = os2.sTypoAscender, -os2.sTypoDescender
        else:
            self.asc, self.desc = hhea.ascent, -hhea.descent

    def width(self, text, size, ls):
        s = size / self.upm
        return sum(self.gs[self.cmap[ord(c)]].width * s + ls for c in text)

    def baseline(self, size, line_height):
        s = size / self.upm
        a, d = self.asc * s, self.desc * s
        return (line_height - (a + d)) / 2 + a

    def path(self, text, size, x, baseline, ls):
        s = size / self.upm
        pen = SVGPathPen(self.gs)
        for c in text:
            g = self.gs[self.cmap[ord(c)]]
            g.draw(TransformPen(pen, (s, 0, 0, -s, x, baseline)))
            x += g.width * s + ls
        return pen.getCommands()


GROTESK = Face(FONTS / "ofl/spacegrotesk/SpaceGrotesk[wght].ttf", 700)
OSWALD = Face(FONTS / "ofl/oswald/Oswald[wght].ttf", 700)


def f(v):
    return f"{v:.2f}".rstrip("0").rstrip(".")


def rotated_corners(x, y, w, h, deg):
    cx, cy, r = x + w / 2, y + h / 2, math.radians(deg)
    pts = []
    for px, py in ((x, y), (x + w, y), (x, y + h), (x + w, y + h)):
        dx, dy = px - cx, py - cy
        pts.append((cx + dx * math.cos(r) - dy * math.sin(r), cy + dx * math.sin(r) + dy * math.cos(r)))
    return pts


def stamp(x, y, w, h, ink, border, gap, inner, radius, text_d, deg, worn):
    """A rubber stamp: outer border, a transparent gap, a thin inner rule, then the letters."""
    cx, cy = x + w / 2, y + h / 2
    o = border / 2
    i_off = border + gap + inner / 2
    filt = ' filter="url(#worn)"' if worn else ""
    return (
        f'<g transform="rotate({f(deg)} {f(cx)} {f(cy)})" fill="none" stroke="{ink}"{filt}>'
        f'<rect x="{f(x + o)}" y="{f(y + o)}" width="{f(w - border)}" height="{f(h - border)}" rx="{f(max(radius - o, 0))}" stroke-width="{f(border)}"/>'
        + (f'<rect x="{f(x + i_off)}" y="{f(y + i_off)}" width="{f(w - 2 * i_off)}" height="{f(h - 2 * i_off)}" rx="1" stroke-width="{f(inner)}"/>' if inner else "")
        + f'<path d="{text_d}" fill="{ink}" stroke="none"/></g>'
    )


WORN = ('<defs><filter id="worn" x="-5%" y="-5%" width="110%" height="110%"><feTurbulence type="fractalNoise" '
        'baseFrequency="0.85" numOctaves="2" seed="7"/><feDisplacementMap in="SourceGraphic" scale="2.6"/></filter></defs>')


def wordmark(word_color, ink, stamp_size, title):
    size, ls = 124, -5
    word_w = GROTESK.width("money", size, ls)
    wrap_w, wrap_h = word_w + 56, size
    word = GROTESK.path("money", size, 0, GROTESK.baseline(size, size), ls)
    s_ls, lh = 7, stamp_size * 1.1
    text_w = OSWALD.width("REDUX", stamp_size, s_ls)
    sw, sh = text_w + 36 + 8, lh + 6 + 8
    sx, sy = wrap_w + 6 - sw, wrap_h + 14 - sh
    text_d = OSWALD.path("REDUX", stamp_size, sx + 4 + 18, sy + 4 + 4 + OSWALD.baseline(stamp_size, lh), s_ls)
    pts = rotated_corners(sx, sy, sw, sh, -9) + [(0, 0), (word_w, wrap_h)]
    m = 8
    x0, y0 = min(p[0] for p in pts) - m, min(p[1] for p in pts) - m
    x1, y1 = max(p[0] for p in pts) + m, max(p[1] for p in pts) + m
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="{f(x0)} {f(y0)} {f(x1 - x0)} {f(y1 - y0)}" '
            f'width="{round(x1 - x0)}" height="{round(y1 - y0)}" role="img" aria-label="{title}">'
            f'<title>{title}</title>{WORN}<path d="{word}" fill="{word_color}"/>'
            + stamp(sx, sy, sw, sh, ink, 4, 3, 2, 6, text_d, -9, True) + "</svg>")


def icon(tile, letter, ink, outline=None, title="Money Redux"):
    """App icon, drawn on the 128 px design; scale it with width and height."""
    S = 128
    fs, ls = 96, -3
    m_w = GROTESK.width("m", fs, ls)
    mx, my = (S - m_w) / 2, (S - fs) / 2 - 7
    m_d = GROTESK.path("m", fs, mx, my + GROTESK.baseline(fs, fs), ls)
    rs, rlh = 22, 22 * 1.15
    rw, rh = OSWALD.width("R", rs, 0) + 12 + 6, rlh + 6
    rx, ry = S - 19 - rw, S - 30 - rh
    r_d = OSWALD.path("R", rs, rx + 3 + 6, ry + 3 + OSWALD.baseline(rs, rlh), 0)
    edge = f'<rect x="0.5" y="0.5" width="127" height="127" rx="27.5" fill="none" stroke="{outline}"/>' if outline else ""
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 128 128" width="128" height="128" role="img" '
            f'aria-label="{title}"><title>{title}</title><rect width="128" height="128" rx="28" fill="{tile}"/>{edge}'
            f'<path d="{m_d}" fill="{letter}"/>' + stamp(rx, ry, rw, rh, ink, 3, 0, 0, 4, r_d, -9, False) + "</svg>")


def favicon(tile, letter, ink, title="Money Redux"):
    """Favicon, drawn on the 32 px design: the stamp becomes a plain mark."""
    S, fs = 32, 25
    m_w = GROTESK.width("m", fs, 0)
    mx, my = (S - m_w) / 2, (S - fs) / 2 - 2
    m_d = GROTESK.path("m", fs, mx, my + GROTESK.baseline(fs, fs), 0)
    qx, qy = S - 5 - 7, S - 8 - 7
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 32" width="32" height="32" role="img" '
            f'aria-label="{title}"><title>{title}</title><rect width="32" height="32" rx="7" fill="{tile}"/>'
            f'<path d="{m_d}" fill="{letter}"/><rect x="{f(qx)}" y="{f(qy)}" width="7" height="7" rx="2" fill="{ink}" '
            f'transform="rotate(-9 {f(qx + 3.5)} {f(qy + 3.5)})"/></svg>')


def png(svg, width, path):
    cairosvg.svg2png(bytestring=svg.encode(), write_to=str(path), output_width=width)


def png_image(svg, width):
    data = cairosvg.svg2png(bytestring=svg.encode(), output_width=width)
    if data is None:
        raise RuntimeError("cairosvg returned no PNG data")
    return Image.open(io.BytesIO(data))


svgs = {
    "logo-light.svg": wordmark("#4A5361", "#D93A2F", 44, "Money Redux"),
    "logo-dark.svg": wordmark("#F2F0EA", "#FF5A4E", 40, "Money Redux"),
    "icon-dark.svg": icon("#1C2430", "#F2F0EA", "#E2443A"),
    "icon-light.svg": icon("#FAFAF7", "#1C2430", "#E2443A", outline="#D6D3CB"),
    "favicon.svg": favicon("#1C2430", "#F2F0EA", "#E2443A"),
}
for name, svg in svgs.items():
    (OUT / name).write_text(svg + "\n")

png(svgs["logo-light.svg"], 1000, OUT / "logo-light.png")
png(svgs["logo-dark.svg"], 1000, OUT / "logo-dark.png")
for size in (512, 192, 64):
    png(svgs["icon-dark.svg"], size, OUT / f"icon-{size}.png")
png(svgs["icon-dark.svg"], 180, OUT / "apple-touch-icon.png")
png(svgs["favicon.svg"], 32, OUT / "favicon-32.png")
png(svgs["favicon.svg"], 16, OUT / "favicon-16.png")
ico = [png_image(svgs["favicon.svg"], 16), png_image(svgs["favicon.svg"], 32), png_image(svgs["icon-dark.svg"], 48)]
ico[2].save(OUT / "favicon.ico", sizes=[(16, 16), (32, 32), (48, 48)], append_images=ico[:2])
# The Windows installer and its shortcuts.
app = [png_image(svgs["favicon.svg"], s) for s in (16, 32)] + [png_image(svgs["icon-dark.svg"], s) for s in (48, 64, 256)]
app[-1].save(OUT / "app.ico", sizes=[i.size for i in app], append_images=app[:-1])
print("\n".join(sorted(p.name for p in OUT.iterdir())))
