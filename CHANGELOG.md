# Changelog

- 2027-01-02 04:57 Airports now have the round buttons from iPhone: Terminals, Check-Ins, Gates, Bag Claims, Food, Drinks, Shops and Restrooms. Each opens a list of what is inside that airport, with ratings, photos and a filter per terminal, and shows the places on the map. Closing a place brings you back to the list. Airports where Apple gives no such data stay as they were.

- 2026-12-28 16:11 Tunnel beacons, part two of the test. The app now asks for all its permissions together, once, the first time you open it: location, nearby devices (for these beacons) and notifications (for the next turn). While the switch is off, it checks in the background, only on a drive through one of these tunnels, whether the beacons work, and then sends us just the word "yes" or "no". No location and nothing about you or your phone.

- 2026-12-28 16:00 New test, off by default: "Tunnel beacons". In the road tunnels of New York the app can listen to the Bluetooth beacons on the tunnel walls, so your position keeps up where there is no GPS. To try it, tap the round profile button and switch it on. Without it your position in a tunnel is estimated as before.

- 2026-12-28 13:45 Maps Web now tells you when there is a new version. A pop-up shows everything that changed since yours, with Update and Later. You can turn it off: tap the round profile button and switch off "Check for updates".

- 2026-12-28 13:45 Holding a finger on the map now drops one large pin that stays, instead of pins that flicker and shrink. The card shows the address of that spot, and so do Recents, sharing and directions.

- 2026-12-28 13:15 3D is lighter for the phone: buildings outside the picture are no longer drawn. The thin grey sticks in parks and over water are gone.

- 2026-12-28 12:57 The place card now looks like the one on iPhone: light grey card with white tiles, square photos that say where they come from, and Hours, Details and Good to Know laid out the same way. The missing icons (parking, kids, pets and about 130 more) are there, the Order button is back for places that deliver, doubled rows are gone, and Wednesday fits on one line.

- 2026-12-28 12:52 The 3D map now has Apple's street trees: along streets and in parks, where Apple has them. 3D buildings that were missing in some areas, for example around downtown Denver, are back.

- 2026-12-23 16:00 Search works with Apple's new website check. Apple now refuses searches that don't come from its own web page, so the app reuses the map page it already has open, and quietly opens one in the background if that runs out.

- 2026-12-08 23:17 Moving and scrolling the map works again. The earlier change to the blue location dot in 3D has been undone.

- 2026-12-08 22:58 In 3D, the blue location dot now stays on its spot on the map when you tilt, turn or move the map. The navigation arrow and route labels stay in place too.

- 2026-12-01 18:00 Configure signed non-debuggable release APK, lint 9.5.3 without task suppression, and CI baseline-profile/nondebuggable checks; build verification pending GitHub.

- 2026-12-01 20:51 Add satellite/hybrid Flyover mesh and splats with bounded streaming/cache/upload work; preserve standard building mode, default-off toggle and release logging off. Source/shader checks passed; Android CI and device acceptance pending.

- 2026-12-01 21:05 Preserve native place annotation identity during card selection; reuse existing POIs and reserve red fallback for explicit coordinate pins. Source syntax checked; GitHub build and real UI pending.

- 2026-12-02 18:42 Port approved 2x Flyover R3D unpacker to the iOS web map; source diff checked, GitHub build and phone UI pending.

- Search works again after Apple's new website check, reusing the open map page's session and quietly renewing it in the background when needed.

- Airports show round buttons for Terminals, Check-Ins, Gates, Bag Claims, Food, Drinks, Shops and Restrooms, each opening a list of places inside that airport with a terminal filter and map markers.

## 2026-12-01 17:44 UTC — Restore successful debug build configuration

- Restore the workflow and three Gradle files exactly to commit `9089f25`, the previously successful debug configuration.
- Revert the release/ProfileInstaller change and subsequent release lint workaround after release lint analysis failed. Vela navigation source is unchanged.
- Validation: exact baseline file comparison and `git diff --check`; no new Android compilation or device test.

- 2026-12-01 18:24 Release builds no longer start DiagLog uploader or enqueue diagnostic messages; debug uploader retained. Source syntax checked; GitHub release pending.

- 2026-12-01 18:41 Custom iOS buildings toggle on/off from 2D/3D button, off by default; drawing/fetching requires on, standard map, and 3D pitch. Source checks passed; GitHub build pending.

- 2026-12-02 21:21 Correct map control adapter startup by separating concatenated production scripts with an explicit semicolon (source commit 8271d1149254770e7f6f1f51402e1e4162a0b3ae). Live Chromium checked adapter initialization, hidden duplicate controls, camera movement, visible 55-degree tilt, mouse drag, repeated injection and zero page errors. GitHub Actions run 46972409020 succeeded; release ci-20-1 APK downloaded with matching SHA-256 249b57a80462bd11391932e110972e476b5c3b7bf460fa58f16106ed8e6e12bc. Native Android UI remains untested.

