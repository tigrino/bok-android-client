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
| Somebody who replaces a request or a reply on its way | Codes that are read out by telephone, the known CA for a renewal (section 9) |
| An observer of the network | Matter of Bok |

Not covered: a compromised system, root access, somebody who can use the unlocked device, and an
accessibility service that the user has switched on. Section 12 lists the remaining risks.

### Rules

- `PendingIntent`s are explicit and immutable. `MainActivity` ignores the content of intents. Only the name under which it was started counts: the notification of a question (section 15.3) uses one that no other app can use.
- `VpnService.Builder.allowBypass` is never called.
- The lock screen shows that a VPN is active or has ended, not the name of the network and no reason.
- Libraries are open source, and their checksums are recorded for Gradle. The Bok library is a
  submodule pinned to a commit. No binaries are committed.

## 2. Processes and components

| Component | Process | Purpose |
|---|---|---|
| `ui.MainActivity`, `ui.MainViewModel` | main | Screens |
| `vpn.GuardService` | main | Restarts the VPN after a crash (section 6) |
| `vpn.UpdateReceiver` | main | Restarts the VPN after an update of the app (section 6) |
| `vpn.BokVpnService` | `:vpn` | Android's `VpnService`, runs the node |
| `vpn.ControlService` | `:vpn` | Status for the screens, AIDL interface `IControl` |
| `vpn.CheckService` | `:check`, isolated | Checks an import, creates requests, opens replies and invitations, reads the list of names, AIDL interface `ICheck` |

Only `:vpn` and `:check` load the library. A crash of the library ends the process it happens in
and nothing else. `:check` is an isolated process: it has no permissions, no access to the files of
the app and no network. A configuration that nobody has accepted yet can neither end a running
connection nor cause a DNS query there. The service in `:vpn` checks a stored network again before
every start.

Only `MainActivity` and `BokVpnService` are exported, the latter with the permission
`BIND_VPN_SERVICE`, which covers starting and binding. Components that libraries add are removed.

## 3. Library

`core.BokCore` has a method for each function of the C interface, version 1, that the app uses. All
of them can block and are never called on the main thread.

```kotlin
interface BokCore {
    fun version(): String
    fun check(config: String, keys: String, pki: String?): String
    fun startNames(config: String, keys: String, pki: String?, names: String?, tunFd: Int, logFd: Int, namesFd: Int): String?
    fun names(config: String?, pki: String?, names: String?): String            // section 13
    fun await(): String?
    fun stop()
    fun rebind()
    fun status(): String
    fun enrollRequest(name: String): String                                     // section 9.1
    fun enrollOpen(state: String, reply: String, knownCa: String?): String      // section 9.1
    fun inviteOpen(invitation: String, scanned: Boolean, password: String?, knownCa: String?): String    // section 9.7
}
```

`startNames` owns `tunFd` and `namesFd` from the call on, also if it fails, and returns an error or null.
`names` is the stored list of names or null, and `namesFd` one end of a socket pair, or -1 if the node
answers no lookups (section 13). `bok_start`, which knows no names, is not used.
`await` blocks until the node has stopped and returns the reason, or null after a normal stop.
`stop` returns when the node has stopped and ends a start in progress. The library works on a
duplicate of `logFd`, which stays with the caller.

`bok_reload` is not used: the user cannot edit a stored network. New keys, certificates and settings come as a new
import, by section 9, or by an update (section 15), and the node is started again with them. The functions for creating keys are not needed, because a request creates them.

`version` returns `{"bok": "0.2.0", "nebula": "1.12.0", "interface": 1, "enroll": 1, "invite": 1, "names": 1, "update": 1}`. If the number of the interface or that of `names` is not 1, every check and every start is
refused, and every start also without `update` 1, with a message that names the wrong version.

```kotlin
fun interfaceOf(version: String): Int?   // null if the text cannot be read
fun namesOf(version: String): Int?       // the same for "names"
```

The library comes from the submodule `bok`, at a fixed commit. The build compiles it for all
processors, and the app contains its licences as the asset `bok-licences.txt`. `core.createBok()`
returns the library. Several calls in one process return the same node, because its state belongs
to the process.

- A small layer in C (JNI) passes all texts as UTF-8 in both directions, also characters outside the
  basic plane.
- A text with a zero byte is refused before the library sees it, since it would be cut off there:
  `check` and `names` return the code `config`, `startNames` an error, and both descriptors are closed as always.
- Missing `pki` reaches the library as NULL.
- `await` returns at once if no node was started, and also if the node has ended before the call.
- The results and texts of the library are described in sections 12.3 and 12.4 of `doc/DESIGN.md` in
  the Bok repository, the limits for configurations in section 12.7.

The build type `standin` contains a stand-in instead of the library. It carries no traffic and
exists only for the tests from outside (`test/device/run.py`), which need crashes and delays at a chosen
moment. It is never published.

### 3.1 Results

Package `net.tigr.bok.core`. The parsers never throw. Unknown fields are ignored.

