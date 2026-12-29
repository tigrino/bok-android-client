# Design of the Android app

Author: Albert 'Tigr' Zenkoff
Status: Draft under review
Date: 2026-12-29

This document defines what the app does and how it is built. The wire format, the encryption
and the C interface of the library belong to [Bok](https://github.com/tigrino/bok). Sections
marked *planned* are not implemented yet.

## 1. Goals

1. A phone or tablet with Android 8.0 (API 26) or newer takes part in a Bok network as a
   normal node.
2. Private keys that are created on the device never leave it.
3. The app never claims a connection that does not exist, and names the likely cause of a
   failure without guessing.
4. The VPN returns by itself after a crash, a change of the network, and a restart of the
   device if always-on VPN is active.
5. F-Droid can build the app from source. No advertising, no tracking, no updater, no
   proprietary library.

### Threats

| Attacker | Protection |
|---|---|
| Another app on the device | App sandbox, no exported component except the start screen and the VPN service, which only Android may bind |
| Somebody with a copy of the storage or a backup | Networks are encrypted with a key in the Android Keystore, backups are switched off |
| Somebody who sees the screen or the list of recent apps | Pages with secrets block screenshots, secret fields are masked |
| An imported file | Size limit, strict check by the library, no file or listener opened because of a configuration |
| An observer of the network | Matter of Bok |

Not covered: a compromised system, root access, and somebody who can use the unlocked device.

## 2. Processes and components

| Component | Process | Purpose |
|---|---|---|
| `ui.MainActivity`, `ui.MainViewModel` | main | Screens |
| `vpn.GuardService` | main | Restarts the VPN after a crash (section 6) |
| `vpn.BokVpnService` | `:vpn` | Android's `VpnService`, runs the node |
| `vpn.ControlService` | `:vpn` | Lets the screens call the library through the AIDL interface `IControl` |

Only `:vpn` loads the library, also for checking a configuration. A crash of the library ends
this process and nothing else. Only `MainActivity` and `BokVpnService` are exported, the latter
with the permission `BIND_VPN_SERVICE`.

## 3. Library

`core.BokCore` has one method per function of the C interface, version 1. All of them can block
and are never called on the main thread.

```kotlin
interface BokCore {
    fun version(): String
    fun check(config: String, keys: String, pki: String?): String
    fun start(config: String, keys: String, pki: String?, tunFd: Int, logFd: Int): String?
    fun await(): String?
    fun stop()
    fun rebind()
    fun status(): String
}
```

`start` owns `tunFd` from the call on, also if it fails. `start` returns an error or null.
`await` blocks until the node has stopped and returns the reason, or null after a normal stop.

Until the library exists, debug builds contain a stand-in that carries no traffic, and release
builds are disabled.

### 3.1 Results

Package `io.github.tigrino.bok.core`. The parsers never throw. Unknown fields are ignored.

```kotlin
data class Prefix(val address: String, val length: Int) {
    companion object { fun parse(text: String): Prefix? }
}
fun Prefix.network(): Prefix
data class Dns(val servers: List<String>, val searchDomains: List<String>, val matchDomains: List<String>)

sealed interface CheckResult {
    data class Valid(val networks: List<Prefix>, val routes: List<Prefix>, val mtu: Int,
        val deviceName: String, val notAfter: String, val dns: Dns?, val warnings: List<String>) : CheckResult
    data class Invalid(val code: String, val error: String) : CheckResult
    companion object { fun parse(text: String): CheckResult }
}

data class Peer(val name: String?, val addresses: List<String>, val remote: String?,
    val relayed: Boolean, val pending: Boolean, val lighthouse: Boolean)
data class NodeStatus(val state: String, val peers: List<Peer>, val droppedForTime: Long) {
    val lighthouseReached: Boolean
    companion object { val STOPPED: NodeStatus; fun parse(text: String): NodeStatus }
}
```

- `Prefix.parse` accepts `ADDRESS/LENGTH` with a numeric IPv4 or IPv6 address and a length of 0
  to 32 or 0 to 128, and returns null for everything else.
- `Prefix.network` clears the host bits: 10.20.30.3/24 becomes 10.20.30.0/24.
- `CheckResult.parse` reads

  ```
  {"certificate": {"name": "phone", "not_before": "...", "not_after": "2027-12-01T00:00:00Z"},
   "networks": ["10.20.30.7/24"], "unsafe_routes": [{"route": "192.0.2.0/24"}], "mtu": 1300,
   "dns": {"servers": [], "search_domains": [], "match_domains": []}, "warnings": ["..."]}
  ```

  `dns` can be null. A text with `error` is `Invalid` with its `code`:
  `{"code": "keys", "error": "..."}`. A missing `code` counts as `internal`. If the text is not
  what is described here, for example if a required field is missing or a prefix is not valid, the
  result is `Invalid` with the code `internal`. A valid result has at least one network.
- `NodeStatus.parse` reads

  ```
  {"state": "running", "reason": null, "bok": {"counters": {"bok.drop.time": 0}},
   "peers": [{"name": "lighthouse", "vpn_addrs": ["10.20.30.1"], "remote": "203.0.113.10:23817",
              "relays": [], "pending": false, "lighthouse": true}]}
  ```

  `state` is `stopped`, `starting`, `running` or `stopping`. `bok`, `name` and `remote` can be
  null. `relayed` is true if `relays` is not empty. `droppedForTime` is the counter
  `bok.drop.time`, 0 if it is missing. A text that cannot be read counts as `STOPPED`.
- `lighthouseReached` is true if a peer is a lighthouse and not pending.

## 4. Networks and storage

A network consists of an id (UUID), a name, the configuration (YAML), the network keys, the
optional PEM texts `ca`, `cert` and `key` as JSON (`pki`), and the apps that stay outside the VPN.

```kotlin
package io.github.tigrino.bok.data
class Network(val id: String, val name: String, val config: String, val keys: String,
    val pki: String?, val excludedApps: Set<String> = emptySet()) {
    fun with(name: String = this.name, excludedApps: Set<String> = this.excludedApps): Network
    fun toJson(): String
    companion object {
        fun fromJson(id: String, text: String): Network
        fun pki(ca: String, cert: String, key: String): String?
    }
}
class NetworkStore(context: Context) {
    var activeId: String?
    fun list(): List<Network>
    fun unreadable(): Int
    fun load(id: String): Network?
    fun save(network: Network)
    fun delete(id: String)
    companion object { fun newId(): String }
}
```

- `toJson` and `fromJson` keep everything except the id. `toString` contains no secret.
- `pki` puts the texts that are not blank into JSON with the names `ca`, `cert` and `key`, and
  returns null if all are blank. An omitted field is taken from the configuration by the library.
- Every network is one file, encrypted with AES-256-GCM. The key is created in the Android
  Keystore and cannot be exported. The id is authenticated with the content, so that a file
  renamed to another id cannot be read.
- Files are replaced atomically. They are stored in the directory that Android excludes from
  backups, and backups are switched off as well.
- `list` is sorted by name without regard to case and leaves out networks that cannot be
  decrypted, which happens if the Keystore has lost the key. `unreadable` counts them. `load`
  returns null for them and for unknown ids.
- `activeId` is the network that was connected last, null if there is none. Always-on VPN uses it.
  Deleting this network resets it.
- An id that is not a UUID is never used as a file name.

## 5. Connection

### 5.1 Start

The user switches a network on. The app asks for the permission to show notifications (Android 13
and newer, a refusal has no consequence for the VPN) and for the confirmation as VPN app. Then it
starts `BokVpnService` with the id. The service

1. shows the notification that Android demands, with an action to disconnect,
2. loads the network and calls `check`,
3. creates the tun device (section 5.2),
4. calls `start` and waits for the end of the node in a thread of its own.

If a step fails, the service ends, and the screens show the reason. Only one network is connected
at a time, connecting another one replaces it.

Android starts the service without an id for always-on VPN, also several times. If a network is
connected or being connected, such a start has no effect. Otherwise the network of `activeId` is
used.

### 5.2 Tun device

| Property | Value |
|---|---|
| Addresses | `networks` |
| Routes | the networks of `networks` and `routes`, without host bits and duplicates |
| MTU | `mtu` |
| DNS | servers and search domains, if `dns` is not null |
| Excluded apps | always the app itself, and those chosen by the user. Uninstalled ones are skipped |
| Metered | like the network below |

The exclusion of the app itself keeps the packets of the node out of its own tunnel, also with a
default route and with Android's setting "Block connections without VPN".

Android blocks a protocol family (IPv4, IPv6) for which the tun device has neither address nor
route. This would cut off the normal internet connection beside a VPN that carries only IPv4.
The families are therefore allowed to bypass the VPN, unless the VPN carries a default route.
Then a missing family stays blocked, because a user who sends everything through the VPN does not
expect IPv6 to leave beside it. A default route is 0.0.0.0/0 or ::/0, also in two halves.

```kotlin
fun mayBypassUnusedFamily(routes: List<Prefix>): Boolean
```

### 5.3 Overtaking

Each wish to connect or disconnect has a number. Work that belongs to an older number changes
nothing any more. A disconnection during a start ends the start, and no node is left running.

### 5.4 Change of the network

The service watches the default network of the app, which is the one below the VPN. When another
network takes over, it calls `rebind`. The first one after the start does not count.

### 5.5 End

| Cause | Result |
|---|---|
| User, notification, or another VPN app takes over | Disconnected, no error |
| Error of the node or during the start | Disconnected, the reason is shown |
| Crash of the process | Section 6 |

## 6. Recovery after a crash

Android does not restart the service after a crash, not even for always-on VPN: when the process
dies, the tunnel disappears first, and Android loses track of the service while it disconnects.

The file `wish` contains the id of the network that is supposed to be connected. It is written
before every start and deleted whenever a connection ends on purpose or with an error. The VPN
service binds `GuardService` in the main process. When the VPN process is gone, Android destroys
the guard. If the wish still exists then, the guard starts the VPN again.

```kotlin
package io.github.tigrino.bok.data
class Wish(context: Context) {
    val id: String?
    fun set(id: String)
    fun clear()
    fun nextAttempt(now: Long): Long?
}
fun restartDelay(crashes: List<Long>, now: Long): Long?
```

- `restartDelay` gets the times of earlier crashes in milliseconds and returns the waiting time in
  milliseconds: 0, 750, 3750, 15750 and 63750 for 0 to 4 crashes within the last ten minutes, and
  null from 5 on. Times in the future, after the clock was set back, do not count.
- `nextAttempt` returns this delay for the stored crashes and adds the new one. At the limit it
  deletes the wish and returns null. Without a wish it returns null.
- `set` with the same id keeps the stored crashes, with another id it starts at 0.
- If the VPN is not started again, a notification tells the user.

## 7. What the user is told

```kotlin
package io.github.tigrino.bok.core
enum class Health { OFF, CONNECTING, CONNECTED, NO_NETWORK, WRONG_CLOCK, NO_LIGHTHOUSE }
fun health(status: NodeStatus, online: Boolean, seconds: Long, earlierTimeDrops: Long): Health
```

`seconds` is the time since the node was first seen running, `earlierTimeDrops` the value of
`droppedForTime` at that moment, `online` whether the device has an internet connection. The first
row that applies decides:

| Condition | Result | Text |
|---|---|---|
| The node is stopped | `OFF` | Off |
| Not online | `NO_NETWORK` | This device has no internet connection |
| A lighthouse is reached | `CONNECTED` | Connected |
| Less than 15 seconds | `CONNECTING` | Connecting |
| More than 10 packets dropped for their time since then | `WRONG_CLOCK` | Switch on automatic date and time |
| Otherwise | `NO_LIGHTHOUSE` | No lighthouse answers. It may be down, or the internet connection blocks the VPN |

Some drops are normal after a start, therefore the 10. A blocked network and a lighthouse that is
down look the same, so the text names both.

## 8. Screens

| Screen | Content |
|---|---|
| Home | Networks with switch and state, last error, import, log |
| Import | Name, configuration, network keys, CA, certificate, private key. Each can be pasted or read from a file of at most 256 KiB |
| Network | State, devices with VPN addresses and path, apps outside the VPN, link to always-on VPN, delete |
| Apps | All apps with a start screen, to be left out of the VPN |
| Log | The last 64 KiB, share, clear |
| Join | *Planned*, section 9 |

- An import can only be saved after `check` has accepted exactly this input. A change of the input
  discards the result. The app shows device name, addresses, expiry and warnings before saving.
- The input of an import is never written into Android's saved state. It is discarded when the page
  is left.
- The import page blocks screenshots. Private key and network key are masked.
- Deleting a connected network disconnects it.

## 9. Joining a network (*planned*)

The library creates a request with `bok_enroll_request` and opens the reply with
`bok_enroll_open`. The app

1. stores the secret `state` of every open request encrypted, until its reply has been stored or
   the user discards the request,
2. shows the request as QR code and text, with a code of four groups that the administrator
   compares,
3. opens the reply from a QR code, a file or a pasted text,
4. shows the name of the network and the code of the CA at the first enrolment, and keeps the result
   only in memory until the user has confirmed that code by telephone or in person,
5. calls `check`, stores the network and deletes the `state`.

## 10. Log

The library and the service append to one file that stays on the device. It is started anew when
it is larger than 1 MiB at the start of a connection. It contains no keys, because the library
filters its output and the service writes no configuration and no text of an exception. It can
contain addresses, so sharing is up to the user.

## 11. Tests

| Kind | Covers |
|---|---|
| Unit tests on the computer | Sections 3.1, 5.2 (`mayBypassUnusedFamily`), 6 (`restartDelay`), 7, and JSON of section 4 |
| Tests on a device or emulator | Sections 4, 5, 6 and 8 with a real Keystore and VPN service |
| With the library, *planned* | Traffic with a Bok node, change of the network, sleep, battery, ARM devices |

The tests are written from this document, not from the code.

## 12. Known gaps

- The library is not included yet.
- Android has no split DNS for VPN apps. `matchDomains` cannot be honoured: with DNS servers, all
  names of the apps inside the VPN go to them.
- With Android's "Block connections without VPN", excluded apps have no connection at all.
- After a failed decryption, only a new import helps.
