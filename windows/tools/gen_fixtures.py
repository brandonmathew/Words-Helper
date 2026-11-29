#!/usr/bin/env python3
"""Generate the synthetic detection fixtures under windows/tests/fixtures/.

Each fixture is a procedurally rendered board screenshot (PIL) plus a JSON
ground truth with the exact board rectangle, size, full bonus map, start
cell, board letters and rack the detector must report. These stand in for
real screenshots in CI: the real ones are personal and are never committed.

Two visual styles are rendered, matching the two games the detector is
built for: a light "wwf" style (coloured bonus cells with white labels,
orange tiles, yellow rack) and a dark "scrabble" style (grey cells,
blue/pink/red bonus cells, cream tiles). Bonus layouts for the 11x11 and
15x15 fixtures are the known layouts from shared/vectors.json (so the
fingerprint path is exercised); the 13x13 and 9x9 fixtures use random
symmetric layouts (so visible-cell classification is proven on its own).

    python3 windows/tools/gen_fixtures.py
"""
import json
import os
import random
import sys

from PIL import Image, ImageDraw, ImageFont

FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
HERE = os.path.dirname(__file__)
OUT = os.path.join(HERE, "..", "tests", "fixtures")

WWF = dict(
    page=(23, 78, 140), panel=(168, 196, 224), gap=(168, 196, 224),
    empty=(226, 232, 240), TL=(108, 174, 94), TW=(242, 152, 44),
    DW=(213, 96, 86), DL=(58, 128, 199), start=(126, 92, 178),
    tile=(246, 172, 62), tile_text=(64, 42, 24), rack=(250, 206, 82),
    label=(255, 255, 255),
)
DARK = dict(
    page=(22, 23, 34), panel=(22, 23, 34), gap=(38, 40, 52),
    empty=(176, 181, 192), TL=(17, 99, 163), TW=(213, 44, 49),
    DW=(241, 169, 175), DL=(124, 179, 214), start=(126, 92, 178),
    tile=(246, 228, 175), tile_text=(24, 24, 24), rack=(246, 228, 175),
    label=(255, 255, 255),
)

VALUES = dict(A=1, B=4, C=4, D=2, E=1, F=4, G=3, H=3, I=1, J=10, K=5, L=2,
              M=4, N=2, O=1, P=4, Q=10, R=1, S=1, T=1, U=2, V=5, W=4, X=8,
              Y=3, Z=10)


def font(size):
    return ImageFont.truetype(FONT, size)


def draw_centered(d, box, text, fnt, fill):
    x0, y0, x1, y1 = box
    bb = d.textbbox((0, 0), text, font=fnt)
    w, h = bb[2] - bb[0], bb[3] - bb[1]
    d.text(((x0 + x1 - w) / 2 - bb[0], (y0 + y1 - h) / 2 - bb[1]), text, font=fnt, fill=fill)


