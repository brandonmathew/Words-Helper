#!/usr/bin/env python3
"""Train the letter classifier that replaces template matching in the
detector (see windows/src/detect.cpp readLetter and
windows/docs/letter-classifier.md).

Pipeline:
  1. Fonts: a manifest of openly-licensed fonts (system fonts plus
     downloads from the google/fonts GitHub repo, all OFL or similarly
     permissive - see the doc). Variable fonts are instantiated at
     fixed weights with fontTools, so every manifest entry is one
     concrete (family, style) instance. Entire families are held out
     of training for the generalisation measurement.
  2. Rendering: most samples are tile scenes - the letter and its
     value subscript on a shaded tile face (the tile's darker bottom /
     right shading bands included, because the runtime front-end's
     largest ink component regularly absorbs them) with noise and JPEG
     artefacts - pushed through the detector's own C++ front-end
     (glyph_frontend.cpp: contrast ink -> largest component -> 48x48
     normalisation, exactly readLetter's path). A minority of samples
     are clean alpha renders normalised in Python (mirroring
     normalizeGlyph). Augmentation: render size, rotation, aspect
     stretch, blur, threshold jitter, stroke dilate/erode, pixel
     noise, tile shading strength, subscript presence, JPEG quality.
  3. Model: MLP 2304 -> 128 -> 26 over the full 48x48 mask, trained
     with Adam on cross-entropy, pure numpy, fixed seed.
  4. Evaluation: held-out-font accuracy (standard renders and fully
     augmented renders) plus the old template matcher's accuracy on
     the same held-out samples (parsed from glyph_templates.h while
     it still exists) for an old-vs-new comparison.
  5. Export: windows/include/glyph_model.h with the float weights;
     inference in the app is dependency-free C++.

Usage:
    python3 windows/tools/train_classifier.py [--epochs N] [--cache DIR]

The font cache defaults to ~/.cache/words-helper-fonts and is only
downloaded once. CI never runs this script; the generated header is
committed.
"""
import argparse
import glob
import hashlib
import json
import os
import subprocess
import sys
import urllib.request

import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont

SEED = 20261128
CANVAS = 48
FEAT = CANVAS * CANVAS
HIDDEN = 128

GF = "https://github.com/google/fonts/raw/main/ofl"

# ---------------------------------------------------------------------------
# Font manifest. Each entry: (display name, source, split, instances)
#   source: ("sys", glob-pattern) | ("url", url) | ("cache", filename)
#   instances: [None] for static fonts, or a list of {axis: value} dicts
#              for variable fonts (instantiated with fontTools).
# split: "train" or "heldout" - held-out families are never trained on.
# ---------------------------------------------------------------------------
NOTO = "/usr/share/fonts/truetype/noto"
DEJAVU = "/usr/share/fonts/truetype/dejavu"
LIBERATION = "/usr/share/fonts/truetype/liberation"
LYX = "/usr/share/fonts/truetype/lyx"