```kotlin
data class Prefix(val address: String, val length: Int) {
    companion object { fun parse(text: String): Prefix? }
}
fun Prefix.network(): Prefix
data class Dns(val servers: List<String>, val searchDomains: List<String>, val matchDomains: List<String>)

sealed interface CheckResult {
    data class Valid(val networks: List<Prefix>, val routes: List<Prefix>, val mtu: Int,
        val deviceName: String, val notAfter: String, val dns: Dns?, val warnings: List<String>,
        val names: Names? = null, val fingerprint: String? = null,                 // section 13.7
        val groups: Groups? = null) : CheckResult                                  // section 14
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
  usual text forms, also with an IPv4 address in the last 32 bits, without brackets and zone. The
  length is a decimal number without sign and leading zeros, 0 to 32 or 0 to 128. No spaces, no names.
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
  `mtu`, which is a positive number. The others can be missing or null and then count as empty, `dns` as null. If a required
  field is missing or anything has a wrong form, the result is `Invalid` with the code `internal`.
- A text with `error` is `Invalid`: `{"code": "keys", "error": "..."}`. The codes are `config`,
  `keys`, `ca`, `cert`, `key`, `cert_expired`, `cert_not_yet_valid` and `internal`. A missing or
  unknown code becomes `internal`, the text of the error is kept.
- The library can quote the configuration, so its texts are cleaned before they are shown: control
  characters, line breaks and invisible format characters become one space each, and texts are cut after 500
  characters. This applies to `error`, `warnings`, groups, the names of devices and the errors of `start` and `await`. An answer longer than
  256 Ki characters is `Invalid` with the code `internal`.
- `not_after` must be a time and the DNS servers addresses, which become canonical. Domains are cleaned
  like texts. More than 100 networks, 1000 routes, 100 warnings, or 16 entries in a list of `dns` are
  refused, because a hostile configuration could block the app with them.
- `names` can be missing or null: `{"zones": ["bok"], "servers": ["10.20.30.1"], "search_domains": ["bok"], "hosts": [{"names": ["printer.bok"],
  "addrs": ["192.0.2.10"]}]}`. `zones` has exactly one entry, and `names` of a host as well. Both must be DNS names in lower case: at most 253
  characters, labels of 1 to 63 letters, digits and hyphens, which neither begin nor end with a hyphen, and the last label not only of digits. The library
  checks everything else, such as the length of a zone. `addrs` is required, `servers`,
  `search_domains` and `hosts` can be missing. Addresses are treated like DNS servers, and search domains like those of `dns`. At most 16
  entries for each list, 17 search domains and 256 hosts are accepted. `fingerprint` is a field of `certificate` and can be missing. Everything else is
  `Invalid` with the code `internal`: what the user is not shown must not take effect.
- `NodeStatus.parse` reads

  ```
  {"state": "running", "reason": null, "bok": {"counters": {"bok.drop.time": 0}},
   "peers": [{"name": "lighthouse", "vpn_addrs": ["10.20.30.1"], "remote": "203.0.113.10:23817",
              "relays": [], "pending": false, "lighthouse": true}]}
  ```

  `state` is `stopped`, `starting`, `running` or `stopping`. `bok`, `name` and `remote` can be
  null, and `name` is null during the first handshake. Only `state` is required, another value than these
  four counts as unreadable. A missing `pending` or `lighthouse` counts as false. `relayed` is true if `relays` is not empty. `droppedForTime` is the counter
  `bok.drop.time`, 0 if it is missing. A text that cannot be read counts as `STOPPED`.
- `lighthouseReached` is true if a peer is a lighthouse and not pending.

## 4. Networks and storage

A network consists of an id (UUID), a name, the configuration (YAML), the network keys, the
optional PEM texts `ca`, `cert` and `key` as JSON (`pki`), the apps that stay outside the VPN, and
what the user has seen and confirmed at the import: expiry of the certificate, whether the VPN
carries all traffic, its routes as returned by `tunRoutes`, its DNS servers, and what it does with names (section 13.2).

```kotlin
package net.tigr.bok.data
class Network(val id: String, val name: String, val config: String, val keys: String,
    val pki: String?, val notAfter: String, val allTraffic: Boolean, val routes: List<String>,
    val dnsServers: List<String>, val excludedApps: Set<String> = emptySet(),
    val created: String? = null, val renewedBy: String? = null,          // section 9
    val deviceName: String? = null, val addresses: List<String>? = null, // null for networks from older versions
    val agreed: Agreement? = null) {                                     // section 13.7, null for networks from 1.0.0
    fun withExcludedApps(apps: Set<String>): Network
    fun withAgreement(agreement: Agreement): Network
    val publicPki: String?               // pki without the private key, null if pki is null
    fun toJson(): String
    companion object {
        fun fromJson(id: String, text: String): Network
        fun pki(ca: String, cert: String, key: String): String?
    }
}
/** What the screens need. It contains no secret. */
data class Summary(val id: String, val name: String, val notAfter: String, val allTraffic: Boolean,
    val routes: List<String>, val dnsServers: List<String>, val excludedApps: Set<String>,
    val addresses: List<String>? = null, val agreed: Agreement? = null)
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
    fun save(network: Network)          // throws IOException, KeyMissingException
    fun delete(id: String)
    fun deleteLost()
    companion object { fun newId(): String }
}
```

- `toJson` and `fromJson` keep everything except the id. `toString` contains no secret. The agreement is the field `names`. If it is
  missing or null, `agreed` is null.
- `pki` puts the texts that are not blank into JSON with the names `ca`, `cert` and `key`, and
  returns null if all are blank. An omitted field is taken from the configuration by the library.
- Every network is one file, encrypted with AES-256-GCM. It is passed to the Keystore in pieces of 32 KiB, because that of Android 8 and 9 fails with more than about 100 KiB at once, or returns a part without an error. The id is authenticated with the content,
  so that a file renamed to another id cannot be read. An id that is not a UUID in lower case is
  never used as a file name: `load` returns `Missing`, `save` fails.
- The key is in the Android Keystore and cannot be exported. Only `save` creates it, and only if no
  network is stored. If networks exist and the key does not, `save` fails with
  `KeyMissingException` and changes nothing, because some versions of Android also report a key as
  missing when the Keystore cannot be reached. The user can remove the unreadable networks with
  `deleteLost`, after a question, and then import again. The key is bound
  neither to a screen lock nor to an unlocked device, because the VPN must return while the
  device is locked.
- `load` tells apart: `Missing` (no such file), `Lost` (the key is gone, or the file is damaged or
  belongs to another id), and `Unavailable` (the Keystore reports another error, which may be
  temporary). `list` is sorted by name without regard to case and counts the last two. The screens
  advise a new import for `Lost` only.
- `activeId` is the network that the user switched on last, also if that failed, or null.
  Always-on VPN uses it. Deleting this network resets it.

All files are in the directory that Android always excludes from backups and transfers to other
devices. In addition, backups are switched off. Except the log, a file is replaced by writing a
temporary file, flushing it to the storage and renaming it, so that a reader in any process sees the
old or the new content. Changes of networks happen one after the other. An error while writing,
for example because the storage is full, is shown and never ends the app or leaves a connection in
an unclear state. The log is the exception: it is not essential, so its errors are ignored.

| File | Written by |
|---|---|
| networks | main process, and `:vpn` for updates (section 15.2) |
| `activeId` | main process |
| `wish`, last error | `:vpn`, and the main process only after `:vpn` has gone or when the user dismisses the error |
| log | `:vpn`. The main process only empties it |
| lists of names (section 13.4) | `:vpn`. The main process only removes them |

## 5. Connection

### 5.1 Start

The user switches a network on. The app asks for the permission to show notifications (Android 13
and newer, a refusal has no consequence for the VPN) and for the confirmation as VPN app. Then it
stores `activeId` and starts `BokVpnService` with the id. The service is a foreground service of the
type `systemExempted` and shows the notification that Android demands, with an action to
disconnect. It then

1. waits until `GuardService` is connected (section 6), for at most five seconds,
2. loads the network, calls `check`, and compares the result with what the user has confirmed: if the
   routes, the DNS servers, the agreement about names or the statement about all traffic differ, it refuses the network and
   asks for a new import,
3. creates the tun device (section 5.2), which replaces the one of a previous network without a gap,
4. ends the node of the previous network, if there is one, and waits until it has stopped,
5. stores the names of the previous node (section 13.4), calls `startNames` and waits for the end of the node in a thread of its own.

While a network is being connected, the screens show it as "Connecting", also if the node of another
network still runs. If step 2 fails while another network is connected, that network stays
connected, and the reason is shown. If a step fails otherwise, the connection ends with this error
(section 5.5).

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
| DNS | servers and search domains, see section 13.1 |
| Excluded apps | always the app itself, and those chosen by the user. Uninstalled ones are skipped |
| Metered | like the network below |

```kotlin
package net.tigr.bok.core
fun isFullTunnel(routes: List<Prefix>): Boolean
fun isFullTunnel(result: CheckResult.Valid): Boolean
fun tunRoutes(networks: List<Prefix>, routes: List<Prefix>): List<Prefix>
fun mtuTooSmall(result: CheckResult.Valid): Boolean
fun uncovered(servers: List<String>, routes: List<Prefix>): List<String>   // servers outside all routes
```

- `isFullTunnel` is true if the routes cover more than half of all IPv4 addresses, or more than half of
  2000::/3, the range of all public IPv6 addresses. Overlapping routes count once. This recognises a
  default route in any number of parts and "everything except private networks", but neither half of
  IPv4 nor the private range fc00::/7. `::/1` counts, because it contains 2000::/3 completely.
- `isFullTunnel` of a result and `tunRoutes` apply this to `routes`, and also to the `networks` of a
  family if they are larger than a /8 together. The usual networks of the VPN itself must not turn one
  half into more than half, but a configuration must not be able to hide a part of its routes there
  either.
- `tunRoutes` returns the networks of `networks`, then those of `routes`, without host bits and
  duplicates. If exactly one of the two families is covered in this sense, the default route of the
  other one is added at the end, 0.0.0.0/0 or ::/0. The library drops what it cannot deliver. Without
  this, the other family would leave beside a VPN that is meant to carry everything.
- A full tunnel needs an MTU of at least 1280. Below that, Linux removes IPv6 from the device, and
  IPv6 would leave beside the VPN without an error. Such a configuration is refused, at the import
  and at every start.
- Without a full tunnel, both families may use the network below. Android would otherwise block a
  family for which the tun device has no address, and with it the normal internet connection.

The exclusion of the app itself keeps the packets of the node out of its own tunnel, also with a
default route and with Android's setting "Block connections without VPN".

### 5.3 Overtaking

Each wish to connect or disconnect overtakes the earlier ones. A disconnection during a start or
during the waiting time of section 6 ends it, and no node is left running. Connecting another network
also ends a start in progress. The last wish always wins, also if the switch is used quickly several
times or while the process of the VPN is still starting or has just crashed. The screens send both
kinds of wishes as start commands to the service, because Android keeps their order. After switching
off, the network is shown as off at once.

### 5.4 Change of the network

The library has to know at once when the network below the VPN is another one, because its
connections to other devices can be useless then. If it learns that late or not at all, a connection
can stand still for about 20 seconds.

- **The network below** is `activeNetwork` of Android, if that is no VPN. Before Android 12 this is null for the VPN app itself while its VPN is connected and "Block
  connections without VPN" is on. Then `bestNetwork` chooses among all networks with internet access that are no VPN, nearly as
  Android itself does (section 12): one whose access was checked with success before others, and then Ethernet, WLAN, anything else, mobile data. Service and screens (section 7) use the same function. Its addresses are those of its link properties, without the
  link-local ones. While it has no others, it counts as no network.
- **When the app looks:** every time Android reports that a network with internet access, other than a VPN, has appeared, has gone, has other link
  properties, is about to be given up for a better one, or that Android's check of its internet access has another result. The app looks at once and
  again a second later, and besides every 30 seconds while the device is awake. Android sends these reports after it has changed the
  default network, with one exception: a lost network is reported before the next one is in use, so the first look waits for 200 ms then. A change without any
  report is possible, but rare. The looks every 30 seconds find it.
- **The reports never say which network is the one below.** They come from `registerNetworkCallback`. The callbacks that seem to fit better are wrong:
  `registerDefaultNetworkCallback` reports the VPN itself, depending on the version of Android, although this app is excluded from it.
  `registerBestMatchingNetworkCallback` misses the change to mobile data that is kept ready in the background, unless the app has one more permission.
- **`NetworkChanges`** compares what a look has found with the last look. `rebind` is called if there is a network, and it is the first one,
  another one, one that follows a time without any, or the same one with other addresses. The order of the addresses does not matter.
- So one change leads to one call. An address that arrives later, as IPv6 often does, leads to another one. The library has to
  make several calls harmless. Without a node, the call does nothing.
- `rebind` runs in a thread of its own, because it can take time.
- There is one `NetworkChanges` for each instance of the service, and it leaves out the link-local addresses itself. The first look of an instance usually
  calls `rebind` without a node. A look never happens during a start, so no change is used up by a node that does not accept the call yet.
- Android warns that what it answers directly after a report can be out of date. The second look corrects an old answer.
- The page of a network can call `rebind` as well, without any change (section 13.5).

Foreign names (section 13.3) use the network below, and the fixed provider for Private DNS is read from it with each look. Looks run in the
thread that starts and ends nodes, so they wait during a start and follow directly after it.

```kotlin
// core, no Android classes
class NetworkChanges {
    fun look(network: Long?, addresses: Collection<InetAddress>): Boolean   // true: call rebind. network is Network.networkHandle, null without one
}
enum class Medium { ETHERNET, WIFI, OTHER, MOBILE }                          // best first
data class Candidate(val network: Long, val validated: Boolean, val medium: Medium)
fun bestNetwork(candidates: List<Candidate>): Long?                          // null for an empty list. The first one of equals
```

### 5.5 End

| Cause | Result |
|---|---|
| User, notification, another VPN app takes over | Disconnected, no error |
| Error of the node or during the start | Disconnected, the reason is shown as a notification, on the home screen with the name of the network until it is dismissed or the next connection starts, and on the page of the network |
| Crash of the process | Section 6 |

The last error is stored in a file, so that it survives the end of the process. Errors that the library
reports with a code are introduced by a text of the app.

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
the wish has been deleted. The wish also names the instance of the service that has written it, and a
guard ignores wishes of other instances. It also does nothing if the user has given a newer command
than the one in the wish, which Android delivers at that moment. When the VPN process is gone, Android destroys the guard. If the wish
still exists then, the guard starts the VPN service again at once and passes the waiting time. The
service shows "Reconnecting" in its notification and waits in the foreground, because Android may freeze a process in
the background.

Android can accept this start and lose it, if the process has died while the tunnel was being
created. The guard therefore looks at the wish three seconds later. The new service writes it again
under its own name as soon as it has shown its notification, so an unchanged wish means that it has
not started, or only very slowly. The guard then repeats the start. After three starts it gives up,
because Android may freeze the process after ten seconds. It also gives up if another VPN app has
connected meanwhile, because a repetition would disconnect that one.

After an update of the app, `UpdateReceiver` starts the VPN again if a wish exists. This does not
count as a crash. A wish from before a restart of the device is not valid any more, always-on VPN
uses `activeId` instead.

```kotlin
package net.tigr.bok.data
class Wish(context: Context) {
    val id: String?
    fun set(id: String, owner: String = "", command: Long = 0)   // throws IOException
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
- After `clear`, all crashes are forgotten.
- `set` with the same id keeps the stored crashes, with another id it starts at 0.
- If the VPN is not started again, a notification tells the user. It says whether the limit was reached or
  the start has failed.

After a crash, Android restores the connection of the screens to `ControlService` later with every
crash, up to minutes. The screens therefore connect again themselves, within a second while the app is
visible. Otherwise they would show "Off" while the VPN runs.

## 7. What the user is told

```kotlin
package net.tigr.bok.core
enum class Health { OFF, CONNECTING, CONNECTED, NO_NETWORK, WRONG_CLOCK, NO_LIGHTHOUSE }
class HealthTracker { fun update(status: NodeStatus, network: Long?, now: Long): Health }
```

`update` is called about once per second while the app is visible. `network` identifies the default
network below the VPN, null if there is none. It does not matter whether Android could reach the
internet through it, because filtered networks look like that. `now` is a monotonic time in
milliseconds.

The *reference* is the latest of these moments: the node was first seen as not stopped, a
lighthouse was reached (the last call with a reached lighthouse), the network changed, `droppedForTime` fell (another node). The first row that applies decides:

| Condition | Result | Text |
|---|---|---|
| `stopped` or `stopping` | `OFF` | Off |
| No network | `NO_NETWORK` | This device has no network connection |
| `starting` | `CONNECTING` | Connecting |
| A lighthouse is reached | `CONNECTED` | Connected |
| Less than 15 seconds since the reference | `CONNECTING` | Connecting |
| `droppedForTime` has grown by more than 10 since the reference | `WRONG_CLOCK` | Packets are refused because of their time. Switch on automatic date and time |
| Otherwise | `NO_LIGHTHOUSE` | No lighthouse answers. Lighthouses help devices find each other. It may be down, this network may block the VPN, or the clock of this device may be wrong |

Some drops are normal after a start, therefore the 10. A lighthouse drops packets with a wrong time
silently, so a wrong clock can also look like a lighthouse that is down, and the last text names
all three.

```kotlin
enum class Expiry { VALID, SOON, EXPIRED, UNKNOWN }
fun expiry(notAfter: String, now: java.time.Instant): Expiry
```

`EXPIRED` from the moment `notAfter` on, `SOON` in the 14 days before it (exactly 14 days before
included), `UNKNOWN` if the text is not a time like `2027-12-01T00:00:00Z`. The screens show dates in the time zone
and form of the device. The home screen and the
page of the network show a hint for `SOON` and `EXPIRED`.

## 8. Screens

| Screen | Content |
|---|---|
| Home | Networks with switch and state, hints about certificates, last error, open requests, what cannot be read and its removal, *Join a network*, log |
| Ways to join | *Scan an invitation* (section 9.7), *Create a request* (9.3), *Import configuration files* (8.1) |
| Import | Section 8.1 |
| Network | State, groups of this device (section 14), devices with VPN addresses and path (direct, through a relay, or unknown), what the VPN carries (routes, DNS servers, warnings of section 8.1, what Android blocks, see below), apps outside the VPN, link to always-on VPN, delete |
| Apps | All apps with a start screen, to be left out of the VPN. A change applies to the next connection, and the screen says so |
| Log | The last 64 KiB, newest at the end and visible first, version of the library, share after a warning, empty |
| Request, reply, invitation | Section 9 |

**What Android blocks (since 1.4.0):** with "Block connections without VPN", Android also blocks everything that the VPN does not carry. With a network that
does not carry all traffic, the device has no normal internet connection then, and nothing in Android says why. The page of the
connected network says so if `VpnService.isLockdownEnabled` is true, which exists since Android 10. It does not say so if the network carries all
traffic. If the connection leaves out apps (`Running.excludedApps`), the page also says that these have no connection at all, whatever the network carries. `Running` (section 13.7) has the field `lockdown` for it, which is asked each time and not only at the start of the connection, so an open page changes by itself within seconds.

Deleting a connected network disconnects it. A name cannot be changed later. The networks are read again
whenever the app becomes visible. Every switch and check box has a label for screen readers.

### 8.1 Import

- Fields: name, configuration, network keys, CA, certificate, private key. The last three are only
  needed if the configuration does not contain them. Each can be pasted or read from a file.
- All fields together may have at most 64 KiB as UTF-8. A larger file is refused.
- *Check* calls the library in `:check`. If that process ends during the check, the configuration
  is refused with a message that says so, also if it does not answer within 20 seconds. *Check* can be
  repeated without a change.
- After a successful check the page shows: name of the device, addresses, expiry, groups (section 14), warnings, all
  routes, the DNS servers, and these statements if they apply:
  - "All internet traffic of this device goes through this network", for a full tunnel. It has to be
    confirmed with a check box. The page recommends Android's setting "Block connections without
    VPN" for such networks.
  - "All name lookups go to ...", if DNS servers are set. It has to be confirmed as well. A server that
    none of the routes covers is reached outside the VPN, and the page warns about that.
  - A warning, if a full tunnel sets no DNS servers: the names are then looked up in the network below.
- *Save* is possible only for exactly the input that was checked, with all confirmations given. A
  change of the input or another check discards result and confirmations. The input is only discarded after it was stored.
- The input is never written into Android's saved state. It is discarded when the page is left.
- The page blocks screenshots and autofill. Private key and network keys are masked. The fields
  ask the keyboard not to learn. The page recommends files, because other apps may see the
  clipboard.

## 9. Joining a network

The device creates its own keys. The administrator answers its request with `bok enroll`. Formats,
encryption and codes are described in section 13 of `doc/DESIGN.md` in the Bok repository.

### 9.1 Library

```kotlin
fun enrollRequest(name: String): String
fun enrollOpen(state: String, reply: String, knownCa: String?): String
```

Both run in `:check` through `ICheck`, like the check of an import: a reply comes from outside, and the
main process never loads the library. They are refused with the code `internal` if `version` does not
contain `"enroll": 1`. A process that ends or does not answer within 20 seconds counts as an error. **After
every error the request stays open and unchanged.** The node key is always a new one, so `node_key` is
NULL. The library therefore cannot know whether a request renews a network: the app has to
remember it and to pass `knownCa`.

```kotlin
sealed interface RequestResult {
    data class Created(val request: String, val check: String, val state: String) : RequestResult
    data class Failed(val code: String, val error: String) : RequestResult
    companion object { fun parse(text: String): RequestResult }
}
sealed interface ReplyResult {
    data class Opened(val network: String, val caCheck: String, val known: Boolean, val created: String,
        val config: String, val keys: String, val pki: String) : ReplyResult
    data class Failed(val code: String, val error: String) : ReplyResult
    companion object { fun parse(text: String): ReplyResult }
}
fun sameCheck(typed: String, expected: String): Boolean
```

- The parsers never throw. A text without `error` that lacks a field or has one of a wrong type gives
  `Failed` with the code `internal`. `toString` of these classes contains no secret.
- Codes of a request are `name`, `key` and `internal`, those of a reply `format`, `version`, `other_device`,
  `other_ca`, `ca` and `internal`. Every other code becomes `internal`, also if `error` is not a text.
- An answer longer than 512 Ki characters gives `internal`. This is more than the library returns for a reply of
  64 KiB.
- `network` and `error` are cleaned as in section 3.1. All other texts are kept exactly.
- All texts except `network` must not be empty. `known` must be a boolean. `created` must be a time
  like `2026-12-30T00:00:00Z`, and times are compared as moments, not as texts. `pki` is the JSON text of the
  object, unknown fields included, whose `ca`, `cert` and `key` must be texts that are not blank.
- A zero byte is refused before the library is called: in a name with the code `name`, in a reply with
  `format`, otherwise with `internal`.
- `sameCheck` removes white space and the hyphen `-` from both texts, converts them to upper case, reads O as
  0, I and L as 1. It is true if both then have 16 characters and are equal.

### 9.2 Storage

```kotlin
class Request(val id: String, val renewal: Boolean, val name: String, val request: String,
    val check: String, val state: String, val asked: Long, val networkCode: String? = null)
/** Without a secret. */
data class RequestSummary(val id: String, val renewal: Boolean, val name: String, val asked: Long)
data class RequestListing(val requests: List<RequestSummary>, val lost: Int, val unavailable: Int)
class RequestStore(context: Context) {
    fun list(): RequestListing
    fun load(id: String): Request?      // null if it is missing or cannot be read
    fun save(request: Request)          // throws IOException, KeyMissingException
    fun change(id: String, edit: (Request) -> Request)      // nothing if it cannot be read
    fun delete(id: String)
    fun deleteLost()                    // like NetworkStore.deleteLost, networks and requests
}
```

- **The id of a renewal is that of its network**, a new network gets the id of its request. So there is
  at most one renewal for each network, and a file is always replaced as a whole. There is also at most one
  request for a new network: `save` deletes other readable ones after it has stored the new one.
- A request that replaces another one is only made after a question, because replies to the old one are
  then lost.
- `asked` is the time of the request in milliseconds since 1970, `networkCode` the code of the network, if the user has typed
  it already. `list` is sorted by `asked`.
- Requests are files like networks (section 4), encrypted with the same key, in a directory of their own.
  The text `request:` and the id are authenticated with the content, so that a request can never be read as a
  network. For networks it remains the id alone.
- The key is created only if neither a network nor a request is stored. `KeyMissingException` and the
  removal of unreadable files cover both kinds.
- `Network` gets these fields, null if they are missing in a stored file: `created`, the time in the reply,
  `renewedBy`, the `check` of the request it comes from, both null after an import, and `deviceName`, the name in the
  certificate. An expired certificate cannot be read any more, and the name is needed to renew it. `addresses` are the VPN
  addresses in the certificate, for the comparison in section 9.7.
- `RequestStore.list` also deletes unfinished files of both kinds, which remain if the process dies while it writes,
  because they contain keys.
- **Remains after a crash:** `list` deletes a request for a new network if a network with its id exists, and a
  renewal if `renewedBy` of its network equals its `check`. Its result was stored, only the deletion is missing.
- Deleting a network deletes its request first. A renewal whose network is missing or lost can only be
  discarded, it never becomes a request for a new network. If the network is only unavailable, the page
  says to try again later.

### 9.3 Request

1. The user enters a name for the device: 1 to 64 characters, no invisible ones. Spaces at both ends are
   removed. The model is suggested, for a renewal the stored `deviceName`, because rules of
   the network can depend on it. If it was not stored, `check` gives the name, unless the certificate has expired. The library decides whether the name is allowed.
2. The request is stored first. Only then does the page show it. If storing fails, it shows the
   error and no request, because the administrator could otherwise answer one whose keys are lost.
3. The page of an open request shows at any time, also after a restart of the app:
   - the request as QR code, *Share* and *Copy*, both without the code
   - the code of the device
   - the steps: "1. Send the request to your administrator. 2. Call the administrator yourself, on a number
     that you already have. 3. Read out the code of your device, and type the code of the network that they
     read to you. 4. When the reply has arrived, come back here and tap *Open reply*."
   - for a renewal, the steps are the same without the code of the network
   - the field *Code of the network*, for a new network only. It can be filled in during this call, before
     the reply exists, and is stored with the request
   - *Open reply* and *Discard*, the latter after a question, because a reply is then useless
4. The code of the device cannot be copied or shared, and the page blocks screenshots: whoever replaces
   the request on its way could replace the code in the same message.
5. The page mentions that a request sent by mail or messenger shows the provider that Bok is used, and
   that the QR code avoids this.

The home screen shows open requests. *Join a network* leads to the ways to join, *Renew with a
request* always on the page of a network, since new network keys and a change of the CA arrive in the same
way. The hints for `SOON` and `EXPIRED` lead there, and also mention a new invitation. If a request is already open, they lead to it.

### 9.4 Reply

A reply is read from a file or pasted. More than 64 KiB are refused before the library is called.

| Step | New network | Renewal |
|---|---|---|
| 1. Open | `knownCa` is null. If `known` is true, that is an error | `knownCa` is `ca` from the stored `pki`. If `known` is false, the reply is refused like `other_ca` |
| 2. Origin | The code of the network is compared. If none was typed yet, the page asks for it | - |
| 3. Time | - | If the `created` of the stored network is later, the page shows both times and asks. "No" leaves the request open. Equal times or a missing one are no reason to ask |
| 4. Check | `check` in `:check`. Everything that an import refuses is refused here, also a small MTU (section 5.2). Results and confirmations as in section 8.1 | the same |
| 5. Store | The name of the network is suggested and can be changed. It must not be empty. If a network with this name exists, the page says that this is another one | Id, name and the apps outside the VPN stay, everything else is replaced. If the network does not exist any more, nothing is stored |
| 6. End | The request is deleted. The page says that the network is ready and offers to switch it on | The request is deleted, and the network is connected again (see below) |

**Code of the network.** It is the only protection against a false reply at the first join.

- The page says: "Call the administrator yourself, on a number that you already have. Never use a code that
  came with the reply, in a message, or from somebody who called you."
- The field offers no paste, and refuses every change that adds more than one character at once. The page never shows the expected code.
- The name of the network is only shown when the code fits, because the sender chooses it and could write
  instructions into it.
- If the code does not fit, the page says so. The user can correct it as often as necessary. The page adds:
  "If it still does not fit, the reply is not from your administrator. Do not continue."
- If the user types the code of the device instead, the page says that this is the code of this device.

**Leaving the page.** Until step 5 the result exists only in memory. Step 5 stores nothing if the request was
discarded or replaced meanwhile. The app has only one instance of its screens. Changing to another app, for example
to telephone, the screen lock and a rotation keep it. *Back* discards it. If Android ends the process, the
page of the request appears again, and the reply has to be opened again.

**After a refusal in step 4** the page offers to check again, for example after the clock was set, and advises to ask
the administrator for a new reply.

**Time.** `created` is always shown, with the advice to use the latest one if there are several replies. It is
what the computer of the administrator said, and is not compared with the clock of the device.

**Connecting again after a renewal.** The app tells the service that the network has changed. If this network is
connected, being connected or waiting after a crash, the service starts it again as in section 5.1.
Otherwise it does nothing, so that a disconnection just before is respected (section 5.3). If another network is
being connected at this moment and fails, and the node of this network therefore goes on, it is started again with
the new settings after that. If step 2 of
section 5.1 refuses the new settings, the old node goes on and the reason is shown. After a later error the
VPN is off (section 5.5).

**Without a CA.** If the stored `pki` contains no `ca`, because the configuration of an import contains it, a renewal
is not possible. The page says that the network can be joined as a new one instead.

| Code | What the page says |
|---|---|
| `format` | The reply is damaged or incomplete. Copy only the text that begins with `bokrep1:`, or use the file |
| `version` | App and administrator use different versions. Update only from where you installed the app |
| `other_device` | The reply belongs to another request, perhaps to an older one of this device. The administrator has to answer the open one |
| `other_ca`, new network | The signature is wrong. Do not use this reply, call the administrator, on a number that you already have |
| `other_ca`, renewal | The reply does not come from this network. Call the administrator, on a number that you already have |
| `ca` | The stored CA cannot be used for a renewal. Discard the request and join as a new one |
| `internal` | An internal error, with the text of the library |

After `other_ca` in a renewal the page offers neither to try without the known CA nor to delete the network,
because this is what the sender of a false reply wants. Deleting and joining as new remains possible as
an action of its own.

### 9.5 Protection of the pages

- The pages for joining and import block screenshots. On Android 12 and newer they also hide windows of other apps
  (`setHideOverlayWindows`), which could cover the code of the device with another one.
- Nothing of a request or a reply is written into the log or into Android's saved state.
- `MainActivity` does not accept requests or replies through intents.

### 9.6 QR codes

The QR code of the request is drawn with ZXing (Apache licence), and the scanner reads with it. The scanner uses
Android's camera interface directly. It needs no service of Google and no other library.

- It asks for the camera when the page is opened. If the user refuses, the page says what the camera is needed for, and
  offers to ask again or Android's settings. Without a usable camera it says so. Opening a file always remains possible.
- It shows and reads the square in the middle of a picture with up to 1080 lines. No picture is stored.
- The camera is closed when the page is left, when the app goes into the background, and as soon as a text was read that looks like an
  invitation. **It starts again only when the user taps *Scan again*.** The same code is mostly still in view, and would
  replace a message about it at once.
- If the camera cannot be used, for example because another app has it, *Try again* is offered. It is also tried again whenever the
  app comes back to the front.
- If the camera refuses pictures with 1080 lines, 720 and 480 are tried. No picture can end the app, whatever it does to the decoder.
- Reading replies to a request with the camera is a possible later step.

### 9.7 Invitations

An invitation is the easy way: the computer of the administrator creates everything, including the private key of this
device, and the user scans it. Whoever sees the QR code or has the file and its password can join as this device. Formats and
command are described in section 14 of `doc/DESIGN.md` in the Bok repository.

```kotlin
fun inviteOpen(invitation: String, scanned: Boolean, password: String?, knownCa: String?): String
```

It runs in `:check` like `enrollOpen` and has the same result, read by `ReplyResult.parseInvitation`. It is refused with the code
`internal` if `version` does not contain `"invite": 1`.

**`scanned`** is true only for a text from the scanner of the app. A file has it false, and the library then accepts only an encrypted
invitation. Otherwise an attacker could replace a protected file by an open one. The app does not accept invitations from the
clipboard, from links or shared by other apps.

**Sequence of codes.** An invitation can be a single QR code or a sequence of small ones, because a camera held in the hand can hardly read a large
one. A part is `bokpart1:ID:I/N:TEXT`, with 4 letters or digits as `ID`, `1 <= I <= N <= 64` without leading zeros, and 1 to 1000
characters of text: letters, digits, `-`, `_` and `:`, which is everything an invitation consists of. `Parts.add` takes them in any order and repeatedly, and returns the whole text when all `N` are there. A repeated part is ignored. A part with
another `ID` or `N` begins again. Malformed parts are ignored. If none has
been accepted yet, the page says that app and administrator use different versions. The page shows how many parts were found.

| Step | What happens |
|---|---|
| 1. Scan | A code that is no invitation gives a message, one for requests and replies and one for all others, and scanning goes on. A file with a request or reply gives the same message. The camera is off while the user chooses a file and while it is read |
| 2. Password | Only for a protected invitation. It can be corrected as often as necessary. It is the only proof of the origin of a file, so the page says: "Call the administrator yourself, on a number that you already have. Never use a password that came with the file, in a message, or from somebody who called you." |
| 3. Known network | The invitation is opened again with the CA certificates of each stored network as `knownCa`. The networks for which `known` is true are those it can update. This also works after their certificates have expired |
| 4. Check | `check` in `:check`, as for a reply. What an import refuses is refused here. *Check again* and *Scan again* are offered then |
| 5. Page | "Join NAME?" or "Update NAME?" with everything of section 8.1. All traffic and DNS servers are statements above the button, not check boxes: the button is the confirmation |
| 6. Join | A new network is stored and connected at once, after Android's questions. An update keeps id, name and the apps outside the VPN, replaces everything else, and is connected again if it was connected |

- **Choice.** If the network is known, the user can update it or add another one. The update is preselected if exactly one network fits, or
  exactly one of them has the device name of the invitation. Otherwise the user has to choose.
- **Name.** The name of a new network is that in the invitation. If it is missing or in use, the page asks for one, and the field is empty. If it is in
  use, the page also says that this is another network than the one with this name. A name in use is not accepted, without regard to upper and lower case.
- **Networks that cannot be compared**, because they cannot be read at the moment or not any more, or because their CA is only in the imported
  configuration: the page says that the invitation could belong to one of them.
- If another network is connected and a new one is joined, the page says that the other one will be disconnected.
- The page repeats above the button that an invitation must come directly from the administrator.
- **Time.** If the stored `created` is later than that of the invitation, the page shows both times.
- **Other device.** If device name or addresses in the certificate differ from those of the stored network, or the stored ones
  cannot be read any more, the page shows both. Every member of the network could pass on an invitation of their own, and
  would then know the key of this device.
- In both cases the button works only after a check box, *Replace the present settings anyway*. Another choice of the network
  clears it.
- If the text of joined parts is refused, the parts are discarded, and *Scan again* begins a new collection.
- The invitation, its password and its parts exist only in memory. They are discarded when the page is left, by *Back*, and after storing.
  *Back* has no effect while the network is being stored. An error of the library leads back to the first page with the message, except for the password.
- Changing to another app, the screen lock and a rotation keep an opened invitation, as for a reply (section 9.4). If Android ends the
  process, it is gone.
- A file of more than 64 KiB is refused before the library is called. A zero byte in an invitation gives `format`.
- After *Join* and *Update* the home screen appears.
- `renewedBy` is null after an invitation. An open request for the same network stays open.

| Code | What the page says |
|---|---|
| `format` | The invitation is damaged or incomplete |
| `version` | App and administrator use different versions |
| `password_needed` | No error: the page asks for the password. The app never passes an empty one |
| `not_encrypted` | The file is not protected, do not use it, ask for a new invitation |
| `password_wrong` | The password does not fit, or the file is damaged |
| `other_ca` | The signature is wrong. Do not use this invitation, call the administrator |
| `ca`, `internal` | An internal error, with the text of the library |

## 10. Log

The library and the service append to one file that stays on the device. It is emptied when it is
larger than 1 MiB. This is checked at every start and every minute while connected. Emptying means
cutting the file to length 0, because the library keeps it open. It contains no keys: the library
filters its output, and the service writes neither a configuration nor the text of an error, only the
code of a refused check. It does
contain addresses, among them those of lighthouses, so the app warns before sharing it.

## 11. Tests

| Kind | Covers |
|---|---|
| Unit tests on the computer | Functions and classes of sections 3, 5.2, 5.4, 6 (`restartDelay`), 7, 9.1, 13.7, 14, 15.1, 15.3 and 15.4, and the JSON of sections 4 and 9.2 |
| Tests on a device or emulator | Sections 4, 5, 6, 8, 9, 13, 14 and 15 with a real Keystore and VPN service |
| With the library on a device or emulator | Section 3: every function through JNI, repeated starts, descriptors, the library in the isolated process |
| With a Bok node, *planned* | Traffic, change of the network, sleep, battery, ARM devices, the added default route of section 5.2 |

The tests are written from this document, not from the code.

## 12. Known gaps and remaining risks

Gaps:

- After a crash or an error, traffic uses the normal connection until the VPN is back, unless
  "Block connections without VPN" is on. The app does not hold the tunnel open meanwhile.
- If the main process and the VPN process die together, only always-on VPN starts again, after a
  restart of the device.
- If Android ends or freezes the main process in the seconds after a crash, the VPN may stay off without a
  notification.
- Before the first unlock after a restart, there is no VPN, because the keys are not available.
- Android has no split DNS for VPN apps. If the node answers no lookups (section 13.1) but the configuration has DNS servers, all names of
  the apps inside the VPN go to them, whatever `matchDomains` says.
- After a renewal by a reply or an invitation the previous settings are gone. If the new ones do not work, another request is needed. Updates keep them for a while (section 15.4).
- Without DNS servers in the configuration, names that do not belong to the network are looked up in the network below, also with a full
  tunnel.
- In a mobile network with IPv6 only, Android can add its translation for IPv4 a moment after the change. The app does not notice that, so a
  lighthouse with an IPv4 address only can be reached a little later.
- Before Android 12 and with "Block connections without VPN", the app can only guess which network Android uses (section 5.4). It is wrong if the user
  has chosen to use a WLAN without internet access although there is mobile data, or if there is a WLAN besides a connection through Bluetooth.
- If the network changes and the same one is back before a start of the connection is finished, the app does not notice it.

Remaining risks:

- Private keys are protected in storage, but they are in the memory of the process while a node
  runs, and shortly in `:check` when a network is checked or its page is opened, and Java and Go cannot erase them reliably. They are not keys of the Keystore hardware.
- An app that may read the clipboard sees pasted keys.
- Excluded apps are outside the VPN, and have no connection at all with "Block connections without
  VPN".
- Host names of lighthouses are looked up outside the VPN.
- The `firewall` section of the configuration decides which other nodes can reach this device.
- **An invitation contains the private key of the device.** Whoever photographs the QR codes, or gets a file and its password, can join as
  this device until its certificate is blocked. A request (section 9.3) avoids this.
- Whoever gets the user to scan a false invitation decides where the traffic of the device goes. The page shows the name and
  what the network carries, but it cannot prove who made the invitation.
- Joining with a request (section 9.3) is only as safe as the call: whoever accepts a code from a message, or from a stranger
  who calls, can end up in the network of an attacker.
- Before Android 12, another app with the permission to draw over others can cover the code of the
  device.
- Whoever transports a reply can hold it back. The time in a reply only leads to a question, so a user
  can accept an old one.
- The provider of a mail or messenger service sees the name of the device in a request, and that Bok is used.

## 13. Names of hosts (since 1.1.0)

The user reaches a device of the network by its complete name, for example `nas.bok`. If only `nas` is typed, Android adds the ending, because
it is set as search domain. A certificate that says only `nas` is answered as `nas.bok`. The library holds the list of names and answers
lookups inside the tunnel, see section 15 of `doc/DESIGN.md` in the Bok repository. The app sets the DNS server, answers the names that do not
belong to the network, keeps the list between connections, and shows it.

### 13.1 Lookups on or off

Lookups are **on** if all of this is true, otherwise they are **off**:

- `check` returns `names` with at least one entry in `servers`
- the user has agreed to the names (section 13.2)
- the network below has no fixed provider for Private DNS

| | On | Off |
|---|---|---|
| DNS servers of the tun device | `names.servers` | those of `dns` as in section 5.2, none with a fixed provider |
| Search domains | exactly `names.search_domains` | those of `dns`, none with a fixed provider |
| Start | `startNames` with one end of a socket pair | `startNames` with -1 |

**Fixed provider.** With one, Android can resolve no name at all as soon as a VPN sets a DNS server: it looks for the provider inside the VPN. This was measured with
Android 15. The provider is known from `LinkProperties.privateDnsServerName` of the network below, from Android 9 on. The service watches only whether there is one, not which:

- Without a network below, the last known value counts.
- It is compared while a node runs, and once more directly after a start. A value that has been different for two seconds leads to one new connection of the kind of section 9.4. If that is refused, the old
  node goes on, and there is no further attempt before the next change. If a provider has gone, nothing is stored as an error. If one has appeared, the reason is stored and shown,
  because no name at all can be looked up with the DNS servers of the old node. The page of the network says that, too, after 10 seconds.
- During the waiting time after a crash nothing happens, since the start that follows uses the new value anyway.

### 13.2 What the user agrees to

A configuration decides which names it takes over. Import, reply and invitation therefore show, together with section 8.1:

- the zone: "Names that end in .bok lead into this network". A network has exactly one, and fixed names always lie in it
- "A name without a dot, such as printer, is looked for in this network first, as printer.bok"
- all fixed names with their addresses, from `names.hosts` of `check`
- with `dns`: "Names in example.com are looked up by 10.20.30.5", or "All name lookups go to 10.20.30.5" if `match_domains` is empty. Both need the check box of section 8.1

A zone other than `bok`, `internal`, `home.arpa` or one below it needs a check box of its own, also for an invitation. Its text takes the place of the first
sentence: "All names in example.com, also those of public websites, lead into this network".

`Network` stores what was agreed to: the zone, fixed names, name servers, search domains and match domains. If a start finds something else, the network is refused as in step 2 of section 5.1.

**Networks from 1.0.0.** The names are switched on without a question only if the zone is `bok` and there are neither fixed names nor `dns`. Otherwise the network behaves as in
1.0.0, including `dns`, and its page offers *Use names* with the same statements.

### 13.3 Foreign names

`ForeignNames` runs in `:vpn` and serves the other end of the socket pair. A message is `kind (1) | number (4) | content`. Kind 1 is a query, kind 2 the answer with the same number, and
kind 3 says that there is a new list. Other kinds are ignored.

- **Network below:** the network below of section 5.4 at the time of the query. Without one, the empty answer follows at once. If a look finds another network, open queries through a former one are cancelled and get the empty answer.
- **Android 10 and newer:** `DnsResolver.rawQuery`. It respects Private DNS and uses Android's cache of that network.
- **Android 8 and 9, and on all versions names in `.local` and names without a dot:** `Network.getAllByName` for the types A and AAAA, with a TTL of 60 seconds. Unlike `rawQuery` it
  uses mDNS and the search domains of the network below, so `printer` is found there as without the VPN. Other types get an answer without content. Android then takes
  care of encryption, retries and mDNS, and the app does not have to read messages from a foreign network. At most 32 of these run at once, further ones wait.
- Every query gets exactly one answer, after 10 seconds at the latest. At most 200 are open, because Android allows 256 for the whole app, and the node needs some
  for itself. A further one ends the oldest, which gets the empty answer. If new ones were refused instead, an app could block all others with a few names whose servers never answer.
- **No answer lives longer than 60 seconds.** The library limits it. Android keeps the answers for the VPN and not for the network they come from, so a forged answer of a WLAN would otherwise go along into the
  next network.
- What the user looks up is never logged, not even the number of queries.
- Every thread and every callback catches everything. The executor never refuses work. A lock of its own covers writing and the end of the socket, because a late callback must not write to a number that belongs to
  another file by then. A failure here never ends the connection.
- If the start is overtaken before `startNames` was called, the app closes both ends.

### 13.4 Storage

The text `stored` of the library is kept for each network in a file of its own in the directory `names`, encrypted like networks (section 4). The text `names:` and the id are authenticated with it.

- **Only `:vpn` writes and only one thread does it,** the one that starts and ends nodes. It reads the text from the library after kind 3, once after `startNames`, and after a node has ended, always before the next
  one is started. The answer contains in `node` the fingerprint of the certificate of its node. It is stored only if this is the certificate
  of the network. The order and this comparison both prevent that the list of one network is stored for another.
- The fingerprint of the network comes from `certificate.fingerprint` of `check`.
- Without lookups there is no socket and so no kind 3. The list is then read once a minute.
- The text `boknames1:AA`, which contains no list, is not stored if there was none or none that could be read at the start.
- The stored list is read after the last one was written. It is written only if it has changed, at most once in 10 seconds, and the last one before the service ends.
- The main process removes the list when it deletes a network, not `NetworkStore.delete` itself.
- `:vpn` never creates the key, and writes only for a network that still exists. Lists count neither for the creation of the key nor for lost networks (section 4). The main process
  removes the list with its network, and lists whose network has no file. It never touches unfinished files of `:vpn`.
- A list that is missing, cannot be read or is larger than 512 KiB is no error. The start goes on without it, because the library fetches it again. A renewal keeps the list, the library checks it against the CA.

### 13.5 The list on the screen

The page of a network shows its devices, connected or not: name, addresses, whether there is a tunnel, directly or through a relay, and a sentence if a device has no name.

- **Source:** always `names` in `:check` with the stored settings and the stored list, when the page is opened and when the stored list has changed. `key` is removed from `pki` before. A key that an imported configuration itself contains stays there. Configuration and list are passed
  through descriptors, and the result comes back in the same way with at most 2 MiB, because Android limits what it transfers at once. Each end of a pipe has a thread of its own. The call has the same 20 seconds
  as a check, and does not run while a request creates keys.
- If the page is opened while the network is connected and there is no list, the app calls `rebind` once, so that the library asks for it soon. It asks
  only rarely after many failures, and not at all while the device sleeps.
- After that the network is checked, with its private key and in a new process: for the groups of this device (section 14.2), and to find out whether *Use names* is offered if it comes from 1.0.0. This call has 20 seconds of its own.
- Whether a device is connected, and how, comes from `status`, compared by address. A fixed name has no certificate, so nothing is said about a connection to it. This device is marked. A tunnel counts more than a handshake with the
  same device. A device with the problem `replaced` has no connection, because it is that of its successor. Connected devices that are not in the list, and handshakes with such ones, are shown as well, with the name in their certificate. So nothing is missing in comparison to
  1.0.0 if the lighthouses have an older version.
- Without a list: "The names come from the lighthouse when you are connected", or "This network has no names" if `names` is null. Neither, as long as that is not known.
- The entry also shows the groups of the device (section 14.2).
- A tap on a device shows its groups and offers *Copy name*, *Copy address* and, if possible, *Open in browser*.

**Open in browser** opens `http://NAME/`, where NAME is the complete name of the device. The user could otherwise type it into the address bar, where some browsers search for it instead.
It is offered only if all of this is true at the moment of the tap. Otherwise a DNS server outside of the network could lead to a forged page. The page names the first condition that is missing:

| Condition | Text |
|---|---|
| this network is connected, not being connected | Connect first |
| lookups are on in the running connection | see section 13.6 |
| the device has a name | the sentence for its problem |
| the name ends in the zone of the running connection. The stored settings can be newer, and the node would send the name to a foreign DNS server | The network has other settings than when it was connected. Switch it off and on again |
| there is a default browser in the same profile, found with a neutral `http:` address | No default browser is set. Copy the name instead |
| the running connection does not leave this browser out | BROWSER is left out of the VPN. Change it under *Apps outside the VPN*, and connect again |

The link is sent to exactly this app. `:vpn` says which network runs, whether lookups are on and which apps were left out when the tun device was created. The stored selection can be newer.

| `problem` | What the page says |
|---|---|
| `expired` | The certificate of this device has expired. Ask your administrator |
| `address` | This device has no address in your network. Ask your administrator |
| `replaced` | Another device or a fixed name has taken over the address or the name of this one |
| `characters` | The name contains characters that are not possible here, so only its address works |
| `reserved` | This name has a special meaning, so only the address works |
| `dots` | The ending of this name does not belong to this network, so only the address works |
| `ambiguous` | Several devices have this name, so only the address works. Ask your administrator |
| other | This device has no usable name, only the address works |

**Name of this device.** For a request (section 9.3), the app suggests the model as the name. From 1.1.0 on it suggests a form that can be used as a name in the network: lower case, and a hyphen in place of
everything except letters and digits, for example `pixel-8`. The user can still type any name that the library allows. A hint says that only letters, digits and hyphens lead to a name that others can use.

### 13.6 What the user is told if names do not work

| Cause | Text, on the home screen below the state and on the page of the network |
|---|---|
| fixed provider | Names such as nas.bok do not work, because this device uses the private DNS provider dns.google. Addresses work. For names, set Private DNS to Automatic in Android's network settings. Your other lookups are then encrypted only where the network supports it |
| not agreed | This network can use names. *Use names* |
| no servers | This network cannot look up names. Ask your administrator |

The network counts as connected. If a fixed provider keeps the servers of `dns` from being used, the page does not claim that lookups go to them.

### 13.7 Interfaces

```kotlin
// core
data class FixedName(val name: String, val addresses: List<String>)
data class Names(val zone: String, val servers: List<String>, val searchDomains: List<String>, val hosts: List<FixedName>)    // in CheckResult.Valid, null if missing
data class Host(val names: List<String>, val certificate: String?, val addresses: List<String>, val problem: String?,
    val groups: Groups? = null)                                             // section 14
sealed interface HostList {
    data class Hosts(val zone: String?, val hosts: List<Host>) : HostList
    data class Failed(val code: String) : HostList
    companion object { fun parse(text: String): HostList }
}
data class StoredNames(val node: String, val text: String)
fun storedNames(text: String): StoredNames?      // only the fields "node" and "stored" of the answer, null if one is missing
/** What the user has agreed to. zone is null if names is null in the result of check. The two lists of domains are those of dns. */
data class Agreement(val zone: String?, val hosts: List<FixedName>, val searchDomains: List<String>, val matchDomains: List<String>)
fun CheckResult.Valid.agreement(): Agreement
enum class LookupsOff { NO_NAMES, NOT_AGREED, NO_SERVERS, PROVIDER }    // the first that applies, in this order
fun lookupsOff(checked: CheckResult.Valid, agreed: Agreement?, provider: Boolean): LookupsOff?    // null: lookups are on
fun isPublicZone(zone: String): Boolean                                 // needs the check box of section 13.2
/** An entry of the list on the screen: the devices of hosts, then the peers that are not among them. own are the addresses of this device. */
data class Device(val name: String?, val certificate: String?, val addresses: List<String>, val problem: String?, val peer: Peer?,
    val own: Boolean = false, val groups: Groups? = null)                   // groups: section 14
fun devices(hosts: List<Host>, peers: List<Peer>, own: List<String>, ownGroups: Groups? = null): List<Device>    // own without the length, ownGroups: section 14
fun suggestedName(model: String): String                                // "Pixel 8" becomes "pixel-8", "3310" becomes "device-3310", at most 63 characters, empty if nothing is left
// vpn
data class Running(val id: String? = null, val off: LookupsOff? = null, val zone: String? = null, val excludedApps: Set<String> = emptySet(), val lists: Int = 0,
                   val lockdown: Boolean = false) {                     // since 1.4.0: Android blocks connections without VPN. Missing in the text: false
    // zone is that of the running node, null if it answers no lookups
    fun toJson(): String
    companion object { fun parse(text: String): Running }               // a text that cannot be read: nothing runs
}
// AIDL
IControl { String running(); void fetchNames(); }      // fetchNames calls rebind. Running as JSON. lists changes with each stored list. id is null while a network is being connected
ICheck { ParcelFileDescriptor names(in ParcelFileDescriptor input); }
```

`startNames` owns `tunFd` and `namesFd` in every case, like `start`. The parser follows the rules of section 3.1, except that long lists are cut and never refused: at most 2000 devices, and 16 addresses for each. Names that are no DNS names, addresses that are none, and entries without
certificate and name are left out. Addresses become canonical. The limit is that of the pipe, not that of section 3.1, and `Failed` keeps every code of the library, such as
`no_names`. More than the limit in a pipe counts like a list that cannot be read. `names` has at most one entry today. One
odd certificate must not hide all others. A library without `"names": 1` is refused like one with a wrong interface.

### 13.8 Limits and remaining risks

- **Bare names** that the network does not know, such as `printer`, are looked up in the network below, so that devices at home are still found. This is a decision of the owner. Android tries `nas.bok` first. As long as
  the phone has no list yet, `nas` is asked outside after that, and a hostile WLAN can answer it. Names with the ending, such as `nas.bok`, never go outside while lookups are on, and *Open in browser* uses only these.
- Apps that are left out of the VPN, and browsers with a DNS provider of their own, do not find the names.
- While the VPN is off or being connected, a name can go to the DNS server of the network below. "Block connections without VPN" reduces that. There are reports that Android lets lookups pass in spite of it.
- An open tab or a bookmark with `http://nas.bok/` can be loaded again while the VPN is off. A hostile WLAN can then answer, and gets the cookies of the page. Only HTTPS on the device prevents this.
- With lookups on, an app that asks hundreds of names a second can disturb the lookups of others.
- Names, also bare ones, were tried in the emulator with Android 8, 9, 10, 15 and 16, and on real devices. Answers larger than the MTU, the refusal of port 853 and when `privateDnsServerName` appears were measured only with
  Android 15, the address bar only with Chrome 124.

## 14. Groups (since 1.2.0)

Groups are texts in a certificate. The firewall of a node can use them to decide who may reach it, so they are the basis of access control
in many networks. Only whoever signs the certificate can set them. The app shows them and does nothing else with them: they need no
confirmation, are not stored, and never lead to a refusal. Their purpose is that a forgotten or wrong group is noticed, because otherwise the
device connects and some computers do not answer.

### 14.1 Library

The library reports two fields in `certificate` of `check` and in each entry of `hosts` in `names`. The number of the interface stays 1.

| Case | `groups` | `groups_cut` |
|---|---|---|
| certificate without groups | `[]` | `false` |
| certificate with groups | texts in the order of the certificate, at most 256 with at most 64 characters each | `true` if anything differs from the certificate |
| fixed name, which has no certificate (only in `hosts`) | `null` | `null` |
| library before 1.2.0 | missing | missing |

```kotlin
// core
/** cut: not exactly what the certificate says */
data class Groups(val names: List<String>, val cut: Boolean)
```

`CheckResult.parse` and `HostList.parse` read them in the same way. Unlike other fields, they never lead to `Invalid`, and never remove an entry
from the list:

- `groups` is missing, null or not a list: the groups are not known, `Groups` is null. The same applies to an entry of `hosts` without a certificate, or with one that is not a text, whatever else it contains.
- An empty list is a certificate without groups: `Groups` with no names. This is not the same as not known.
- Every text is cleaned as in section 3.1. Order and repetitions are kept, and so is an empty text.
- Only the first 256 entries are looked at. Further ones, and entries that are not a text, are left out.
- `cut` is true if `groups_cut` is anything else than `false`, also if it is missing, or if the app itself has changed or left out something.

An entry of `hosts` describes exactly one certificate, and its groups are those of this one.

`devices` passes the groups of a `Host` on to its `Device`. **The entry of this device is the exception:** it gets the groups in its own stored certificate, which `devices` receives as
`ownGroups`, null if they are not known. After a renewal, the list can contain the previous certificate for a long time, and the page would contradict itself. A fixed name with the address of this device is not its entry. A connected device that is not in the list has no known groups.

### 14.2 What the user sees

| Place | Content |
|---|---|
| Result of a check: import, reply and invitation | the groups of this device, before the user agrees to anything |
| Page of a network | the groups of this device, below what the network carries |
| Entry in the list of devices | the groups in one line, which ends with an ellipsis if they do not fit, and after 100 characters at the latest. Nothing if there is none to show, also if `cut` is true |
| Dialog of a device | its groups, or "No groups" |

- Groups that are not known are not mentioned anywhere. The app never says "none" in this case.
- Without groups, the first two places say: "This device is in no groups. Computers that only let in certain groups will not answer it."
- With groups, they say that other devices can use them to decide whom they let in, and that only the administrator can change them.
- Except in the list of devices, each group has a line of its own with a mark at its beginning, because a group can contain a comma. A long one goes on beside its mark, not below it, so that its end does not look like a text of the app. A screen reader does not read the mark. The first 10 are shown,
  and the others after a tap on "Show all 12 groups", which names the number of those in `Groups`. One that is empty or contains only spaces is
  shown as "(empty)", in italics except in the list of devices. Spaces are all characters that Unicode calls so.
- In the list of devices, a group with letters that are written from right to left is enclosed in U+2068 and U+2069, so that it does not change the order of the others.
- If `cut` is true, "Not shown exactly as in the certificate" follows. In the list of devices only the dialog says so.
- If `cut` is true and no group is left to show, the app does not say "none" either. The heading for the groups stands alone, with the sentence about `cut`.
- The page of a network gets the groups of this device from `check` with the stored settings. This happens once after it is opened, after the list of devices was read (section 13.5), and again if the stored network changes, or with the next list if the check ended or gave no answer. The list never waits for it.
  The two calls never run at the same time, because `check` needs the private key, and the process that reads the names of others must not have it. The groups are thus also known for networks from
  older versions of the app, and without a connection. If the check refuses the network, for example because its certificate has expired, or if it ends or does not answer in time, nothing is said about groups.

### 14.3 Limits

- The app shows what the certificates say, not what the firewall of another device makes of it. That is known only there.
- The groups of other devices come from the lists of the lighthouses, and only certificates that the CA of the network has signed are in them.
- Many long groups make certificates large. A list holds 128 KiB and the stored text 256 KiB of them. In a network with more than that, devices are missing in the list without a
  notice.
- `:vpn` reads the list from the running node, where it can be several times larger. An answer with more than 4 Mi characters is not read, and the stored list stays as it was. Names go on working.
- The groups of other devices can be out of date after a renewal, until the next list arrives.
- A renewal shows the new groups, but does not say which ones were lost. This is a decision of the owner: the administrator assigns groups, and the user usually has no influence on that.
- Different groups can look alike because of similar letters. Only the CA of the network decides about them, so nobody tries to detect this. Spaces at the beginning or end and characters without a visible form are
  replaced by the library with U+FFFD, and `cut` is true.
- Everybody in the network can see the groups of all devices in the list. This was already so before the app showed them.

## 15. Updates of a network (since 1.3.0)

The administrator can put new settings, a new certificate and new network keys for a device on the lighthouses. The node fetches them through the VPN, the library
checks them, and the app stores and uses them. The formats, the checks and the reasons are in the design of Bok, section 17. This section describes the part of the
app. An *update* here is always one for a network, never one of the app.

**The rule of the owner:** the administrator decides, and the app does not warn about it. It asks only if something changes that the user has confirmed (section 15.3).

### 15.1 Library

```kotlin
// BokCore
/** Tells the node that runs which settings it uses. Returns an error or null. */
fun updateBegin(used: String?, seen: String?, ask: Boolean, problem: String?, problemWith: String?): String?
/** Blocks until the next event and returns it, or null when the node has ended or none runs. The text contains private keys. */
fun updateWait(): String?
const val UPDATE = 1
// core
fun updateOf(version: String): Int?
fun BokCore.updateError(): String?
sealed interface UpdateEvent {
    data object Reached : UpdateEvent
    class Update(val created: String, val changed: Set<Part>, val config: String, val keys: String, val pki: String) : UpdateEvent
    data object Unknown : UpdateEvent
    companion object { fun parse(text: String): UpdateEvent }
}
enum class Part { LIGHTHOUSES, CA }
```

- A library whose version has not `"update": 1` is refused at every start, like one without names.
- `parse`: `{"event": "reached"}` is `Reached`. `{"event": "update", ...}` needs the texts `created`, `config` and `keys`, and the object `pki`, which becomes JSON text
  as in section 4. `created` has to be a time as in a reply (section 9.1). `changed` is a list that can contain `lighthouses` and `ca`; other entries are ignored, and a missing list is empty.
  Everything else is `Unknown` and is ignored, because later versions can have further events. Nothing of the text is ever logged or quoted. `toString` of `Update` contains only the time.
- `CheckResult.Valid` gets `updates: Boolean?`, from the field `updates` of `bok_check`: whether the settings let the node fetch updates. Null if it is missing or no truth
  value. It never leads to `Invalid`.

### 15.2 Storage

`Network` gets these fields. All of them can be missing in a stored network, which is then one without them.

```kotlin
// core
enum class Fetch { AUTOMATIC, ASK, OFF }                                   // the choice of the user
enum class Obstacle { ASKING, DECLINED, UNREACHED, STORAGE, ACTIVATION }   // why an update is not in use, in lower case the words of the library
data class Report(val why: Obstacle, val created: String)                  // created: the time of this update
// data, additional fields of Network
val fetch: Fetch = Fetch.AUTOMATIC, val seen: String? = null, val report: Report? = null,
val changedAt: Map<Part, Long> = emptyMap(), val other: Network? = null, val change: Change? = null
```

| Field | JSON | Meaning |
|---|---|---|
| `fetch` | `updates`: `"automatic"`, `"ask"`, `"off"` | the choice of the user |
| `seen` | `seen`: text | greatest time that needs no further attention. Null: the same as `created` |
| `report` | `report`: `{"why": "unreached", "created": "..."}` | what the library is told as `problem` and `problem_with` |
| `changedAt` | `changed`: `{"lighthouses": 1798750000000, "ca": ...}` | when an update last changed them, on the clock of the device, in milliseconds since 1970 |
| `other` | `other`: an object like that of a network | the other version during a change. Its own `other` and `change` are always null |
| `change` | `change`: an object with `running` (`"new"`, `"old"`), `step`, `waited`, `failures`, `resting_since` (number or null), `parts` (list of `"lighthouses"`, `"ca"`) | the state of a change (section 15.4) |

- **A value that cannot be read never makes a network unreadable:** an unknown `updates` counts as automatic, a report, `seen` or an entry of `changed` that makes no sense as missing. If one of `other` and `change` is missing or cannot be read, or if the
  numbers in `change` are impossible, both count as missing. The outer version stays in use.
- **The outer object is the version in use:** configuration, keys, `pki`, expiry, what the user has confirmed, `created`, name and addresses in the certificate. So everything else in the app always sees the version that runs or is to run. `created` is the
  time `used` of the library.
- **What belongs to the network and not to a version** is always taken from the outer object: id, name, `excludedApps`, `renewedBy`, `fetch`, `seen`, `report`, `changedAt`. When the versions change places, these stay where they are.
- **Both versions and the state are in one file.** It is replaced as a whole, so a loss of power leaves the state before or after a step, never one in between.
- **The agreement about names** (section 13.2) is stored for each version, because it contains the zone and the fixed names. Whether the user has agreed at all belongs to the network: an update gets its own agreement if the present version has one, and none otherwise.
  If the user agrees during a change, this counts for the version in use only. When the other one starts without an agreement, it gets its own if zone, search domains and match domains are the same as in the version before. Otherwise its names stay off until the
  user agrees.
- **Reply, invitation and import** store a network without `other`, `change`, `report` and `changedAt`. `seen` is null, also if it was greater before. `fetch` stays as the user chose it, and is `AUTOMATIC` for a new network.
- `Summary` gets `created`, `fetch`, `report` and `changedAt`.

```kotlin
// Network
fun sameVersion(other: Network): Boolean      // created, config, keys and pki are equal
fun take(update: Network, parts: Set<Part>): Network
fun after(step: Step, now: Long): Network
```

- `take`: the version in `update` becomes the one in use, the present one becomes `other`, and a former `other` is gone. `change` is `Change(parts = parts)`, `seen` is `created` of the update. Everything that belongs to the network stays as it is. It is only called without a change
  or while OLD runs.
- `after`, by the action of the step (section 15.4): `NONE` and `CONFIRM` store `step.change`. `SWITCH` lets the versions change places and stores `step.change`. `FINISH` and `GIVE_UP` remove `other` and `change`; `FINISH` also removes `report`, and `changedAt` gets `now` for each of the
  former `parts`. If `step.obstacle` is not null, `report` gets it with `created` of NEW.

**Two processes write.** Section 4 allowed only the main process. Now `:vpn` writes networks as well, but only for updates.

- One function runs a block with a lock that holds in both processes. It takes the lock within the process first, and then one on the file `lock` in the directory of all files, which Android releases when a process ends. Calls inside each other are counted, and only the outermost one opens,
  locks and closes the file, because closing it anywhere releases the lock of the whole process.
- Everything that writes, deletes or first reads and then writes a network or a request uses it, and so does the removal of unfinished files. Reading alone does not.
- `:vpn` never creates the key and never stores a network whose file is gone. It reads the network again within the lock. If that is no longer the version with which its node was started (`sameVersion`), and not because of a step of its own, the step is dropped.
- **The main process** has shown something to the user that can be out of date. An agreement about names, a reply and an invitation are stored only if the stored network is still the version that the page has compared or examined, checked within the lock. Otherwise nothing is
  stored, and the page reads it again.

### 15.3 What needs a question

`:vpn` calls `check` for the settings of the update and for the version in use. A question is needed if the results differ in one of these:

- whether all traffic goes through the VPN, or the routes as `tunRoutes` returns them
- DNS servers, search domains or match domains of `dns`
- the zone, or the search domains of the names

The order never counts. Everything else is taken over without a question and without a notice, also groups, fixed names, firewall, expiry and block lists.

```kotlin
data class Both<T>(val present: T, val next: T)
/** What the user has to decide about. Null: no difference. */
data class Differences(val allTraffic: Both<Boolean>? = null, val routes: Both<List<String>>? = null, val dns: Both<Dns?>? = null,
    val zone: Both<String?>? = null, val searchDomains: Both<List<String>>? = null) {
    val none: Boolean
}
fun differences(present: CheckResult.Valid, next: CheckResult.Valid): Differences
```

`zone` is null in a pair, and `searchDomains` empty, if `names` is null in the result. `routes` are the texts of `tunRoutes`.

| Choice | An update without differences | An update with differences |
|---|---|---|
| `AUTOMATIC` | is taken over at once | question |
| `ASK` | question | question |
| `OFF` | waits without a question | waits without a question |

- **An update waits in the memory of `:vpn`** until the node ends, because the library delivers it only once in each run. After the next start it is delivered again. A newer one replaces it. If the user changes the choice, the table is applied again to an update that waits. It is never stored before it is taken over.
- **A question** is a notification "New settings are waiting for your decision", without the name of the network, and a card on the home screen and on the page of the network. Both lead to a page. The notification does so only if the user would not lose anything
  on the present page, otherwise it just opens the app. The page shows the time of the update, the differences as "until now" and "new", the
  statements and check boxes of sections 8.1 and 13.2 for what is new, and *Use* and *Decline*. Without differences the page says that routes, name servers and the ending of the names stay the same, and that other settings can have changed.
- **Once for each update.** While a question is open, `report` is `ASKING` with its time, and this is stored. If that is not what was stored before, the notification comes with a sound. Otherwise, after a new start, it only appears again without one. It is removed when the question is gone.
- **An answer names both versions,** the update and the one in use with which it was compared, by their times. If one of them is not the present one any more, the answer has no effect, and the page shows the present question or closes. The screens never get keys, only times and differences.
- *Decline* stores `seen` with the time of the update, and `DECLINED`.
- If `check` refuses the update, or its MTU is too small for the app (section 5.2), it is not taken over: `seen` and `ACTIVATION` are stored, and nothing else changes.

### 15.4 Change of the version

The rules are those of section 17.10 of the design of Bok. The app keeps them in a class without Android, so that they can be tested without a device. NEW is the version of the update, OLD the one before it.

```kotlin
// core
enum class Version { NEW, OLD }
data class Change(
    val running: Version = Version.NEW,
    val step: Int = 0,               // 0 to 4: the waiting time is 5, 10, 20, 40 or 60 minutes
    val waited: Long = 0,            // milliseconds that count
    val failures: Int = 0,           // how often OLD was reached after NEW had failed, 0 to 2
    val restingSince: Long? = null,  // on the clock of the device, in milliseconds since 1970. Only for OLD
    val parts: Set<Part> = emptySet(),
) {
    fun waiting(ms: Long): Step              // so much more time awake with a network, and no lighthouse has answered in this run
    fun reached(now: Long): Step             // the first answer of this run
    fun confirmed(): Step                    // two minutes awake after reached without a crash. Only for NEW
    fun crash(): Step                        // a crash, an error of startNames, or a node that ended without an order
    fun networkChanged(): Step
    fun rested(now: Long): Step              // called regularly while OLD rests
    fun refused(): Step                      // the app refuses the version that should run, but not the other one
    fun otherRefused(step: Step, wrongClock: Long? = null): Step   // instead of step, a SWITCH, if the app refuses the version it leads to
}
data class Step(val change: Change?, val action: Action, val obstacle: Obstacle? = null)      // change: what is stored
enum class Action { NONE, CONFIRM, SWITCH, FINISH, GIVE_UP }
```

*Resting* means that `restingSince` is not null. *Over* means that `waited` is at least the waiting time of `step`. A `SWITCH` always changes `running`, sets `waited` to 0 and `restingSince` to null, and keeps `failures` and `parts`. From NEW it has an obstacle, from OLD none.

| Call | Runs | Result |
|---|---|---|
| `waiting(ms)` | resting | `NONE`, nothing changes |
| | otherwise | `waited` grows by `ms`. If it is over: `SWITCH`, `step` one higher but at most 4, `UNREACHED`. Otherwise `NONE` |
| `reached(now)` | NEW | `CONFIRM`, nothing changes, also not `waited` |
| | OLD, resting | `NONE`, nothing changes |
| | OLD, not resting | `failures` grows by one. At 1: `SWITCH`, `step` 0. At 2: `NONE`, `restingSince` is `now`, `step` and `waited` 0. At 3: `GIVE_UP` |
| `confirmed()` | NEW | `FINISH` |
| | OLD | `NONE`, nothing changes |
| `crash()` | resting | `NONE`, nothing changes |
| | otherwise | `waited` grows by 40% of the waiting time. If it is over: `SWITCH`, `step` one higher but at most 4, `ACTIVATION`. Otherwise `NONE` |
| `networkChanged()` | resting | `SWITCH`, `step` 0 |
| | otherwise | `step` becomes 0, `waited` stays. If it is over now: as for `waiting`. Otherwise `NONE` |
| `rested(now)` | resting | `SWITCH`, `step` 0, if 24 hours have passed since `restingSince`, or if `now` is before it. Otherwise `NONE` |
| | otherwise | `NONE`, nothing changes |
| `refused()` | NEW | `SWITCH`, `step` 0, `ACTIVATION` |
| | OLD | `SWITCH`, `step` 0 |
| `otherRefused(step)` | NEW, so OLD is refused | `NONE`, `running` stays NEW, `step` and `waited` 0 |
| | OLD, so NEW is refused, `wrongClock` is null | `GIVE_UP`, `ACTIVATION` |
| | the same, `wrongClock` is not null | `NONE`, `running` stays OLD, `failures` stays, `restingSince` is `wrongClock`, `step` and `waited` 0 |

With `FINISH` and `GIVE_UP`, `change` is null. If `step` is no `SWITCH`, `otherRefused` returns it unchanged. `wrongClock` is the present time if `check` refuses the version with `cert_not_yet_valid`, because this can be the fault of the clock.

- **`refused` for NEW** leads to OLD first, and NEW is given up at the next try, because `otherRefused` applies then. The library describes this as one step. The result is the same.
- **Why `reached` changes nothing for NEW:** the count of the crashes must go on. If it began again with every contact, settings that crash some seconds after it would never lead back to OLD. So three crashes always do, and earlier waiting can make it fewer. The way back costs little
  then, because OLD leads to NEW again at once.
- **A step that ends NEW for good** (`GIVE_UP`) leaves `seen` at its time, so it is not fetched again.
- A newer update that arrives while OLD runs during a change is treated like one without a change, compared with OLD (section 15.3), and `take` begins a new `Change`. The former NEW is gone. One that arrives while NEW runs waits until the change is finished.
- If the user changes the choice to *ask* or *off*, a change goes on.

### 15.5 In the service

Everything here runs in the thread that starts and ends nodes, except the waiting for events.

- **After `startNames` has succeeded,** the same thread calls `updateBegin` with `created`, `seen` (or `created`, if null) and `report`. `ask` is false only for `OFF`. A thread of its own then calls `updateWait` until it returns null, and hands the events over together with the node they belong to. Events of a node that is no
  longer the present one are dropped. Before the next `startNames`, and after the previous node was stopped, the app waits for the end of this thread. Otherwise it could take the events of the next node.
- **If `updateBegin` returns an error,** it is called once more with null for all texts. If that fails as well, no time is counted in this run, because `reached` could never arrive. The log gets a fixed text.
- When the choice or the report changes, `updateBegin` is called again. The screens tell `:vpn` about a new choice, which then reads the network again.
- **A look** is that of section 5.4. The time since the last look counts if there was a network below the VPN at that time, no lighthouse has answered in this run, and a change is going on. `SystemClock.uptimeMillis` leaves out the time asleep.
  The time is stored when it has grown by a minute, and when the node ends.
- **A change of the network** is another `Network` object of Android than the last one that was known in this process. The first one after the start of the service is no change, and neither is the return of the same object. After `reached` in a run of NEW, neither `waiting` nor `networkChanged` is called.
- **Two minutes after `CONFIRM`,** counted by the looks and without the time asleep, `confirmed` is called. If the node ends before, they begin again with the next `reached`.
- **Every start** first stores the time that the present node has waited, and reads the network after that.
- **A crash** is noticed by the next instance of the service: it finds a `Wish` of this start of the device, for the same network, written by another instance. Every intended end removes the wish. The exception is the start by `UpdateReceiver`, which is marked. A crash is counted once for each instance, after the
  network was read and before the library is called for it, and stored at once. It does not matter who has started the VPN again.
- **An error of `startNames`** during a change counts as a crash, unless the start was overtaken. **So does a node that ends without an order,** with or without a reason. In this case the app waits two
  seconds, because the tun device can close before Android calls `onRevoke` when another VPN app has taken over. That ends everything as in section 5.5. `VpnService.prepare` must not be used here, because it would disconnect the other app. After it was
  counted and stored, the VPN starts again after the time from `Wish.nextAttempt`. If that gives up, the connection ends with the error.
- **`Wish` forgets its crashes,** by a new function `forgetCrashes()`, when an update is taken over and with every `SWITCH` that does not come from `crash` while OLD ran. Without that, a version would inherit the crashes of the other one, and the app would give up before the way back. Two versions that both crash
  still reach the limit, and the VPN ends with a notification.
- **Errors that have nothing to do with the settings** do not count and are handled as in section 5.5: the Keystore is not available, the storage is full, the tun device cannot be created, the library has the wrong version.
- **Before every start and before every `SWITCH`** a version is examined: `check` accepts it, it is what the user has confirmed (section 5.1), and its MTU is large enough. If the version in use is refused at a start during a change, the other one is examined. If that one is accepted, `refused` applies. If both are refused, the
  connection ends with the reason for the version in use. For `cert_expired` the text says that a new invitation is needed, for `cert_not_yet_valid` that the clock has to be checked. If the version after a `SWITCH` would be refused, `otherRefused` applies instead.
- **After a step is stored** that needs a new start, the VPN starts again like after a renewal, without removing the last error and without telling the user if it fails. If this start fails while the previous node goes on, for example because the Keystore cannot be reached, it is repeated with each look until the version that runs
  is the one that is stored.
- **If storing fails** when an update is taken over, nothing changes, `STORAGE` is reported to the library but not stored, and it is tried again with each look. If it fails for another step, the node goes on as it is and the step is repeated with each look.
- **The notification and the screens** show "Connecting" as for every start. Neither an update that is taken over nor a way back leads to a notification.
- `Running` gets the number `settings`, which grows after each network that `:vpn` has stored, so that the screens read the networks again, and `question`, which grows when a question appears, changes or goes.
- Every thread and every event handler catches everything. An exception of the parser can quote its text, and Android would write it to the log of the system.

```kotlin
IControl {
    void updatesChanged(String id);                       // the choice of the user has changed
    String question();                                    // JSON, null if none is open: id, created, present, differences
    void answer(String id, String created, String present, boolean use);
}
```

### 15.6 What the user sees

| Place | Content |
|---|---|
| Result of a check: import, reply and invitation | if `updates` is true and the choice is `AUTOMATIC`: "This network gets new settings from its administrator by itself. You can change this later on its page." Otherwise nothing |
| Page of a network | *New settings from the administrator*: the choice between "Use automatically", "Ask me first" and "Do not fetch". Only if `updates` of the settings in use is true. Below it the lines of the next table |
| Home screen | the card for a question |

| Case | Line, with the date in the form of the device |
|---|---|
| `created` is not null | "Settings from DATE" |
| `report` is `UNREACHED` or `ACTIVATION`, and `created` of the version in use is null or earlier than the time in the report | "New settings from DATE did not work. The previous ones are in use" |
| `changedAt` has `LIGHTHOUSES` | "The lighthouses were changed on DATE" |
| `changedAt` has `CA` | "The authority of this network was changed on DATE" |

- The lines are information. None of them has a notification, a mark or the color of a warning.
- The words "update" and "automatic updates" are not used on the screens, because they would be understood as updates of the app.
- Groups, expiry and everything else on the page of the network are those of the version in use.
- The hint about a certificate that ends soon (section 7) stays. With updates it appears only if none has arrived for a long time.

### 15.7 Limits and remaining risks

- `:vpn` opens updates in the process of the node, not in an isolated one. The library looks at the signature of the CA first, so only somebody with the CA key can reach the parser.
- During a change, the device keeps two sets of keys. The old one goes two minutes after the first contact with a lighthouse.
- **Settings that reach no lighthouse cost at least five minutes awake without the VPN for each try,** and there are up to three tries before they are given up. With a full tunnel the device has no internet in this time. The administrator should give a new template to one device first.
- Somebody who can block a network can delay an update, and by blocking only NEW three times have it given up. The administrator then has to make a new package.
- A crash that comes later than two minutes after the first answer, and settings that reach a lighthouse but no other computer, are not noticed.
- An open question is lost when the VPN ends, and comes back with the next start. While the VPN is off, nothing arrives.
- Two versions that both fail quickly end the VPN after about eight failures. If each of them runs for more than about 100 seconds before it fails, the app goes on starting them, as it does with a single version.
- If the clock of the device is behind, it can refuse a young certificate in both versions. The VPN is off then, also with always-on VPN, until the user switches it on after the clock is right.
- If the storage stays full while NEW reaches nothing, the way back cannot be stored, and the device stays with NEW until there is space.
- A process that ends between a stored step and the new start is counted for the version that did not run yet. Three of them are still needed.
- With good settings the connection is unsteady for up to 7 seconds when the VPN starts again. Whether connections of other apps survive this was not measured.
