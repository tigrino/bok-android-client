# Map

Keep this map current: update it in the same change that adds, moves, renames or
removes a file or section.

## Files

| Path | Content |
|---|---|
| `README.md` | What the app is, how it works, joining a network, rules for contributions |
| `doc/DESIGN.md` | What the app does and how: processes, library interface, storage, connection, recovery, screens, enrolment, tests, gaps |
| `app/build.gradle.kts` | Build of the app, versions of Android |
| `app/src/main/AndroidManifest.xml` | Permissions, services and their processes |
| `app/src/main/aidl/` | Interfaces between the processes |
| `app/src/main/kotlin/net/tigr/bok/*.kt` | What the service and the screens share: texts of errors, the network below the VPN |
| `app/src/main/kotlin/net/tigr/bok/core/` | Library interface, its results, requests and replies, routes, state of the connection. No Android classes |
| `app/src/main/kotlin/net/tigr/bok/data/` | Networks, open requests, encrypted storage, the wish to be connected |
| `app/src/main/kotlin/net/tigr/bok/vpn/` | VPN service, check, recovery, notifications, log |
| `app/src/main/kotlin/net/tigr/bok/ui/` | Screens |
| `app/src/main/res/` | Texts, icons, theme, backup rules |
| `bok/`, `.gitmodules` | Submodule: source code of the Bok library at a fixed commit. Changes belong into its own repository |
| `app/src/library/` | Connection to the library (JNI), for debug and release builds |
| `app/src/standin/` | Stand-in for the library, and a tool that makes a network look as if 1.0.0 had stored it. Only for `test/device/run.py`, never published |
| `app/src/test/`, `app/src/androidTest/` | Unit tests, tests inside the app on a device. Written from `doc/DESIGN.md`, not from the code |
| `test/device/` | Tests of the installed app from outside, through adb, and scripts that make throwaway networks, replies and invitations |
| `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `gradle/` | Build settings, versions and checksums of tools and libraries |
| `doc/icon.svg` | The icon of Bok, for this project and others. The app has its own copy as vector drawables in `app/src/main/res/` |
| `fastlane/` | Icon, texts and changes of each version, for the release and later for F-Droid |
| `RELEASING.md` | Version numbers, and how a release is built, checked and published |
| `CLAUDE.md` | This map |
| `LICENSE` | MIT licence |
| `.gitignore` | Excludes local files, signing keys, key material, captures, logs and build output |

## Local files, never committed

| Path | Content |
|---|---|
| `local/` | Notes and coordination between projects. Nothing from it may be copied into committed files without a check for private details |

## Where to find what

| Question | Place |
|---|---|
| What may be committed | `README.md`, Contributing |
| Parts of the app and their processes | `README.md`, How it works |
| Enrolment of a device | `README.md`, Joining a network, and `doc/DESIGN.md`, section 9 |
| Threats, rules, remaining risks | `doc/DESIGN.md`, sections 1 and 12 |
| Behaviour after a crash or an update | `doc/DESIGN.md`, section 6 |
| Texts about the state of a connection | `doc/DESIGN.md`, section 7 |
| New settings from the administrator, and the way back from them | `doc/DESIGN.md`, section 15 |
| Wire format, replay protection, library | the Bok repository, `doc/` |
