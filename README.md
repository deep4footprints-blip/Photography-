# Lumen: a camera app for better photos, every time

**Download:** [Lumen.apk](https://github.com/deep4footprints-blip/Photography-/releases/download/latest/Lumen.apk) (rebuilt on every push to `main`)

Most bad phone photos fail on light, framing, shake and exposure, not megapixels. Lumen attacks those four, then adds computational stacking where the phone's single shot is weakest.

## Smart (default)
Twice a second, Smart reads the viewfinder (brightness, clipping, snow, sky vs subject, warmth, motion, faces) plus the sensor's real ISO and shutter speed, then:
- sets **EV**: +0.7 on snow, lowered step by step when highlights clip, lifted for dark faces
- sets **white balance**: daylight in golden hour so the warm glow survives (uses your location and the sun's height)
- picks **how to shoot**: single max-quality / HDR+ for high contrast or backlight / Night stack (6–8 frames) in low light, or a single shot if something is moving
- **focuses and meters on faces**, and **auto-levels** tilted shots after capture

The badge shows what it decided and why; tap it to lock the decision.

## Lumen look (development)
A sensor JPEG handed to third-party apps is flat. Every photo (all modes except Pro) is developed like a camera maker's pipeline would: adaptive black point, shadow lift, highlight roll-off, local contrast (CLAHE), vibrance that spares snow and skin, a scene-aware grade (warmer golden hour, cleaner snow, cooler blue hour) and output sharpening. **Vivid** (default) / **Natural** / **Off**. The untouched camera original is kept in `Pictures/Lumen/Originals`; in the editor, hold the photo to compare.

Tuned for the **OnePlus Nord CE4** (50MP LYT-600 + OIS, 2x is a crop, 8MP ultra-wide); see Guide → Nord CE4 tips.

## Stars mode (night sky)
**Best route on OnePlus / Samsung:** these phones cap how long third-party apps may expose (often well under a second), while their own Pro mode allows 30 s. So: shoot in Pro mode (1x, 20 s, ISO 1600–3200, focus ∞, WB 4000K, 12.5MP, 3 s timer, phone resting still), then **Stars → Develop Pro photos** in Lumen. One shot is developed directly; several shots of the same scene are star-aligned and stacked for less noise. Either way you get the 4 looks below.

In-app capture (for phones that do allow long exposures to apps):
Phone resting on a rock or bag → Lumen locks focus at infinity and takes 15–45 s of long manual exposures (up to 4 s each, ISO 1600–6400, phone noise reduction off). It rejects shaky frames, removes hot pixels, and averages the frames while dropping the brightest sample at each pixel (planes and satellites vanish). Then it develops **4 versions** that get more dramatic:
1. **Natural**: what your eye saw, cleaner
2. **Clear sky**: darker sky, brighter stars
3. **Dramatic**: deep blue sky, star glow, silhouetted ridges
4. **Cinematic**: teal/orange film grade, vignette, 2.39:1 widescreen crop (landscape shots)

The panel shows the exposure plan, whether the sky is fully dark, and when the moon sets or rises.

## Capture modes
| Mode | What it does | Use for |
|---|---|---|
| **Photo** | Highest-resolution, max-quality single shot; **MAX MP** unlocks the sensor's full-res mode (50/108/200 MP) where supported | Everyday, daylight |
| **HDR+** | 3 bracketed exposures (−2 / 0 / +2 EV), aligned and fused (Mertens) | Snow + shade, sunrise, bright sky |
| **Night** | 8 frames aligned and averaged; optional ∞ focus | Blue hour, town lights, stars |
| **Silk** | 12 frames averaged | Silky rivers and clouds |
| **Pro** | Manual ISO, shutter (up to 8 s), focus (incl. ∞), white balance | Full control |
| **Phone HDR / Phone Night / Portrait** | Your phone maker's own engines (shown only if your phone exposes them) | Often the strongest option on flagships |

## Shooting aids
- Live **level** that turns green when the horizon is straight (works in portrait and landscape)
- **Grids**: thirds, golden ratio, centre
- Live **histogram** with clipping warnings, plus **coaching hints** ("High contrast: tap for HDR+", "Bright snow: EV +0.7")
- **Steady shot**: waits for the phone to be still before firing; 2/5/10 s **timer**; **volume-button shutter**
- Tap to focus and meter, long-press for AE/AF lock, pinch or lens chips to zoom, EV slider
- **Post-shot review**: flags tilt, blown highlights, crushed shadows and soft focus

## Light planner (offline)
Golden hour, blue hour, sunrise and sunset with compass bearings; current sun height and direction; moon phase for star nights; a 24 h light strip. Works for GPS or preset spots (Shimla, Narkanda, Sarahan, Sangla, Rakchham, Chitkul, Kalpa, Roghi).

## Guide
10 one-tap **shot recipes** that configure the camera for you (snow, alpenglow, stars, blue hour, rivers, people, temples, vistas, car), a Shimla–Kinnaur spot guide, 10 rules, and cold-weather field tips.

## Editor (non-destructive)
Auto fix, 8 looks (Himalayan Clear, Golden, Alpenglow, Snow Bright, Blue Hour, Moody, Mono…), exposure, contrast, highlights, shadows, warmth, tint, saturation, clarity/dehaze, **one-tap Straighten** using the tilt recorded at capture, and rotate. Saves a new copy; the original is never touched.

Photos are saved to `Pictures/Lumen`.
