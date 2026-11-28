# ThorControls

Per-app refresh rates for the **AYN Thor**, plus an automatic sleep for the
bottom screen.

Pick the apps and games you care about, give each one **60 Hz** or **120 Hz**,
and ThorControls switches the Thor's refresh rate whenever you open them.

- **Your apps only.** Choose apps from a searchable list of everything
  installed. Apps you don't pick are left alone.
- **Per game, too.** Emulators get a separate gameplay rate, and detected
  RetroArch and DroidDeck (Steam) games can each have their own.
- **Bottom screen sleep.** The bottom screen turns black after the number of
  seconds you choose without a touch. Double-tap to wake it. Any app can keep
  it awake.
- **Small and quick.** No ads, no tracking, no accounts. Plain Android views
  on a true-black background for the OLED screens.

## Install

1. Open [Releases](https://github.com/bartm6/ThorControls/releases) and download
   the newest `ThorControls-v<version>-arm64.apk`.
2. Open it on the Thor and allow installing from your browser or file manager
   if Android asks.
3. Open ThorControls and tap **Open settings** on the *Finish setup* card.

Later updates: **Settings → Check for updates** finds new releases (including
prereleases), checks the download and its signature, and opens Android's
installer. Your settings carry over.

## Setup

ThorControls asks for two permissions. Both are in **Settings** (gear icon).

| Permission | Why |
|---|---|
| **Modify system settings** | To change the refresh rate. |
| **App detection** (accessibility) | To see which app is open on the top screen, and to notice touches on the bottom screen for bottom screen sleep. |
| **Game detection** (optional) | Separate rates per DroidDeck Steam game. Uses AYN's built-in system bridge, with a wireless-debugging pairing fallback. |

## Using it

**Choose apps.** Tap **Choose apps**, tick the apps and games you want, then
tap **Done**. Use the search box or the *Selected* filter to find them.

**Set a rate.** Every app has a switch: **Manual** (use the Thor's own
setting), **60** or **120**. 60 Hz shows in blue, 120 Hz in amber.

**Details.** Tap an app's row to open its details:

- **Gameplay** (emulators and DroidDeck): the rate while a game is running.
  *Menu* means it uses the app's own rate.
- **Detected games**: one rate per game. Tap a name to rename it, or
  **Find name** for Steam games.
- **Keep bottom screen awake**: shown while bottom screen sleep is on.
- **Add to category**: sort apps into your own sections. Use **Edit** on a
  section to rename or delete it.
- **Remove**: take the app off your list. Its rates are kept if you add it
  back.

**Master switch.** The switch in the top bar turns automatic switching on or
off. While it's off, the list is dimmed and the Thor goes back to its own
refresh-rate setting.

### Gameplay detection

| App | How the gameplay rate is detected |
|---|---|
| RetroArch | Its local status interface. In RetroArch, turn on **Settings → Network → Network Commands** (port 55355). |
| DroidDeck | Its local content provider, with Game detection enabled. |
| Dolphin, Azahar / Citra / Lime3DS, melonDS, Eden / Yuzu / Sudachi / Citron | The emulator's game screen versus its menu. |

### Bottom screen sleep

Turn it on in **Settings → Bottom screen**, then set **Sleep after** to any
number of seconds from 5 to 86,400.

- After that long without a touch, the bottom screen turns black. It's an OLED
  panel, so black pixels are switched off.
- **Double-tap** it to wake it. Single taps while it's asleep do nothing.
- Opening an app on the bottom screen restarts the countdown.
- It does nothing while the bottom screen is already off or the Thor is
  asleep.
- Tick **Keep bottom screen awake** in an app's details to stop it from
  sleeping while that app is open on the top screen.

### Backup

**Settings → Back up settings** saves your apps, categories, rates and
settings to a JSON file. **Restore settings** loads one.

## How it works

Android's refresh-rate settings (`min_refresh_rate` / `peak_refresh_rate`)
affect both of the Thor's screens. Changing them while the 60 Hz bottom panel
is off can leave it black, so ThorControls only writes them when both screens
are on and settled. If the Thor is in top-screen-only mode, the bottom screen
is switched on for the change and off again 1.5 seconds later. A change that
fails isn't retried until a different rate is needed, and a rate you change
yourself in AYN's control center isn't overridden until the next app switch.

Bottom screen sleep draws a black accessibility overlay on the bottom
display, plus a 1×1 pixel watcher that notices touches there.

## Privacy

- No analytics, ads or accounts.
- Network use: RetroArch's status on `127.0.0.1` only, Steam names only when
  you tap **Find name**, and GitHub only when you check for updates.
- The accessibility service reads which app is open and notices touches on
  the bottom screen. It doesn't read keystrokes or screen text.

## Building

Requirements: **Git**, **Node.js** (no `npm install` needed), and optionally
Android Studio (SDK 35 and JDK 17) for local build checks.

```sh
npm run setup-signing   # once: create the release key and the 4 GitHub secrets
npm run deploy          # check, raise the version, commit, push
npm run deploy -- -m "What changed"
npm run bump            # only raise the version
```

`npm run deploy` refuses to upload if a check fails: missing build files,
Java files outside `com.thor.controls`, signing keys or other private files
in the folder, or a failed local Gradle build.

GitHub Actions then builds an R8-optimized ARM64 APK and publishes every new
version as a **prerelease**. When a prerelease is good, open **Actions →
Publish full release → Run workflow** to make it a full release (the same
APK, not rebuilt).

Without the signing secrets, builds are test APKs under **Actions →
Artifacts** only: their key changes every run, so they could never update an
installed copy.

Manual builds: `./gradlew :app:assembleDebug`, or `:app:assembleRelease` for
the optimized APK. Windows: `gradlew.bat`. VS Code tasks are under
**Terminal → Run Task → Thor: …**.

### Signing

Every update must be signed with the same key, or Android refuses to install
it over the old one. `npm run setup-signing` creates the key in
`ThorControls-signing` in your user folder, outside the project. **Back that
folder up.** Without it, installed copies can't be updated without
uninstalling, which erases their settings. Never commit the key.

### Settings format

All saved settings live in one SharedPreferences file, and their keys are
listed in `ProfileStore.java`. Keep them stable so updates carry settings
over.

### Project layout

| File | Role |
|---|---|
| `RateController` | Writes refresh rates safely (both screens on, settled). |
| `AppMonitorService` | Accessibility service: foreground app, game detection, sleep. |
| `BottomScreenSleeper` | Bottom screen sleep and double-tap wake. |
| `ProfileStore` | All saved settings (stable keys). |
| `MainActivity`, `SettingsSheet`, `AppPicker`, `Ui` | The interface. |
| `RetroArchProbe`, `DroidDeckProbe`, `ActivityModeDetector` | Gameplay detection. |
| `AppUpdater` | Verified updates from GitHub Releases. |

## Compatibility

- **Device:** built for the AYN Thor on stock firmware (Android 13, ARM64).
- **Android versions:** `minSdk` 30, `targetSdk` 33.
- **Testing:** refresh-rate switching and bottom screen sleep rely on AYN's
  firmware behaviour, so test changes on a real device.
- **History:** formerly *ThorRefreshRateControl* (`com.thor.refreshrate`).
  ThorControls (`com.thor.controls`) is a separate app, so move your settings
  with a backup.