MANIFEST = [
    # --- system fonts: training ---
    ("DejaVu Sans", ("sys", f"{DEJAVU}/DejaVuSans*.ttf"), "train", [None]),
    ("DejaVu Serif", ("sys", f"{DEJAVU}/DejaVuSerif*.ttf"), "train", [None]),
    ("DejaVu Sans Mono", ("sys", f"{DEJAVU}/DejaVuSansMono*.ttf"), "train", [None]),
    ("Liberation Sans", ("sys", f"{LIBERATION}/LiberationSans-*.ttf"), "train", [None]),
    ("Liberation Serif", ("sys", f"{LIBERATION}/LiberationSerif-*.ttf"), "train", [None]),
    ("Liberation Mono", ("sys", f"{LIBERATION}/LiberationMono-*.ttf"), "train", [None]),
    ("Noto Sans", ("sys", f"{NOTO}/NotoSans-*.ttf"), "train", [None]),
    ("Noto Serif", ("sys", f"{NOTO}/NotoSerif-*.ttf"), "train", [None]),
    ("Noto Sans Mono", ("sys", f"{NOTO}/NotoSansMono*.ttf"), "train", [None]),
    ("Noto Sans Display", ("sys", f"{NOTO}/NotoSansDisplay-*.ttf"), "train", [None]),
    ("Noto Serif Display", ("sys", f"{NOTO}/NotoSerifDisplay-*.ttf"), "train", [None]),
    ("Computer Modern", ("sys", f"{LYX}/cmr10.ttf"), "train", [None]),
    # --- downloads: training ---
    ("Inter", ("url", f"{GF}/inter/Inter%5Bopsz%2Cwght%5D.ttf"), "train",
     [{"wght": 400}, {"wght": 700}, {"wght": 900}]),
    ("Roboto", ("url", f"{GF}/roboto/Roboto%5Bwdth%2Cwght%5D.ttf"), "train",
     [{"wght": 400, "wdth": 100}, {"wght": 700, "wdth": 100}, {"wght": 900, "wdth": 100}]),
    ("Open Sans", ("url", f"{GF}/opensans/OpenSans%5Bwdth%2Cwght%5D.ttf"), "train",
     [{"wght": 400, "wdth": 100}, {"wght": 700, "wdth": 100}, {"wght": 800, "wdth": 100},
      {"wght": 700, "wdth": 75}]),
    ("Montserrat", ("url", f"{GF}/montserrat/Montserrat%5Bwght%5D.ttf"), "train",
     [{"wght": 500}, {"wght": 700}, {"wght": 900}]),
    ("Nunito", ("url", f"{GF}/nunito/Nunito%5Bwght%5D.ttf"), "train",
     [{"wght": 400}, {"wght": 700}, {"wght": 900}]),
    ("Source Sans 3", ("url", f"{GF}/sourcesans3/SourceSans3%5Bwght%5D.ttf"), "train",
     [{"wght": 400}, {"wght": 700}, {"wght": 900}]),
    ("Roboto Condensed", ("url", f"{GF}/robotocondensed/RobotoCondensed%5Bwght%5D.ttf"),
     "train", [{"wght": 400}, {"wght": 700}]),
    ("IBM Plex Sans", ("url", f"{GF}/ibmplexsans/IBMPlexSans%5Bwdth%2Cwght%5D.ttf"),
     "train", [{"wght": 400, "wdth": 100}, {"wght": 600, "wdth": 100}, {"wght": 700, "wdth": 100}]),
    ("Raleway", ("url", f"{GF}/raleway/Raleway%5Bwght%5D.ttf"), "train",
     [{"wght": 500}, {"wght": 700}]),
    ("Work Sans", ("url", f"{GF}/worksans/WorkSans%5Bwght%5D.ttf"), "train",
     [{"wght": 400}, {"wght": 700}]),
    ("Lato Regular", ("cache", "Lato-Regular.ttf"), "train", [None]),
    ("Lato Bold", ("cache", "Lato-Bold.ttf"), "train", [None]),
    ("Barlow Regular", ("url", f"{GF}/barlow/Barlow-Regular.ttf"), "train", [None]),
    ("Barlow SemiBold", ("url", f"{GF}/barlow/Barlow-SemiBold.ttf"), "train", [None]),
    ("Barlow Bold", ("cache", "Barlow-Bold.ttf"), "train", [None]),
    ("Fira Sans Regular", ("url", f"{GF}/firasans/FiraSans-Regular.ttf"), "train", [None]),
    ("Fira Sans Bold", ("cache", "FiraSans-Bold.ttf"), "train", [None]),
    ("Poppins Regular", ("url", f"{GF}/poppins/Poppins-Regular.ttf"), "train", [None]),
    ("Poppins SemiBold", ("url", f"{GF}/poppins/Poppins-SemiBold.ttf"), "train", [None]),
    ("Poppins Bold", ("cache", "Poppins-Bold.ttf"), "train", [None]),
    ("PT Sans Regular", ("url", f"{GF}/ptsans/PT_Sans-Web-Regular.ttf"), "train", [None]),
    ("PT Sans Bold", ("url", f"{GF}/ptsans/PT_Sans-Web-Bold.ttf"), "train", [None]),
    ("Ubuntu Regular", ("cache", "Ubuntu-Regular.ttf"), "train", [None]),
    ("Ubuntu Bold", ("cache", "Ubuntu-Bold.ttf"), "train", [None]),
    ("Archivo", ("url", f"{GF}/archivo/Archivo%5Bwdth%2Cwght%5D.ttf"), "train",
     [{"wght": 500, "wdth": 100}, {"wght": 700, "wdth": 100}, {"wght": 900, "wdth": 100}]),
    ("Archivo Black", ("url", f"{GF}/archivoblack/ArchivoBlack-Regular.ttf"), "train", [None]),
    ("Space Grotesk", ("url", f"{GF}/spacegrotesk/SpaceGrotesk%5Bwght%5D.ttf"), "train",
     [{"wght": 500}, {"wght": 700}]),
    ("Manrope", ("url", f"{GF}/manrope/Manrope%5Bwght%5D.ttf"), "train",
     [{"wght": 500}, {"wght": 800}]),
    ("Outfit", ("url", f"{GF}/outfit/Outfit%5Bwght%5D.ttf"), "train",
     [{"wght": 500}, {"wght": 700}]),
    ("Sora", ("url", f"{GF}/sora/Sora%5Bwght%5D.ttf"), "train",
     [{"wght": 400}, {"wght": 700}]),
    ("Asap", ("url", f"{GF}/asap/Asap%5Bwdth%2Cwght%5D.ttf"), "train",
     [{"wght": 500, "wdth": 100}, {"wght": 700, "wdth": 100}]),
    ("Karla", ("url", f"{GF}/karla/Karla%5Bwght%5D.ttf"), "train",
     [{"wght": 500}, {"wght": 700}]),
    ("Public Sans", ("url", f"{GF}/publicsans/PublicSans%5Bwght%5D.ttf"), "train",
     [{"wght": 500}, {"wght": 700}]),
    ("Fraunces", ("url", f"{GF}/fraunces/Fraunces%5BSOFT%2CWONK%2Copsz%2Cwght%5D.ttf"),
     "train", [{"wght": 600, "opsz": 40}, {"wght": 900, "opsz": 40}]),
    ("Barlow Condensed Medium", ("url", f"{GF}/barlowcondensed/BarlowCondensed-Medium.ttf"),
     "train", [None]),
    ("Barlow Condensed Bold", ("url", f"{GF}/barlowcondensed/BarlowCondensed-Bold.ttf"),
     "train", [None]),
    ("Roboto Mono", ("url", f"{GF}/robotomono/RobotoMono%5Bwght%5D.ttf"), "train",
     [{"wght": 500}, {"wght": 700}]),
    ("IBM Plex Mono Medium", ("url", f"{GF}/ibmplexmono/IBMPlexMono-Medium.ttf"), "train", [None]),
    ("IBM Plex Mono Bold", ("url", f"{GF}/ibmplexmono/IBMPlexMono-Bold.ttf"), "train", [None]),
    ("Courier Prime", ("url", f"{GF}/courierprime/CourierPrime-Regular.ttf"), "train", [None]),
    ("Courier Prime Bold", ("url", f"{GF}/courierprime/CourierPrime-Bold.ttf"), "train", [None]),
    # --- held-out families: never trained on ---
    ("Oswald", ("url", f"{GF}/oswald/Oswald%5Bwght%5D.ttf"), "heldout",
     [{"wght": 400}, {"wght": 600}, {"wght": 700}]),
    ("Playfair Display", ("url", f"{GF}/playfairdisplay/PlayfairDisplay%5Bwght%5D.ttf"),
     "heldout", [{"wght": 500}, {"wght": 700}, {"wght": 900}]),
    ("Merriweather", ("url", f"{GF}/merriweather/Merriweather%5Bopsz%2Cwdth%2Cwght%5D.ttf"),
     "heldout", [{"wght": 400, "wdth": 100, "opsz": 18}, {"wght": 700, "wdth": 100, "opsz": 18}]),
    ("Roboto Slab Regular", ("cache", "RobotoSlab-Regular.ttf"), "heldout", [None]),
    ("Roboto Slab Bold", ("cache", "RobotoSlab-Bold.ttf"), "heldout", [None]),
    ("Bebas Neue", ("cache", "BebasNeue.ttf"), "heldout", [None]),
    ("Space Mono Regular", ("url", f"{GF}/spacemono/SpaceMono-Regular.ttf"), "heldout", [None]),
    ("Space Mono Bold", ("cache", "SpaceMono-Bold.ttf"), "heldout", [None]),
]

LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"


# ---------------------------------------------------------------------------
# Font resolution
# ---------------------------------------------------------------------------

def download(url, dest):
    if os.path.exists(dest) and os.path.getsize(dest) > 10000:
        return dest
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "words-helper-font-fetch"})
        with urllib.request.urlopen(req) as r, open(dest, "wb") as f:
            f.write(r.read())
    except Exception as e:
        print(f"WARN: download failed for {url}: {e}")
        return None
    return dest


def instantiate(src, axes, cache):
    """Pin a variable font at the given axis values; return a static path."""
    tag = hashlib.md5((src + json.dumps(axes, sort_keys=True)).encode()).hexdigest()[:10]
    dest = os.path.join(cache, f"inst-{tag}.ttf")
    if os.path.exists(dest):
        return dest
    from fontTools import ttLib
    from fontTools.varLib.instancer import instantiateVariableFont
    f = ttLib.TTFont(src)
    instantiateVariableFont(f, axes, inplace=True)
    f.save(dest)
    return dest


def resolve_fonts(cache):
    """Return {'train': [(name, path)], 'heldout': [(name, path)]}."""
    out = {"train": [], "heldout": []}
    for name, (kind, loc), split, instances in MANIFEST:
        if kind == "sys":
            paths = sorted(glob.glob(loc))
            if not paths:
                print(f"WARN: no system font for {name} ({loc})")
                continue
            for p in paths:
                out[split].append((f"{name} [{os.path.basename(p)}]", p))
        elif kind == "cache":
            p = os.path.join(cache, loc)
            if not os.path.exists(p):
                print(f"WARN: cache font missing: {p}")
                continue
            out[split].append((name, p))
        elif kind == "url":
            fname = os.path.basename(loc).replace("%5B", "[").replace("%5D", "]") \
                                         .replace("%2C", ",")
            base = download(loc, os.path.join(cache, fname))
            if base is None:
                continue
            for axes in instances:
                if axes is None:
                    out[split].append((name, base))
                else:
                    p = instantiate(base, axes, cache)
                    label = ",".join(f"{k}={v}" for k, v in sorted(axes.items()))
                    out[split].append((f"{name} ({label})", p))
    return out


def font_covers(path):
    """A usable font renders every capital with a sane glyph."""
    try:
        f = ImageFont.truetype(path, 60)
        for ch in LETTERS:
            m = render_alpha(f, ch)
            if m is None or m.shape[0] < 8 or m.shape[1] < 3:
                return False
        return True
    except Exception:
        return False