- 2026-12-02 21:37 Restore selected-place map scrolling by disconnecting the unused website Look Around preview, including late insertion; connect native deselection to map pin clearing, invalidate pending lookup/status, and handle Back for medium/results sheet while preserving selected-place dismissal priority (source commit 6726183035da2aff463667c1187bff2e954488af). Two live Apple Maps touchscreen cycles covered actual POI selection/native echo, drag with selection retained, selection-only/full-search clear, repeated injection and zero page errors. JavaScript parser and native callback/state source assertions passed. GitHub Actions run 46975254218 succeeded; release ci-21-1 APK downloaded with matching SHA-256 4d7f2a112a1510007bf9b2c51c52d5256dbf672c6f7cdc39a13ea09e0c0860a6. Native Android X/Back UI remains untested.

- 2026-12-02 22:09 Fix Flyover R3D georeference on current Apple v1490 while retaining older tiles: match the shared five-byte transform prefix in R3dCodec.kt. One current and two saved older real tile bodies passed marker/transform checks; source commit 521c2550772b5d5aa8eda4b02b88d8ea19d55d77, GitHub Actions run 46982474626 succeeded, release ci-22-1 downloaded with matching SHA-256 9f0476e7559c8c75289c45d761f8d7aa75e7dc9f60fd49d6a670478f4f7ef18b. Phone UI remains unverified.

- 2026-12-02 23:26 Increase standard map maximum zoom 21→24 (up to 8x linear magnification) using the supported camera range, preserving the initial camera; satellite/hybrid retain the raster-source zoom19 cap. Source commit 1a76ce91b2f515af085d5a4407112244dc676e11. Live browser touchscreen pinch-in/out, repeated injection and stable street geometry at zoom21/22/23/24 checked with zero page errors; GitHub Actions run 46993765818 succeeded and published ci-26-1. APK SHA-256 60ab29df645950a1f982cff6d343001effb8afd7f177c92e4e66f2a1d6e51e89 matched the published checksum. Native Android phone pinch/UI remains untested.

- 2026-12-02 23:55 Increase satellite/hybrid maximum zoom 19→24 using new Apple tile requests and a scoped bootstrap raster-limit override; highest zoom imagery may be server-upscaled. Port Claude shared Flyover ground datum with 5km relatch, retained Tile.ground, versioned 48-byte FLW1 header/cache and identical height offsets for mesh/splat shaders (source 24ac3279f0ffe11e345f3e26ab55711912e2869c). Live browser satellite/hybrid zoom24 and normal touchscreen zoom-out checked: 93 tile responses HTTP200, zero page errors. Real v1490 tile loader/WebGL2 checks retained 5,652,280 geometry bytes and confirmed matching mesh/splat height offsets with zero GL/page errors. GitHub Actions run 46997961089 succeeded and published ci-27-1; APK SHA-256 a7c74094aaf5c12f0f861447447b39f730690e8f8dd48c8a4079b8793ebc83de matched the published checksum. Native Android phone seam/pinch UI remains untested.

- 2026-12-03 00:59 Port Google Flyover improvements including tree group shading, background triangle/group ordering and atomic index buffers, independent-depth fades, shared ground height, detail-first/latest-worker planning, next-zoom/finer fallback, motion settling, idle disk preparation, bounded compressed/warm caches and RAM/thermal caps, pooled HEVC/YUV decode with software fallback, shared OkHttp/raw LRU/empty TTL, and inactive 2D pass skipping; preserve zoom24 and selection fixes. Source 4026e860c404cb2c42fe76a939921704a10405ef; compile SDK uses release(37){minorApiLevel=1} / platforms;android-37.1, retaining target36/min29. GitHub Actions run 47006868993 succeeded and published ci-31-1. Public APK HTTP200, 141998087 bytes, SHA-256 624edf6a917ce50bab7ffc7e2006961b288f8690b8ca2b0f656394f8fb73cdb5 matched its published checksum: https://github.com/IvanChanPing/iosmaps-map/releases/download/ci-31-1/iosmaps-apple-web-release.apk . Actual-data WebGL component checks rendered 10873 tree triangles with zero GL/page errors; real parent/child replacement at zero alpha changed zero pixels, half fade changed 65079 bytes over 21378 covered pixels, and all four shaders shared the same ground offset. CPU-decoded real HEIC YUV accounted GPU memory was 8860195 versus RGBA 12140372 bytes; JVM cancellation/group coverage passed. Physical Android UI, MediaCodec execution and phone performance remain untested; these component checks do not establish device acceptance. Crash-guarded Surface decoder path remains intentionally unused.

- 2026-12-25 16:17 UTC — small22-port-source-20261225 source-only / unreleased: failed same-point Look Around recovery and pending query invalidation; shared dependency-free Rust policies with JNI/CMake/workflow wiring; existing photo limits and identities retained.
