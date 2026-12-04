# LyricsAdapter Android agent guidance

This repository is the Android client of LyricsAdapter. The desktop app
(Electron, https://github.com/xwsjjctz/LyricsAdapter) is a separate repository
and stays the reference for product behaviour and shared formats.

## Decisions in force

Agreed with the owner on 2026-10-22 (the licence and AMLL port on 2026-10-29).
Change them only when the owner asks.

- The Android app is licensed AGPL-3.0-only (`LICENSE`), because its
  focus-mode word animation is ported from AMLL, which is AGPL-3.0-only.

- Native Kotlin with Jetpack Compose for UI and Media3 for playback. Playback,
  queues and the four library slots (local, cloud, online, playlist) live on the
  service side (a `MediaLibraryService`), not in the UI, so background controls
  keep working when the activity is gone. The first slice uses a plain
  `MediaSessionService` with the local library only; switch to
  `MediaLibraryService` when browsing by external controllers is added.
- Music-source plugins are the desktop's `.laplugin` packages, run unchanged in
  QuickJS through `compat-js`. Do not port plugin protocols to Kotlin.
- iOS will be a separate SwiftUI app later. Keep non-UI logic (plugin host,
  lyrics, WebDAV, library model, persistence rules) in pure Kotlin modules with
  no `android.*` imports; put platform services behind interfaces, as
  `plugin-host` does with `HttpTransport`, `HostCrypto`, `PluginDataStore` and
  `PluginLogger`. Do not add Kotlin Multiplatform targets until iOS work starts.
- Releases are APKs on GitHub only; no Google Play.
- Local music comes only from user imports through the Storage Access Framework
  with persisted URI permissions: files picked singly, or a folder (a document
  tree), which the library then follows (`FolderScanner`, `FolderSync`). No
  MediaStore scanning, no media permissions.
  The one exception is downloaded online songs: the app inserts them into
  MediaStore (`Music/LyricsAdapter`) itself, which needs no permission, and
  imports the returned URI.
- Do not read or borrow from older Android implementations elsewhere in the
  parent workspace folder.

## Layout and commands

| Path | Contents |
| --- | --- |
| `compat-js/` | Node compatibility prelude for plugins; `npm run build` writes `plugin-host/src/main/resources/com/lyricsadapter/pluginhost/compat.js` |
| `plugin-host/` | Pure Kotlin plugin host: one QuickJS runtime per plugin, JS event loop, host bindings |
| `plugin-host-spike/` | JVM command line against the live services (`smoke`, `qq-login`) |
| `audio-tags/` | Tag reading and writing: a Rust crate on lofty (`rust/`) with UniFFI Kotlin bindings (`src/main/kotlin`, generated and committed); `fixtures/` tags sample files with the desktop's libraries and records what desktop reads |
| `lyrics/` | Pure Kotlin LRC/QRC/YRC parser and line model; `fixtures/` records what desktop's `lrcParser.ts` returns; `LineMotion` ports AMLL's word float, held-word emphasis and fill sweep, which desktop's focus mode runs, pinned in `LineMotionTest` against values measured on desktop over CDP |
| `library/` | Pure Kotlin library model: `Track`, the poster wall layout (`wall/`: desktop's narrow templates and its wide band packer, tested cell by cell against desktop's TypeScript output), download file names, and what following a folder adds and removes (`FolderSync`) |
| `webdav/` | Pure Kotlin WebDAV client on OkHttp: connection test, PROPFIND listing, text files, byte ranges; paths follow desktop's `webdavPath.ts`; reads desktop's Metadata v3 (`_manifest.json` + `_chunk_*.json`) |
| `update/` | Pure Kotlin logic of the app's own updates: `AppVersion` (parsing, ordering, desktop's rule for who follows pre-releases) and `ReleaseFeed` (GitHub's release list read into installable releases, the one to update to, which download addresses are trusted) |
| `gdrive/` | Pure Kotlin Google Drive library and account: `DriveAccount` (client and tokens under one mutex, a generation checked before anything is stored, a disconnect that keeps the gate busy until its cleanup has run) with PKCE, the RFC 8252 loopback socket and the page that returns to the app; and `DriveApi` — folder listing with shortcuts (a shortcut's target is described by its own metadata, since the shortcut carries no size or md5), a breadth-first scan for songs and their `.lrc` sidecars (500 folders, one entry per file id, reports truncation), ranged reads with a 206 check and a byte cap, `.lrc` text (UTF-8 or GB18030), page-loop protection and Google's 429/5xx/rate-limit-403 backoff. No `android.*`, so all of it is tested on the JVM |
| `app/` | The Android app: SAF import into Room, Media3 playback service, the playlist page (search pinned over the list) and settings under iOS 26 Apple Music style Liquid Glass controls (`ui/glass/` on Kyant0's Backdrop library: the mini player over a draggable tab bar, menus drawn in the page, one edge look for all glass in `GlassSurface.kt`, the header's scroll edge, whose veil thickens to the page's colour at the top), last playback restored on start, online downloads and focus mode |
| `tools/i18n/` | `generate.py` writes `values-en/ja/ko/de/fr` from `values/strings.xml`: strings whose Chinese matches desktop's `zh.json` take desktop's translations, the rest come from `manual.py` |
| `tools/icons/` | `generate.py` writes the `ui_*`/`ms_*` drawables from desktop's Material Symbols Rounded font (`node_modules/material-symbols`) at the axes desktop's CSS uses: FILL 0 opsz 24 by default, FILL 1 opsz 48 in focus mode |
| `tools/ci/` | `verify_apk.sh <apk>`, which both workflows run on what they build: the APK must be signed, carry the version in `gradle.properties` and pass `check_page_size.py` (every native library loads on 16 KB page devices) |
| `spike-android/` | Android app whose instrumented tests run the plugin host and the tag library on a device; also the lyrics rendering prototype |
| `buildSrc/` | `BuildRustLibraries`, the cargo-ndk task both Android apps use to build `libaudio_tags.so` |

```bash
(cd compat-js && npm install && npm run build)   # after editing compat-js/src; compat.js is generated
./gradlew :plugin-host:test
./gradlew :plugin-host-spike:run --args="smoke"
./gradlew :audio-tags:test                       # builds the host library with cargo first
./gradlew :audio-tags:generateBindings           # after changing the Rust API
(cd audio-tags/fixtures && npm install && npm run generate)   # needs ffmpeg and metaflac
./gradlew :lyrics:test :library:test :webdav:test :update:test :gdrive:test
node lyrics/fixtures/generate.mjs ../LyricsAdapter   # after changing parser cases; argument is the desktop checkout
./gradlew :app:installDebug                      # installs as com.lyricsadapter.app.debug
./gradlew :app:installProfile                    # release code (R8) under the debug id and key, for measuring speed
./gradlew :app:assembleRelease                   # signed when keystore.properties exists at the root (never committed)
python3 tools/i18n/generate.py                   # after changing values/strings.xml
python3 tools/icons/generate.py ../LyricsAdapter # after adding an icon; needs fonttools and brotli
python3 tools/startup/generate.py ../LyricsAdapter # the startup screen's artwork from desktop's; needs Pillow
./gradlew :spike-android:connectedDebugAndroidTest
```

Plugins are read from the desktop's install directory `~/.la/plugin/<id>/`.
Building the Android app needs the NDK, the Rust Android targets and cargo-ndk.

## Startup screen

Desktop's startup screen (`index.html`, `src/styles/startup.css`,
`src/services/startupScreen.ts`) in three steps that show the same picture:
the system's launch window (`Theme.LyricsAdapter.Launch`, the activity's theme
in the manifest only), `StartupScreen` over the app from its first frame, and
its lift once `AppScreen` reports the library read and the last playback
restored. `MainActivity` switches to `Theme.LyricsAdapter` before it is
created, so recreating the activity never shows the launch picture. What
shows under the screen at its lift must be settled: restore without
animation, and wait for what arrives late (the player reporting its track).

## Plugins in the app

`app/.../plugins/` follows desktop's registry: a `.laplugin` is JSON with
`manifest`, `code` and the code's SHA-256, unpacked into `files/plugins/<id>/`;
official packages come only from the catalog (`LyricsAdapter-Music-Plugins`,
catalog v2) and must match its pinned SHA-256. Secrets use desktop's names
(`music-plugin:<id>:secret:<name>`, the plugin reads `cookie`) inside the
Keystore-encrypted store. Online songs play as `online:<source>:<songmid>`
URIs that `PlaybackService` resolves through the plugin when the stream opens,
falling back `flac → 320 → 128 → m4a` like desktop's stream protocol.
Plugins on desktop's platform API (`manifestVersion`, `activate(context)`) run
through `PlatformPlugin` and compat-js `platformRuntime.js` (desktop's
`pluginRuntime.ts` and `pluginValidation.ts` are the contract), for the
`music.source` and `lyrics.translation` extensions. Music sources of either
API answer the same calls (`MusicSourcePlugin`, compat-js `musicSource.js`).
`./gradlew :plugin-host-spike:run --args="translate"` runs the installed LLM
translation plugin against a local stand-in model.
`./gradlew :plugin-host-spike:run --args="probe --query …"`
lists which search results stream without a login, for manual testing.

## Cloud library

The cloud slot reads the WebDAV library the way desktop's `useWebDAV` does:
list the root directory, trust a `Metadata/_manifest.json` entry while its
size and `getlastmodified` still match the file, fill covers and lyrics from
the chunks in the background, and read tags from the first bytes of a song
the manifest does not describe. Like desktop, it writes what those head reads
found back to the folder (`CloudMetadataWriter`: server manifest as baseline,
chunks first and manifest last) only on 123pan; generic WebDAV stays read-only. Playback adds Basic authentication only for
the WebDAV host (`PlaybackService`), so redirects to a CDN never carry it.

The slot holds two clouds: `WebDavLibrary` and `GDriveLibrary`, aggregated by
`CloudLibrary`. Each keeps its own cache and cover directory
(`cloud-library.json`/`cloud-covers/`, `gdrive-library.json`/`gdrive-covers/`),
so one cloud's cleanup never deletes the other's covers; a Drive song's id is
`gdrive:<fileId>` beside WebDAV's `webdav:<path>`. `CloudHealth`
(`cloud-health.json`) records what was reached and since when it was not: an
unreachable cloud's songs are hidden from the list and the counts, and its cache
is dropped after three days offline (credentials and remote files are never
touched). Both clouds read tags, covers and embedded lyrics through the same
`CloudHeadProber` (512 KB, then 4 MB, into a sparse scratch file, then the Rust
`audio-tags` bindings). A Drive scan fingerprints each song by size,
`modifiedTime`, md5 and its `.lrc` id, skips unchanged ones, probes two at a
time and flushes its cache every five, and refuses a truncated scan rather than
replacing the library with a partial one.

Drive playback resolves `gdrive:<fileId>` to
`https://www.googleapis.com/drive/v3/files/<fileId>?alt=media`; the token is
attached by `GDriveAuthorization` only for that host and path, a refused token
is renewed once by `GDriveAuthenticator` (concurrent refusals share one refresh: `DriveAccount.replaceAccessToken` hands out the token that is already newer), and the player keeps the network awake
(`WAKE_MODE_NETWORK`) with a load-error policy that waits out 429/5xx and fails
401/404 at once.

## Tag writing

`audio-tags` must never drop data it does not understand. FLAC and MP3 edits
split the common fields out of the Vorbis comments / ID3v2 tag, change them and
merge them back; do not save these formats through lofty's `TaggedFile`, which
discards every item lofty has no key for (QRC/YRC included).
`AudioTagsTest` guards this with fixtures carrying a PRIV frame and a custom
Vorbis field. Word lyrics follow desktop's `wordLyricsTagService.ts`.

## Lyrics

- Desktop parses LRC/QRC/YRC with AMLL (`@applemusic-like-lyrics/lyric`),
  which is AGPL-3.0-only. Do not translate AMLL code; write the Kotlin parser
  from the formats and match desktop by comparing with what desktop's own
  `src/shared/lrcParser.ts` returns (run it under Node, as
  `spike-android/tools/demo-lyrics.mjs` does).
- Read the playback position only in draw lambdas and in the active-line
  `derivedStateOf`, so a frame redraws without recomposing; the spike's
  `LyricsView` keeps the UI thread under 3 ms per frame this way.
- Blur and the AGSL background must stay switchable for slower devices.
- Laying out a song's lines costs a text layout and a layer each. `LyricsView`
  lays out the lines around the sung one at once and the rest a few per frame
  (`LINES_PER_FRAME`), after focus mode has slid in; `balancedLines` measures a
  line once and reads word widths from it; `SungLinePainter` works out a
  line's word timing when it is first sung. Keep opening focus mode to a
  frame or two: check with `dumpsys gfxinfo <package> framestats` on the
  profile build (about 35 ms for the first frame on the test phone).
- Text drawn under a plain translation lands on whole pixels, so slow
  motion of a few pixels (a word floating up, a line settling) moves in
  visible one-pixel steps. Move such text as an offscreen layer instead, as
  `SungLinePainter` does for moving words and letters and `LyricsView` for
  each line; check with a screen recording that it moves every frame.
- AMLL's player (`@applemusic-like-lyrics/core`), which desktop's focus mode
  uses, may be ported: `lyrics/.../LineMotion.kt` ports its word animations
  from the version desktop runs (the source is in that package's source map).
  Ported files name the AMLL files they follow and keep its AGPL notice.
  Check the result against desktop's running focus mode over CDP, as sizes,
  alphas, blur and timings, and pin what desktop shows in tests.

## Matching desktop behaviour

When Android must behave like desktop, the desktop repository is the source of
truth: plugin manifest and host contract (`src/shared/musicPlugin.ts`,
`src/shared/plugin.ts`, `electron/services/pluginHandle.ts`), online music DTOs
(`src/shared/onlineMusic.ts`), lyrics parsing (`src/shared/lrcParser.ts`) and the
WebDAV Metadata v3 format. Cite the desktop file you follow, and pin expected
values in tests (as `LegacyMusicPluginTest` does with vectors produced by Node).

## Releases

Releases follow desktop's flow. The version is `appVersionName` in the root
`gradle.properties` (the version code is derived from it). Work reaches
`master` through a pull request from `dev`, which runs
`.github/workflows/pr-check.yml` (the JVM tests and `:app:assembleProfile`).
Both workflows build with the runner's newest NDK (`ANDROID_NDK_LATEST_HOME`,
read in the shell: the `env` context does not hold the runner's variables).
`.github/workflows/release.yml` is run by hand
(`gh workflow run release.yml --ref master`): it refuses a version that
already has a tag or release, builds the signed APK, uploads it to a draft
release and then publishes the draft, which is what creates the `v<version>`
tag. Never push a `v*` tag yourself. `v0.*` and suffixed versions are marked
pre-release. It needs the `ANDROID_KEYSTORE_BASE64`,
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`
secrets and fails without them. Release builds use R8: keep rules for reflection-based code (JNA and
the UniFFI bindings) live in `app/proguard-rules.pro`, and resources must be
loaded by absolute path, because R8 moves classes between packages.

## The app's own updates

`app/.../update/AppUpdater.kt` follows desktop's `electron/updater.ts`: a
check five seconds after launch and from Settings › About, the newer version
downloaded at once (on a metered network only when asked), then installed
through `PackageInstaller` when the user asks, or by itself when the app is
put away with nothing playing. Android has no equivalent of desktop's
incremental download; the whole APK is fetched.

- The feed is GitHub's release list, not `releases/latest`, which leaves
  pre-releases out, and every `v0.*` is one. An app under 1.0 or with a
  suffixed version takes pre-releases, as on desktop. A release counts once
  it carries an asset ending in `.apk`; GitHub's `digest` of it is checked.
- `BuildConfig.UPDATE_FEED_URL` is the feed: this repository's in release
  builds, none in debug and profile builds (a release APK is another package
  to them, so the row in About is hidden). `-PupdateFeedUrl=…` sets it for
  any build: a fork's repository, or a test feed. To try the whole flow on
  an emulator, build two profile APKs with different `-PappVersionName` and
  the same `-PupdateFeedUrl=http://10.0.2.2:<port>/releases.json`, and serve
  a release list naming the newer one from the host.
- The system only installs an APK signed with the installed app's key. The
  first update needs the user to allow "install unknown apps" for the app;
  after that Android 12 and later may install without asking
  (`USER_ACTION_NOT_REQUIRED`; seen on API 34 and 36 emulators, not yet tried
  on a phone, whose ROM may still ask). Where
  the system still asks during a quiet attempt, the session is abandoned and
  the user is told once to install from settings.
- Installing ends the app's process and nothing may bring it back to the
  screen (background activity starts are blocked), so there is no "restart".
- An update installs over the app: `files/` (library, plugins, logins) stays.
  Only uninstalling, or installing a build under another package name or
  key, starts empty.

## Testing on a device

The test phone's ROM sets `persist.log.tag=S`, silencing app logs. To see one
tag, run `adb shell setprop log.tag.<Tag> VERBOSE`, and set it back to `S`
afterwards.

## Build notes

- `settings.gradle.kts` uses `PREFER_SETTINGS` because a user-level Gradle init
  script may add mirror repositories to every project.
- OkHttp 5.5 requires `compileSdk` 37 or later; `targetSdk` follows Android
  behaviour changes separately.
- The official plugins' audio CDNs return `http://` URLs and Android blocks
  cleartext by default. NetEase's CDN also answers over https.