def random_layout(rng, n, count=30):
    cells = {}
    types = ["DL", "TL", "DW", "TW"]
    tries = 0
    while len(cells) < count and tries < 500:
        tries += 1
        r, c = rng.randrange(n), rng.randrange(n)
        if (r, c) in cells or (r == n // 2 and c == n // 2):
            continue
        t = types[rng.randrange(len(types))]
        for (rr, cc) in {(r, c), (c, r), (n - 1 - r, c), (r, n - 1 - c),
                         (n - 1 - r, n - 1 - c), (n - 1 - c, n - 1 - r),
                         (c, n - 1 - r), (n - 1 - c, r)}:
            cells[(rr, cc)] = t
    return cells


def render(fid, style, n, bonuses, start, tiles, rack, seed, bonus_check,
           mini_row=False, chrome=False):
    """tiles: dict (r,c)->letter. rack: string with '?' for an empty slot."""
    rng = random.Random(seed)
    pitch = rng.choice([38, 44, 52, 60])
    board_px = pitch * n
    margin_l = rng.randrange(60, 300)
    margin_t = rng.randrange(60, 260)
    if chrome:
        # Room for the toolbar band two pitches above the board.
        margin_t = max(margin_t, 2 * pitch + 40)
    rack_tile = int(pitch * (1.7 if style is WWF else 1.3))
    rack_gap = 6
    rack_w = rack_tile * 7 + rack_gap * 6
    W = margin_l + max(board_px, rack_w) + rng.randrange(60, 320)
    if chrome:
        # Room for the side panel two pitches right of the board.
        W = max(W, margin_l + board_px + 2 * pitch + 180)
    H = margin_t + board_px + rack_tile + rng.randrange(90, 200)
    img = Image.new("RGB", (W, H), style["page"])
    d = ImageDraw.Draw(img)
    # distractors: muted rectangles/circles elsewhere on the page
    for _ in range(14):
        x, y = rng.randrange(W - 120), rng.randrange(H - 80)
        col = tuple(max(0, min(255, v + rng.randrange(-25, 25))) for v in style["page"])
        if rng.random() < 0.5:
            d.rectangle([x, y, x + rng.randrange(30, 120), y + rng.randrange(20, 70)], fill=col)
        else:
            d.ellipse([x, y, x + 40, y + 40], fill=col)
    bx, by = margin_l, margin_t
    d.rectangle([bx - 6, by - 6, bx + board_px + 6, by + board_px + 6], fill=style["panel"])
    gap = 3
    lab_f = font(int(pitch * 0.34))
    tile_f = font(int(pitch * 0.52))
    sub_f = font(int(pitch * 0.22))
    for r in range(n):
        for c in range(n):
            x0, y0 = bx + c * pitch + gap // 2, by + r * pitch + gap // 2
            x1, y1 = bx + (c + 1) * pitch - gap // 2, by + (r + 1) * pitch - gap // 2
            if (r, c) in tiles:
                d.rounded_rectangle([x0, y0, x1, y1], 4, fill=style["tile"])
                draw_centered(d, (x0, y0, x1, y1), tiles[(r, c)], tile_f, style["tile_text"])
                d.text((x1 - pitch * 0.26, y0 + 1), str(VALUES[tiles[(r, c)]]),
                       font=sub_f, fill=style["tile_text"])
            elif (r, c) == start:
                d.rounded_rectangle([x0, y0, x1, y1], 4, fill=style["start"])
                draw_centered(d, (x0, y0, x1, y1), "+", font(int(pitch * 0.6)), style["label"])
            elif (r, c) in bonuses:
                t = bonuses[(r, c)]
                d.rounded_rectangle([x0, y0, x1, y1], 4, fill=style[t])
                draw_centered(d, (x0, y0, x1, y1), t, lab_f, style["label"])
            else:
                d.rounded_rectangle([x0, y0, x1, y1], 4, fill=style["empty"])
    # rack row below the board
    rx = bx + (board_px - rack_w) // 2 if rack_w <= board_px else bx
    ry = by + board_px + rng.randrange(int(pitch * 0.5), int(pitch * 1.1))
    for i, ch in enumerate(rack):
        x0 = rx + i * (rack_tile + rack_gap)
        d.rounded_rectangle([x0, ry, x0 + rack_tile, ry + rack_tile], 6, fill=style["rack"])
        if ch != "?":
            rf = font(int(rack_tile * 0.52))
            draw_centered(d, (x0, ry, x0 + rack_tile, ry + rack_tile), ch, rf, style["tile_text"])
            d.text((x0 + rack_tile - int(rack_tile * 0.24), ry + 2), str(VALUES[ch]),
                   font=font(int(rack_tile * 0.2)), fill=style["tile_text"])
    if mini_row:
        # a smaller row of tiles off to the right (like a turn-history strip)
        mx = bx + board_px + 40
        mt = ry + 4
        small = int(pitch * 0.65)
        for i, ch in enumerate("DAUNT"):
            x0 = mx + i * (small + 3)
            if x0 + small >= W - 10:
                break
            d.rounded_rectangle([x0, mt, x0 + small, mt + small], 3, fill=style["tile"])
            draw_centered(d, (x0, mt, x0 + small, mt + small), ch, font(int(small * 0.5)),
                          style["tile_text"])
    if chrome:
        # Browser-chrome / side-panel edges in the shape of issue #33:
        # a strong full-width horizontal edge exactly two pitches above
        # the board (a toolbar's lower edge), NO edge one pitch above
        # the board, a strong vertical edge two pitches right of the
        # board (a side panel's border), and a weaker partial-height
        # vertical edge one pitch right (panel content). A lattice
        # scorer that ignores its weakest lines extends the board over
        # these and reports 17x17; the ground truth stays 15x15.
        edge_y = by - 2 * pitch
        d.rectangle([0, edge_y - pitch // 2, W - 1, edge_y], fill=(96, 100, 118))
        panel_x = bx + board_px + 2 * pitch
        d.rectangle([panel_x, by + pitch, panel_x + 150, by + board_px],
                    fill=(44, 46, 60))
        weak_x = bx + board_px + pitch
        d.rectangle([weak_x, by + board_px // 4, weak_x + 3,
                     by + (3 * board_px) // 4], fill=(120, 126, 146))
    os.makedirs(OUT, exist_ok=True)
    img.save(os.path.join(OUT, fid + ".png"))
    board = ["".join(tiles.get((r, c), ".") for c in range(n)) for r in range(n)]
    truth = dict(
        id=fid, size=n,
        rect=[bx, by, bx + board_px, by + board_px],
        start=list(start), board=board,
        bonuses=[dict(row=r, col=c, type=t) for (r, c), t in sorted(bonuses.items())],
        rack="".join(ch for ch in rack if ch != "?"),
        rackDisplay=rack,
        bonusCheck=bonus_check,
    )
    with open(os.path.join(OUT, fid + ".json"), "w") as f:
        json.dump(truth, f, indent=1)
    print("wrote", fid, "pitch", pitch, "canvas", (W, H))


def load_layout(vec_id):
    with open(os.path.join(HERE, "..", "..", "shared", "vectors.json")) as f:
        vecs = {v["id"]: v for v in json.load(f)["vectors"]}
    v = vecs[vec_id]
    return {(b["row"], b["col"]): b["type"] for b in v["bonuses"]}, tuple(v["start"])


def main():
    rng = random.Random(20261128)
    wwf_bonuses, wwf_start = load_layout("real-wwf-empty-11x11")
    scr_bonuses, scr_start = load_layout("real-playscrabble-daunt-15x15")

    tiles = {}
    for word, (r, c), dr, dc in [("JOBS", (2, 0), 1, 0), ("SWORDS", (5, 0), 0, 1),
                                 ("NEXT", (8, 2), 0, 1), ("AVES", (6, 3), 1, 0)]:
        for i, ch in enumerate(word):
            tiles[(r + dr * i, c + dc * i)] = ch
    render("synth-wwf-11", WWF, 11, wwf_bonuses, wwf_start, tiles,
           "KOUDTIA", 11, "full")

    tiles = {}
    for i, ch in enumerate("DAUNT"):
        tiles[(7, 6 + i)] = ch
    for i, ch in enumerate("POKE"):
        tiles[(5 + i, 9)] = ch
    render("synth-scrabble-15", DARK, 15, scr_bonuses, scr_start, tiles,
           "UOOEQKP", 15, "full", mini_row=True)

    lay13 = random_layout(rng, 13)
    tiles = {}
    for word, (r, c), dr, dc in [("TRAIN", (3, 3), 0, 1), ("HOUSE", (6, 5), 1, 0),
                                 ("PLUM", (9, 2), 0, 1)]:
        for i, ch in enumerate(word):
            tiles[(r + dr * i, c + dc * i)] = ch
    render("synth-wwf-13-random", WWF, 13, lay13, (6, 6), tiles,
           "EANBOT?", 13, "visible")

    lay9 = random_layout(rng, 9, count=18)
    render("synth-dark-9-random", DARK, 9, lay9, (4, 4), {},
           "QZAEIOU", 9, "full")

    # Issue #33 regression shape: a lone first word on a 15x15 board
    # (WAIST down column H, as in the real frame) surrounded by
    # browser-chrome and side-panel edges two cells out.
    tiles = {}
    for i, ch in enumerate("WAIST"):
        tiles[(4 + i, 7)] = ch
    render("synth-scrabble-15-chrome", DARK, 15, scr_bonuses, scr_start,
           tiles, "EAATDKO", 17, "full", chrome=True)

    # Letter-classifier generalisation fixture (issue #37): rendered in
    # Roboto Slab Bold (Google Fonts, OFL), a family the classifier's
    # training manifest holds out entirely, so this fixture keeps
    # measuring font generalisation in CI. Skipped when the font is not
    # available locally (the committed PNG/JSON are the test inputs).
    global FONT
    heldout_font = os.environ.get(
        "WH_HELDOUT_FONT",
        os.path.expanduser("~/.cache/words-helper-fonts/RobotoSlab-Bold.ttf"))
    if os.path.exists(heldout_font):
        saved = FONT
        FONT = heldout_font
        tiles = {}
        for i, ch in enumerate("STONE"):
            tiles[(4 + i, 7)] = ch
        render("synth-scrabble-15-heldout", DARK, 15, scr_bonuses, scr_start,
               tiles, "BRIGHTS", 19, "full")
        FONT = saved
    else:
        print(f"note: held-out font not found, skipping heldout fixture ({heldout_font})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