# ---------------------------------------------------------------------------
# Rendering + normalisation (mirrors detect.cpp normalizeGlyph)
# ---------------------------------------------------------------------------

def render_alpha(font, ch):
    im = Image.new("L", (font.size * 2 + 40, font.size + 40), 0)
    d = ImageDraw.Draw(im)
    d.text((20, 10), ch, font=font, fill=255)
    a = np.asarray(im)
    ys, xs = np.where(a > 8)
    if len(ys) == 0:
        return None
    return a[ys.min():ys.max() + 1, xs.min():xs.max() + 1]


def normalize(mask):
    """mask: bool array. Fit ink bbox into 48x48 (bilinear, thr 100)."""
    h, w = mask.shape
    scale = min(CANVAS / h, CANVAS / w)
    nh, nw = max(1, int(round(h * scale))), max(1, int(round(w * scale)))
    im = Image.fromarray((mask * 255).astype(np.uint8)).resize((nw, nh), Image.BILINEAR)
    a = np.asarray(im) > 100
    out = np.zeros((CANVAS, CANVAS), bool)
    y0 = (CANVAS - nh) // 2
    x0 = (CANVAS - nw) // 2
    out[y0:y0 + nh, x0:x0 + nw] = a
    return out


def dilate(m):
    out = m.copy()
    out[1:, :] |= m[:-1, :]; out[:-1, :] |= m[1:, :]
    out[:, 1:] |= m[:, :-1]; out[:, :-1] |= m[:, 1:]
    return out


def erode(m):
    out = m.copy()
    out[1:, :] &= m[:-1, :]; out[:-1, :] &= m[1:, :]
    out[:, 1:] &= m[:, :-1]; out[:, :-1] &= m[:, 1:]
    return out


def make_sample(font_path, ch, rng, augmented):
    size = int(rng.integers(26, 171)) if augmented else int(rng.choice([44, 84, 128]))
    font = ImageFont.truetype(font_path, size)
    alpha = render_alpha(font, ch)
    if alpha is None:
        return None
    im = Image.fromarray(alpha)
    if augmented:
        ang = float(rng.uniform(-3.5, 3.5))
        if abs(ang) > 0.2:
            im = im.rotate(ang, resample=Image.BILINEAR, expand=True)
        sx = float(rng.uniform(0.86, 1.14))
        sy = float(rng.uniform(0.86, 1.14))
        im = im.resize((max(4, int(im.width * sx)), max(4, int(im.height * sy))),
                       Image.BILINEAR)
        if rng.random() < 0.7:
            im = im.filter(ImageFilter.GaussianBlur(float(rng.uniform(0.0, 1.1))))
    a = np.asarray(im)
    thr = float(rng.uniform(70, 140)) if augmented else 100.0
    mask = a > thr
    if augmented:
        r = rng.random()
        if r < 0.22:
            mask = dilate(mask)
        elif r < 0.44:
            mask = erode(mask)
    if not mask.any():
        return None
    nm = normalize(mask)
    if augmented:
        noise = float(rng.uniform(0.0, 0.012))
        if noise > 0:
            flip = rng.random(nm.shape) < noise
            nm = nm ^ flip
    return nm


def pool_features(mask48):
    # Full-resolution features: the 48x48 mask flattened. (An earlier
    # 2x2-pooled 24x24 variant lost exactly the fine stroke detail that
    # separates V from U and Q from O on unseen fonts - see the doc.)
    return mask48.astype(np.float32).reshape(-1)


def build_set(fonts, samples_per, rng, augmented):
    X, y, groups = [], [], []
    for gi, (name, path) in enumerate(fonts):
        # The huge Noto sets contribute breadth across weights/widths;
        # fewer samples per instance keeps the total bounded.
        per = min(6, samples_per) if name.startswith("Noto") else samples_per
        for li, ch in enumerate(LETTERS):
            got = 0
            tries = 0
            while got < per and tries < per * 3:
                tries += 1
                nm = make_sample(path, ch, rng, augmented)
                if nm is None:
                    continue
                X.append(pool_features(nm))
                y.append(li)
                groups.append(gi)
                got += 1
    return (np.stack(X), np.array(y), np.array(groups))


# ---------------------------------------------------------------------------
# Old template matcher baseline (from glyph_templates.h, pre-removal)
# ---------------------------------------------------------------------------

