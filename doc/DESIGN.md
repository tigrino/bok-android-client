# Design of the Android app

Author: Albert 'Tigr' Zenkoff
Status: Reviewed, findings worked in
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
| An imported file | Size limit, check in an isolated process without network access, everything the configuration takes over is shown before it is saved (section 8.1) |
| An observer of the network | Matter of Bok |

Not covered: a compromised system, root access, somebody who can use the unlocked device, and an
accessibility service that the user has switched on. Section 12 lists the remaining risks.

### Rules

- `PendingIntent`s are explicit and immutable. `MainActivity` ignores the content of intents.
- `VpnService.Builder.allowBypass` is never called.
- The lock screen shows that a VPN is active, not the name of the network.
- Libraries are open source, and their checksums are recorded for Gradle. The Bok library is a
  submodule pinned to a commit. No binaries are committed.

## 2. Processes and components

| Component | Process | Purpose |
|---|---|---|
| `ui.MainActivity`, `ui.MainViewModel` | main | Screens |
| `vpn.GuardService` | main | Restarts the VPN after a crash (section 6) |
| `vpn.UpdateReceiver` | main | Restarts the VPN after an update of the app (section 6) |
| `vpn.BokVpnService` | `:vpn` | Android's `VpnService`, runs the node |
| `vpn.ControlService` | `:vpn` | Status and disconnection for the screens, AIDL interface `IControl` |
| `vpn.CheckService` | `:check`, isolated | Checks an import, AIDL interface `ICheck` |

Only `:vpn` and `:check` load the library. A crash of the library ends the process it happens in
and nothing else. `:check` is an isolated process: it has no permissions, no access to the files of
the app and no network. A configuration that nobody has accepted yet can neither end a running
connection nor cause a DNS query there. The service in `:vpn` checks a stored network again before
every start.

Only `MainActivity` and `BokVpnService` are exported, the latter with the permission
`BIND_VPN_SERVICE`, which covers starting and binding.

## 3. Library

`core.BokCore` has a method for each function of the C interface, version 1, that the app uses. All
of them can block and are never called on the main thread.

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
`stop` returns when the node has stopped and ends a start in progress.

`bok_reload` is not used: a stored network is never edited, new keys or certificates come as a new
import or by section 9. The functions for creating keys follow with section 9.

`version` contains the number of the interface. If it is not 1, every check and every start is
refused with a message that names the wrong version.

```kotlin
fun interfaceOf(version: String): Int?   // null if the text cannot be read
```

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

- `Prefix.parse` accepts `ADDRESS/LENGTH` and returns null for everything else. The address is an
  IPv4 address of four decimal numbers without leading zeros, or an IPv6 address in one of the
  usual text forms, without brackets and zone. The length is a decimal number without sign, 0 to 32
  or 0 to 128. No spaces, no names.
- The address of a `Prefix` made by `parse` or `network` is in canonical form (RFC 5952, lower
  case, longest run of zeros as `::`), so that equal prefixes are equal objects.
  `2001:DB8:0:0::1/64` becomes `2001:db8::1`. An IPv4 address mapped into IPv6 is refused.
- `Prefix.network` clears the host bits: 10.20.30.3/24 becomes 10.20.30.0/24.
- `CheckResult.parse` reads

  ```
  {"certificate": {"name": "phone", "not_before": "...", "not_after": "2027-12-01T00:00:00Z"},
   "networks": ["10.20.30.7/24"], "unsafe_routes": [{"route": "192.0.2.0/24"}], "mtu": 1300,
   "dns": {"servers": [], "search_domains": [], "match_domains": []}, "warnings": ["..."]}
  ```

  Required are `certificate` with `name` and `not_after`, `networks` with at least one entry, and
  `mtu`. The others can be missing or null and then count as empty, `dns` as null. If a required
  field is missing or anything has a wrong form, the result is `Invalid` with the code `internal`.
