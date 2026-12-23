# EdgeKeys

A lightweight Android application that provides customizable, floating keyboard controls over **Minecraft Bedrock Edition** on Android, by injecting real Linux keyboard events through the kernel's **uinput** subsystem.

EdgeKeys lets touchscreen players place action buttons at the extreme edges of the screen - including regions where Minecraft's native touch-control editor refuses to place buttons - while Minecraft keeps treating the touchscreen normally for camera movement.

**What EdgeKeys is NOT:** it is not an auto-clicker, a macro recorder, a game modification, or a replacement Minecraft interface. It does not touch Minecraft's files, inject code into Minecraft, or require Minecraft-specific patches. It is an external input-overlay application.

---

## Implementation status (honest)

| Stage | Status |
| --- | --- |
| Application code implemented (Kotlin) | Done |
| Native uinput helper implemented (C) | Done |
| Helper C file compiled | Yes - syntax checked with host GCC, `-Wall -Wextra`, zero warnings. NOT yet cross-compiled with the Android NDK |
| Gradle project resolved / APK built | NOT yet - no Android SDK/NDK available in the authoring environment. First build must happen in Android Studio |
| Installed on device | Not yet |
| Tested on an emulator | Not yet |
| Tested on the actual RMX2185 | Not yet |
| Verified in Minecraft Bedrock | Not yet |