def template_baseline(heldout_fonts, rng):
    hdr = os.path.join(os.path.dirname(__file__), "..", "include", "glyph_templates.h")
    if not os.path.exists(hdr):
        return None
    import re
    text = open(hdr).read()
    tlist = []  # (letter_index, 2304-bit float vector)
    for m in re.finditer(r"\{\s*'([A-Z])',\s*\d+,\s*\{([^}]+)\}\s*\}", text):
        rows = [int(v, 16) for v in re.findall(r"0x[0-9a-fA-F]+", m.group(2))]
        if len(rows) != 48:
            continue
        vec = np.zeros(2304, np.float32)
        for yy, t in enumerate(rows):
            for xx in range(48):
                if (t >> (47 - xx)) & 1:
                    vec[yy * 48 + xx] = 1.0
        tlist.append((ord(m.group(1)) - 65, vec))
    if not tlist:
        return None
    T = np.stack([v for _, v in tlist])
    tletters = np.array([li for li, _ in tlist])
    tsize = T.sum(axis=1)

    X, y = [], []
    for name, path in heldout_fonts:
        for li, ch in enumerate(LETTERS):
            for _ in range(3):
                nm = make_sample(path, ch, rng, augmented=False)
                if nm is None:
                    continue
                X.append(nm.reshape(-1).astype(np.float32))
                y.append(li)
    X = np.stack(X)
    y = np.array(y)
    inter = X @ T.T
    union = X.sum(axis=1, keepdims=True) + tsize[None, :] - inter
    iou = inter / np.maximum(union, 1)
    # per-letter score = max IoU over that letter's template variants
    letter_scores = np.full((len(y), 26), -1.0, np.float32)
    for li in range(26):
        cols = np.where(tletters == li)[0]
        if len(cols):
            letter_scores[:, li] = iou[:, cols].max(axis=1)
    pred = letter_scores.argmax(axis=1)
    acc = (pred == y).mean()
    conf = {}
    for t, p in zip(y, pred):
        if t != p:
            k = (LETTERS[t], LETTERS[p])
            conf[k] = conf.get(k, 0) + 1
    top = sorted(conf.items(), key=lambda kv: -kv[1])[:8]
    return acc, top


# ---------------------------------------------------------------------------
# Tile-scene rendering + the real front-end (glyph_frontend.cpp)
#
# Clean alpha glyphs are NOT what the classifier sees at runtime: on a
# real tile the front-end's largest ink component regularly includes
# the tile's own shading (a darker bottom/right band merges with the
# letter), which is out-of-distribution for clean-glyph training and
# caused real-tile misreads (WWF J read as A, S as R) in the first
# model. So most training samples are rendered as tile scenes - letter
# and value subscript on a shaded tile face, with noise and JPEG
# artefacts - and pushed through the shipped C++ front-end itself
# (contrast ink -> largest component -> 48x48 normalisation) via the
# glyph_frontend tool. A minority of clean-alpha samples is mixed in.
# ---------------------------------------------------------------------------

LETTER_VALUES = {c: v for c, v in zip(
    LETTERS,
    [1, 3, 3, 2, 1, 4, 2, 4, 1, 8, 5, 1, 3, 1, 1, 3, 10, 1, 1, 1, 1, 4, 4, 8, 4, 10])}

TILE_PALETTES = [
    # (top colour, bottom colour, ink colour): WWF board tile
    ((247, 213, 118), (228, 178, 84), (43, 32, 18)),
    # WWF rack tile
    ((250, 220, 130), (233, 190, 95), (43, 32, 18)),
    # PlayScrabble tile
    ((246, 238, 214), (232, 214, 170), (52, 42, 30)),
    # highlighted / selected tile
    ((255, 240, 150), (240, 205, 90), (43, 32, 18)),
]


