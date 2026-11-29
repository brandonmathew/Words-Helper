# Letter classifier

The detector reads tile letters with a small trained classifier
(`windows/include/glyph_model.h`, inference in `windows/src/detect.cpp`
`readLetter`/`classifyGlyph`). It replaces the original approach —
template matching against six fonts plus per-pair structural
arbitration — which kept failing on game fonts outside its template
set (S read as B, C as O, G as O in live games). There is no template
matcher and no arbitration left: the classifier's output is final.

## Model

MLP over the same 48×48 normalised glyph mask the detector has always
computed (contrast ink → largest component → aspect-preserving fit to
48×48): 2304 inputs → 128 ReLU hidden → 26 letter outputs, softmax.
Inference is dependency-free C++ (sparse first layer: only ink pixels
contribute). The generated header is ~3.9 MB of float weights.

## Training data

`windows/tools/train_classifier.py` (pure numpy + Pillow, fixed seed
20261128; CI never runs it — the generated header is committed).

- **Fonts:** a manifest of openly-licensed fonts (system DejaVu /
  Liberation / Noto / Computer Modern plus OFL families fetched from
  the google/fonts repo: Inter, Roboto, Open Sans, Montserrat, Nunito,
  and ~30 more; variable fonts are pinned at fixed weights with
  fontTools). 432 usable instances train; 13 instances from 8 families
  (Oswald, Playfair Display, Merriweather, Roboto Slab, Bebas Neue,
  Space Mono) are held out entirely and never trained on.
- **Samples:** most are synthetic *tile scenes* — the letter and its
  value subscript on a shaded tile face (WWF and PlayScrabble
  palettes, bottom/right shading bands, a slice with a smooth bevel
  ramp), with noise and JPEG artefacts — pushed through the detector's
  own C++ front-end (`windows/tools/glyph_frontend.cpp`, which
  #includes detect.cpp) so training sees exactly what runtime sees.
  A minority are clean alpha renders. Augmentation: tile size
  56–150 px, letter size/position jitter, rotation/stretch/blur and
  threshold jitter on the clean set, JPEG quality 58–96.
- **Strip augmentation (training only):** on real WWF tiles the
  bottom bevel's darkest core pixels pass the front-end's contrast
  threshold and, bridged by JPEG noise, merge with a low glyph into a
  thin full-width base — the failure behind a real WWF J reading as
  A/H. 15% of tile scenes therefore use a solid base strip (6–12% of
  the tile side at 0.55–0.70 face brightness, plus a weaker right
  strip), calibrated to the real mask's geometry (merged base ≈ 4–6
  rows of the 48-row glyph image). A stronger first version (10–20%
  tall, 25% of samples) swamped training and was cut back to this.
  Evaluation renders never use the strip style: its synthetic
  front-end masks (glyph fragments latched onto the strip) do not
  resemble real tiles, so including it would measure the
  augmentation, not font generalisation.
- **Hygiene:** samples whose front-end mask has < 3% ink (the
  front-end latched onto shading or a fragment, not the glyph) are
  dropped and counted. There is no upper ink bound: a bold glyph
  merged with the tile's bevel band is a real runtime input (it is
  exactly how a real WWF J presents), and an earlier 3–55% ink
  window that dropped those samples measurably hurt held-out
  accuracy (98.8%, dominated by C→O errors).

## Gates (both must pass to ship)

1. **Held-out fonts ≥ 99%** on both standard and fully augmented
   renders, measured on *every* generated sample (no drops at
   evaluation time). Old template matcher on the same held-out fonts:
   ~0.78–0.80.
2. **Real tiles 100%:** every board and rack tile in Brandon's real
   frames with known ground truth (the three Stage-2 fixtures plus
   the ARCADE, WAIST and LEGIT live frames, including the S, C and G
   that beat the old matcher) must read correctly end-to-end through
   the shipped detector. The one excluded cell is ARCADE's final E,
   which is painted over by the app's own overlay in that desktop
   screenshot — the glyph is not in the pixels (live capture never
   contains the overlay).

## Results

Shipped model (seed 20261128, 96,864 training samples: 74,400
tile-scene + 22,464 clean-alpha):

| Evaluation | Accuracy |
| --- | --- |
| Held-out fonts, standard renders (2,028 samples, 4 errors) | **99.80%** |
| Held-out fonts, augmented renders (2,028 samples, 10 errors, no dominant confusion) | **99.51%** |
| Old template matcher on the same held-out fonts | 78–80% |
| Real tiles with known ground truth (7 frames, end-to-end) | **95 / 95 (100%)** |

The real-tile set covers every frame with known ground truth,
including the three letters that beat template matching + structural
arbitration: the rack S in the ARCADE frame, the C in ARCADE, and the
G in LEGIT — plus the WWF J whose bevel-merged mask read as A, then
H, until the strip augmentation landed. Full detection of a 15×15
board (lattice + all cells + rack) takes ~0.16 s; the classifier
itself is negligible (225 sparse tile reads per board). The weights
header is ~3.9 MB of generated source (~1.2 MB of float data).
