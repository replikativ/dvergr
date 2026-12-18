# dvergr logo set: python3 doc/logo/generate.py doc/logo
# Three dwarves, one above two, joined by a lambda: agents composed by functions,
# a parent and the two worlds it forked.
import sys, os

GRAPHITE, STEEL = "#0C1321", "#E6EDF3"  # shared with Spindel: tile, wordmark text
# hats (top, below), moustaches and lambda, for dark and for light backgrounds
ON_DARK = {"top": "#10DCE5", "below": "#FF5365", "beard": "#F5EFE4", "lam": "#10DCE5"}
ON_LIGHT = {"top": "#0097A7", "below": "#E8384F", "beard": GRAPHITE, "lam": "#0097A7"}

HAT = "M0 0L90 148Q0 103 -90 148Z"
BEARD = "M-74 153C-43 170 -28 138 0 138C28 138 43 170 74 153C67 190 25 198 0 166C-25 198 -67 190 -74 153Z"
LAMBDA = "M234 265H258L321 389L301 398L265 326L225 398L205 390L254 303Z"
# the lambda at 16 px, pixel by pixel: a long stroke down to the right, a short one to the left
LAMBDA_PIXELS = [(7, 7), (7, 8), (8, 8), (8, 9), (8, 10), (9, 10), (9, 11), (9, 12), (10, 12), (10, 13),
                 (7, 11), (7, 12), (6, 12), (6, 13)]


def dwarf(x, y, hat, beard):
    return (f'<g transform="translate({x} {y})"><path fill="{hat}" d="{HAT}"/>'
            f'<path fill="{beard}" d="{BEARD}"/></g>')


def mark(c):
    """The mark in a 512 box, without a tile."""
    return (dwarf(256, 55, c["top"], c["beard"]) + dwarf(145, 244, c["below"], c["beard"])
            + dwarf(367, 244, c["below"], c["beard"]) + f'<path fill="{c["lam"]}" d="{LAMBDA}"/>')


def svg(box, body):
    return f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {box} {box}">{body}</svg>\n'


def logo():
    # on the graphite tile: works on light and dark pages
    return svg(512, f'<rect width="512" height="512" rx="56" fill="{GRAPHITE}"/>'
               f'<g transform="translate(26 26) scale(.9)">{mark(ON_DARK)}</g>')


def small_dwarves(c):
    # on a 16 grid: hats and one-pixel moustaches on whole pixels
    return (f'<rect width="16" height="16" rx="3" fill="{GRAPHITE}"/>'
            f'<path fill="{c["top"]}" d="M8 1L11 5H5Z"/><path fill="{c["beard"]}" d="M6 5H10V6H6Z"/>'
            f'<path fill="{c["below"]}" d="M4 8L7 12H1Z"/><path fill="{c["beard"]}" d="M2 12H6V13H2Z"/>'
            f'<path fill="{c["below"]}" d="M12 8L15 12H9Z"/><path fill="{c["beard"]}" d="M10 12H14V13H10Z"/>')


def icon():
    # 24-48 px
    c = ON_DARK
    return svg(16, small_dwarves(c)
               + f'<path d="M6.8 7.2L9.6 13.6M8.3 10.2L6.6 13.6" stroke="{c["lam"]}" stroke-width="1.3" '
                 f'stroke-linecap="round" fill="none"/>')


def icon16():
    # 16 px: the lambda on whole pixels
    c = ON_DARK
    return svg(16, small_dwarves(c)
               + "".join(f'<rect x="{x}" y="{y}" width="1" height="1" fill="{c["lam"]}" '
                         f'shape-rendering="crispEdges"/>' for x, y in LAMBDA_PIXELS))


if __name__ == "__main__":
    out = sys.argv[1]
    os.makedirs(out, exist_ok=True)
    files = {
        "dvergr-logo.svg": logo(),
        "dvergr-icon.svg": icon(),
        "dvergr-icon-16.svg": icon16(),
        "dvergr-mark-dark.svg": svg(512, mark(ON_DARK)),    # for dark backgrounds
        "dvergr-mark-light.svg": svg(512, mark(ON_LIGHT)),  # for light backgrounds
    }
    for name, s in files.items():
        open(os.path.join(out, name), "w").write(s)