- A text with `error` is `Invalid`: `{"code": "keys", "error": "..."}`. The codes are `config`,
  `keys`, `ca`, `cert`, `key`, `cert_expired`, `cert_not_yet_valid` and `internal`. A missing or
  unknown code becomes `internal`, the text of the error is kept.
- `NodeStatus.parse` reads

  ```
  {"state": "running", "reason": null, "bok": {"counters": {"bok.drop.time": 0}},
   "peers": [{"name": "lighthouse", "vpn_addrs": ["10.20.30.1"], "remote": "203.0.113.10:23817",
              "relays": [], "pending": false, "lighthouse": true}]}
  ```

  `state` is `stopped`, `starting`, `running` or `stopping`. `bok`, `name` and `remote` can be
  null, and `name` is null during the first handshake. Only `state` is required. `relayed` is true if `relays` is not empty. `droppedForTime` is the counter
  `bok.drop.time`, 0 if it is missing. A text that cannot be read counts as `STOPPED`.
- `lighthouseReached` is true if a peer is a lighthouse and not pending.

## 4. Networks and storage

A network consists of an id (UUID), a name, the configuration (YAML), the network keys, the
optional PEM texts `ca`, `cert` and `key` as JSON (`pki`), the apps that stay outside the VPN, and
facts from the check at the import: expiry of the certificate, whether the VPN carries all traffic,
and whether it sets DNS servers.

```kotlin
package io.github.tigrino.bok.data
class Network(val id: String, val name: String, val config: String, val keys: String,
    val pki: String?, val notAfter: String, val allTraffic: Boolean, val ownDns: Boolean,
    val excludedApps: Set<String> = emptySet()) {
    fun withExcludedApps(apps: Set<String>): Network
    fun toJson(): String
    companion object {
        fun fromJson(id: String, text: String): Network
        fun pki(ca: String, cert: String, key: String): String?
    }
}
/** What the screens need. It contains no secret. */
data class Summary(val id: String, val name: String, val notAfter: String, val allTraffic: Boolean,
    val ownDns: Boolean, val excludedApps: Set<String>)
data class Listing(val networks: List<Summary>, val lost: Int, val unavailable: Int)
sealed interface Loaded {
    class Found(val network: Network) : Loaded
    data object Missing : Loaded
    data object Lost : Loaded
    data object Unavailable : Loaded
}
class NetworkStore(context: Context) {
    var activeId: String?
    fun list(): Listing
    fun load(id: String): Loaded
    fun save(network: Network)
    fun delete(id: String)
    companion object { fun newId(): String }
}
```

- `toJson` and `fromJson` keep everything except the id. `toString` contains no secret.
- `pki` puts the texts that are not blank into JSON with the names `ca`, `cert` and `key`, and
  returns null if all are blank. An omitted field is taken from the configuration by the library.
- Every network is one file, encrypted with AES-256-GCM. The id is authenticated with the content,
  so that a file renamed to another id cannot be read. An id that is not a UUID in lower case is
  never used as a file name: `load` returns `Missing`, `save` fails.
- The key is in the Android Keystore and cannot be exported. Only `save` creates it. It is bound
  neither to a screen lock nor to an unlocked device, because the VPN must return while the
  device is locked.
- `load` tells apart: `Missing` (no such file), `Lost` (the key is gone, or the file is damaged or
  belongs to another id), and `Unavailable` (the Keystore reports another error, which may be
  temporary). `list` is sorted by name without regard to case and counts the last two. The screens
  advise a new import for `Lost` only.
- `activeId` is the network that the user switched on last, also if that failed, or null.
  Always-on VPN uses it. Deleting this network resets it.

All files are in the directory that Android always excludes from backups and transfers to other
devices. In addition, backups are switched off. Files are replaced atomically, except the log.

| File | Written by |
|---|---|
| networks, `activeId` | main process |
| `wish` | `:vpn`, and the main process only after `:vpn` has gone |
| log | `:vpn`. The main process only empties it |

