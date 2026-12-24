# AGENTS.md

Guidance for AI agents working in this repo. Read this file fully before making changes.

## What this project is

The Android client for [noscat](https://github.com/Letdown2491/noscat), a Nostr-native device
mesh (0.5: Marmot groups on Nostr relays for membership, FIPS with QUIC streams for
data). Identity is an npub. This repo is
native Kotlin (Compose) on top of the upstream `noscat-ffi` UniFFI bridge crate; the
protocol and the FFI layer live in the noscat workspace, never in this repo.

**Phase 1 (current scope): remote-reach client only.** The phone dials out: chat
with members, send/receive files, open members' web services in the browser,
forward their TCP services to local ports, open terminals on computers, and join
a mesh by scanning a member's QR (send it a join request, get invited, join).

Phase 2: expose/serve (phone publishes services peers can dial). The FFI already
has `up()` for node mode when this starts.
Phase 3: full VPN via Android `VpnService` + a userspace IP stack. Shelved; do not
start it without an explicit ask. It is Kotlin/Java-only, which is one reason the app
layer stays native Kotlin instead of a cross-platform framework.

## Non-negotiable rules

1. **Zero protocol code in this repo.** If a change needs FIPS, QUIC streams, Marmot, Nostr
   events, relay logic, advert handling, or FFI surface changes, it belongs in the
   noscat repo's `crates/noscat-ffi`, published to crates.io, then bumped here.
   To try unreleased noscat changes, build from the local checkout
   (`scripts/build-native.sh local`); releases use the published crate.
   The upstream API contract is `API.md` in the
   [noscat repo](https://github.com/Letdown2491/noscat/blob/main/API.md): consult
   it before touching event handling, mesh glue, or the FFI surface. Its
   "Current as of" stamp must be >= the noscat-ffi version in this repo's build.
2. **Kotlin sees only safe surfaces:** identities (npub strings), plain commands
   (`forward`, `sendFile`, `sendChat`, `up`), the mesh helpers
   (`meshPrepare`/`meshJoin`/`meshSync`/`meshMembers`), and the
   `EventListener` callback. Never leak ports-as-socket-addrs, hex keys beyond what
   the UI shows, or relay URLs into app logic unless a feature genuinely needs them.
3. **No em or en dashes anywhere in the repo, and no hyphen standing in for one**
   (" - " between words): use a colon, semicolon, comma or parentheses. Applies to
   code comments, UI text, docs, commit messages, everything.
4. **Rust builds run only inside the podman container.** The host is a bootc system
   with no Rust toolchain. Do not try `cargo` on the host.
5. **Events arrive on a background thread.** `EventListener.on_event` is called from a
   Rust-spawned thread. Kotlin must hop to the main thread before touching UI state.
   Compose state is written on the main thread only: from a worker, through
   `ClientHolder.onMain` (runs now on main, else posted in order).
6. **No FFI call on the main thread.** Even a trivial getter (`npub()`) can stall
   behind the node's relay work inside the Rust locks and ANR the app. Cache values
   at client start (`ClientHolder.myNpub`) and run sends on `Dispatchers.IO`.
7. **GitHub pushes go over SSH** (`git@github.com:...`), not HTTPS; the stored HTTPS
   credential cannot push workflow files.

## Layout

- `app/`: the Android app. `MainActivity.kt` holds the screens; `Ui.kt` holds
  the shared look (the same language as noscat-desktop): `Palette` (status
  colors, brand blue, avatar hues from the npub by FNV-1a, identical to the
  desktop's so a device has one color everywhere), `noscatColors` (neutral
  surfaces, no tint), presence (`Presence`, `presenceText`), `Avatar`,
  `SectionLabel`, `EmptyState`, the logo with its connection ring
  (`LogoHalo`/`MeshButton`: green connected, amber connecting, red offline),
  the mesh sheet and the Invite dialog. Screens: the join flow (scan or
  paste a pairing code, then wait for approval showing the pairing code to
  compare with the other screen), then four tabs in the desktop sidebar's order: Devices (THIS
  PHONE with rename, OTHER DEVICES; tap a row to chat; on the row Send a
  file, Terminal (devices that offer one) and a More button whose menu,
  anchored at it, has every action: chat, send a file, share
  clipboard (previewed first), terminal, Access for this device, Block or Unblock. Long-press opens the same menu),
  Chat (list with last message, time, unread; a conversation hides the tab
  bar and has its own top bar), Files (Received/Sent segmented; Clear sent
  history is in the top bar's overflow menu, Sent side only), Services
  (In the mesh: other members' services grouped by member, Open and Copy
  address for web ones, Forward for TCP ones (by name, `forwardService`, so a member's services on its network work too; those have port 0 and read "on its network"), icon actions, a status ring
  around each round icon; then the running port forwards, shown only
  while any run; a forward starts from a service's Forward
  (`ForwardDialog`, the local port starting as the service's, above
  1024), nowhere else; the phone offers no services itself; device rows
  list each member's services; then Shared names (0.10.0): `SharedRowItem`
  with Open, Change and Forget (confirmed), `SharedDialog` for a new or
  changed name, hosts first choice first, at most 8, hosts no member
  offers now listed as "(not offered now)" so they can be removed, and a
  name another shared name has refused; `ClientHolder.shared`,
  `saveShared` (a rename forgets the old name and reports when it cannot)
  and `removeShared`, read again on each return to the app
  (`ClientHolder.resumes`)). Selected tabs use filled
  icons, others outlined, all one size. Settings is not a tab: the logo
  button at the top right opens the mesh sheet (mesh name, "Connected N of
  M" counting other devices, Invite a device, Settings, Disconnect or
  Reconnect), and Settings opens as a page with a back arrow, in cards:
  This phone, Network (only with something to act on, see `Relays.kt`; the mesh's STUN servers as an editable
  comma-separated `ip:port` field: `meshStun`/`setMeshStun`, as the
  desktop's Settings > Network), Access (a summary and Open, see `Access.kt`), Appearance, Diagnostics, Danger
  zone. Disconnect acts at once
  (Reconnect undoes it); only Forget asks. Disconnect keeps the
  phone a member: `ClientHolder.disconnect` closes the client and sets the
  `disconnected` pref, so it stays offline across restarts until
  Reconnect. Forget mesh (Settings) is `ClientHolder.forget`:
  `meshLeave` (30 s; with built-in relays it fails when no other member can be reached), then it deletes `filesDir/device`
  and `members.json` and drops to the join flow. If leaving fails, nothing
  is deleted and Settings also offers Forget anyway, which deletes without leaving (`anyway`). Clients are stopped with `close()`, never left to the
  garbage collector: a collected-later client still holds the directory.
  `ClientHolder.kt` owns the running client and exposes client lifetime,
  roster cache, chat history, unread counts, forwards, and transfer state
  as Compose snapshot state. A roster fetch merges with the one shown in `mergeRoster` (pure, tested in `RosterTest`); terminal output and exits reach their session's terminal through `toTerminal`. `Feedback.kt` has `toast` and `copyToClipboard`, safe from any thread; nothing else calls `Toast` or the clipboard manager directly.
  The roster persists to `filesDir/members.json` so startup renders the
  device list instantly. The running client follows the mesh live, so
  `meshSync`/`meshMembers` read its members (names and `lastSeenSecs`
  presence) without a relay round trip; `ClientHolder` syncs on a 2
  minute timer, when listening starts, and on the `MeshJoined`,
  `Roster`, `MemberSeen` and `MeshLeft` events. The dot is green when
  `MeshMember.connected` (a direct link or live connection; the client
  re-dials online members every 30 s, backing off to 10 minutes for one
  it cannot reach, and emits `Roster` on every
  connection change; never saved), amber when only the advert is fresh
  (under ten minutes, aged forward from `rosterAgeBase` on a 15 s tick),
  grey otherwise.
  The device lives in `filesDir/device` (pref `device_dir`). Creating a mesh from the phone needs UI that does not
  exist yet; the desktop app or a CLI device creates it. Inviting is approving a join request
  (see Runtime behavior). The join screen's `meshJoin` runs
  a temporary device for `filesDir/device`; it is released when the call
  returns, and only then does `ClientHolder.restart` start the app's
  client there (one device per directory).
- `app/.../Share.kt` (0.12.0): this phone's screen for a member. Off until turned on in Settings > Screen (pref `share_screen`; `Share.offer` hands it to each client). `Share` keeps who waits and who sees; `ShareActivity` asks and leads to Android's own prompt, which comes at every session whatever the rules say; `ShareService` (type mediaProjection) runs a session, with Stop and Stop control in its notification; `Capture` is the virtual display into the phone's VP8 encoder, at the size and bitrate `ScreenStream.plan` says. While the viewer is behind or paused the display loses its surface, so nothing is encoded that would have to be sent, and getting it back redraws the whole screen. Android's yes is for one member and one session: `drop` forgets it.
- `app/.../Hands.kt` (0.12.0): the accessibility service that acts for a member in control. It asks for no events and cannot read windows; keep it so. `Finger` plays one live finger in continued gesture segments, `HeldKeys` maps keys (Escape Back, Super alone Home, Alt+Tab Recents), text goes through the service's input connection (Android 13+). A held key repeats here, not at the viewer.
- `app/.../Terminal.kt` (0.6): a terminal on a member. `RemoteTerminal`
  holds one session's state; `RemoteTerminalView` draws Termux's
  `TerminalEmulator` with its `TerminalRenderer` (Apache 2.0, see NOTICE;
  only the emulator and renderer: Termux's `TerminalSession` forks a local
  process, which this app never does) and turns keys into terminal bytes;
  `TerminalScreen` is the full-screen page with an extra keys row (Esc,
  sticky Ctrl and Alt, Tab, arrows, Home, End, Paste). The session starts
  once the view knows its size (`ClientHolder.startTerminal`, blocking on
  a worker: the member may ask its user first, shown as "Waiting for X to
  approve"); Back closes it, which ends the session. The keyboard opens
  when the session starts; a tap brings it back and a drag scrolls back
  (the gesture listener claims `onDown`, or the view never sees the rest
  of a gesture). One terminal at a
  time. The Terminal icon sits on rows of devices whose `control` is set
  (computers); a refusal greys it (`ClientHolder.terminalRefused`). A
  phone hosts no terminal; it enables access prompts only while it shares its screen.
- `app/.../Screen.kt` (0.12.0): a member's screen, and control of it. `RemoteScreen` holds the one session (in `ClientHolder.screen`, so it survives a rotation): a reader thread takes frames from the FFI's `ScreenView` and feeds `Decoder` (MediaCodec, VP8), whose own thread draws and reports each picture as shown, without which the member holds back. No surface (a rotation, another app): the decoder goes, the member is asked to pause (0 fps) and the next surface starts from a keyframe; after two minutes away the session ends. `Viewport` (pure, tested) is the zoom and pan; `RemoteScreenView` a TextureView with it as its transform; `ScreenScreen` the full-screen page. The icon shows on rows of devices whose `screen` is offered. Control (offered as `ScreenOffer.CONTROL`) is a `ScreenInput` beside the view, used on an executor of its own since the other one may wait: `Control.kt` has `ControlTouch` (pure, tested: touches to clicks, drags, scrolling, zoom) and `Keys` (USB key numbers); the view's input connection types text as it is, and sticky Ctrl, Alt and Super go around the next key or click.
- `app/.../Access.kt` (0.10.0): the Access page, opened from Settings' Access card (a summary line and Open) or straight to one device from its menu on Devices ("Access for this device"; Back then closes the page instead of showing the list). Two tabs: Devices (a list with a line each: Blocked, its own send rule, or Follows the defaults; a device's page has Block above Send things, Allow or Block, greyed while blocked, and Use the defaults when it has its own rules) and Defaults (Send things for devices without their own rules; a change that affects any device names them in a confirmation). Block is also in the device menu, with `BlockDialog`; Unblock acts at once. Sending is the only group that applies to a phone: it serves no ports and hosts no terminal. Kept on the phone. Rules load off the main thread in `rememberAccess`, again whenever `ClientHolder.accessVersion` changes (every `setAccess`, `resetAccess` and `setBlocked` bumps it). Activity comes in 0.11.0, with screen requests. `setBlockedOrSay` is the one block flow (the menu and the page), and `changeOrSay` runs any access change off the main thread with a toast when it does not take.
- `app/.../Services.kt` (0.10.0, moved out of `MainActivity.kt`): the Services tab (`ServicesScreen`, `ServiceRow`, `ForwardDialog`) and shared names (`SharedRowItem`, `SharedDialog`).
- `app/.../NoscatService.kt`: the foreground service that keeps the client
  alive while the app is in the background. `startIfWanted` runs it only
  in a mesh and not disconnected, while the app is visible. The app starts the device one way, `ClientHolder.ensureRunning` (from `onStart`, after a join and on reconnect): the service when it is wanted, else a client for the app alone. Its type is
  dataSync: Android 15 allows six hours a day and then calls `onTimeout`,
  which stops it (opening the app starts it again). A start the system
  refuses (`startForeground` from the background) stops it instead of
  crashing. Not in a mesh, the activity closes the standalone client in
  `onStop` and starts it in `onStart` (`pauseStandalone`).
- Startup: `ClientHolder.init` (main thread) reads the Keystore and the
  saved roster, chats and transfers on the `noscat-init` thread; the
  `ready` latch opens when that is done, and `getOrStart` waits on it, so
  no client starts before the storage key is set. One writer thread saves
  the app's files in order, each with `AtomicFile` (`writeLater`,
  `deleteLater`: Forget deletes through it, after queued writes).
- The inbox is the external files dir from Android 10, and
  `filesDir/inbox` before (where the external dir is readable by apps
  with the storage permission) or without external storage.
- `app/.../Relays.kt` (0.11.0): what Settings > Network shows: which devices the mesh waits for before the switch, and after it only fallback relays and STUN servers that are left over, with a way to drop them. With neither, the card is hidden. The switch happens by itself and shows no message (a decision, not an omission).
- `scripts/build-native.sh`: cross-compiles the `noscat-ffi` crate
  for arm64, strips the .so into `app/src/main/jniLibs/`, and regenerates the
  Kotlin bindings. `local` builds the `~/Documents/noscat` checkout.
- `app/src/main/java/uniffi/`: generated Kotlin bindings (git-ignored,
  regenerated by the script at build time).

## Commands (verified)

Native bridge: cross-compile `noscat-ffi` for arm64 (a published version, or the
local noscat checkout for unreleased changes), strip, and regenerate the Kotlin bindings (a few minutes
on a warm cache). The Rust build is the debug profile unless `PROFILE=release`
(LTO; built with symbols because uniffi reads the bindings from them, stripped
afterwards). `scripts/build-release.sh` does that plus a signed `assembleRelease`
(signing from the git-ignored `keystore.properties`; the keystore lives outside the
repo, never commit either). Version: `versionName` shares noscat's major.minor
(0.8.x runs noscat 0.8) and its patch counts app-only releases (0.5.1 was the
UX pass, matching noscat-desktop 0.5.1); `versionCode` goes up every release.

```
./scripts/build-native.sh local    # or a version number for a published crate
```

Install on a device (wireless debugging works; `adb` is not on PATH):

```
~/Android/Sdk/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug builds log the Rust side to a file (`startDebugLog` in
`ClientHolder.init`, debuggable builds only): `adb shell run-as
io.github.letdown2491.noscat cat files/noscat-debug.log`. Logcat (`-s
noscat:D`) has the app's own lines, including how long the start took.

Kotlin: build the app with the Gradle wrapper (committed). The host has no system
JDK; use the tarball JDK in `~/opt`:

```
JAVA_HOME=$(echo ~/opt/jdk-21*) ./gradlew :app:assembleDebug --no-daemon
```

Toolchain on this machine (installed by hand, nothing on the immutable host):
- Since 0.11.0: Gradle 9.9.4, AGP 9.5.3 with its built-in Kotlin, Kotlin 2.5.0, compileSdk 37.2. targetSdk stays 36: 37 asks the user for a new permission before an app may use the home network, so it comes with 0.13.0, whose Bluetooth needs the same permission group (noscat's `docs/plan-0.13.0.md`).
- Every native library in the APK must be laid out for 16 KB memory pages, which some newer phones use (it works on 4 KB ones too). `build-native.sh` sets it for ours; Termux's `libtermux.so` has 4 KB and only starts local shells, so `app/build.gradle.kts` leaves it out. After adding a dependency with native code, check each `.so` in the APK with the NDK's `llvm-readelf -lW`: every LOAD line must end in 0x4000 or more.
- JDK 21 and Gradle 8.10.2 unpacked in `~/opt` (Gradle was only needed to generate
  the wrapper; use `./gradlew` for everything else).
- Android SDK at `~/Android/Sdk` (installed by Studio's first-run wizard), with
  `local.properties` pointing at it. `cmdline-tools/latest` lives inside the SDK;
  platforms 35 and 37 and build-tools 35/36 are installed. Licenses already accepted;
  to add packages:
  `JAVA_HOME=$(echo ~/opt/jdk-21*) ~/Android/Sdk/cmdline-tools/latest/bin/sdkmanager 'platforms;android-XX'`

UniFFI gotchas already paid for; do not regress:
- Kotlin bindings need JNA: `implementation("net.java.dev.jna:jna:5.19.1@aar")` in
  `app/build.gradle.kts` (the `@aar` classifier only; the plain jar duplicates
  classes and fails the build).
- Kotlin package comes from `crates/noscat-ffi/uniffi.toml` in the noscat repo
  (`[bindings.kotlin] package_name` = `uniffi.noscat`), not a bindgen flag.
- UniFFI 0.29 Kotlin: Rust constructors map to real Kotlin constructors
  (`NoscatClient(...)`, not `NoscatClient.new(...)`), flat errors surface as
  `NoscatException`, `u16` maps to `UShort`, `u64` to `ULong`, record fields are
  camelCased (`this_device` -> `thisDevice`), and free functions become top-level
  `generateIdentity()` / `identityFromSecret()` / `meshJoin(...)` etc. Check
  the generated file when the Rust surface changes.

## Upgrading noscat

The FFI crate is `crates/noscat-ffi` in the noscat workspace, version-locked to
the whole workspace (one version bump per release, all crates together). To pick
up changes: publish/bump there, update the version (or checkout path) in
`scripts/build-native.sh`, rerun it, and check whether the FFI surface grew; the
Kotlin bindings regenerate with it.

## Runtime behavior the app must handle (phase 1)

- Members advertise inside the group every two minutes (the client does this). On
  network change (Wi-Fi to cellular) `ClientHolder.watchNetwork` (a
  `ConnectivityManager` default-network callback registered in `init`) calls
  `networkChanged()` when the default network changes or its addresses do; expect
  connections to drop (`Event.TunnelClosed`) and come back on next use. noscat
  retries a failed chat send once on a fresh connection.
- Background survival needs the foreground service (`NoscatService`, started from
  `MainActivity`); without it, Android kills the UDP sockets when the app is
  backgrounded.
- File transfers complete asynchronously: `sendFile` returns the transfer id;
  `TransferStarted`, `TransferProgress` (both directions) and the outcome
  arrive as events carrying it. `ClientHolder.transfers` keeps them, with the
  history in `noBackupFilesDir/transfers.json` (cleared by Forget mesh).
  Inbound files land in the app inbox automatically.
- A rename in Settings calls `ClientHolder.rename`: saved to prefs and sent
  to the running client (`setDeviceName`), no restart.
- Join requests (`Event.JoinRequest`) wait in `ClientHolder.joinRequests`
  and show as cards on Devices with the pairing code the asker's screen
  shows too (`JoinReq.code`; it has no name before it is added); Approve calls
  `invite` off the main thread.
- `Notifier` posts notifications on three channels (Messages, Files, Join
  requests): chat unless that conversation is on screen in the foreground
  (`visibleChat`, `inForeground`), files received in the background, and
  join requests. Tapping one opens the chat or tab (`NavRequest`; the
  activity is singleTop). POST_NOTIFICATIONS is asked at first start.
  Foreground pop-ups name devices, never npubs (`nameOf`, `scrub`).
- The device files (`identity.nsec`, `mesh-state.json`, `mesh-history.json`,
  `access.json`, `services.json`, `url-names.json`) are sealed at rest:
  `ClientHolder.init` gets a 32-byte storage key from
  `IdentityStore.storageKey` (random, wrapped by the Keystore AES key, kept
  in prefs) and calls `setStorageKey` before anything touches the device
  dir. Plain files migrate on start. The app never reads `identity.nsec`:
  the client config passes no secret with a mesh dir. An unreadable key is
  never replaced (a new one would not open the files); only Forget mesh
  recovers.
- Backup and device-to-device transfer are off (`allowBackup="false"`,
  `res/xml/data_extraction_rules.xml` excludes everything): a restored
  device dir would make two phones the same device with diverging mesh
  state. A new phone joins as a new device.
- Chats persist in `noBackupFilesDir/chats.json` (500 per conversation,
  saved debounced); Forget clears them.
- Chat is asynchronous too: sends (`sendChat`, `sendClipboard`) are
  fire-and-forget; the optimistic bubble is marked delivered by the
  `ChatDelivered` event (the member acknowledged it), never by the call returning.
  Failure surfaces as `ChatFailed`; either event settles only the newest
  pending bubble. Tapping a failed bubble is `ClientHolder.retryChat` (the
  failed bubble goes, the text is sent as a new message); long-press opens
  Copy, Delete (`deleteChat`, this phone only) and Try again. Nothing is resent
  automatically: the member may have it. Incoming messages arrive as
  `ChatMessage`.
- Order: `displayOrder()` sorts the roster as noscat's `members()` does (by
  name, then unnamed; presence never reorders), because the roster keeps a
  cached name when a fetch has none. This phone is first on Devices, in its own THIS PHONE section.
  The chat list shows every member, latest conversation first, then device
  order.
- An outgoing send can be cancelled: `cancelTransfer(path, peer)` stops it
  between chunks (`TransferCancelled` event); the receiver keeps a
  resumable partial, so the next send of the same file continues.
- Port forwards are managed, not write-only: `forward()` returns an id,
  `listForwards()` snapshots them, `cancelForward(id)` stops one, and every
  end arrives as `ForwardStopped{id, error}` so the Services list
  reconciles.

## Conventions

- The product's name is **Noscat**: in UI text, launcher entries,
  notifications and prose in docs. `noscat` stays lowercase where it is an
  identifier: the command (`noscat up`), crates, packages, app ids, data
  folders, the `noscat:` pairing scheme, and code formatting in docs.
- Kotlin: package `io.github.letdown2491.noscat`, Compose + Material 3, minSdk 26.
- Commit messages: imperative, no em dashes.
- When Gradle work happens, prefer lockfiles and pinned versions so builds are
  reproducible from a clean checkout.
- Work on `master`; commit and push there. Releases are tagged `vX.Y.Z`
  (latest: v0.9.1) with the signed APK attached.
- Zapstore: `zapstore.yaml` is the listing. After the GitHub release is up, `zsp publish` in the repo root sends that release's APK to Zapstore; it signs with `SIGN_WITH` from `.env` (gitignored, never committed). The APK must stay arm64 only (`abiFilters` in `app/build.gradle.kts`) and signed with the same keystore, and `versionCode` must go up, or Zapstore refuses it.
