# AGENTS.md — Android File Manager (Rust backend)

> **For any AI assistant working on this project: read this file first.**
> It contains every decision the owner (Parsa) has made. Do not re-ask
> questions answered here, and do not change fixed decisions without
> Parsa's explicit approval. **After every work session, update the
> "Current status" and "Changelog" sections** so the next AI (Parsa may
> switch AIs at any time) can continue without losing context.

## What this project is

A simple, lightweight Android file manager.

- Owner: Parsa. Test phone: Xiaomi 14T (arm64). Dev laptop: Windows.
- Built step by step with AI help (started with Claude free account,
  so message limits matter: be efficient, complete files, no placeholders).
- MVP features, and ONLY these for now:
  1. View/browse files and folders
  2. Copy
  3. Cut (move)
  4. Remove (delete)
  5. Rename
- Trash, multi-select, open files and new folder were added later at Parsa's request.
- Search, sort and thumbnails were added at Parsa's request.
- Auto app version, share, file details and a hidden-files toggle were added at Parsa's request.
- Zip/unzip and GitHub Releases were added at Parsa's request.
- NOT in MVP (later, only if Parsa asks):
  duplicate finder, cloud/FTP/SMB, root access.

## Fixed architecture decisions (do not change without asking)

- **Rust does all heavy/file work.** Listing, copy, cut, delete, rename —
  all in Rust, compiled to a native library (`.so`). Rust is never
  translated to Kotlin; Parsa explicitly rejected that idea.
- **UI: Kotlin + Jetpack Compose + Material 3**, like a normal Android app.
  No forced design: the AI chooses a simple, clean UI itself. Keep it simple.
- **Bridge: UniFFI** generates Kotlin bindings that call Rust.
  (Alternative considered: hand-written JNI. Only switch if profiling shows
  the bridge is the bottleneck on huge folders.)
- Package: `io.github.parsainnerd.filemanager` — GitHub username: parsaiNNerd. Package name is permanent identity, never change it after first install/release. App label on the phone: Files. minSdk 26. arm64-v8a only for now.
- Project layout:
  - `app/` — Android app (Kotlin/Compose)
  - `rust/` — Rust crate named `filecore` (pure Rust, no Android/UI code,
    testable with `cargo test` on a PC)
  - `.github/workflows/build-apk.yml` — CI (see below)
- **Gradle compiles Rust itself** (cargo-ndk) and generates UniFFI Kotlin
  bindings during the build, identically on Windows and Linux CI.
  Generated files live under `build/` and are never committed.
- Android-system features stay in Kotlin: All-files-access permission flow,
  open/share intents, thumbnails, progress notification/foreground service.
- Direct filesystem paths with `MANAGE_EXTERNAL_STORAGE` permission.
  Avoid SAF/MediaStore for browsing/copy (slow, per-file IPC);
  MediaStore only for thumbnails if ever needed.

## Performance rules (Parsa wants the fastest way)

1. One bridge call per operation. Never cross Kotlin<->Rust per file.
   `list_dir` returns the whole folder; long jobs report progress a few
   times per second, not per byte/file.
2. Copy: kernel `copy_file_range` in large chunks (progress + cancel
   between chunks), fallback 1 MiB buffered copy. Move on same storage =
   rename (instant). Parallel workers only for many small files.
   No per-file fsync, no hash-verify unless Parsa enables it.
3. Release Rust profile: opt-level 3, LTO, codegen-units 1, strip.
   Judge speed only on release builds.
4. Keep dependencies minimal. MVP Rust crates: `uniffi` + `thiserror` only.
   Add rayon/ignore/rusqlite/zip/blake3 only when a feature needs them.
   No Tokio (file work is blocking I/O; Kotlin coroutines + Rust threads).

## Rust API plan

- `list_dir(path, show_hidden) -> Vec<FileEntry>` — name, path, is_dir, size_bytes,
  modified_unix_seconds; folders first, then files, name-sorted ignoring case.
- `folder_info(path, token)` — recursive size and item count for Details
- `rename(path, new_name)`
- `delete(paths)` — recursive for folders
- `copy(sources, dest_dir, conflict_policy, progress_callback)` — job, cancellable
- `move_items(sources, dest_dir, ...)` — rename fast path, copy+delete fallback
- Typed errors via thiserror + UniFFI. Rust unit tests for core logic.

## Build & CI

- Local: `./gradlew assembleDebug` (Android Studio Run also works).
  Prerequisites: JDK 17, Android SDK + NDK, Rust with
  `aarch64-linux-android` target, `cargo-ndk`.