No hardware or Minecraft test has been performed and none is claimed. See [Testing plan](#testing-plan) for the staged checklist.

---

## Target device

Primary development and testing device:

- Realme C11 (2020) - RMX2185 / RMX2185T2
- SoC: MediaTek Helio G35 (MT6765), GPU PowerVR GE8320, 2 GB RAM
- Android 11 (API 30), kernel Linux 4.9.190
- Root: Magisk (su available), SELinux permissive
- Verified on the device: `/dev/uinput` exists (`CONFIG_INPUT_UINPUT=y`), `/dev/input/event*` present

The app targets API 26+ (minSdk 26), `targetSdk 30` (chosen deliberately: Android 11 device, and it avoids the Android 14+ foreground-service-type requirements). `compileSdk 34`. ABIs built: `armeabi-v7a`, `arm64-v8a`, `x86_64` (the last one for emulator testing).

---

## Repository structure

```
app/build.gradle                    module config (AGP 8.5.2, Kotlin 1.9.24, NDK/CMake)
app/proguard-rules.pro              minification disabled; rules kept for future use
app/src/main/AndroidManifest.xml    permissions (overlay, FGS, notifications), components
app/src/main/cpp/
  uinput_keyboard.c                 root helper: uinput device + abstract socket server
  bootstrap.c                       no-op shared lib that forces the helper build
  CMakeLists.txt                    builds the helper and stages it into jniLibs/<abi>/
app/src/main/java/dev/edgekeys/
  KeyMap.kt                         Linux keycodes + picker catalog + ButtonSpec model
  LayoutManager.kt                  layout persistence, defaults, named profiles
  StatusBus.kt                      dependency-free status/event bus (main-thread dispatch)
  InputBackend.kt                   backend interface (root/uinput today, Shizuku later)
  RootManager.kt                    su probing, helper install to /data/adb, launch
  RootUinputBackend.kt              socket client: KEYDOWN / KEYUP / RELEASEALL / PING
  InputManager.kt                   FIFO routing + per-key reference counting
  OverlayButton.kt                  per-button view (pointer-id multi-touch, own window)
  OverlayController.kt              WindowManager add/remove, edit-mode dragging
  overlay/OverlayService.kt         foreground service wiring everything together
  MainActivity.kt                   status + controls
  SettingsActivity.kt               layout editor (keys, size, color, opacity, enable)
app/src/main/res/                   strings, colors, theme, vector icons
```

---

## Architecture

```
+-----------------------------------------------------------------+
| Minecraft Bedrock                                               |
|   touchscreen  <- native touch input (camera etc.)  UNTOUCHED   |
|   keyboard     <- Android input framework <- /dev/input/eventX  |
+-----------------------------------------------------------------+
                                     ^
                                     | evdev events (EV_KEY + EV_SYN)
+------------------------------------+----------------------------+
| edgekeys_helper (root, C)          |                            |
|   owns /dev/uinput                 |                            |
|   creates "EdgeKeys Virtual        |                            |
|    Keyboard" (BUS_USB)             |                            |
|   abstract unix socket server      |                            |
|   "dev.edgekeys.helper.v1"         |                            |
+------------------------------------+----------------------------+
                 ^  KEYDOWN 57 / KEYUP 57 / RELEASEALL ...
                 |  abstract unix domain socket (LocalSocket)
+----------------+-----------------------------------------------+
| EdgeKeys app (Kotlin)                                           |
|   OverlayService (foreground, notification)                     |
|     OverlayController  - one WindowManager overlay window per   |
|                          button (TYPE_APPLICATION_OVERLAY,      |
|                          NOT_FOCUSABLE + NOT_TOUCH_MODAL +      |
|                          LAYOUT_IN_SCREEN)                      |
|     OverlayButton      - per-button multi-touch state machine   |
|     InputManager       - per-key press counting, FIFO worker    |
|     RootUinputBackend  - InputBackend implementation (socket)   |
|     RootManager        - su lifecycle, helper install/start     |
|     LayoutManager      - button configs, JSON in SharedPreferences|
+-----------------------------------------------------------------+
```

Key design decisions:

- **One overlay window per button.** Touches anywhere outside a button's window pass straight through to the game, so camera drag always works. Multi-touch across buttons is naturally independent (separate touch streams per window), and within one button every pointer id is tracked individually - no global pressed flag.
- **Persistent root helper.** `su` is executed once per overlay session, not per keystroke. The app talks to the helper over an abstract Unix domain socket.
- **Stuck-key safety.** The helper releases all keys when: the client disconnects, a new client connects, SIGTERM/SIGINT/SIGHUP arrives, its parent dies (`PR_SET_PDEATHSIG`), or stdin closes (app process death). The app additionally sends `RELEASEALL` when hiding the overlay, reloading layouts, toggling edit mode, and on service shutdown. Two buttons mapped to the same key are ref-counted in `InputManager` so releasing one does not release the other.
- **Kernel-ABI-safe events.** The helper writes a fixed-layout `input_event` whose `long` fields match the kernel's per ABI (32-bit userland on a 64-bit kernel gets the compat layout automatically).

---

## Root helper protocol

Line-based UTF-8 text over the abstract Unix socket `dev.edgekeys.helper.v1`, `\n` terminated. The helper sends `READY edgekeys-helper v1` after each accepted connection and replies to every command.

| Command (app to helper) | Effect | Reply |
| --- | --- | --- |
| `KEYDOWN <code>` | Emit `EV_KEY <code> 1` + `EV_SYN`. Duplicate down for an already-held code is ignored. Codes outside the registered set answer `ERR bad code`. | `OK` |
| `KEYUP <code>` | Emit `EV_KEY <code> 0` + `EV_SYN`. Stray up (not held) is ignored. | `OK` |
| `RELEASEALL` | Emit key-up for every held key. | `OK` |
| `REPEATCFG <delay> <rate>` | Helper-side autorepeat in ms (`EV_KEY value=2`). `0 0` disables (default). | `OK` |
| `PING` | Liveness probe. | `PONG` |
| `STATUS` | Device state query. | `READY uinput ok` or `NODEVICE` |
| `EXIT` | Clean shutdown: release all, `UI_DEV_DESTROY`, exit. | `BYE` |

Errors: `ERR <reason>` lines. Diagnostics on failure are written to stderr as `FATAL: ...` (e.g. `FATAL: cannot open /dev/uinput: Permission denied`) and are surfaced by the app in its status UI.

Every `EV_KEY` event is followed by its own `EV_SYN SYN_REPORT`. The virtual device registers `EV_KEY`, `EV_SYN`, `EV_REP` and a full standard US keyboard key set (letters, digits, modifiers, F1-F12, keypad, nav, punctuation) with `BUS_USB` identity, so Android classifies it as a USB keyboard and Minecraft sees ordinary keyboard input.

---

## Default layout and mapping

| Button | Linux key | Code |
| --- | --- | --- |
| W / A / S / D | KEY_W / KEY_A / KEY_S / KEY_D | 17 / 30 / 31 / 32 |
| JMP | KEY_SPACE | 57 |
| SNK (sneak) | KEY_LEFTSHIFT | 42 |
| SPR (sprint) | KEY_LEFTCTRL | 29 |
| INV | KEY_E | 18 |

These are defaults only - **every button's key mapping is configurable** in the button editor (full standard keyboard list, in `KeyMap.kt`, kept in sync with the helper's registered keys). Simultaneous key presses are supported (W+Space, W+A, W+Shift, W+Ctrl, A+D, ...).

Note: Minecraft's attack/use actions are normally mouse-driven; keyboard equivalents depend on Minecraft version and user key binds. Attack/Use buttons are therefore not in the default set - add them via "+ Add button" and map them to whatever works in your Minecraft config (spec suggests LEFT CTRL / RIGHT CTRL as candidates).

---

## Building

Requirements:

- Android Studio Koala (2024.1.1) or newer, or command-line Gradle 8.7+
- JDK 17
- Android SDK Platform 34
- NDK (default current) and CMake 3.22.1 - install via SDK Manager ("SDK Tools" tab)

Steps:

