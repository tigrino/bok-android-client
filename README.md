# Bok for Android

An Android app for [Bok](https://github.com/tigrino/bok), a mesh VPN that does not look like
one. Bok is [Nebula](https://github.com/slackhq/nebula) with a disguise: the packets that
nodes exchange look like random data, so that filters which search for known VPN protocols
find nothing to recognise.

> **Status:** early development. There is no working app yet. This page describes what is
> being built.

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
a crash there does not end the screens.

## Joining a network

This is the planned procedure:

1. The phone creates its keys and shows a *request*, as a QR code or a text. It contains no
   secrets.
2. The administrator of the network reads the request on a computer, compares a short code
   with the one on the phone and signs the certificate. The result is a *reply*, encrypted for
   this phone.
3. The phone reads the reply, shows the name of the network and connects.

Existing configurations can be imported as well.

## What it does not do

- The limits of Bok apply. It does not hide that, when and how much two devices communicate,
  and it does not help in networks that block all UDP or admit only known protocols.
- Bok nodes cannot talk to plain Nebula nodes.
- The clock of the phone must agree with the other nodes within two minutes. Automatic time
  is sufficient.

## Building and installing

There is nothing to build yet. The app is planned for Android 8.0 and newer and for
distribution through [F-Droid](https://f-droid.org).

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