- GitHub Actions: `.github/workflows/build-apk.yml` runs on every push to
  `main` (and manually). It installs JDK 17, Android SDK/NDK, Rust,
  cargo-ndk; runs `cargo test --locked` in `rust/`; builds a signed release APK if the signing secrets exist (else debug);
  uploads the APK as an artifact
  (Actions tab -> run -> Artifacts). Keep the project matching these
  assumptions; if you change them, update the workflow in the same commit.
- CI debug APKs use a fresh debug signing key per runner: installing a new
  one over an old one may require uninstalling first, and unknown/changing
  signing keys trigger Google Play Protect warnings when sideloading.
  Parsa does not want Play Protect warnings on install. Plan: create ONE
  personal release keystore early, keep it backed up, store it base64 in
  GitHub Secrets, and have CI sign release APKs with it (same package name
  + same key forever = smooth updates, builds reputation). Note: no trick
  fully removes the first-time sideload warning for an unknown developer;
  installing via USB/ADB avoids the sideload prompt, and distributing via
  Google Play (even internal testing) removes it. File managers are a
  permitted use of All-files access on Play, with a declaration form.
  GitHub Secrets used by the workflow: KEYSTORE_BASE64, KEYSTORE_PASSWORD,
  KEY_ALIAS, KEY_PASSWORD. Gradle reads KEYSTORE_FILE/KEYSTORE_PASSWORD/
  KEY_ALIAS/KEY_PASSWORD from the environment. Never commit a keystore
  or password; never share them with any AI.
- Pin exact, mutually compatible versions of everything (AGP, Kotlin,
  Compose, UniFFI, JNA). No `+`/dynamic versions. UniFFI version in
  Cargo.toml, the bindgen, and the JNA dependency must match.
  Record chosen versions in "Current status" below.

## Work plan (no phases)

Simple browse-only app first. Then Parsa asks for features one step at a
time (copy, cut, remove, rename). Do not add features he did not ask for.

## Changelog format (the release notes are read from it)

- Every CI release takes "What's new" from the LAST entry under
  `## Changelog`, so add new entries at the bottom and add one for every
  push that changes the app.
- One entry: `- YYYY-MM-DD: text`, on a line starting with `- `.
  More lines of the same entry are indented by two or more spaces (indented
  `- ` sub-bullets are fine). The date is left out of the notes.
- Write it for the people who download the APK: what changed, in plain words.
  Entries are public.
- `## Changelog` is the exact heading, and no other line of the entry may
  start with `## `.
- A push without a new entry repeats the previous one. Commit messages since
  the previous release are used only if no entry can be read.

## Rules for AI assistants

- Read this file before doing anything. Check "Current status" for where
  work stopped; continue from there, do not restart or re-decide.
- No phases. Add only the feature Parsa asks for, one step at a time.
- Complete files only: no placeholders, no TODOs, no "..." omissions.
- If you cannot run code, say so; never claim a build/test passed.
- When Parsa reports an error, fix that error; do not rewrite the project.
- Keep explanations short; Parsa prefers simple, direct answers.
- **Update this file at the end of every session**: tick phase checkboxes,
  fill in versions, note what works, what is broken, and the next step.
  Commit it with the code changes.

## Open questions (ask Parsa when reached, do not guess)

- App icon (app label decided: Files).
- Publish one day, or only for Parsa's phone? (Affects signing/permissions.)
- SD card / USB-OTG support?

## Current status