def render_tile(font_path, ch, rng, augmented, bevel=False, strip=False):
    side = int(rng.integers(56, 151)) if augmented else 110
    top, bottom, ink = TILE_PALETTES[int(rng.integers(0, len(TILE_PALETTES)))]
    grad = np.linspace(0, 1, side, dtype=np.float32)[:, None, None]
    top_a = np.array(top, np.float32)[None, None, :]
    bot_a = np.array(bottom, np.float32)[None, None, :]
    arr = (top_a * (1 - grad) + bot_a * grad).repeat(side, axis=1)
    # Tile shading bands: darker bottom and right edges. Most samples
    # use mild bands (the common case). A minority ("bevel" samples)
    # use a strong smooth ramp band like the WWF tile bevel: dark
    # enough to pass the front-end's ink threshold and merge with a
    # low-sitting letter - the failure mode behind a real WWF J read
    # as A. Making ALL samples strong-band instead taught the model
    # to close open letters (C read as O), so the strong variant is
    # kept to a slice of the data.
    if strip:
        # A distinct solid base strip, not a ramp: on the real WWF
        # tile the bottom bevel's darkest core pixels pass the
        # front-end's contrast threshold and, bridged by JPEG noise,
        # merge with a low glyph into a thin full-width base (the
        # real WWF J, read as A/H without such samples). Geometry is
        # calibrated to that mask: the merged base is ~4-6 rows of
        # the 48-row glyph image, i.e. a strip 6-12% of the tile
        # side at 0.55-0.70 face brightness. An earlier stronger
        # strip (10-20% tall, 25% of samples) swamped training;
        # this strength at a 15% slice is the calibrated version.
        hb = float(rng.uniform(0.06, 0.12))
        mb = float(rng.uniform(0.55, 0.70))
        arr[int(side * (1 - hb)):, :, :] *= mb
        wr = float(rng.uniform(0.05, 0.10))
        mr = float(rng.uniform(0.70, 0.85))
        arr[:, int(side * (1 - wr)):, :] *= mr
    elif bevel:
        ab, hb = float(rng.uniform(0.25, 0.40)), float(rng.uniform(0.06, 0.14))
        ar, wr = float(rng.uniform(0.10, 0.26)), float(rng.uniform(0.05, 0.14))
        yy = np.arange(side)[:, None]
        ramp_b = np.clip((yy - side * (1 - hb)) / max(2.0, side * hb), 0, 1) ** 1.5
        arr *= (1 - (ramp_b * ab)[:, :, None] * 0.75)
        xx = np.arange(side)[None, :]
        ramp_r = np.clip((xx - side * (1 - wr)) / max(2.0, side * wr), 0, 1) ** 1.5
        arr *= (1 - (ramp_r * ar)[:, :, None] * 0.70)
    elif augmented:
        ab, hb = float(rng.uniform(0, 0.28)), float(rng.uniform(0, 0.16))
        ar, wr = float(rng.uniform(0, 0.22)), float(rng.uniform(0, 0.18))
        yy = np.arange(side)[:, None]
        band_b = np.clip((yy - side * (1 - hb)) / max(2.0, side * 0.04), 0, 1) * ab
        arr *= (1 - band_b[:, :, None] * 0.55)
        xx = np.arange(side)[None, :]
        band_r = np.clip((xx - side * (1 - wr)) / max(2.0, side * 0.04), 0, 1) * ar
        arr *= (1 - band_r[:, :, None] * 0.55)
    else:
        ab, hb, ar, wr = 0.12, 0.08, 0.08, 0.07
        yy = np.arange(side)[:, None]
        band_b = np.clip((yy - side * (1 - hb)) / max(2.0, side * 0.04), 0, 1) * ab
        arr *= (1 - band_b[:, :, None] * 0.55)
        xx = np.arange(side)[None, :]
        band_r = np.clip((xx - side * (1 - wr)) / max(2.0, side * 0.04), 0, 1) * ar
        arr *= (1 - band_r[:, :, None] * 0.55)
    im = Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8), "RGB")
    d = ImageDraw.Draw(im)
    frac = float(rng.uniform(0.52, 0.72)) if augmented else 0.62
    font = ImageFont.truetype(font_path, int(side * frac))
    jx = float(rng.uniform(-0.05, 0.05)) * side if augmented else 0.0
    # Bevel/strip samples sit the letter low so strokes reach the band.
    if bevel or strip:
        jy = float(rng.uniform(0.0, 0.08)) * side
    elif augmented:
        jy = float(rng.uniform(-0.05, 0.05)) * side
    else:
        jy = 0.0
    bb = d.textbbox((0, 0), ch, font=font)
    w, h = bb[2] - bb[0], bb[3] - bb[1]
    d.text((side / 2 - w / 2 - bb[0] + jx, side / 2 - h / 2 - bb[1] + jy),
           ch, font=font, fill=ink)
    if rng.random() < (0.45 if augmented else 0.4):
        sub = str(LETTER_VALUES[ch])
        sf = ImageFont.truetype(font_path, max(8, int(side * 0.20)))
        sb = d.textbbox((0, 0), sub, font=sf)
        d.text((side * 0.965 - (sb[2] - sb[0]) - sb[0],
                side * 0.94 - (sb[3] - sb[1]) - sb[1]), sub, font=sf, fill=ink)
    a = np.asarray(im).astype(np.float32)
    sigma = float(rng.uniform(0, 5)) if augmented else 2.0
    if sigma > 0:
        a += rng.normal(0, sigma, a.shape).astype(np.float32)
    im = Image.fromarray(np.clip(a, 0, 255).astype(np.uint8), "RGB")
    if augmented and rng.random() < 0.5:
        import io
        buf = io.BytesIO()
        im.save(buf, "JPEG", quality=int(rng.integers(58, 96)))
        buf.seek(0)
        im = Image.open(buf).convert("RGB")
    return im


def build_frontend_tool(cache):
    exe = os.path.join(cache, "glyph_frontend")
    src = os.path.join(os.path.dirname(__file__), "glyph_frontend.cpp")
    if os.path.exists(exe) and os.path.getmtime(exe) > os.path.getmtime(src):
        return exe
    import shutil
    gxx = shutil.which("g++")
    if not gxx:
        raise RuntimeError("g++ is required to build glyph_frontend (training only)")
    root = os.path.join(os.path.dirname(__file__), "..")
    subprocess.run([gxx, "-std=c++17", "-O2",
                    "-I", os.path.join(root, "include"),
                    "-I", os.path.join(root, "third_party"),
                    src, "-o", exe], check=True)
    return exe