## 5. Connection

### 5.1 Start

The user switches a network on. The app asks for the permission to show notifications (Android 13
and newer, a refusal has no consequence for the VPN) and for the confirmation as VPN app. Then it
stores `activeId` and starts `BokVpnService` with the id. The service is a foreground service of the
type `systemExempted` and shows the notification that Android demands, with an action to
disconnect. It then

1. loads the network and calls `check`,
2. ends the node of the previous network, if there is one, and waits until it has stopped,
3. creates the tun device (section 5.2),
4. calls `start` and waits for the end of the node in a thread of its own.

If step 1 fails while another network is connected, that network stays connected, and the reason is
shown. If a step fails otherwise, the connection ends with this error (section 5.5).

Android starts the service without an id for always-on VPN, also several times. If a network is
connected or being connected, such a start has no effect. Otherwise the network of `activeId` is
used. Without one, the start ends with an error.

If Android does not accept the app as VPN any more, because another VPN app was confirmed
meanwhile, creating the foreground service or the tun device fails. The error says so.

### 5.2 Tun device

| Property | Value |
|---|---|
| Addresses | `networks` |
| Routes | `tunRoutes(networks, routes)` |
| MTU | `mtu` |
| DNS | servers and search domains, if `dns` is not null |
| Excluded apps | always the app itself, and those chosen by the user. Uninstalled ones are skipped |
| Metered | like the network below |

```kotlin
package io.github.tigrino.bok.core
fun isFullTunnel(routes: List<Prefix>): Boolean
fun tunRoutes(networks: List<Prefix>, routes: List<Prefix>): List<Prefix>
```

- `isFullTunnel` is true if a route of either family has a length of 7 or less. This covers default
  routes in any number of parts. Larger blocks do not occur for other reasons.
- `tunRoutes` returns the networks of `networks`, then those of `routes`, without host bits and
  duplicates. If exactly one of the two families has a route of length 7 or less, the default route
  of the other family is added at the end, 0.0.0.0/0 or ::/0. The library drops what it cannot
  deliver. Without this, the other family would leave beside a VPN that is meant to carry
  everything.
- Without a full tunnel, both families may use the network below. Android would otherwise block a
  family for which the tun device has no address, and with it the normal internet connection.

The exclusion of the app itself keeps the packets of the node out of its own tunnel, also with a
default route and with Android's setting "Block connections without VPN".

### 5.3 Overtaking

Each wish to connect or disconnect overtakes the earlier ones. A disconnection during a start or
during the waiting time of section 6 ends it, and no node is left running. The last wish always
wins, also if the switch is used quickly several times.

### 5.4 Change of the network

The service watches the default network of the app, which is the one below the VPN, and calls
`rebind` whenever Android reports one, also for the first. The call is harmless if nothing has
changed.

### 5.5 End

| Cause | Result |
|---|---|
| User, notification, another VPN app takes over | Disconnected, no error |
| Error of the node or during the start | Disconnected, the reason is shown on the home screen and as a notification that can be dismissed |
| Crash of the process | Section 6 |

The notification matters because traffic uses the normal connection again after the end of a VPN,
unless the user has switched on "Block connections without VPN".

### 5.6 Sleep

The service is a foreground service, so Android does not end it when the screen is off. In deep
sleep Android holds back network access for most apps. How a connection behaves there has to be
measured with the library on real devices.

## 6. Recovery

Android does not reliably restart the service after a crash, not even for always-on VPN: when the
process dies, the tunnel disappears first, and Android can lose track of the service while it
disconnects. The service therefore asks Android not to restart it (`START_NOT_STICKY`), and the app
does it itself.

The file `wish` contains the id of the network that is supposed to be connected. It is written
before every start and deleted whenever a connection ends on purpose or with an error. The VPN
service binds `GuardService` in the main process with `BIND_AUTO_CREATE` and releases it only after
the wish has been deleted. When the VPN process is gone, Android destroys the guard. If the wish
still exists then, the guard starts the VPN service again at once and passes the waiting time. The
service shows "Reconnecting" and waits in the foreground, because Android may freeze a process in
the background.