- Date: 2026-12-26. Repo: github.com/parsaiNNerd/innerd-files (public). Signed release APK builds in GitHub Actions; all 4 signing secrets are set. Release keystore is on Parsa's laptop (alias: filemanager).
- Versions: Gradle 9.8.1, AGP 9.4.1, Kotlin 2.5.0, Compose BOM 2025.09.00, activity-compose 1.13.1, SDK 36, NDK 28.2.13676358, UniFFI 0.29.4, thiserror 2.0.17, zip 9.10.1 (only `deflate-flate2-zlib-rs`; needs Rust 1.89+), JNA 5.17.0, JDK 17.
- AGP 9 uses built-in Kotlin: there is no `org.jetbrains.kotlin.android` plugin; the Kotlin version is pinned by the `buildscript` classpath in the root `build.gradle.kts`; generated bindings are added through `kotlin.directories`.
- Parsa reports the build with search/sort/thumbnails and the new tool versions is green in GitHub Actions.
- Confirmed by Parsa: the homepage, browsing and rename/copy/cut versions work on Xiaomi 14T.
- Present, not reported as tested on the phone: multi-select, open / open with, new folder, trash, search, sort, thumbnails, grid view.
- Added now, not yet built or tested on the phone: auto version, share, file details, show hidden files. 31 Rust tests and binding generation pass. Kotlin was only syntax-checked with kotlinc 2.5.0 (no Android SDK or Google Maven access), so it is NOT type-checked.
- Added now, not yet built in CI or tested on the phone: zip/unzip and GitHub Release. 36 Rust tests and binding generation pass, and `cargo check` for aarch64-linux-android passes. Kotlin was NOT compiled; the workflow step was not run.
- Zip: `rust/src/archive.rs` (`compress_items`, `extract_zip`). Zips are made next to the first item (`<name>.zip` or `archive.zip`, then ` (1)`). Links and `.FilesTrash` are skipped, hidden files included. Extraction goes through a temporary folder, so an unsafe or damaged zip leaves nothing; taken names get ` (1)`. Password zips and methods other than stored/deflate give an error. File dates are not kept in zips. No percent or cancel.
- Release: on push to main the workflow publishes tag and title `v0.1.<run number>` with the signed APK; a re-run replaces the asset. Without signing secrets no release is made. The repo is public, so releases are public.
- Added now, not yet built in CI or tested on the phone: progress + cancel and the foreground service. 40 Rust tests and binding generation pass, and `cargo check` for aarch64-linux-android passes. Kotlin was NOT compiled.
- Progress: `rust/src/progress.rs` (`ProgressListener`, `CancelToken`, at most 4 reports a second). Kotlin calls `transfer_items_job`, `compress_items_job`, `extract_zip_job`. Cancel keeps finished top-level items; a half-copied folder is removed whole; "extract to folder" and compress keep nothing. Same-storage moves are renames and report nothing.
- Background: `OperationService.kt` (dataSync, partial wake lock, notification with Cancel); the work runs in `FileOps`. One operation at a time. Dialogs are drawn once, in `MainActivity`, after 500 ms. Trash/restore/delete have no progress or service.
- Added now, not yet built in CI or tested on the phone: app icon and theme choice. No Rust changes. Kotlin and resources were NOT compiled by Android tools.
- Icon: adaptive vector icon (`drawable/ic_launcher_*.xml`, `mipmap-anydpi-v26/`), blue #1565C0, white folder with "iNN", monochrome layer. No PNGs.
- Theme: homepage row "Theme: System / Light / Dark" (`Prefs.theme`), colors in `Theme.kt` (dynamic on Android 12+, black background in dark). Android 12+ also sets the app night mode. The activity handles `uiMode` itself.
- Parsa reports the icon + theme version (0.1.12) built green and is installed on the phone.
- Added now, not yet built in CI or tested on the phone (Kotlin/resources only, NOT compiled by Android tools):
  long-press selects (no menu; tap toggles; trash items still open a menu on tap); bottom `ActionBar` in selection mode (Copy, Cut, Delete, Share, Rename, Compress, Details, More; Trash: Restore, Delete forever); APK icons as thumbnails (`Thumbnails.kt`); tapping a .zip shows Extract here / Extract to folder / Open with.
