# Lumen Night: stars, Kinner Kailash and the two of you

**Download:** [Lumen.apk](https://github.com/deep4footprints-blip/Photography-/releases/download/latest/Lumen.apk) (rebuilt on every push to `main`)

The app is built for one shot: the night sky over a snow mountain, with people in front.

## Night (in-app capture, Camera2)
1. **Star focus.** The app tests 8 lens positions on 1 s frames and keeps the one with the sharpest star peaks.
2. **Light reading.** In full dark it uses 10 s at ISO 3200. At twilight it shortens the exposure and keeps the snow out of clipping.
3. **Gapless sky stack.** It shoots back-to-back identical exposures (1, 2 or 3 min total) with ISP noise reduction, sharpening and OIS turned off. White balance and tone curve are frozen, so every frame matches.
4. **Two-zone stacking.**
   - Sky: aligned on the stars with a tile-based rotation and drift fit.
   - Land: left as shot, so the ridge stays razor sharp.
   - The horizon is found automatically from the stack.
   - A trimmed mean drops each pixel's brightest sample, which removes satellites, planes and hot pixels.
5. **People.** A walk-in countdown, then autofocus and a 4-frame torch-lit bracket. The people the light reached are found, developed on their own, and blended under the stars.
6. **Develop.** Natural / Vivid / Dramatic, saved to `Pictures/Lumen`. The processing steps:
   - robust sky-glow clip and midtone stretch
   - half-strength colour neutralisation
   - star boost with noise reduction that leaves stars untouched
   - chroma noise reduction
   - lamp-green foliage taming

## Develop Pro photos
Shoot 4–15 frames in OnePlus Pro mode (ISO 3200, 10 s, focus ∞, WB 4000–4600 K, tripod), plus an optional torch-lit people frame. Pick them here and the same pipeline runs on them.

The processing was tuned in Python on real Kalpa test stacks before being ported to Kotlin/OpenCV.
