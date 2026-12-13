package com.deep.photography

class Spot(
    val name: String,
    val lat: Double,
    val lng: Double,
    val best: String,
    val shots: List<String>
)

class Recipe(
    val title: String,
    val use: String,
    val tips: List<String>,
    val mode: Mode,
    val fallback: Mode = Mode.PHOTO,
    val ev: Float = 0f,
    val zoom: Float? = null,
    val timer: Int = 0,
    val grid: Grid = Grid.THIRDS,
    val infinityFocus: Boolean = false
)

object Content {

    val rules = listOf(
        "Wipe the lens before every session. Pocket grease is the #1 cause of hazy, flary phone photos.",
        "Light beats gear. Shoot the first and last hour of sun; the Light tab tells you exactly when.",
        "Keep the horizon level. Wait for the level line to turn green.",
        "Put the subject on a third line, not dead centre, unless the scene is symmetrical.",
        "Add foreground for depth: a rock, prayer flags, a fence, a person.",
        "Use lines. Roads, rivers and ridges lead the eye into the frame.",
        "Expose for the highlights. Never let snow or sky blow out; drag EV down until the warning clears.",
        "Don't digital-zoom past your lens steps (1x, 2x, 3x, 5x). Walk closer instead.",
        "Hold still. Use Steady, the 2 s timer, or rest the phone on a wall, rock or bag.",
        "Simplify: one subject, clean background. Take 3 variations of every good scene."
    )

    val recipes = listOf(
        Recipe(
            "Snow & bright peaks", "Sunny snowfields, white peaks against blue sky, snow with dark forest",
            listOf(
                "The camera reads snow as grey and darkens it. HDR+ keeps both white snow and the shadowed slopes.",
                "In Photo mode, dial EV to about +0.7 so snow stays white.",
                "Polariser trick: hold polarised sunglasses flat over the lens and rotate them. The sky turns deeper blue and glare drops.",
                "Avoid flat midday light. Mornings give the side light that shows snow texture."
            ),
            mode = Mode.HDR, ev = 0.3f
        ),
        Recipe(
            "Peaks at sunset (alpenglow)", "Kinner Kailash from Kalpa, any snow peak facing the setting sun",
            listOf(
                "Check the Light tab: watch the peaks through golden hour into blue hour.",
                "In the last 15 minutes the snow turns orange, then pink. Lower EV a little to keep that colour rich.",
                "2x zoom compresses the ridges and makes the peaks loom larger.",
                "Keep shooting after sunset. Blue light on snow is often the best frame of the day."
            ),
            mode = Mode.PHOTO, ev = -0.3f, zoom = 2f
        ),
        Recipe(
            "Sunrise / shooting into the sun", "Dawn over the ridges, sun stars, silhouettes",
            listOf(
                "HDR+ keeps detail in the bright sky and the dark land at the same time.",
                "Hide most of the sun behind a ridge edge or branch for a crisp sunstar.",
                "Tap on the bright sky to meter it, which gives richer colour.",
                "Wipe the lens. Smudges turn into big flare streaks when you point at the sun."
            ),
            mode = Mode.HDR, ev = -0.3f
        ),
        Recipe(
            "Stars & night sky", "Chitkul and Kalpa have dark skies; best when the moon is down",
            listOf(
                "Stars mode takes 15–45 s of long exposures, removes sensor noise and saves 4 looks: Natural, Clear sky, Dramatic, Cinematic.",
                "Rest the phone on a rock, wall or bag; it must not move. A 3 s timer starts on its own, and any shaky frames are dropped.",
                "The panel shows whether the sky is fully dark and when the moon sets or rises.",
                "Walk away from village lights and street lamps; even one bulb in the frame washes out the sky.",
                "Frame a ridge, rooftop or tree in the bottom third for scale. It turns into a silhouette in Dramatic and Cinematic.",
                "Shoot sideways (landscape) for the widescreen Cinematic crop.",
                "If stars look soft, nudge the focus slider slightly and shoot again."
            ),
            mode = Mode.STARS, fallback = Mode.NIGHT, timer = 3
        ),
        Recipe(
            "Blue-hour town lights", "Shimla's Ridge and hillside lights, 20–35 min after sunset",
            listOf(
                "Shoot when the sky's blue roughly matches the brightness of the town lights.",
                "Brace the phone on a railing. Night stacks 8 frames for clean, sharp detail.",
                "Lower EV a little if the street lamps flare."
            ),
            mode = Mode.NIGHT, timer = 2
        ),
        Recipe(
            "Silky rivers & clouds", "Baspa at Rakchham and Chitkul, Sutlej rapids, streams",
            listOf(
                "Rest the phone on a rock. Silk averages 12 frames so moving water turns smooth while rocks stay sharp.",
                "Works best in shade or overcast light; in harsh sun the water can blow out.",
                "For frozen splashes, use Photo instead."
            ),
            mode = Mode.SILK, timer = 2
        ),
        Recipe(
            "People in the landscape", "Portraits with mountains, couple shots, travel memories",
            listOf(
                "2x zoom flatters faces and pulls the mountains closer behind them.",
                "Place the person on a third line, with the horizon away from their neck.",
                "Face them toward soft light (open shade or golden hour), never harsh overhead noon sun.",
                "Snow bounces light back up, giving natural fill on faces.",
                "Take a burst of 5 and keep the one with the natural expression."
            ),
            mode = Mode.PORTRAIT, fallback = Mode.PHOTO, zoom = 2f
        ),
        Recipe(
            "Temples & wooden villages", "Bhimakali at Sarahan, Kamru fort, Chitkul's slate-roof houses",
            listOf(
                "Keep the phone level and upright so walls don't lean (green level line).",
                "Morning or late-afternoon side light brings out the wood carving.",
                "Shoot a detail set: door, window, roofline, carving.",
                "Respect no-photo signs and inner sanctums. Ask before photographing people."
            ),
            mode = Mode.PHOTO, zoom = 1f
        ),
        Recipe(
            "Valley vistas", "Sangla valley, the view from Hatu Peak, the Sutlej gorge",
            listOf(
                "Add foreground (a rock, fence, prayer flags or a person) so the photo has depth.",
                "Put the horizon on the upper or lower third line, not the middle.",
                "Distant ridges look hazy; the Himalayan Clear look in the editor cuts haze.",
                "HDR+ helps when the valley floor is in shade and the peaks are in sun."
            ),
            mode = Mode.HDR, zoom = 1f
        ),
        Recipe(
            "From the car", "Kinnaur cliff roads, river bends, snow walls",
            listOf(
                "Press the lens flat against the glass to kill reflections, and wipe the window.",
                "Shoot at road bends, where the road becomes a leading line.",
                "Steady waits for a calm moment. Take several shots and keep the sharpest."
            ),
            mode = Mode.PHOTO
        )
    )