- Added now, not yet built in CI or tested on the phone: Settings screen (`SettingsScreen.kt`, gear on the homepage): theme (moved from the homepage), show hidden files, default sort, trash auto-empty (Never/7/30 days), About. `delete_expired_trash` in Rust runs once per app start. Rust tests pass; Kotlin was NOT compiled by Android tools.
- Added now (optimization only), not yet built in CI or tested on the phone. 43 Rust tests pass; Kotlin was NOT compiled and R8 has NOT been run.
- Release is minified and resource-shrunk; keep rules in `app/proguard-rules.pro` (JNA, `...filemanager.core.**`, attributes, `-dontwarn java.awt.**`). A new class reached by reflection/JNI needs a rule. Debug is not minified, so test the release APK.
- `ListCache.kt`: last result of each category, Recent and the Downloads root, in memory and `cacheDir/lists`; shown at once, always reloaded.
- Search streams through `search_items_stream` + `SearchListener` (batches of up to 50, every 100 ms); results are sorted (`sort_found`) when the scan ends.
- Added now, not yet built in CI or tested on the phone: icon letters "iNN"; `rust/src/walk.rs` (shared parallel folder walk, at most 8 threads, std only) used by search, Details folder size, trash sizes and progress totals; `ThumbnailDisk.kt` (`cacheDir/thumbnails`, 100 MB, oldest first) with size and Clear cache in Settings. Deleting stays on `remove_dir_all`. 46 Rust tests pass; Kotlin was NOT compiled by Android tools.
- Version: CI passes `VERSION_CODE` (run number); versionName is `0.1.<code>`, shown at the bottom of the homepage. Local builds are 1, so they cannot be installed over a newer CI build without uninstalling.
- Share: `shareFiles` in `OpenFiles.kt`, files only; hidden in multi-select if a folder is chosen.
- Details: `FileDetails.kt`. Folder totals come from Rust `folder_info` (includes hidden files, excludes `.FilesTrash`, does not follow links, cancellable).
- Hidden files: `Prefs.showHidden`, default off, toggled in the sort menu of folder lists and search. Rust `list_dir`, `list_dir_sorted` and `search_items` take `show_hidden`. `.FilesTrash` is always hidden. MediaStore categories never show hidden files.
- Sort: one remembered choice (`Prefs.kt`). Before the user picks: folders and search by name; Recent, categories and trash newest first.
- Search: Rust `search_items(root, query, limit, sort, token)`, std threads, limit 500, skips `.FilesTrash`, includes hidden files only when `show_hidden`, cancellable.
- Thumbnails: `Thumbnails.kt` (memory cache only; MediaStore thumbnail when indexed, else decoded from file; audio uses embedded cover).
- DELETE IS NOW TRASH, not permanent. Trash is `/storage/emulated/0/.FilesTrash` (`<id>/data/<name>` + `<id>/info`, plus `.nomedia`). Permanent deletion only from the Trash screen (with confirmation). No automatic expiry.
- Code: `SearchScreen.kt`, `Prefs.kt`, `Thumbnails.kt`, `lib.rs` (all file work, batch functions return `BatchReport`), `FileOps.kt` (operations, clipboard, selection), `Lists.kt`, `TrashScreen.kt`, `OpenFiles.kt`, `FileDialogs.kt`, `FileDetails.kt`, `HomeScreen.kt`, `MediaQueries.kt`, `MainActivity.kt` (navigation, file lists).
- APK opening uses REQUEST_INSTALL_PACKAGES; Android asks once to allow installs from this app.
- Not implemented (only if Parsa asks): progress percent / cancel of file operations, foreground service for long copies, trash on SD card itself (SD items are copied to internal trash).
- Added now, not yet built in CI or tested on the phone: release notes, Baseline Profile, early first items for large lists. 47 Rust tests and binding generation pass. The new Rust call and `queryMedia` were run from Kotlin on a PC with stand-ins for Android classes; Compose code was only syntax-checked. The release-notes script was run with a fake `gh`, not on GitHub.
- Release notes: made inside the "Create GitHub Release" step; title `v0.1.<run> (commit date)`; a re-run edits the notes and replaces the APK.
- Baseline Profile: `app/src/main/baseline-prof.txt`, written by hand, plus `androidx.profileinstaller:profileinstaller:1.4.1`. No extra keep rules (the library brings its own). The speed gain has not been measured. New screens used at start should be added to the file.
- Large lists: the first 200 (`FIRST_CHUNK`) are shown early when a list is first opened. Folders: Rust `list_dir_chunked`, only for Name and Type sorts (Date and Size must read every item first). Categories: `queryMedia(onFirst)`, all sorts, ordered by the indexed size and date. "Select all" is off until the list is complete. No early items on reloads, while selecting or when the list is scrolled down. Recent (50) and search (streams, limit 500) are unchanged. Trash is not chunked.
- Parsa reports 0.1.20 (release notes, Baseline Profile, early list items) installed and working.
- Added now, not yet built in CI or tested on the phone (UI only, no Rust or workflow changes; Compose code was only syntax-checked):
  - Insets: every Scaffold uses `safeDrawing`; every bottom bar slot goes through `BottomBars` (`Ui.kt`), which keeps the navigation bar (or keyboard) height even when empty. Lists take `padding.calculateBottomPadding()` as content padding, the rest of the screen uses `padding.exceptBottom()`. New screens must do the same. Manifest: `adjustResize`.
  - Floating pill bars (`FloatingBar`): selection (Copy, Move, Delete, Rename, Share, More), trash (Restore, Delete forever), paste. More holds Compress, Details, Open, Open with, Extract.
  - Icons: no emoji. Vector drawables in `res/drawable` (no icon library); file types and their colors in `FileIcons.kt`; blue folder `ic_folder`.
  - Dates: `formatDate` ("26 Dec 2026", English).
  - Homepage: compact categories, then the Storage card, then Recent files and Trash, version at the bottom.