After an update of the app, `UpdateReceiver` starts the VPN again if a wish exists. This does not
count as a crash. A wish from before a restart of the device is not valid any more, always-on VPN
uses `activeId` instead.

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
  milliseconds: 0, 1000, 5000, 30000 and 60000 for 0 to 4 crashes within the last ten minutes, and
  null from 5 on. A crash exactly ten minutes ago does not count any more. Times in the future,
  after the clock was set back, do not count either.
- `nextAttempt` returns this delay for the stored crashes and adds the new one. At the limit it
  deletes the wish and returns null. Without a wish it returns null.
- `set` with the same id keeps the stored crashes, with another id it starts at 0.
- If the VPN is not started again, a notification tells the user.

## 7. What the user is told

```kotlin
package io.github.tigrino.bok.core
enum class Health { OFF, CONNECTING, CONNECTED, NO_NETWORK, WRONG_CLOCK, NO_LIGHTHOUSE }
class HealthTracker { fun update(status: NodeStatus, network: Long?, now: Long): Health }
```

`update` is called about once per second while the app is visible. `network` identifies the default
network below the VPN, null if there is none. It does not matter whether Android could reach the
internet through it, because filtered networks look like that. `now` is a monotonic time in
milliseconds.

The *reference* is the latest of these moments: the node was first seen as not stopped, a
lighthouse was reached, the network changed. The first row that applies decides:

| Condition | Result | Text |
|---|---|---|
| `stopped` or `stopping` | `OFF` | Off |
| No network | `NO_NETWORK` | This device has no network connection |
| `starting` | `CONNECTING` | Connecting |
| A lighthouse is reached | `CONNECTED` | Connected |
| Less than 15 seconds since the reference | `CONNECTING` | Connecting |
| `droppedForTime` has grown by more than 10 since the reference | `WRONG_CLOCK` | Packets are refused because of their time. Switch on automatic date and time |
| Otherwise | `NO_LIGHTHOUSE` | No lighthouse answers. It may be down, this network may block the VPN, or the clock of this device may be wrong |

Some drops are normal after a start, therefore the 10. A lighthouse drops packets with a wrong time
silently, so a wrong clock can also look like a lighthouse that is down, and the last text names
all three.

```kotlin
enum class Expiry { VALID, SOON, EXPIRED, UNKNOWN }
fun expiry(notAfter: String, now: java.time.Instant): Expiry
```

`EXPIRED` from the moment `notAfter` on, `SOON` in the 14 days before it (exactly 14 days before
included), `UNKNOWN` if the text is not a time in the form `2027-12-01T00:00:00Z`. The home screen and the
page of the network show a hint for `SOON` and `EXPIRED`.

## 8. Screens

| Screen | Content |
|---|---|
| Home | Networks with switch and state, hints about certificates, last error, import, log |
| Import | Section 8.1 |
| Network | State, devices with VPN addresses and path, what the VPN carries, apps outside the VPN, link to always-on VPN, delete |
| Apps | All apps with a start screen, to be left out of the VPN. A change applies to the next connection, and the screen says so |
| Log | The last 64 KiB, share after a warning, empty |
| Join | *Planned*, section 9 |

Deleting a connected network disconnects it. A name cannot be changed later.

### 8.1 Import

- Fields: name, configuration, network keys, CA, certificate, private key. The last three are only
  needed if the configuration does not contain them. Each can be pasted or read from a file.
- All fields together may have at most 64 KiB as UTF-8. A larger file is refused.
- *Check* calls the library in `:check`. If that process ends during the check, the configuration
  is refused with a message that says so.
