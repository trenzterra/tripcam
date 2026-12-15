# Trip Cam

An Android camera and trip-album app built for the Samsung Galaxy S25 Ultra (Android 13+, arm64).

- **Trips as albums:** each trip is a folder (`Pictures/TripCam/<trip>`, `Movies/TripCam/<trip>`), so it also shows up in Samsung Gallery and Google Photos.
- **Album mode (default):** photos and videos saved in chosen gallery folders while a trip is active join that trip automatically, without being copied. By default only `DCIM/Camera` (Samsung Camera and Expert RAW) is collected; other folders can be ticked in Settings › Collect from folders.
- **Camera:** P/A/S/M modes, HDR, grid and level, AF-S / AF-C / manual focus, 12 / 24 / 50MP multi-frame merge, 4K video with Horizon lock.
- **Looks:** built-in film-style looks and imported `.cube` LUTs, live and in the editor.
- **Editor:** crop, rotate, exposure, contrast and more, with a single edited copy and the original always kept. Edits RAW (DNG) when a RAW+JPEG pair exists.
- **Viewer and info:** swipe through a trip, EXIF, location and the file's folder.
- **Import, export and backup:** link photos or whole gallery albums without copying, export a trip as a ZIP or to a folder, and back up the app's data.

## Building

GitHub Actions builds the APK on every push (see the **Build APK** workflow's artifacts). Pushing a `v*` tag also attaches the APK to a release.

Locally: JDK 17+, Android SDK 35, NDK 27.2.12479018 and CMake 3.22.1, then `gradle :app:assembleRelease`.

The release build is signed with the debug key so it can be sideloaded.
