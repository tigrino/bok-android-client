# Bok for Android

<img src="doc/icon.svg" alt="Icon of Bok: a bright mesh in a dark cloud" width="128" align="right">

An Android app for [Bok](https://github.com/tigrino/bok), a mesh VPN that does not look like
one. Bok is [Nebula](https://github.com/slackhq/nebula) with a disguise: the packets that
nodes exchange look like random data, so that filters which search for known VPN protocols
find nothing to recognise.

> **Status:** version 1.3.0 takes over new settings from the administrator. It is tested thoroughly in an emulator with Android 8 to 16. Version 1.1.0 was
> also tested briefly on two tablets with Android 15 and 16. How it does over weeks, on phones and with mobile data is not known yet, so keep
> another way to your computers at first.

## What it does

- Connect a phone or tablet to a Bok network as a normal node.
- Join a network by scanning an invitation, or with a request, so that the private key never leaves the device.
- Keep several networks, with one active at a time.
- Work with Android's always-on VPN, and leave selected apps out of the VPN.
- Reach the devices of the network by name, such as `nas.bok`, if its lighthouses run Bok 1.1.0 or newer. All other
  names are looked up as without the VPN.
- Show the groups of this device and of the others. Groups are part of a certificate, and a computer can use them to decide whom it lets in.
  It needs lighthouses with Bok 1.1.0 or newer for the groups of the others.
- Take over a new certificate, new settings and new network keys that the administrator has put on the lighthouses, if the network allows it. The app goes back
  to the previous ones if the new ones do not work, and asks before routes, name servers or the ending of the names change. For each network you can choose to be
  asked every time, or never to fetch anything. It needs lighthouses with Bok 1.3.0 or newer.
- Show which devices are connected, directly or through a relay, and name the likely cause
  if a connection fails.

The app contains no advertising, no tracking and no updater of its own. It needs a Bok
network that you or somebody you know runs. There is no central service.

## Installation

Download `bok-VERSION-release.apk` from the [releases](https://github.com/tigrino/bok-android-client/releases) and open it on the
phone. The app needs Android 8.0 or newer. Android asks whether the browser or file manager may install apps.

The certificate of the signature has this SHA-256 fingerprint. `apksigner verify --print-certs FILE` shows it, and Android refuses
an update with another signature:

```
2af834e7cf6cd0d03ee43a50c3e853b780f93edaf030069622461f328fd63bae
```

The app has no updater. Look at the releases from time to time, or let an app such as
[Obtainium](https://github.com/ImranR98/Obtainium) do it. Distribution through F-Droid is planned.

**Versions.** The first two numbers are those of the Bok release that the app belongs to, for example 1.0. The last one
counts the corrections of the app and is independent of Bok. The log page of the app shows which version of Bok it contains.

## How it works

```
   screens                    Kotlin, Jetpack Compose
        |
   VPN service                own process, Android's VpnService
        |
   JNI layer                  small, in C
        |
   Bok library                Go, built from the Bok repository
```

The wire format, the encryption and the replay protection are those of Bok. The app contains
no second implementation of them. The library runs in the process of the VPN service, so that
a crash there does not end the screens. Imported configurations are checked in another,
isolated process without network access.

[doc/DESIGN.md](doc/DESIGN.md) describes the app in detail, including the threats it
considers, the known gaps and the remaining risks.

## Joining a network

There are two ways. *Join a network* in the app offers both.

**Scan an invitation.** The administrator creates an invitation on a computer with `bok invite`. The
phone scans it from the screen, the user sees what the network will carry, and joins. The invitation contains the private key of the
phone, so nobody else may see it. For a phone in another place, it can be a file with a password.

**Create a request.** The private key never leaves the phone:

1. The phone creates its keys and shows a *request*, as a QR code or a text, and a short code.
   The request contains no secrets.
2. The administrator of the network reads the request on a computer, types the code that the
   user reads out, and signs the certificate. The result is a *reply*, encrypted for this phone,
   and a code for the network.
3. The phone reads the reply. The user types the code of the network, sees what the network will
   carry, and connects.

Existing configurations can be imported as well.

## What it does not do

- Names of devices do not work while a fixed provider is set under "Private DNS" in Android, and not in apps that look up names by
  themselves, such as a browser with its own secure DNS. Addresses always work.
- The limits of Bok apply. It does not hide that, when and how much two devices communicate,
  and it does not help in networks that block all UDP or admit only known protocols.
- Bok nodes cannot talk to plain Nebula nodes.
- The clock of the phone must agree with the other nodes within two minutes. Automatic time
  is sufficient.

## Building and testing

You need JDK 17 or newer, Gradle 9.9.4, and the Android SDK with platform 36, build tools 36.0.0
and NDK 29.0.14206865. The path to the SDK is taken from `ANDROID_HOME`. The Bok library is built
from the submodule `bok` and needs Go 1.27.5, make, patch and Perl. Another version of Go is
refused, because it would give another library. The first build downloads the modules of the
library and checks them against its `go.sum`.

```
git submodule update --init      # the source code of the library
gradle assembleDebug             # the app, in app/build/outputs/apk/debug/
gradle testDebugUnitTest         # unit tests
gradle lintDebug                 # static checks
gradle connectedDebugAndroidTest # tests on a device or emulator
gradle assembleStandin           # the app for the next command, with a stand-in for the library
python3 test/device/run.py SERIAL # tests of the installed app from outside, needs an emulator
```

`-PbokAbis=x86_64` builds the library only for the processor of an emulator, which is faster.

After a change of a library, record the checksums again with
`gradle --write-verification-metadata sha256` and the first three Gradle commands, and look at
the difference. Use an empty directory as `GRADLE_USER_HOME` for it, because files that are already there are not recorded.

The tests on a device delete the data of the app there. The app runs on Android 8.0 and newer.
[RELEASING.md](RELEASING.md) describes how a release is made.

## Contributing

- This repository is public. Never commit keys, tokens, certificates, real configuration
  files, packet captures, logs, screenshots of real networks, local paths, personal notes, or
  real host names, network names, addresses and other details of a deployment. Review
  `git diff --cached` before each commit. `.gitignore` is a safety net, not a check.
- Examples and test data use 192.0.2.0/24, 198.51.100.0/24, 203.0.113.0/24, 2001:db8::/32 and
  `example.com`. Addresses inside the VPN use 10.20.30.0/24.
- Libraries must be open source, because F-Droid builds the app from source. No binaries are
  committed.
- Changes to the protocol or to the library belong into the Bok repository.

## Licence

Published under the [MIT licence](LICENSE), copyright 2026 Albert 'Tigr' Zenkoff. Nebula is
copyright Slack Technologies, Inc. and also under the MIT licence. This is an independent
project and not connected with the Nebula authors.