    val spots = listOf(
        Spot(
            "Shimla — Ridge & Mall Road", 31.1040, 77.1730, "Blue hour; early morning",
            listOf(
                "Christ Church from the Ridge in blue hour, 20–35 min after sunset (Night mode, braced on a railing).",
                "Hillside houses lit up at night look like a glittering slope. Try 2x from the Ridge edge.",
                "Early morning the Ridge is empty: clean frames of the church."
            )
        ),
        Spot(
            "Jakhoo Temple", 31.1014, 77.1846, "Morning",
            listOf(
                "Shoot the huge Hanuman statue from low down, with 0.5x if you have it, to include the sky.",
                "Monkeys here grab phones and glasses. Keep a firm grip and nothing dangling."
            )
        ),
        Spot(
            "Narkanda & Hatu Peak", 31.2650, 77.4600, "Morning (clear air)",
            listOf(
                "Wide Himalayan panorama with the wooden Hatu temple as foreground.",
                "Deodar forest with snow: use HDR+, or EV +0.7 in Photo."
            )
        ),
        Spot(
            "Sarahan — Bhimakali Temple", 31.5097, 77.7944, "Morning side light",
            listOf(
                "Layered wood-and-stone temple architecture; keep verticals straight.",
                "Detail shots of the carved doors and windows.",
                "Respect photography rules inside the temple complex."
            )
        ),
        Spot(
            "Sangla & Kamru Fort", 31.4240, 78.2610, "Afternoon",
            listOf(
                "Baspa valley vistas with ridges layered in haze; the Himalayan Clear look in the editor cuts haze.",
                "Kamru village's tower and houses, with the valley behind them."
            )
        ),
        Spot(
            "Rakchham", 31.3906, 78.3569, "Late morning",
            listOf(
                "Silky Baspa river over boulders: Silk mode, phone resting on a rock.",
                "Meadows and peaks; put a person small in the frame for scale."
            )
        ),
        Spot(
            "Chitkul", 31.3517, 78.4378, "Mid-morning to early afternoon; night for stars",
            listOf(
                "Deep valley: sun reaches the village late and leaves early. Check the Light tab, but expect shade earlier than the sunset time says.",
                "Wooden houses with slate roofs and the Mathi temple: Photo mode, side light.",
                "Baspa riverbed with peaks behind: HDR+.",
                "Some of the darkest skies on the trip: Stars recipe."
            )
        ),
        Spot(
            "Kalpa — Kinner Kailash view", 31.5370, 78.2546, "Sunset (alpenglow) and dawn",
            listOf(
                "Kinner Kailash range face-on across the Sutlej valley.",
                "Last 15 min before sunset: the Alpenglow recipe, with 2x zoom on the peaks.",
                "Dawn: the range against a glowing sky; use HDR+.",
                "Apple orchards and old houses make strong foreground."
            )
        ),
        Spot(
            "Roghi & the cliff road", 31.5560, 78.2380, "Afternoon",
            listOf(
                "The road cut into a sheer cliff is a dramatic leading line.",
                "Stay behind barriers. Never step back toward an edge for a shot."
            )
        )
    )

    val fieldTips = listOf(
        "Cold drains batteries fast. Keep the phone in an inside pocket and carry a power bank.",
        "Coming indoors from the cold, leave the phone in a closed bag for 15–20 min so the lens doesn't fog.",
        "Your breath fogs the lens in the cold. Wipe it before each shot.",
        "The network drops in Kinnaur; this app works fully offline (camera, light planner, guide).",
        "High-res photos are 5–20 MB each, so free up storage before the trip.",
        "Always ask before photographing locals, especially elders and children."
    )
}