1. Clone this repository and open it in Android Studio. The Gradle wrapper JAR is intentionally not committed (binary); Android Studio will sync using `gradle/wrapper/gradle-wrapper.properties` (Gradle 8.7). For a terminal build, run `gradle wrapper --gradle-version 8.7` once with a local Gradle, then use `./gradlew`.
2. `Build > Make Project` or `./gradlew assembleDebug`.
3. Install: `adb install app/build/outputs/apk/debug/app-debug.apk`.

Release builds are signed with the debug keystore for convenience (personal use); adjust `app/build.gradle` for your own signing config.

**Verify the helper made it into the APK:**

```
unzip -l app-debug.apk | grep libedgekeys_helper.so
```

If it is missing, check the CMake build: the `edgekeys_bootstrap` shared-library target (a no-op) forces the `edgekeys_helper` executable to compile, and a POST_BUILD step stages the binary as `app/src/main/jniLibs/<abi>/libedgekeys_helper.so`, which AGP always packages into the APK. `RootManager` also has an APK-extraction fallback and will report a clear diagnostic if the binary cannot be found at runtime.

---

## Usage

1. Grant overlay permission (button in the app opens Android's display-over-apps settings).
2. Tap **Start overlay**. Confirm the Magisk root prompt once; the helper is installed to `/data/adb/edgekeys/helper` and kept alive for the session.
3. **Button settings** opens the editor: add/remove buttons, change label, key, size (36-96 dp), color, opacity, enable/disable, and save/load named profiles or reset to defaults. Changes apply live to a running overlay.
4. **Edit mode: ON** makes the overlay buttons draggable - position them anywhere, including screen edges Minecraft does not allow. Edit mode disables key sending while active. Dragging is saved automatically.
5. The persistent notification offers **Show / hide** (hiding releases all keys) and **Stop**.
6. Stop the service (or hide the overlay) to release every held key.

The app works entirely offline. No analytics, no network permission.

---

## Minecraft notes

- The intended behavior: touchscreen keeps camera movement; the virtual keyboard handles movement and actions; Minecraft should detect "EdgeKeys Virtual Keyboard" like any USB keyboard (you have verified on this device that Minecraft accepts simultaneous physical-keyboard + touch input; EdgeKeys produces exactly that kind of input).
- If Minecraft does not react, check that the virtual device exists while the overlay runs:

```
adb shell su -c "cat /proc/bus/input/devices | grep -A4 EdgeKeys"
adb shell getevent -il | grep -i edgekeys
```

- If keys reach Android but not Minecraft, try toggling Minecraft's keyboard detection (open/close its settings) while the overlay is running, since Minecraft may only rescan input devices on certain events.
- If the helper fails to start under SELinux enforcing, either keep the device permissive (it already is on the target device) or move the helper install path from `/data/local/tmp` to `/data/adb/edgekeys` (already the default here, Magisk-owned and exec-friendly).

---

## Testing plan

Do not tick anything that has not actually been run.

**Stage 1 - Android project**
- [ ] Gradle build succeeds (debug APK)
- [ ] APK installs on RMX2185
- [ ] Overlay permission flow works
- [ ] Foreground service starts and stops, notification shows

**Stage 2 - Native keyboard**
- [ ] Root prompt appears and is granted
- [ ] Helper installs to `/data/adb/edgekeys/helper` and stays alive
- [ ] `getevent -il` lists "EdgeKeys Virtual Keyboard" while overlay runs
- [ ] Virtual device disappears after service stop

**Stage 3 - Overlay**
- [ ] Buttons draw over Minecraft, touches outside buttons reach the game
- [ ] Dragging in edit mode works; positions survive service restart
- [ ] Multi-touch: two fingers on two buttons press two keys simultaneously
- [ ] Hiding overlay / stopping service releases all keys (verify with `getevent`)

**Stage 4 - Minecraft**
- [ ] Minecraft recognizes keyboard input from the virtual device
- [ ] Movement (WASD) while rotating camera with the touchscreen simultaneously
- [ ] Jump while moving; multiple simultaneous buttons
- [ ] Hide/restore overlay does not leave stuck keys
- [ ] All keys released when the service stops

---

## Performance notes

For the 2 GB / Helio G35 target: zero-dependency app (no AndroidX, no Compose), classic views only; no animations; reused Paint objects and no per-frame allocations in the overlay; per-button windows instead of a full-screen interception layer; a single FIFO worker thread for input (no polling - event-driven socket I/O); helper uses `poll()` with no idle wakeups when autorepeat is disabled.

---

## Roadmap (not implemented yet)

Multiple saved profiles per game, optional virtual mouse (must not replace touch camera), controller backend, layout import/export, adjustable button shapes, custom icons, toggle/hold modes, D-pad, virtual joystick, per-button repeat config, Shizuku backend (only if it can reliably operate `/dev/uinput`; the `InputBackend` interface is the extension point).

---

## License

MIT - see [LICENSE](LICENSE).