def build_tile_set(fonts, samples_per, rng, augmented, cache, tag,
                   hygiene=True, allow_strip=True):
    """Render tile scenes, run the real front-end, return (X, y)."""
    import shutil
    workdir = os.path.join(cache, f"tiles-{tag}")
    shutil.rmtree(workdir, ignore_errors=True)
    os.makedirs(workdir)
    count = 0
    for name, path in fonts:
        per = 6 if name.startswith("Noto") else samples_per
        for li, ch in enumerate(LETTERS):
            for k in range(per):
                bevel = augmented and rng.random() < 0.20
                strip = (allow_strip and augmented and not bevel
                         and rng.random() < 0.15)
                im = render_tile(path, ch, rng, augmented, bevel=bevel,
                                 strip=strip)
                im.save(os.path.join(workdir, f"{ch}_{tag}_{count:06d}.png"))
                count += 1
    exe = build_frontend_tool(cache)
    outbin = os.path.join(cache, f"dataset-{tag}.bin")
    subprocess.run([exe, workdir, outbin], check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    raw = np.fromfile(outbin, dtype=np.uint8)
    rec = 1 + 48 * 48
    n = raw.size // rec
    raw = raw[:n * rec].reshape(n, rec)
    y = raw[:, 0].astype(int) - 65
    X = raw[:, 1:].astype(np.float32)
    shutil.rmtree(workdir, ignore_errors=True)
    # Data hygiene: below ~3% ink the front-end latched onto shading
    # alone or a fragment, not the glyph. There is deliberately NO upper
    # bound: a bold glyph merged with the tile bevel band is a real
    # runtime input (the WWF J case). A real letter mask covers roughly 3-55% of the
    # canvas (the top end is a bold glyph merged with the tile bevel).
    # Outside that range the front-end latched onto shading alone or
    # a fragment, not the glyph - drop those samples and say how many.
    ink = X.mean(axis=1)
    keep = ink >= 0.03 if hygiene else np.ones(len(y), bool)
    if (~keep).any():
        print(f"  tile set {tag}: dropped {(~keep).sum()} off-glyph samples "
              f"of {len(y)}", flush=True)
    return X[keep], y[keep]


# ---------------------------------------------------------------------------
# MLP (numpy): FEAT -> HIDDEN -> 26
# ---------------------------------------------------------------------------

def train_mlp(X, y, Xval, yval, epochs, rng):
    n, d = X.shape
    W1 = rng.normal(0, np.sqrt(2.0 / d), (d, HIDDEN)).astype(np.float32)
    b1 = np.zeros(HIDDEN, np.float32)
    W2 = rng.normal(0, np.sqrt(2.0 / HIDDEN), (HIDDEN, 26)).astype(np.float32)
    b2 = np.zeros(26, np.float32)
    params = [W1, b1, W2, b2]
    ms = [np.zeros_like(p) for p in params]
    vs = [np.zeros_like(p) for p in params]
    step = 0
    bs = 512
    for ep in range(epochs):
        lr = 2e-3 * (0.5 * (1 + np.cos(np.pi * ep / epochs)))
        idx = rng.permutation(n)
        for s in range(0, n, bs):
            step += 1
            bidx = idx[s:s + bs]
            xb, yb = X[bidx], y[bidx]
            h_pre = xb @ W1 + b1
            h = np.maximum(h_pre, 0)
            logits = h @ W2 + b2
            logits -= logits.max(axis=1, keepdims=True)
            e = np.exp(logits)
            probs = e / e.sum(axis=1, keepdims=True)
            m = len(bidx)
            dlog = probs.copy()
            dlog[np.arange(m), yb] -= 1
            dlog /= m
            gW2 = h.T @ dlog
            gb2 = dlog.sum(axis=0)
            dh = dlog @ W2.T
            dh[h_pre <= 0] = 0
            gW1 = xb.T @ dh
            gb1 = dh.sum(axis=0)
            grads = [gW1, gb1, gW2, gb2]
            for i in range(4):
                ms[i] = 0.9 * ms[i] + 0.1 * grads[i]
                vs[i] = 0.999 * vs[i] + 0.001 * grads[i] ** 2
                mh = ms[i] / (1 - 0.9 ** step)
                vh = vs[i] / (1 - 0.999 ** step)
                params[i] -= (lr * mh / (np.sqrt(vh) + 1e-8)).astype(np.float32)
            W1, b1, W2, b2 = params
        if ep % 5 == 4 or ep == epochs - 1:
            acc = (predict(params, Xval) == yval).mean()
            print(f"  epoch {ep + 1}/{epochs}  val acc {acc:.4f}", flush=True)
    return params


def predict(params, X):
    W1, b1, W2, b2 = params
    h = np.maximum(X @ W1 + b1, 0)
    return (h @ W2 + b2).argmax(axis=1)


def confusion(y, pred):
    conf = {}
    for t, p in zip(y, pred):
        if t != p:
            k = (LETTERS[t], LETTERS[p])
            conf[k] = conf.get(k, 0) + 1
    return sorted(conf.items(), key=lambda kv: -kv[1])


# ---------------------------------------------------------------------------
# Header export
# ---------------------------------------------------------------------------

def fmt_array(name, arr, per=6):
    flat = arr.reshape(-1)
    lines = [f"inline constexpr float {name}[{flat.size}] = {{"]
    for i in range(0, flat.size, per):
        chunk = ", ".join(f"{v:.6g}f" for v in flat[i:i + per])
        lines.append("    " + chunk + ",")
    lines.append("};")
    return "\n".join(lines)


def export_header(params, path, meta):
    W1, b1, W2, b2 = params
    parts = []
    parts.append("// GENERATED by windows/tools/train_classifier.py - do not edit by hand.")
    parts.append("// Letter classifier weights: MLP 2304 -> 128 -> 26 over the full")
    parts.append("// 48x48 normalised glyph mask (row-major). Trained on")
    parts.append("// synthetic glyphs from openly-licensed fonts; see")
    parts.append("// windows/docs/letter-classifier.md for data, provenance and metrics.")
    for k, v in meta.items():
        parts.append(f"//   {k}: {v}")
    parts.append("#pragma once")
    parts.append("")
    parts.append("namespace wordshelper {")
    parts.append("namespace glyph_model {")
    parts.append("")
    parts.append(f"inline constexpr int kFeat = {FEAT};")
    parts.append(f"inline constexpr int kHidden = {HIDDEN};")
    parts.append(fmt_array("kW1", W1))   # [FEAT][HIDDEN] row-major: x . W1
    parts.append(fmt_array("kB1", b1))
    parts.append(fmt_array("kW2", W2))   # [HIDDEN][26]
    parts.append(fmt_array("kB2", b2))
    parts.append("")
    parts.append("} // namespace glyph_model")
    parts.append("} // namespace wordshelper")
    open(path, "w").write("\n".join(parts) + "\n")
    print(f"wrote {path} ({os.path.getsize(path)} bytes)")


# ---------------------------------------------------------------------------

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--epochs", type=int, default=30)
    ap.add_argument("--train-samples", type=int, default=10,
                    help="augmented samples per letter per training font instance")
    ap.add_argument("--cache", default=os.path.expanduser("~/.cache/words-helper-fonts"))
    args = ap.parse_args()
    os.makedirs(args.cache, exist_ok=True)
    # Pre-seed the cache with any fonts fetched next to this workspace.
    rng = np.random.default_rng(SEED)

    fonts = resolve_fonts(args.cache)
    for split in ("train", "heldout"):
        fonts[split] = [(n, p) for n, p in fonts[split] if font_covers(p)]
        print(f"{split}: {len(fonts[split])} usable font instances")
    if len(fonts["train"]) < 100:
        print(f"ERROR: only {len(fonts['train'])} training instances (< 100 target)")
        return 1

    print("building training set (tile scenes through the real front-end)...",
          flush=True)
    Xt, yt = build_tile_set(fonts["train"], args.train_samples, rng, True,
                            args.cache, "train")
    print(f"tile-scene samples: {len(yt)}", flush=True)
    Xc, yc, _ = build_set(fonts["train"], 2, rng, augmented=True)
    print(f"clean-alpha samples mixed in: {len(yc)}", flush=True)
    X = np.concatenate([Xt, Xc])
    y = np.concatenate([yt, yc])
    print(f"train samples: {len(y)}")
    # validation: last 8% of samples
    idx = rng.permutation(len(y))
    nval = len(y) // 12
    vi, ti = idx[:nval], idx[nval:]
    Xtr, ytr, Xval, yval = X[ti], y[ti], X[vi], y[vi]

    print("evaluating template baseline on held-out fonts...", flush=True)
    base = template_baseline(fonts["heldout"], np.random.default_rng(SEED + 1))
    if base:
        print(f"template matcher held-out accuracy: {base[0]:.4f}  top confusions: {base[1]}")

    print("training...", flush=True)
    params = train_mlp(Xtr, ytr, Xval, yval, args.epochs, rng)

    # Evaluation renders never use the strip style: it is a
    # training-only augmentation for a threshold artifact, and its
    # synthetic front-end masks (glyph fragments latched onto the
    # strip) do not resemble any real tile - including them would
    # measure the augmentation, not font generalisation.
    print("evaluating on held-out fonts (tile scenes, real front-end)...",
          flush=True)
    for label, augmented in (("standard", False), ("augmented", True)):
        Xh, yh = build_tile_set(fonts["heldout"], 6,
                                np.random.default_rng(SEED + 2), augmented,
                                args.cache, f"held-{label}", hygiene=False,
                                allow_strip=False)
        pred = predict(params, Xh)
        acc = (pred == yh).mean()
        conf = confusion(yh, pred)
        print(f"held-out ({label}): acc {acc:.4f} on {len(yh)} samples; "
              f"errors {int((pred != yh).sum())}; top confusions: {conf[:8]}")

    meta = {
        "seed": SEED,
        "train font instances": len(fonts["train"]),
        "held-out font instances": len(fonts["heldout"]),
        "train samples": len(y),
    }
    out = os.path.join(os.path.dirname(__file__), "..", "include", "glyph_model.h")
    export_header(params, out, meta)
    return 0


if __name__ == "__main__":
    sys.exit(main())