- Added now, **never compiled** (no Rust or Android toolchain where it was written), not tested: built-in PDF viewer. Rust: `pdf.rs` (Pdfium via `pdfium-render` =0.9.8, raw bindings; one global lock), `pdf_text.rs` (search, selection, outline; unit tests not yet run). Kotlin: `PdfActivity.kt` (VIEW intent, password, errors), `PdfViewer.kt` (bars, search, contents), `PdfPages.kt` (gestures, tiles, bitmap cache). Text selection stays within one page.
- libpdfium.so: bblanchon/pdfium-binaries `chromium/8179` arm64, downloaded by the Gradle task `fetchPdfium`, SHA-256 checked. Adds about 7 MB to the APK (estimate).
- `Cargo.lock` does not list the new crates yet. CI runs `cargo fetch` first. Locally run `cargo fetch` in `rust/` once, then commit `Cargo.lock` (the workflow step can then be removed).
- Added now, not yet built in CI or tested on the phone: full Persian (Farsi) language support + RTL for the whole app and PDF viewer.
  - String resources: `values/strings.xml` (English default) and `values-fa/strings.xml` (Persian). All UI strings moved to Android string resources.
  - Settings: Language choice (`System / English / فارسی`) stored in `Prefs.language` (`AppLanguage`) and applied live via `ProvideAppLocale` (`LocalContext`, `LocalConfiguration`, `LocalLayoutDirection`) without reinstall.
  - RTL: `android:supportsRtl="true"` in manifest, `ic_back.xml` auto-mirrored back arrow, `TextDirection.Content` for Persian/Arabic file names and outline titles (paths stay `TextDirection.Ltr`). Dates use Gregorian format with localized month names and Western digits (0–9) for consistency.
  - Font: uses system font (no bundled Vazirmatn) to keep APK size minimal; Xiaomi/MIUI/HyperOS and modern Android render Persian well.
  - PDF viewer (`rust/src/pdf_text.rs`): search normalizes Persian/Arabic variants (`ی`/`ي`/`ى` -> `ی`, `ک`/`ك` -> `ک`, `ة` -> `ه`, `آ`/`أ`/`إ` -> `ا`), ignores diacritics/tatweel, folds ZWNJ to space, normalizes presentation forms in copied text and outline titles, and merges RTL `line_boxes` symmetrically. New Rust unit tests added; not yet run in this environment (no Rust/Android toolchain here).