- After a successful check the page shows: name of the device, addresses, expiry, warnings, all
  routes, the DNS servers, and these statements if they apply:
  - "All internet traffic of this device goes through this network", for a full tunnel. It has to be
    confirmed with a check box. The page recommends Android's setting "Block connections without
    VPN" for such networks.
  - "All name lookups go to ...", if DNS servers are set. It has to be confirmed as well.
  - A warning, if a full tunnel sets no DNS servers: the names are then looked up in the network below.
- *Save* is possible only for exactly the input that was checked, with all confirmations given. A
  change of the input discards result and confirmations.
- The input is never written into Android's saved state. It is discarded when the page is left.
- The page blocks screenshots and autofill. Private key and network keys are masked. The fields
  ask the keyboard not to learn. The page recommends files, because other apps may see the
  clipboard.

## 9. Joining a network (*planned*)

The library creates a request with `bok_enroll_request` and opens the reply with
`bok_enroll_open`. `bok_version` must contain `"enroll": 1`.

1. The app stores the secret `state` of every open request encrypted, together with the network it
   was made for in case of a renewal. It is deleted when its reply has been stored or the user
   discards the request.
2. The request is shown as QR code and text, with its code of four groups. The administrator types
   this code into the command. A hint says that a request or reply sent by mail or messenger
   shows the provider that Bok is used, and that the QR codes avoid this.
3. The reply comes from a QR code, a file or a pasted text.
4. *First enrolment:* the app shows the name of the network and asks the user to **type** the code of
   the CA, obtained from the administrator by telephone or in person. It does not display the
   expected code before. Upper and lower case, spaces and hyphens do not matter, O counts as 0, I and
   L as 1. Until the code fits, the result is only kept in memory.
5. *Renewal:* the app passes the stored CA as `known_ca`. If the reply comes from another CA, it is
   refused, and the app does not offer to continue as a first enrolment. The new `ca` replaces the
   stored one completely.
6. The time `created` is stored with the network. If the network already has settings with a later
   time, the app shows both times and asks.
7. The app calls `check`, shows what section 8.1 demands with the same confirmations, and stores the
   network.

## 10. Log

The library and the service append to one file that stays on the device. It is emptied when it is
larger than 1 MiB. This is checked at every start and every minute while connected. Emptying means
cutting the file to length 0, because the library keeps it open. It contains no keys: the library
filters its output, and the service writes no configuration and no text of an exception. It does
contain addresses, among them those of lighthouses, so the app warns before sharing it.

## 11. Tests

| Kind | Covers |
|---|---|
| Unit tests on the computer | Functions and classes of sections 3, 5.2, 6 (`restartDelay`) and 7, and the JSON of section 4 |
| Tests on a device or emulator | Sections 4, 5, 6 and 8 with a real Keystore and VPN service |
| With the library, *planned* | Traffic with a Bok node, the library in an isolated process, change of the network, sleep, battery, ARM devices, the added default route of section 5.2 |

The tests are written from this document, not from the code.

## 12. Known gaps and remaining risks

Gaps:

- The library is not included yet.
- After a crash or an error, traffic uses the normal connection until the VPN is back, unless
  "Block connections without VPN" is on. The app does not hold the tunnel open meanwhile.
- If the main process and the VPN process die together, only always-on VPN starts again, after a
  restart of the device.
- Before the first unlock after a restart, there is no VPN, because the keys are not available.
- Android has no split DNS for VPN apps. With DNS servers, all names of the apps inside the VPN go
  to them, whatever `matchDomains` says.
- Without DNS servers in the configuration, names are looked up in the network below, also with a full
  tunnel.

Remaining risks:

- Private keys are protected in storage, but they are in the memory of the process while a node
  runs, and Java and Go cannot erase them reliably. They are not keys of the Keystore hardware.
- An app that may read the clipboard sees pasted keys.
- Excluded apps are outside the VPN, and have no connection at all with "Block connections without
  VPN".
- Host names of lighthouses are looked up outside the VPN.
- The `firewall` section of the configuration decides which other nodes can reach this device.
