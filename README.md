# Bok for Android

<img src="doc/icon.svg" alt="Icon of Bok: a bright mesh in a dark cloud" width="128" align="right">

An Android app for [Bok](https://github.com/tigrino/bok), a mesh VPN that does not look like
one. Bok is [Nebula](https://github.com/slackhq/nebula) with a disguise: the packets that
nodes exchange look like random data, so that filters which search for known VPN protocols
find nothing to recognise.

> **Status:** early development. The app connects to a Bok network and carries traffic in an
> emulator. It has not been tested on real devices. No release has been published.

## What it will do

- Connect a phone or tablet to a Bok network as a normal node.
- Join a network without the private key ever leaving the device.
- Keep several networks, with one active at a time.
- Work with Android's always-on VPN, and leave selected apps out of the VPN.
- Show which devices are connected, directly or through a relay, and name the likely cause
  if a connection fails.

The app will contain no advertising, no tracking and no updater of its own. It needs a Bok
network that you or somebody you know runs. There is no central service.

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

**Scan an invitation** (planned, needs a version of Bok that is not published yet). The administrator creates an invitation on a computer. The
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
the difference.

The tests on a device delete the data of the app there. The app runs on Android 8.0 and newer. It is planned to be distributed
through [F-Droid](https://f-droid.org).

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
