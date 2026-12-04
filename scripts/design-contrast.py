#!/usr/bin/env python3
"""WCAG contrast of the front-end palette pairs (web/tokens.css). Stdlib only.

Usage: scripts/design-contrast.py          # prints a table, exits 1 if a required pair fails
"""
import math
import re
import sys
from pathlib import Path

TOKENS = Path(__file__).resolve().parents[1] / 'web' / 'tokens.css'


def oklch_to_srgb(l, c, h):
    a = c * math.cos(math.radians(h))
    b = c * math.sin(math.radians(h))
    l_ = l + 0.3963377774 * a + 0.2158037573 * b
    m_ = l - 0.1055613458 * a - 0.0638541728 * b
    s_ = l - 0.0894841775 * a - 1.2914855480 * b
    l3, m3, s3 = l_ ** 3, m_ ** 3, s_ ** 3
    r = 4.0767416621 * l3 - 3.3077115913 * m3 + 0.2309699292 * s3
    g = -1.2684380046 * l3 + 2.6097574011 * m3 - 0.3413193965 * s3
    bl = -0.0041960863 * l3 - 0.7034186147 * m3 + 1.7076147010 * s3
    return [max(0.0, min(1.0, v)) for v in (r, g, bl)]  # linear sRGB, clipped


def luminance(rgb):
    r, g, b = rgb
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def parse(value):
    m = re.match(r'oklch\(\s*([\d.]+)%\s+([\d.]+)\s+([\d.]+)\s*\)', value.strip())
    if not m:
        raise ValueError(value)
    return oklch_to_srgb(float(m[1]) / 100, float(m[2]), float(m[3]))


def ratio(a, b):
    la, lb = luminance(parse(a)), luminance(parse(b))
    hi, lo = max(la, lb), min(la, lb)
    return (hi + 0.05) / (lo + 0.05)


def theme_vars(block):
    return dict(re.findall(r'--([\w-]+):\s*(oklch\([^)]*\))', block))


def blocks(css):
    """Return {'light': vars, 'dark': vars} from the marked sections of tokens.css."""
    out = {}
    for name in ('light', 'dark', 'dark-forced'):
        m = re.search(r'/\* palette:%s \*/(.*?)/\* end \*/' % name, css, re.S)
        out[name] = theme_vars(m.group(1))
    if out['dark'] != out['dark-forced']:
        sys.exit('The two dark palette copies in tokens.css differ.')
    return out


# (foreground, background, minimum ratio, what it is)
PAIRS = [
    ('color-ink', 'color-paper', 7.0, 'body text on page'),
    ('color-ink', 'color-paper-3', 7.0, 'body text on cards'),
    ('color-ink-2', 'color-paper', 4.5, 'secondary text'),
    ('color-muted', 'color-paper', 4.5, 'muted text on page'),
    ('color-muted', 'color-paper-3', 4.5, 'muted text on cards'),
    ('color-muted', 'color-paper-2', 4.5, 'muted text on subtle fill'),
    ('color-accent', 'color-paper', 4.5, 'links and accent text on page'),
    ('color-accent', 'color-accent-soft', 4.5, 'accent text on soft fill'),
    ('color-accent-ink', 'color-accent', 4.5, 'primary button label'),
    ('color-accent-ink', 'color-accent-hover', 4.5, 'primary button label (hover)'),
    ('color-highlight-ink', 'color-highlight', 4.5, 'highlight chip label'),
    ('color-ok', 'color-ok-soft', 4.5, 'Available badge'),
    ('color-warn', 'color-warn-soft', 4.5, 'Reserved badge'),
    ('color-bad', 'color-bad-soft', 4.5, 'error text on its fill'),
    ('color-bad', 'color-paper', 4.5, 'error text on page'),
    ('color-rule-2', 'color-paper', 3.0, 'input border vs page (non-text)'),
    ('color-rule-2', 'color-paper-3', 3.0, 'input border vs card (non-text)'),
    ('color-focus', 'color-paper', 3.0, 'focus ring vs page (non-text)'),
    ('color-focus', 'color-paper-3', 3.0, 'focus ring vs card (non-text)'),
]


def main():
    sets = blocks(TOKENS.read_text())
    failed = 0
    print(f"{'pair':<44}{'light':>8}{'dark':>8}  min")
    for fg, bg, minimum, label in PAIRS:
        cells = []
        for name in ('light', 'dark'):
            v = sets[name]
            r = ratio(v[fg], v[bg])
            cells.append(r)
            if r < minimum:
                failed += 1
        flag = '' if all(c >= minimum for c in cells) else '   FAIL'
        print(f"{label:<44}{cells[0]:>8.2f}{cells[1]:>8.2f}  {minimum}{flag}")
    sys.exit(1 if failed else 0)


if __name__ == '__main__':
    main()
