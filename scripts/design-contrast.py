#!/usr/bin/env python3
"""WCAG contrast of the front-end palette pairs (web/tokens.css: hex and rgb() values). Stdlib only.

Usage: scripts/design-contrast.py          # prints a table, exits 1 if a required pair fails
"""
import re
import sys
from pathlib import Path

TOKENS = Path(__file__).resolve().parents[1] / 'web' / 'tokens.css'


def channel(value):
    value /= 255
    return value / 12.92 if value <= 0.04045 else ((value + 0.055) / 1.055) ** 2.4


def rgba(value):
    """(r, g, b, alpha) in 0..255 from #rrggbb or rgb(r g b / a)."""
    value = value.strip()
    if value.startswith('#'):
        return (*(int(value[i:i + 2], 16) for i in (1, 3, 5)), 1.0)
    m = re.match(r'rgb\(\s*(\d+)\s+(\d+)\s+(\d+)\s*(?:/\s*([\d.]+))?\s*\)', value)
    if not m:
        raise ValueError(value)
    return int(m[1]), int(m[2]), int(m[3]), float(m[4] or 1)


def solid(value, under=None):
    """Linear-light luminance of a colour; a translucent colour is composited over `under` first."""
    r, g, b, a = rgba(value)
    if a < 1:
        ur, ug, ub, _ = rgba(under)
        r, g, b = (c * a + u * (1 - a) for c, u in ((r, ur), (g, ug), (b, ub)))
    return 0.2126 * channel(r) + 0.7152 * channel(g) + 0.0722 * channel(b)


def ratio(fg, bg, page):
    """Contrast of fg on bg. A translucent bg is first laid over `page`; a translucent fg over the result."""
    under = bg
    if rgba(bg)[3] < 1:
        r, g, b, a = rgba(bg)
        pr, pg, pb, _ = rgba(page)
        under = '#%02x%02x%02x' % tuple(round(c * a + p * (1 - a)) for c, p in ((r, pr), (g, pg), (b, pb)))
    la, lb = solid(fg, under), solid(under)
    hi, lo = max(la, lb), min(la, lb)
    return (hi + 0.05) / (lo + 0.05)


def theme_vars(block):
    return dict(re.findall(r'--([\w-]+):\s*((?:#[0-9a-fA-F]{6})|(?:rgb\([^)]*\)))\s*;', block))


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
    ('ink', 'bg', 7.0, 'body text on page'),
    ('ink', 'panel', 7.0, 'body text on panels'),
    ('ink', 'raised', 7.0, 'body text on raised surfaces'),
    ('ink-2', 'bg', 4.5, 'secondary text'),
    ('ink-2', 'panel', 4.5, 'secondary text on panels'),
    ('ink-3', 'bg', 4.5, 'muted text on page'),
    ('ink-3', 'panel', 4.5, 'muted text on panels'),
    ('ink-3', 'sunken', 4.5, 'muted text on tinted fill'),
    ('ink', 'hover', 7.0, 'text on hover tone'),
    ('ink', 'selected', 4.5, 'text on selected tone'),
    ('on-action', 'action', 4.5, 'primary button label'),
    ('on-action', 'action-hover', 4.5, 'primary button label (hover)'),
    ('mark-ink', 'mark', 4.5, 'Sample badge'),
    ('ink', 'mark-soft', 7.0, 'sample note text'),
    ('warn', 'warn-soft', 4.5, 'Reserved badge'),
    ('urgent', 'urgent-soft', 4.5, 'error text on its fill'),
    ('urgent', 'bg', 4.5, 'error text on page'),
    ('line-strong', 'bg', 3.0, 'input border vs page (non-text)'),
    ('line-strong', 'raised', 3.0, 'input border vs raised (non-text)'),
    ('line-strong', 'panel', 3.0, 'input border vs panel (non-text)'),
    ('focus', 'bg', 3.0, 'focus ring vs page (non-text)'),
    ('focus', 'raised', 3.0, 'focus ring vs raised (non-text)'),
]


def main():
    sets = blocks(TOKENS.read_text())
    failed = 0
    print(f"{'pair':<44}{'light':>8}{'dark':>8}  min")
    for fg, bg, minimum, label in PAIRS:
        cells = []
        for name in ('light', 'dark'):
            v = sets[name]
            r = ratio(v[fg], v[bg], v['bg'])
            cells.append(r)
            if r < minimum:
                failed += 1
        flag = '' if all(c >= minimum for c in cells) else '   FAIL'
        print(f"{label:<44}{cells[0]:>8.2f}{cells[1]:>8.2f}  {minimum}{flag}")
    sys.exit(1 if failed else 0)


if __name__ == '__main__':
    main()
