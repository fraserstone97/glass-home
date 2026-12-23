# Glass Home's tiles as they look on the TCL

Real pixels, nothing redrawn. The Guide is Glass Home's own artwork. The other five draw on art inside each
app, and **none of those app files is saved on the Mac**, so they're cut from lossless 1920×1080 captures of the
TV (24 October 2026), at the size the TV shows them. The captures have since-changed corners and edge light, so
trust them for logo, colour, size and position, not the rim. Pixels outside the rounded corners are wallpaper.

All code is in `launcher/src/app/glasshome/launcher/MainActivity.java`, at the Fire TV commit 78f5b0d.

| File | Size | App on the TCL | Taken from | How Glass Home draws it |
|---|---|---|---|---|
| `guide.png` | 800×450 | Glass Home itself | `launcher/res/drawable-nodpi/guide_banner.png`, copied as it is | The banner of `.GuideActivity` in the manifest, scaled by `tileArt()` |
| `bbc-iplayer.png` | 248×148 | `bbc.iplayer.android` | `dk2.png` at 388,96 | The app's own banner: `drawCard()` → `hiRes()` → `tileArt()` |
| `bbc-sounds.png` | 248×148 | `uk.co.bbc.sounds` | `dk2.png` at 1282,557 | The app's own banner, the same way |
| `channel-5.png` | 248×148 | `com.channel5.my5` | `dk2.png` at 1282,324 | The app's own banner, the same way |
| `channel-4.png` | 248×148 | `com.channel4.ondemand` | `dk2.png` at 984,324 | `tvosCard()`: the dark "4" in the app's icon turned white, half the card's height, on #232326 to #050506 |
| `channel-4-highlighted.png` | 298×178 | the same | `z2.png` at 959,309 | The same, selected: larger, with a light across the top |
| `prime-video.png` | 248×148 | `com.amazon.amazonvideo.livingroom` | `dk2.png` at 984,96 | `tvosCard()`: the white shape of the app's icon (`whiteGlyph()`), put on one line by `oneLine()`, on Prime's blue #0578FF, 7% lighter at the top and 6% darker at the bottom |
| `prime-video-highlighted.png` | 298×178 | the same | `fs0.png` at 959,813 | The same, selected |

The captures are on Fraser's Mac in `repos/cleanyourtv/shots/`.

**Not found:** the five apps' original artwork, which is sharper than these. It's in the apps on the TCL (Glass Home
draws its cards at 640×360 from it), so getting it needs the TV on.