- Added now, not yet built in CI or tested on the phone: built-in image viewer, video player, text/code viewer+editor, and music player with background playback service (`MediaViewer.kt`, `MediaSession.kt`, `MediaService.kt`, `TextViewer.kt`, `SyntaxHighlight.kt`).
  - Zero new dependencies: uses Android platform `MediaPlayer`, `MediaSession`, `Notification.MediaStyle`, `ImageDecoder`/`AnimatedImageDrawable`, `BitmapFactory` sampling + `ExifInterface`, and `WallpaperManager`.
  - Manifest adds `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `SET_WALLPAPER`, `MediaService`, `MediaViewerActivity` (`image/*`, `video/*`, `audio/*`), and `TextViewerActivity` (`text/*`).
  - R8 keep rules updated for `MediaViewerActivity`, `TextViewerActivity`, and `MediaService`.
- Added now, not yet built in CI or tested on the phone: image swipe fix, multi-format archive browser/extractor, Persian visual-order PDF search fix, and `Files.apk` release asset naming.
  - Image swipe (`MediaViewer.kt`): replaced `detectTransformGestures` (which consumed single-finger drags at 1x zoom) with edge-aware `awaitEachGesture`; `HorizontalPager` uses `beyondViewportPageCount = 1` and an in-memory `LruCache`. Skips videos/text/audio consistently so image pager stays image-only.
  - Archives (`rust/src/archive.rs`, `ArchiveViewer.kt`): pure-Rust `zip`, `tar`, `tar.gz`/`tgz`, `tar.xz`/`txz` (crates: `tar =0.4.44`, `flate2 =1.1.1` with `zlib-rs`, `lzma-rs =0.3.0`). Browse without extracting, temp-extract preview, extract single item, extract all, compress zip/tar.gz, zip-slip protection, progress + cancel. `7z`/`rar` return clean `UnsupportedArchive` error with "Open with…" fallback (avoids fragile C++ `libunrar` NDK builds).
  - PDF Persian search (`rust/src/pdf_text.rs`): matches both logical and reversed/visual-order queries (`واحد` ↔ `دحاو`), deduplicates/drops overlapping highlights, and reverses visually ordered RTL lines on copy. Unit tests added; not yet run here (no Rust/Android toolchain).
  - Release asset: `.github/workflows/build-apk.yml` uploads `Files.apk`; `index.html` links to `.../releases/latest/download/Files.apk`.
- Added now, not yet built in CI or tested on the phone: Grid view everywhere, first-run permission welcome page, SD card / USB OTG detection, red destructive Delete actions, and logical-first PDF Persian search.
  - Grid view: List/Grid toggle enabled on folders, categories, Recent, search, trash, and archive browser; remembered in `Prefs.grids` + `Prefs.globalGrid`; adaptive columns (`GridCells.Adaptive(112.dp)`), small size/date metadata in grid, checkboxes + long-press select + bottom bar.
  - First-run welcome page (`MainActivity.kt`, `SettingsScreen.kt`): explains why all-files access is needed, "Allow access" / "Not now" limited mode, grant later in Settings, and explanation dialog before notification permission request on long ops.
  - Removable storage (`StorageVolumes.kt`): detects SD card / USB OTG via `StorageManager`, live insert/remove `BroadcastReceiver`, homepage cards with read-only indicator, internal-trash warning for removable items, and MediaStore deduplication.
  - Destructive styling: Delete / Delete forever / Empty trash / Overwrite actions and confirm buttons render in `MaterialTheme.colorScheme.error` (red) in both light and dark themes; disabled actions stay greyed.
  - PDF search (`rust/src/pdf_text.rs`): checks logical order first; falls back to reversed visual-order RTL only when zero logical matches exist on the page. Rust unit tests updated.
- Added now, not yet built in CI or tested on the phone: music player fixes (`MediaService.kt`, `MediaViewer.kt`, R8 rule). Rules to keep:
  - Only `MediaViewerActivity.openMusic` (a fresh open) and user actions start playback. The notification uses `EXTRA_NOW_PLAYING` and never starts a track.
  - One audio focus request and listener. Auto-resume only after a transient loss that paused playing music; user pause, permanent loss, noisy audio and Close clear it.
  - A user pause detaches the foreground notification (so it can be swiped; swipe = stop). A call pause stays in the foreground.
  - Close, swipe and removing the app from Recents release the player, focus and notification. Back out of the player keeps playing.
  - To test on the phone: lock screen seek and Close, call while playing and while paused, unplug headphones, swipe the paused notification, remove from Recents, tap the notification after several track changes.
- Added now, not yet built in CI or tested on the phone: view-only Office viewer for .docx, .pptx, .xlsx, .rtf (`rust/src/office.rs`, `office/rtf.rs`, `OfficeViewer.kt`, VIEW intents). 64 Rust tests and binding generation pass; files made by python-docx, openpyxl and python-pptx parsed. Kotlin was NOT compiled (imports checked against android.jar and existing files); not built for aarch64 here.
  - Design: Rust writes escaped HTML + pictures to `cacheDir/office`; a WebView without JavaScript serves them from a fake origin. This gives zoom, find, selection and RTL without a UI library. No new permission (no INTERNET).
  - Libraries: only `quick-xml` =0.37.5 (small, pure Rust, streaming, needs only memchr). Zip reading reuses `zip`; RTF is hand-written. No Apache POI/calamine (size). Size: host x86_64 release .so 2,470,784 -> 2,728,856 bytes (about +252 KB); arm64 not measured.
  - Limits (keep): no page/slide layout, charts, shapes, headers/footers, footnotes, merged-down Word cells or EMF/WMF/TIFF pictures; lists show bullets, not numbers; dates show as YYYY-MM-DD; sheets stop at 3000 rows x 100 columns; old .doc/.xls/.ppt and encrypted files get a message.
  - `rust/Cargo.lock` was out of date before this change (no tar, lzma-rs or pdfium-render entries, so `--locked` failed); it is regenerated and `cargo metadata --locked` passes.
- Next step: push, fix any build errors from the Actions log, test the music list above, then Office files (Persian docx, multi-sheet xlsx, pptx with notes, rtf, password, damaged, open from another app), then PDFs: 200-page scan, large drawing, password, damaged file, open from another app.
- Still to check from the last version: last item above the buttons (gesture and 3-button) in folders, categories, search, trash, homepage; keyboard in search; selection, trash and paste bars; icons in light and dark.

## Changelog

- 2026-12-23: Project defined with Parsa (scope, Rust backend, simple UI
  chosen by AI, GitHub Actions APK build, this handoff file created).
- 2026-12-23: Package name locked (io.github.parsainnerd.filemanager),
  release keystore created by Parsa, workflow updated to sign release
  APKs from GitHub Secrets when present.
- 2026-12-23: Simple browse-only app delivered as ZIP by Claude; checked by Lorax (package, label Files, workflow unchanged, signing from env vars, no keystore inside).
- 2026-12-23: GitHub Actions build SUCCEEDED (assembleRelease, signed,
  artifact file-manager-apk 6.81 MB) after two workflow fixes: secrets
  check moved from step `if:` to env+shell, and setup-android v3 -> v4
  (Google removed the legacy `tools` package). Next: install APK on
  Xiaomi 14T and test browsing.
- 2026-12-23: Parsa installed the signed APK on his Xiaomi 14T and confirmed it works (browsing OK). Next: Parsa picks the next feature (copy / cut / remove / rename), added one step at a time via Claude ZIP.
- 2026-12-24: Claude added Rename, Copy, Cut (move) and Delete (permanent, with confirmation). Package, label, versions and workflow unchanged. Decided by Parsa: delete is permanent (no trash), single item for now.
- 2026-12-24: Claude added the homepage (requested by Parsa, modelled on Xiaomi My Files, no search). Rust, package, label, versions and workflow unchanged.
- 2026-12-24: Claude added multi-select, open/open with, new folder and trash (requested by Parsa). Delete now moves to trash instead of deleting permanently. Package, label, versions and workflow unchanged.
- 2026-12-24: Claude added search, sort and thumbnails with a grid view (requested by Parsa). No new crates or Gradle dependencies; package, label, versions and workflow unchanged.
- 2026-12-24: Version update only (versions chosen by Parsa): Gradle 8.14.3 -> 9.8.1, AGP 8.13.0 -> 9.4.1, Kotlin 2.2.20 -> 2.5.0, activity-compose 1.11.0 -> 1.13.1. Build files changed for AGP 9 built-in Kotlin; no app, Rust or workflow changes.
- 2026-12-24: Claude added auto app version, share, file details and the hidden-files toggle (requested by Parsa). Workflow: only the `VERSION_CODE` env line added. Manifest: SEND / SEND_MULTIPLE queries. No new dependencies; package and label unchanged.
- 2026-12-25: Claude added zip/unzip (Rust, `zip` crate) and GitHub Releases with the signed APK (requested by Parsa). Workflow: `contents: write` and the release step only. Package and label unchanged.
- 2026-12-26: Claude added progress %, Cancel and a foreground service for copy, cut, compress and extract (requested by Parsa). Workflow unchanged.
- 2026-12-26: Claude added the adaptive app icon and the System/Light/Dark theme choice (requested by Parsa). Workflow unchanged; package and label unchanged.
- 2026-12-26: Claude changed long-press to select, added the bottom action bar, APK icon thumbnails and the zip tap menu (from Parsa's phone testing). Workflow unchanged.
- 2026-12-26: Claude added the Settings screen and trash auto-empty (requested by Parsa). Workflow unchanged.
- 2026-12-26: Claude optimized size and speed: R8, category cache, streaming search (requested by Parsa). No new features; workflow unchanged.
- 2026-12-26: Claude changed the icon to "iNN", added the parallel folder walk and the disk thumbnail cache (requested by Parsa). Workflow and R8 rules unchanged.
- 2026-12-26: Large folders and categories show their first items sooner,
  and the app is set up to start faster. Release pages now say what changed.
- 2026-12-26: A cleaner look. The last file in a list is no longer hidden
  behind the navigation buttons. New floating action bar in one row, new
  blue folders and colored file-type icons instead of emoji, dates shown as
  "26 Dec 2026", and a tidier homepage.
- 2026-12-26: PDF files now open inside the app. Scroll and zoom, search the
  whole document, select and copy text, jump to any page, use the table of
  contents, switch to dark reading, and open password-protected files. Other
  apps can open their PDFs with Files too.
- 2026-12-26: Full Persian (Farsi) language support and RTL layout across the entire app and PDF viewer, with a Language setting (System / English / فارسی) that applies immediately without reinstalling. PDF search now matches Persian and Arabic letter variants (ی/ي and ک/ك), copies text in logical order, and handles RTL highlights and outlines.
  پشتیبانی کامل از زبان فارسی و چیدمان راست‌به‌چپ (RTL) در کل برنامه و نمایشگر PDF اضافه شد؛ شامل تنظیم زبان، جستجوی هوشمند فارسی (ی/ي و ک/ك) و کپی صحیح متن.
- 2026-12-26: Built-in image viewer, video player, text/code editor, and music player with background playback and notification controls. All new UI is localized in English and Persian with RTL support, and "Open with" still lets you choose other apps.
  نمایشگر داخلی تصاویر، پخش‌کننده ویدیو، ویرایشگر متن و کد، و پخش‌کننده موسیقی با پخش در پس‌زمینه و کنترل اعلان اضافه شد (با پشتیبانی کامل از فارسی و راست‌به‌چپ).
- 2026-12-26: Fixed horizontal swipe between images in the built-in viewer (with neighbor preloading and smooth zoom/edge panning), added browsing and extraction for TAR, TAR.GZ, and TAR.XZ archives alongside ZIP (with clean errors and "Open with" for 7z/RAR), fixed Persian PDF search for reversed visual-order text (such as واحد / دحاو) without duplicate highlights, and renamed the release download to Files.apk.
  مشکل ورق زدن افقی تصاویر برطرف شد، مرور و استخراج فایل‌های آرشیو TAR/TAR.GZ/TAR.XZ در کنار ZIP اضافه شد، جستجوی فارسی در فایل‌های PDF با متن معکوس (مثل واحد / دحاو) اصلاح گردید و نام فایل انتشار به Files.apk تغییر یافت.
- 2026-12-26: Added List/Grid view toggle across folders, categories, Recent, search, trash, and archive browsing; added a first-run permission welcome screen with limited mode; added removable SD card / USB OTG detection and homepage cards; highlighted Delete and destructive confirmations in red; and updated Persian PDF search to prefer logical order and fall back to reversed text only when no logical match is found.
  نمایش شبکه‌ای/فهرستی در همه بخش‌ها، صفحه خوش‌آمدگویی و مجوز دسترسی در اجرای اول، شناسایی کارت حافظه و USB OTG روی صفحه اصلی، رنگ قرمز برای دکمه‌ها و هشدارهای حذف و اولویت جستجوی منطقی فارسی در PDF اضافه شد.
- 2026-12-28: Fixed the music player. Notification and lock-screen controls
  (play/pause, next, previous, seek, Close) work and show the right title,
  artist, cover and length. Tapping the notification opens the player without
  restarting the song. Music resumes after a phone call only if it was playing,
  and stays paused when headphones are unplugged. Swiping the notification away
  or removing the app from Recents stops playback.
  مشکلات پخش‌کننده موسیقی برطرف شد. کنترل‌های اعلان و صفحه قفل (پخش/توقف، بعدی، قبلی، جابه‌جایی در آهنگ و بستن) کار می‌کنند و عنوان، هنرمند، تصویر و مدت درست را نشان می‌دهند. لمس اعلان، پخش‌کننده را بدون شروع دوباره آهنگ باز می‌کند. پخش پس از تماس تلفنی فقط اگر قبلاً در حال پخش بوده ادامه می‌یابد و با جدا شدن هدفون متوقف می‌ماند. کنار زدن اعلان یا حذف برنامه از برنامه‌های اخیر، پخش را قطع می‌کند.
- 2026-12-28: Word (.docx), PowerPoint (.pptx), Excel (.xlsx) and RTF files now
  open inside the app, view only. Text, headings, tables, pictures, sheet tabs,
  slide list and notes, search, zoom, share, details and Open with. Persian text
  shows right to left. Damaged, password protected and old .doc, .xls and .ppt
  files show a clear message.
  فایل‌های Word (‎.docx)، PowerPoint (‎.pptx)، Excel (‎.xlsx) و RTF اکنون داخل برنامه باز می‌شوند (فقط نمایش): متن، عنوان‌ها، جدول‌ها، تصویرها، برگه‌ها، فهرست اسلایدها و یادداشت‌ها، جستجو، بزرگ‌نمایی، هم‌رسانی، جزئیات و «باز کردن با». متن فارسی راست‌به‌چپ نمایش داده می‌شود. برای فایل خراب، رمزدار یا قالب قدیمی پیام روشن نشان داده می‌شود.
