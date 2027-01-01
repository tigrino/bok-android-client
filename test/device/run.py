#!/usr/bin/env python3
"""Tests of the installed app of the build type "standin" from outside: as a user of the screens,
and as an observer of the device. They follow doc/DESIGN.md, sections 5, 6, 8, 9 and 13 to 15.

    run.py SERIAL             the usual tests
    run.py SERIAL --all       also the slower and less important ones
    run.py SERIAL --reboot    also always-on VPN after a restart of the device, twice
    run.py SERIAL NAME...     only these tests
    run.py --list             names of the tests

The device must allow "adb root", as an emulator does, and be set to English. THE SCRIPT DELETES
ALL DATA OF THE APP. On anything but an emulator it therefore demands --wipe.

adb is taken from PATH or from $ANDROID_HOME/platform-tools. Every network is entered through the
import page once. After that the script keeps a copy of the encrypted files and puts it back before
each test. Invitations are files in Download, which are opened with Android's file chooser and
deleted at the end. Reading them with the camera is not tested.

The tests of names change the Private DNS of the device and its browsers, and restore them. They need
a network connection of the device, but no server has to answer, except for names_switch. The tests of a change of the network
and some tests of updates switch WLAN and mobile data off and on again. One of them also drops
Android's check of internet access for a moment, with iptables, and one adds an address to the WLAN.
The tests of "Block connections without VPN" switch it on and off. Updates of a network come from the
file files/bok-standin of the app, which plays the lighthouse, see FakeBok.kt.
"""

import argparse
import base64
import collections
import ipaddress
import json
import os
import re
import shlex
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ElementTree

APP = "net.tigr.bok"
VPN = APP + ":vpn"
CHECK = APP + ":check"
DUMP = "/data/local/tmp/bok-test-screen.xml"
APK = "/data/local/tmp/bok-test.apk"
BASE = "no_backup.test"
WATCH = "/data/local/tmp/bok-test-watch"
BOOT_ID = "cat /proc/sys/kernel/random/boot_id"

NAME = "Name on this device"
CONFIG = "Configuration (YAML)"
KEYS = "Network key"

KEY = "bok1:plainkeymark"
CONFIG_MARK = "plainconfigmark"
ALL_TRAFFIC = "All internet traffic of this device goes through this network"
ALL_NAMES = "All name lookups go to"

# Names of hosts, sections 13.2, 13.5 and 13.6
ZONE = "Names that end in .%s lead into this network"
BARE = "A name without a dot, such as printer, is looked for in this network first, as printer.%s"
PUBLIC = "All names in %s, also those of public websites, lead into this network"
DNS_DOMAIN = "Names in %s are looked up by %s"
USE_NAMES = "Use names"
NOT_AGREED = "This network can use names"
NO_SERVERS = "This network cannot look up names. Ask your administrator"
PROVIDER = "dns.google"
WITH_PROVIDER = "do not work, because this device uses the private DNS provider " + PROVIDER
FROM_LIGHTHOUSE = "The names come from the lighthouse when you are connected"
WITHOUT_NAMES = "This network has no names"
COPY_NAME = "Copy name"
COPY_ADDRESS = "Copy address"
BROWSER = "Open in browser"
OUTDATED = "The network has other settings than when it was connected. Switch it off and on again"
NO_BROWSER = "No default browser is set. Copy the name instead"
PROBLEMS = {
    "expired": "The certificate of this device has expired. Ask your administrator",
    "address": "This device has no address in your network. Ask your administrator",
    "replaced": "Another device or a fixed name has taken over the address or the name of this one",
    "characters": "The name contains characters that are not possible here, so only its address works",
    "reserved": "This name has a special meaning, so only the address works",
    "dots": "The ending of this name does not belong to this network, so only the address works",
    "ambiguous": "Several devices have this name, so only the address works. Ask your administrator",
    "future": "This device has no usable name, only the address works",
}
LOCKDOWN = ('Android blocks every connection that does not go through this network, also to the internet, because '
            '"Block connections without VPN" is switched on')
LOCKDOWN_APPS = 'The apps outside the VPN have no connection at all, because "Block connections without VPN" is switched on'
NO_NETWORK = "This device has no network connection"
FINGERPRINT = "ab" * 32

# Groups, section 14.2
OWN_GROUPS = "Groups of this device:"
OWN_NO_GROUPS = "This device is in no groups. Computers that only let in certain groups will not answer it."
GROUPS_HINT = "Other devices can use groups to decide whom they let in. Only your administrator can change them"
GROUPS = "Groups:"
NO_GROUPS = "No groups"
GROUPS_CUT = "Not shown exactly as in the certificate"
SHOW_ALL = "Show all %d groups"

FULL_CHECK = {
    "certificate": {"name": "full-phone", "not_after": "2031-06-15T12:00:00Z"},
    "networks": ["10.20.30.4/24"],
    "unsafe_routes": [{"route": "0.0.0.0/0"}, {"route": "192.0.2.0/24"}],
    "mtu": 1280,
    "dns": {"servers": ["192.0.2.53"]},
    "warnings": ["warning-of-full"],
}


def names_of(zone="bok", servers=("10.20.30.1",), search=None, **hosts):
    """The field "names" of a check. hosts: the first label of a fixed name -> its address."""
    return {"zones": [zone], "servers": list(servers), "search_domains": list(search or [zone]),
            "hosts": [{"names": ["%s.%s" % (name, zone)], "addrs": [address]} for name, address in hosts.items()]}


def check_line(word, routes, dns=(), mtu=1300, names=None, groups=None, cut=False, updates=None):
    """An instruction for the stand-in, with a result like its default but for these values. dns: servers, or the whole field.
    Without groups, the result is that of a library before 1.2.0."""
    result = {
        "certificate": {"name": "stand-in", "not_after": "2030-01-01T00:00:00Z"},
        "networks": ["10.20.30.3/24"],
        "unsafe_routes": [{"route": route} for route in routes],
        "mtu": mtu,
    }
    if dns:
        result["dns"] = dns if isinstance(dns, dict) else {"servers": list(dns)}
    if names:
        result["names"] = names
        result["certificate"]["fingerprint"] = FINGERPRINT
    if groups is not None:
        result["certificate"].update(groups=groups, groups_cut=cut)
    if updates is not None:
        result["updates"] = updates
    return "#%s %s" % (word, json.dumps(result, separators=(",", ":")))


class Net:
    def __init__(self, name, lines, address="10.20.30.3/24", confirm=()):
        self.name = name
        self.lines = ["bok: {}"] + lines
        self.address = address
        self.confirm = confirm


def named(name, *lines, confirm=(), dns=(), address="10.20.30.3/24", groups=None, cut=False, **names):
    """A network with names. names: as for names_of, or names=None for a network without."""
    names = names_of(**names) if "names" not in names else names["names"]
    return Net(name, [check_line("check", [], dns, names=names, groups=groups, cut=cut).replace("10.20.30.3/24", address), *lines], address, confirm)


ALPHA = Net("net-alpha", ["# " + CONFIG_MARK])
FULL = Net("net-full", ["#check " + json.dumps(FULL_CHECK, separators=(",", ":"))],
           "10.20.30.4/24", (ALL_TRAFFIC, ALL_NAMES))
REFUSED = Net("net-refused", ["#start-error start-refused-by-test"])
ENDS = Net("net-ends", ['#status {"state":"running","peers":[]}', "#end-after 6 node-lost-by-test"])
SLOW_SECONDS = 6
SLOW = Net("net-slow", ["#start-delay %d" % SLOW_SECONDS])
# The service gets another result than the import.
OTHER_ROUTES = Net("net-routes", [check_line("recheck", ["198.51.100.0/24"])])
OTHER_DNS = Net("net-dns", [check_line("recheck", [], ["198.51.100.53"])])

# Networks with names. These servers are inside of the VPN, except the last one.
DNS = {"servers": ["10.20.30.9"], "search_domains": ["example.com"]}
LIST = named("net-list", "#hosts-grow lista")
LIST_TWO = named("net-list-two", "#hosts-grow listb", address="10.20.30.4/24")
NAMES_DNS = named("net-names-dns", dns=DNS, confirm=(ALL_NAMES,), servers=["10.20.30.5"], search=["bok", "example.com"])
NO_NAMES_DNS = named("net-no-names", dns=DNS, confirm=(ALL_NAMES,), names=None)
WITHOUT_SERVERS = named("net-no-servers", servers=[])
WITHOUT_SERVERS_DNS = named("net-no-servers-dns", dns={"servers": ["203.0.113.53"], "search_domains": ["example.com"]},
                            confirm=(ALL_NAMES,), servers=[])
FIXED = named("net-fixed", printer="192.0.2.10")
PUBLIC_ZONE = named("net-public", confirm=(PUBLIC % "example.org",), zone="example.org")
INTERNAL = named("net-internal", zone="internal")
# The node asks for a name outside of the network after each call of rebind.
FOREIGN = named("net-foreign", "#query-rebind example.com")
# The service refuses the network from the moment when the test says so.
TOLD = named("net-told", check_line("recheck-told", ["198.51.100.0/24"], names=names_of()))


def device_of(name, address, certificate=None, problem=None, groups=None, cut=False):
    """An entry of a list of names. name is complete, or None. Without groups, it is that of a library before 1.2.0."""
    known = {} if groups is None else {"groups": groups, "groups_cut": cut}
    return {"names": [name] if name else [], "certificate": certificate or name, "addrs": [address], "problem": problem, **known}


def hosts_line(*hosts):
    return "#hosts " + json.dumps(hosts, separators=(",", ":"))


def status_line(*peers):
    """A node with these connections: (name, address, how), how is "direct", "relay" or "pending"."""
    return "#status " + json.dumps({"state": "running", "peers": [
        {"name": name, "vpn_addrs": [address], "remote": "203.0.113.20:23817" if how == "direct" else None,
         "relays": ["10.20.30.1"] if how == "relay" else [], "pending": how == "pending", "lighthouse": name == "lighthouse"}
        for name, address, how in peers]}, separators=(",", ":"))


# Every kind of device in one list.
SHOWN = named(
    "net-shown",
    hosts_line(device_of("nas.bok", "10.20.30.5", "nas"), device_of("tv.bok", "10.20.30.6", "tv"),
               device_of("off.bok", "10.20.30.7", "off"), device_of("phone.bok", "10.20.30.3", "stand-in"),
               *(device_of(None, "10.20.30.%d" % (30 + number), "bad-" + problem, problem) for number, problem in enumerate(PROBLEMS))),
    status_line(("lighthouse", "10.20.30.1", "direct"), ("nas", "10.20.30.5", "direct"), ("tv", "10.20.30.6", "relay"),
                ("visitor", "10.20.30.77", "direct"), ("camera", "10.20.30.8", "direct")),
    camera="10.20.30.8")

# Groups. The service gets others than the page, which must not matter.
IN_GROUPS = Net("net-in-groups", [check_line("check", ["192.0.2.0/24"], groups=["phones, tablets", "office"], cut=True),
                                  check_line("recheck", ["192.0.2.0/24"], groups=["changed"])])
# Its check takes long, the list of names does not.
IN_NONE = named("net-in-none", "#check-delay 6", groups=[], printer="192.0.2.10")
MANY_GROUPS = ["many-%d-%s" % (number, "x" * 30) for number in range(12)]
HEBREW = "\u05d0\u05d1\u05d2"  # Written from right to left.
# A name -> its groups in the choice for the device, None if nothing is said, and whether they are cut.
DEVICE_GROUPS = {
    "some.bok": (["servers, backup", "office"], False),
    "many.bok": (MANY_GROUPS, False),
    "none.bok": ([], False),
    "odd.bok": (["(empty)", "(empty)", HEBREW], True),
    "gone.bok": ([], True),
    "phone.bok": (["present"], False),
    "old.bok": (None, False),
    "camera.bok": (None, False),
    "visitor": (None, False),
}
GROUPS_LIST = named(
    "net-groups-list",
    hosts_line(device_of("some.bok", "10.20.30.11", groups=["servers, backup", "office"]),
               device_of("many.bok", "10.20.30.12", groups=MANY_GROUPS),
               device_of("none.bok", "10.20.30.13", groups=[]),
               device_of("odd.bok", "10.20.30.14", groups=["", "  ", HEBREW], cut=True),
               device_of("gone.bok", "10.20.30.15", groups=[], cut=True),
               # This device, with its previous certificate.
               device_of("phone.bok", "10.20.30.3", "stand-in", groups=["previous"], cut=True),
               device_of("old.bok", "10.20.30.16")),
    status_line(("lighthouse", "10.20.30.1", "direct"), ("visitor", "10.20.30.77", "direct")),
    groups=["present"], camera="10.20.30.18")

# Joining a network

JOIN = "Join a network"
RENEW = "Renew with a request"
DEVICE_NAME = "Name for this device"
CREATE = "Create request"
ASK = "Create a request"
IMPORT = "Import configuration files"
DEVICE_CODE = "Code of your device"
NETWORK_CODE = "Code of the network"
OPEN_REPLY = "Open reply"
DISCARD = "Discard"
REPLY = "Reply"
NETWORK_NAME = "Name of the network on this device"
OPEN_JOIN = "Open request to join a network"
OPEN_RENEWAL = "Open request to renew"
NO_FIT = "does not fit"
READY = "is ready"
RENEWED = "new certificate and settings are stored"

# What the stand-in returns, if a reply does not replace it.
CODE = "7W2T-K3N7-R1QP-EB95"
WRONG_CODE = "7W2T-K3N7-R1QP-EB96"
CA = "stand-in ca"
JOINED = Net("stand-in-net", [])

SENT_NAME = "name-in-reply"
NEW_ADDRESS = "10.20.30.5/24"
NEW_ADDRESS_LINE = check_line("check", []).replace(JOINED.address, NEW_ADDRESS)


def reply(*lines, **fields):
    """A reply for the stand-in. lines: added to the configuration, fields: replace those of the result."""
    if lines:
        fields["config"] = "\n".join(["bok: {}", *lines, ""])
    return "bokrep1:" + base64.b64encode(json.dumps(fields, separators=(",", ":")).encode()).decode()


# Joining with an invitation. The camera cannot be tested from outside, so all invitations are files.

SCAN = "Scan an invitation"
FILE = "Open a file instead"
SCAN_AGAIN = "Scan again"
PROTECTED = "This invitation is protected"
KNOWN = "You already have this network"
ADD = "Add as another network"
REPLACE = "Replace the present settings anyway"
SAME_NAME = "This is another one"
INCOMPARABLE = "could not be compared with this invitation"
UPDATE_JOINED = "Update " + JOINED.name
DOWNLOADS = "/sdcard/Download"

PASSWORD = "9XK4-TT7M-2HPV-C0D1"
WRONG_PASSWORD = "9XK4-TT7M-2HPV-C0D2"
FOREIGN_CA = "ca of the invitation"
INVITED = Net("net-invited", [], "10.20.30.8/24")


def device_line(name, address, routes=()):
    """An instruction for the stand-in: the certificate has this name and address."""
    return check_line("check", routes).replace('"name":"stand-in"', '"name":"%s"' % name).replace(JOINED.address, address)


def invitation(*lines, password=PASSWORD, ca=FOREIGN_CA, **fields):
    """An invitation for the stand-in, like reply. ca signs it, and password=None makes an open one."""
    pki = {"ca": ca, "cert": "stand-in cert", "key": "stand-in key"}
    fields = {"signed_by": ca, "pki": pki, **fields}
    if password:
        fields["password"] = password
    return reply(*lines, **fields).replace("bokrep1:", "bokinv1:")


# In the middle of the year, so that the time zone of the device does not matter.
INVITED_LINE = device_line("invited-phone", INVITED.address, ["192.0.2.0/24"]).replace("2030-01-01", "2030-06-15")


# Updates of a network, section 15. "Update" is no word of the screens, and neither is it one of the names of these networks.

QUESTION = "New settings are waiting for your decision"
QUESTION_TIME = "New settings from your administrator, made on"
QUESTION_SAME = "Routes, name servers and the ending of the names stay the same"
NOT_ALL_TRAFFIC = "Not all internet traffic of this device goes through this network any more"
UNTIL_NOW = "Until now:"
NEW = "New:"
USE = "Use"
DECLINE = "Decline"
CHOICE = "New settings from the administrator"
AUTOMATIC = "Use automatically"
ASK_FIRST = "Ask me first"
NO_FETCH = "Do not fetch"
FETCHES = "This network gets new settings from its administrator by itself"
SETTINGS_FROM = "Settings from"
DID_NOT_WORK = "did not work. The previous ones are in use"
LIGHTHOUSES_CHANGED = "The lighthouses were changed on"
AUTHORITY_CHANGED = "The authority of this network was changed on"
MEANWHILE = "The network has got new settings from its administrator meanwhile"
CRASHED_REPEATEDLY = "It has crashed repeatedly"

FETCHING = Net("net-fetching", [])
FETCHING_CA = "ca of the fetching network"  # Of its own, so that the invitation never fits to another network.
STANDIN_FILE = "files/bok-standin"
TAG = "BokStandin"
OTHER_ROUTE = "198.51.100.0/24"


def made(year):
    """The time of settings. In the middle of a year that is nowhere else on the screens, also not in the time of the device."""
    return "%d-06-15T12:00:00Z" % year


OLD, NEWER, NEWEST = made(2041), made(2042), made(2043)


def settings(mark, *lines, reached=True, routes=("192.0.2.0/24",), names=None, **result):
    """Lines of a configuration that fetches updates. mark: its name in the log of the stand-in, reached: a lighthouse answers at once."""
    line = check_line("check", routes, names=names or names_of(), updates=True, **result)
    return [line, "#mark " + mark, *(["#reached 0"] if reached else []), *lines]


def pki_of(ca=FETCHING_CA, key="stand-in key"):
    return {"ca": ca, "cert": "stand-in cert", "key": key}


def update(created, lines, changed=(), **fields):
    """An instruction for the stand-in: the lighthouse has these settings. A node that runs gets them as soon as it reaches it."""
    return "#update 0 " + json.dumps({"created": created, "changed": list(changed), "config": "\n".join(["bok: {}", *lines, ""]),
                                      "keys": "bok1:standin\n", "pki": pki_of(), **fields}, separators=(",", ":"))


# A call of updateBegin: the time of the settings that run, the time that needs no attention, the choice, and the report. None for null.
Begin = collections.namedtuple("Begin", "used seen ask problem about")


def bare(code):
    """A code without separators, and with the confusions that section 9.1 allows undone."""
    return re.sub(r"[\s-]", "", code).upper().translate(str.maketrans("OIL", "011"))


def device_code(screen):
    """The code of the device on the page of a request, or None."""
    for node in screen.nodes:
        for text in (node.text, node.description):
            found = re.search(r"\b[0-9A-HJKMNP-TV-Z](?:[\s,-]*[0-9A-HJKMNP-TV-Z]){15}\b", text)
            if found and "EditText" not in node.kind:
                return re.sub(r"[\s,-]", "", found.group())
    return None


class Fail(Exception):
    pass


class Skip(Exception):
    pass


def check(condition, text):
    if not condition:
        raise Fail(text)


def wait_until(probe, seconds, what, pause=0.3):
    """Calls probe until its result is true, and returns the result."""
    end = time.monotonic() + seconds
    while True:
        result = probe()
        if result:
            return result
        if time.monotonic() >= end:
            raise Fail("not within %g s: %s" % (seconds, what))
        time.sleep(pause)


def stays(probe, seconds, what, pause=0.5):
    """Fails if the probe is false at any time in these seconds."""
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        check(probe(), what)
        time.sleep(pause)


# Access to the device


class Device:
    def __init__(self, serial):
        home = os.environ.get("ANDROID_HOME", "")
        self.adb = shutil.which("adb") or os.path.join(home, "platform-tools", "adb")
        if not os.path.exists(self.adb):
            sys.exit("adb was found neither in PATH nor in $ANDROID_HOME/platform-tools")
        self.serial = serial

    def run(self, *args, timeout=30):
        """Output of an adb command as bytes. A command that takes too long is a failure."""
        try:
            done = subprocess.run([self.adb, "-s", self.serial, *args], stdin=subprocess.DEVNULL,
                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
        except subprocess.TimeoutExpired:
            raise Fail("adb %s did not end within %g s" % (args[0], timeout)) from None
        return done.stdout

    def shell(self, command, timeout=30):
        return self.run("shell", command, timeout=timeout).decode("utf-8", "replace").strip()

    def as_app(self, command):
        """Runs a command as the app, in its data directory, so that files keep owner and label."""
        return self.shell("run-as %s sh -c %s" % (APP, shlex.quote(command)))

    def become_root(self):
        self.run("root")
        self.run("wait-for-device", timeout=60)
        wait_until(lambda: self.shell("id -u") == "0", 20, "adb runs as root")

    def is_emulator(self):
        return "1" in (self.shell("getprop ro.kernel.qemu"), self.shell("getprop ro.boot.qemu"))

    def pid(self, process):
        found = self.shell("pidof " + process).split()
        return found[0] if found else None

    def sdk(self):
        return int(self.shell("getprop ro.build.version.sdk"))

    def uptime(self):
        """Seconds since the start of the device with the time asleep, like the times in the log of the stand-in."""
        return float(self.shell("cat /proc/uptime").split()[0])

    def uid(self):
        found = re.search(r"^package:%s uid:(\d+)" % re.escape(APP),
                          self.shell("pm list packages -U " + APP), re.M)
        check(found, "the app is not installed")
        return int(found.group(1))

    # Network

    def tuns(self):
        """Addresses of each tun device."""
        result = {}
        for line in self.shell("ip -o addr show").splitlines():
            found = re.match(r"\d+:\s+(tun\d+)\S*\s+inet6?\s+(\S+)", line)
            if found:
                result.setdefault(found.group(1), []).append(found.group(2))
        return result

    def tun(self, address):
        """Name of the tun device with this address, or None."""
        for name, addresses in self.tuns().items():
            if address in addresses:
                return name
        return None

    def watch_tun(self, seconds):
        """Counts the tun devices with an address again and again in the background."""
        command = ("end=$(($(date +%%s) + %d)); while [ $(date +%%s) -lt $end ]; do "
                   "ip -o addr show | grep -c ' tun'; done" % seconds)
        return subprocess.Popen([self.adb, "-s", self.serial, "shell", command], stdin=subprocess.DEVNULL,
                                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)

    def mtu(self, tun):
        found = re.search(r"\bmtu (\d+)", self.shell("ip -o link show dev " + tun))
        return int(found.group(1)) if found else None

    def table(self, tun):
        """Names under which the routing table of the tun device may be shown."""
        index = self.shell("cat /sys/class/net/%s/ifindex" % tun)
        return (tun, str(1000 + int(index))) if index.isdigit() else (tun,)

    def routes(self, tun, family):
        """Lines of the routing table of the tun device."""
        for table in self.table(tun):
            text = self.shell("ip -%d route show table %s 2>/dev/null" % (family, table))
            if text:
                return [line.strip() for line in text.splitlines()]
        return []

    def targets(self, tun, family):
        """Destinations that are routed into the tun device."""
        lines = self.routes(tun, family)
        return {line.split()[0] for line in lines if re.search(r"\bdev %s\b" % tun, line)
                and not line.startswith("unreachable")}

    def uid_ranges(self, tun, family):
        """User ids whose traffic uses the routing table of the tun device."""
        ranges = []
        tables = self.table(tun)
        for line in self.shell("ip -%d rule show" % family).splitlines():
            found = re.search(r"uidrange (\d+)-(\d+).*\blookup (\S+)", line)
            if found and " oif " not in line and found.group(3) in tables:
                ranges.append((int(found.group(1)), int(found.group(2))))
        return ranges

    # Names

    def index(self, address):
        """The number of the tun device with this address. A new device has another one, also under the same name."""
        tun = self.tun(address)
        return self.shell("cat /sys/class/net/%s/ifindex" % tun) if tun else None

    def watch_tuns(self, seconds):
        """Collects the numbers of all tun devices in the background. counted() returns them."""
        command = ("end=$(($(date +%%s) + %d)); while [ $(date +%%s) -lt $end ]; do "
                   "cat /sys/class/net/tun[0-9]*/ifindex 2>/dev/null; sleep 0.05; done" % seconds)
        return subprocess.Popen([self.adb, "-s", self.serial, "shell", command], stdin=subprocess.DEVNULL,
                                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)

    def agents(self):
        """The present networks of Android, one line each. Other lines can be entries of a log."""
        return [line for line in self.shell("dumpsys connectivity").splitlines() if "NetworkAgentInfo" in line]

    def dns(self, address):
        """DNS servers and search domains that Android knows for the tun device with this address."""
        tun = self.tun(address)
        check(tun, "there is no tun device with " + address)
        for line in self.agents():
            found = re.search(r"InterfaceName: %s\b.*?DnsAddresses: \[([^\]]*)\]" % tun, line)
            if found:
                domains = re.search(r"\bDomains: (.*?)(?= \w+: |\s*[\]}]|$)", line[found.end():])
                domains = domains.group(1).replace(",", " ").split() if domains else []
                servers = [text.lstrip("/") for text in re.split(r"[\s,]+", found.group(1)) if text]
                return servers, [] if domains == ["null"] else domains
        raise Fail("dumpsys connectivity does not describe " + tun)

    def private_dns(self, provider, *more):
        """Sets a fixed provider, or removes it with None. more: further commands directly after it."""
        if provider:
            commands = ["settings put global private_dns_specifier " + provider, "settings put global private_dns_mode hostname"]
        else:
            commands = ["settings put global private_dns_mode opportunistic"]
        self.shell("; ".join([*commands, *more]))

    # Browser

    HTTP = "-a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d http://example.com/"

    def default_browser(self):
        """The package of the default browser, or None. Android names itself if it would ask."""
        found = re.search(r"^\s*([\w.]+)/\S+$", self.shell("cmd package resolve-activity --brief " + self.HTTP), re.M)
        return found.group(1) if found and found.group(1) != "android" else None

    def browsers(self):
        found = re.findall(r"^\s*([\w.]+)/\S+$", self.shell("cmd package query-activities --brief " + self.HTTP), re.M)
        return sorted(set(found) - {"android"})

    def opened(self, begin):
        """What was opened since then: the starts in the log as (user id of the caller, component, address), and the present activities
        as (component, address). In the log, newer versions of Android write only "http://NAME/..." instead of the whole address."""
        def read(text):
            address = re.search(r"\bdat=(\S+)", text)
            component = re.search(r"\bcmp=(\S+)", text)
            if address and "act=android.intent.action.VIEW" in text:
                return component.group(1) if component else "", address.group(1)
            return None

        log = self.shell("logcat -d -b main,system -T '%s'" % begin, timeout=60)
        starts = [(int(uid), read(text)) for text, uid in re.findall(r"START u\d+ \{(.*)\}.*? from uid (\d+)", log)]
        present = [read(text) for text in re.findall(r"Intent \{([^}]*)\}", self.shell("dumpsys activity activities"))]
        return [(uid, *found) for uid, found in starts if found], [found for found in present if found]

    # Networks of the device itself

    def default_network(self):
        """The number of the network that Android uses now, or None. The VPN of the app does not count."""
        found = re.search(r"^\s*Active default network: (\d+)", self.shell("dumpsys connectivity"), re.M)
        return found.group(1) if found else None

    def default_interface(self):
        """The name of the device of the network that Android uses now, or None."""
        sample = read_sample(self.shell("dumpsys connectivity"))
        return sample.networks[sample.default][0] if sample and sample.default else None

    def change_network(self):
        """Switches the radios off and on again. For Android, the same WLAN is another network after that."""
        radios = [radio for radio, setting in (("wifi", "wifi_on"), ("data", "mobile_data"))
                  if self.shell("settings get global " + setting) not in ("0", "null")]
        before = self.default_network()
        if not radios or not before:
            raise Skip("the device has no network that can be switched off")
        try:
            self.shell("; ".join("svc %s disable" % radio for radio in radios))
            wait_until(lambda: self.default_network() is None, 20, "the device has no network")
        finally:
            self.shell("; ".join("svc %s enable" % radio for radio in radios))
            wait_until(lambda: self.default_network() not in (None, before), 60, "the device has another network")

    def clock(self):
        return int(self.shell("date +%s"))

    # Notifications

    def notifications(self):
        """Notifications of the app as (ongoing, text of the dump)."""
        text = self.shell("dumpsys notification --noredact")
        start = text.find("Notification List:")
        if start < 0:
            return []
        lines = []
        for line in text[start:].splitlines()[1:]:
            if line.strip() and len(line) - len(line.lstrip()) <= 2:
                break
            lines.append(line)
        result = []
        for record in re.split(r"(?=NotificationRecord\()", "\n".join(lines)):
            if not re.match(r"NotificationRecord\(.*?pkg=%s\s" % re.escape(APP), record):
                continue
            flags = re.search(r"\bflags=(\S+)", record)
            flags = flags.group(1).rstrip("),") if flags else ""
            if flags.startswith("0x"):
                ongoing = bool(int(flags, 16) & 2)
            else:
                ongoing = "ONGOING" in flags
            result.append((ongoing, record))
        return result

    # Screen

    def screen(self):
        """What is on the screen now. uiautomator waits until the screen is idle, and may fail."""
        for _ in range(4):
            text = self.shell("rm -f %s; uiautomator dump %s >/dev/null 2>&1; cat %s"
                              % (DUMP, DUMP, DUMP), timeout=20)
            start, end = text.find("<?xml"), text.rfind("</hierarchy>")
            if start >= 0 and end >= 0:
                try:
                    root = ElementTree.fromstring(text[start:end + len("</hierarchy>")].encode())
                except ElementTree.ParseError:
                    continue
                return Screen(root)
            time.sleep(0.3)
        raise Fail("uiautomator cannot read the screen")

    def wait_screen(self, probe, seconds, what):
        last = []

        def look():
            screen = self.screen()
            last[:] = [screen]
            return screen if probe(screen) else None

        try:
            return wait_until(look, seconds, what, 0.1)
        except Fail as error:
            shown = " | ".join(last[0].texts()) if last else ""
            raise Fail("%s. On the screen: %s" % (error, shown[:600])) from None

    def tap(self, node):
        self.shell("input tap %d %d" % node.center())

    def scroll(self, screen, down):
        width, height = screen.size()
        start, end = (70, 35) if down else (35, 70)
        self.shell("input swipe %d %d %d %d 400" % (width // 2, height * start // 100,
                                                    width // 2, height * end // 100))

    def picture_is_blank(self):
        """True if a screenshot shows nothing, or if Android refuses to make one."""
        data = self.run("exec-out", "screencap 2>/dev/null")
        if len(data) < 12:
            return True
        width, height = struct.unpack("<II", data[:8])
        header = len(data) - width * height * 4
        if header not in (12, 16):
            return True
        row = width * 4
        # Without the bars of the system.
        part = data[header + row * (height * 5 // 100):header + row * (height * 93 // 100)]
        return part == part[:4] * (len(part) // 4)


class Node:
    def __init__(self, element, parent):
        get = element.get
        self.parent = parent
        self.text = get("text") or ""
        self.description = get("content-desc") or ""
        self.kind = get("class") or ""
        self.package = get("package") or ""
        self.checkable = get("checkable") == "true"
        self.checked = get("checked") == "true"
        self.clickable = get("clickable") == "true"
        self.enabled = get("enabled") == "true"
        numbers = [int(n) for n in re.findall(r"-?\d+", get("bounds") or "")]
        self.left, self.top, self.right, self.bottom = numbers if len(numbers) == 4 else (0, 0, 0, 0)

    def center(self):
        return (self.left + self.right) // 2, (self.top + self.bottom) // 2

    def chain(self):
        """This node and those that contain it."""
        node = self
        while node:
            yield node
            node = node.parent

    def shows(self, text):
        return text in (self.text, self.description)

    def names(self, name):
        """True if a text begins with this name of a device. Something else than a longer name may follow."""
        return any(re.match(r"%s(?![\w.-])" % re.escape(name), t) for t in (self.text, self.description))


class Screen:
    def __init__(self, root):
        self.nodes = []

        def add(element, parent):
            node = parent
            if element.tag == "node":
                node = Node(element, parent)
                self.nodes.append(node)
            for child in element:
                add(child, node)

        add(root, None)

    def size(self):
        return max(n.right for n in self.nodes), max(n.bottom for n in self.nodes)

    def texts(self):
        return [t for n in self.nodes for t in (n.text, n.description) if t]

    def has(self, text):
        return any(text in t for t in self.texts())

    def says(self, text):
        """Like has, but not in an input field, because a configuration contains most of the texts itself."""
        return any(text in t for n in self.nodes if not any("EditText" in c.kind for c in n.chain()) for t in (n.text, n.description))

    def word(self, word):
        return any(re.search(r"\b%s\b" % word, t) for t in self.texts())

    def label(self, text):
        """The node with exactly this text, or else the first one that contains it."""
        exact = [n for n in self.nodes if n.shows(text)]
        part = [n for n in self.nodes if text in n.text or text in n.description]
        found = exact or part
        if not found:
            raise Fail("not on the screen: %s. Texts: %s" % (text, " | ".join(self.texts())[:600]))
        return found[0]

    def row(self, text, whole=False):
        """All texts of the entry of a device, which can be tapped, in small letters, or None. whole: only if something of the app
        follows below it. Otherwise the edge of the screen may hide a part, which is then missing in the texts, too."""
        for node in self.nodes:
            if node.names(text):
                outer = next((n for n in node.chain() if n.clickable), None)
                if outer and (not whole or any(n.package == APP and n.bottom > n.top >= outer.bottom for n in self.nodes)):
                    return " ".join(t for n in self.nodes if outer in n.chain() for t in (n.text, n.description) if t).lower()
        return None

    def button(self, text):
        """The last node with this text that can be tapped, or None. Titles cannot be tapped."""
        found = [n for n in self.nodes if n.shows(text) and any(c.clickable for c in n.chain())]
        return found[-1] if found else None

    def usable(self, text):
        button = self.button(text)
        return bool(button) and all(n.enabled for n in button.chain())

    def field(self, label):
        """The input field with this label."""
        node = self.label(label)
        for outer in node.chain():
            if "EditText" in outer.kind:
                return outer
        fields = [n for n in self.nodes if "EditText" in n.kind]
        check(fields, "there is no input field on the screen")
        middle = node.center()[1]
        return min(fields, key=lambda f: max(f.top - middle, middle - f.bottom, 0))

    def toggle(self, text):
        """The switch or check box that belongs to a text."""
        node = self.label(text)
        for outer in node.chain():
            if outer.checkable:
                return outer
        found = [n for n in self.nodes if n.checkable]
        check(found, "there is nothing to switch on the screen")
        middle = node.center()[1]
        return min(found, key=lambda n: abs(n.center()[1] - middle))


# The app


class App:
    def __init__(self, device):
        self.device = device
        self.stored = {}       # name of an imported network -> its file
        self.broken = {}       # name of a network whose import failed -> reason
        self.keyboards = None  # input methods that were switched off
        self.sent = 0          # files for the file chooser
        self.logs = 0          # marks in the log of Android

    def files(self):
        return set(self.device.as_app("find no_backup -type f 2>/dev/null").splitlines())

    def wish(self):
        return any(os.path.basename(f) == "wish" for f in self.files())

    def stop(self):
        self.device.shell("am force-stop " + APP)
        wait_until(lambda: not self.device.tuns(), 10, "the VPN has ended with the app")

    def reset(self, *nets):
        """Stops the app and gives it the networks that the script has imported: those of nets, or else all.
        One always stays, because the app may create a new key if no network is stored, and the copy needs the old one."""
        self.stop()
        copy = "; cp -R %s no_backup" % BASE if self.stored else ""
        self.device.as_app("rm -rf no_backup %s" % STANDIN_FILE + copy)
        if nets and self.stored:
            wanted = {net.name for net in nets if net} & set(self.stored) or {next(iter(self.stored))}
            others = [shlex.quote(file) for name, file in self.stored.items() if name not in wanted]
            if others:
                self.device.as_app("rm -f " + " ".join(others))

    def keep(self):
        """Adds the present files to the copy. It also has the networks that the present test does not see."""
        self.device.as_app("mkdir -p %s; for f in no_backup/*; do cp -R \"$f\" %s/; done" % (BASE, BASE))

    def open(self):
        """Like a tap on the icon of the app. A start without action and category is another one for
        Android: it is that of the notification, and could hide a second instance."""
        self.device.shell("am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER "
                          "-f 0x10200000 -n %s/.ui.MainActivity" % APP)
        return self.home()

    def home(self):
        return self.device.wait_screen(on_home, 15, "the home screen is shown")

    def with_networks(self, *nets):
        """Home screen of an app that is not connected and has these networks, and at most one other. With all networks of
        earlier tests, the home screen would be too long."""
        for net in nets:
            if net.name in self.broken:
                raise Fail("%s could not be imported: %s" % (net.name, self.broken[net.name]))
        missing = [n for n in nets if n.name not in self.stored]
        self.reset(*(nets or (None,)))
        screen = self.open()
        for net in missing:
            try:
                self.open_import(screen)
                self.fill({NAME: [net.name], CONFIG: net.lines, KEYS: [KEY]})
                self.confirm_and_save(net, self.check_accepted(net))
                screen = self.home()
            except Fail as error:
                self.broken[net.name] = str(error)
                raise
        return screen

    # Import page

    def open_import(self, screen):
        self.choose(screen, IMPORT)
        return self.device.wait_screen(lambda s: s.has(CONFIG), 10, "the import page is shown")

    def fill(self, values):
        """Replaces the content of fields. values: label -> lines. Returns the screen."""
        for _ in range(2):
            screen = self.device.screen()
            fields = {label: screen.field(label) for label in values}
            # From the bottom to the top, because a field can grow with its content.
            for label in sorted(values, key=lambda name: -fields[name].top):
                self.enter(fields[label], values[label])
            screen = self.device.screen()
            wrong = [label for label in values
                     if label != KEYS and plain(screen.field(label).text) != plain("".join(values[label]))]
            if not wrong:
                return screen
        raise Fail("the test could not enter its text into: " + ", ".join(wrong))

    def enter(self, field, lines):
        self.device.tap(field)
        self.hide_keyboard()
        commands = []
        if field.text:
            count = len(field.text) + 2
            commands.append("input keyevent" + " 67" * count)   # delete before the cursor
            commands.append("input keyevent" + " 112" * count)  # delete after the cursor
        for number, line in enumerate(lines):
            if number:
                commands.append("input keyevent 66")
            for start in range(0, len(line), 80):
                part = line[start:start + 80].replace(" ", "%s")
                commands.append("input text " + shlex.quote(part))
        self.device.shell("; ".join(commands), timeout=60)

    def hide_keyboard(self):
        """Switches the input methods off if a keyboard appears in spite of the setting. Only on an
        emulator: a script that ends too early would leave a real device without a keyboard."""
        if self.keyboards is not None:
            return
        if "1" not in (self.device.shell("getprop ro.kernel.qemu"), self.device.shell("getprop ro.boot.qemu")):
            time.sleep(0.5)
            if "mInputShown=true" in self.device.shell("dumpsys input_method"):
                self.device.shell("input keyevent 111")  # Escape closes only the visible keyboard.
            return
        time.sleep(0.5)
        self.keyboards = ([], "null")
        if "mInputShown=true" in self.device.shell("dumpsys input_method"):
            default = self.device.shell("settings get secure default_input_method")
            enabled = self.device.shell("ime list -s").split()
            self.keyboards = (enabled, default)
            for method in enabled:
                self.device.shell("ime disable " + shlex.quote(method))

    def show_keyboard(self):
        if self.keyboards:
            enabled, default = self.keyboards
            for method in enabled:
                self.device.shell("ime enable " + shlex.quote(method))
            if enabled and default != "null":
                self.device.shell("ime set " + shlex.quote(default))

    def tap_check(self):
        screen = self.device.screen()
        check(screen.usable("Check"), "the button Check cannot be used")
        self.device.tap(screen.button("Check"))
        return set(screen.texts())

    def check_refused(self):
        """Taps Check and expects a message and no way to save. Returns the new texts."""
        before = self.tap_check()
        screen = self.device.wait_screen(
            lambda s: set(s.texts()) - before and s.usable("Check"), 10, "a message about the refusal is shown")
        check(not screen.usable("Save"), "a refused configuration can be saved")
        return set(screen.texts()) - before

    def check_accepted(self, net):
        """Taps Check and expects the result."""
        self.tap_check()
        if net.confirm:
            return self.device.wait_screen(
                lambda s: all(s.has(t) for t in net.confirm), 10, "the statements to confirm are shown")
        return self.device.wait_screen(lambda s: s.usable("Save"), 10, "the network can be saved")

    def confirm_and_save(self, net, screen):
        for text in net.confirm:
            self.device.tap(screen.toggle(text))
        if net.confirm:
            screen = self.device.wait_screen(lambda s: s.usable("Save"), 5, "Save after all confirmations")
        before = self.files()
        self.device.tap(screen.button("Save"))
        self.device.wait_screen(lambda s: s.has(net.name) and s.button(JOIN)
                                and not s.has(CONFIG), 10, "the new network is on the home screen")
        new = [f for f in self.files() - before if file_id(f) and not in_names(f)]
        check(len(new) == 1, "the import created %d network files" % len(new))
        self.stored[net.name] = new[0]
        self.keep()

    # Pages for joining

    def seek(self, probe, what, seconds=25):
        """Like wait_screen, but it also scrolls after a moment, because these pages can be long."""
        begin = time.monotonic()
        last, down = None, True

        def look(screen):
            nonlocal last, down
            if probe(screen):
                return True
            if time.monotonic() - begin > 2:
                texts = screen.texts()
                if texts == last:  # The end of the page.
                    down = not down
                last = texts
                self.device.scroll(screen, down)
            return False

        return self.device.wait_screen(look, seconds, what)

    def see(self, *texts):
        """Waits until each of these texts was on the screen. Returns the last screen."""
        missing = set(texts)

        def look(screen):
            missing.difference_update([t for t in missing if screen.has(t)])
            return not missing

        return self.seek(look, "the page shows: " + " / ".join(texts))

    def press(self, text):
        """Taps a button as soon as it can be used. Returns the screen before the tap."""
        screen = self.seek(lambda s: s.usable(text), "the button %s can be used" % text)
        self.device.tap(screen.button(text))
        return screen

    def ids(self):
        """Files of networks and requests."""
        return {f for f in self.files() if file_id(f) and not in_names(f)}

    def lists(self, net=None):
        """Files with lists of names, section 13.4: all, or those of a network."""
        wanted = file_id(self.stored[net.name]) if net else ""
        return {f for f in self.files() if in_names(f) and wanted in os.path.basename(f)}

    def digest(self, file):
        return self.device.as_app("md5sum " + shlex.quote(file))

    def choose(self, screen, way):
        """From the home screen to one of the ways to join."""
        self.device.tap(screen.button(JOIN))
        self.device.tap(self.device.wait_screen(lambda s: s.button(way), 10, "the ways to join are shown").button(way))

    def open_join(self, screen):
        self.choose(screen, ASK)
        return self.device.wait_screen(lambda s: s.has(DEVICE_NAME), 10, "the page asks for a name for the device")

    def create_request(self, name=None):
        """Creates a request on the page that asks for the name. Returns the page of the request."""
        if name:
            self.fill({DEVICE_NAME: [name]})
        self.press(CREATE)
        return self.request_page()

    def request_page(self):
        return self.seek(lambda s: device_code(s) and not s.has(REPLY),
                         "the page of the request with the code of the device")

    def renew(self, net):
        """Creates a request from the home screen to renew a network. Returns the page of the request."""
        self.open_page(net)
        self.press(RENEW)
        self.device.wait_screen(lambda s: s.has(DEVICE_NAME) and s.field(DEVICE_NAME).text == "stand-in", 25,
                                "the name in the certificate is suggested")
        return self.create_request()

    def type_code(self, code):
        """Types the code of the network like a person: each character is an input of its own."""
        for _ in range(2):
            screen = self.seek(lambda s: s.has(NETWORK_CODE), "the field for the code of the network")
            field = screen.field(NETWORK_CODE)
            self.device.tap(field)
            self.hide_keyboard()
            commands = []
            if field.text:
                count = len(field.text) + 2
                commands.append("input keyevent" + " 67" * count)
                commands.append("input keyevent" + " 112" * count)
            commands += ["input text " + shlex.quote(character) for character in code]
            if commands:
                self.device.shell("; ".join(commands), timeout=90)
            screen = self.device.screen()
            if screen.has(NETWORK_CODE) and bare(screen.field(NETWORK_CODE).text) == bare(code):
                return screen
        raise Fail("the code of the network cannot be typed")

    def compare(self, code):
        """Types the code of the network on the page of an opened reply."""
        screen = self.type_code(code)
        if screen.button("Compare"):
            self.press("Compare")

    def open_reply_page(self):
        screen = self.seek(lambda s: s.has(REPLY) or s.usable(OPEN_REPLY), "a way to open a reply")
        if not screen.has(REPLY):
            self.device.tap(screen.button(OPEN_REPLY))
            screen = self.seek(lambda s: s.has(REPLY), "the field for the reply")
        return screen

    def open_reply(self, text):
        """Enters a reply and opens it, from the page of the request or of the reply. Returns the
        screen before the reply is opened."""
        self.open_reply_page()
        self.fill({REPLY: [text]})
        return self.press(OPEN_REPLY)

    def can_be_saved(self):
        return self.seek(lambda s: s.usable("Save"), "the content of the reply can be saved")

    def store(self):
        """Saves the content of a reply, and waits until the page says that it was stored."""
        self.press("Save")
        return self.seek(lambda s: s.has(READY) or s.has(RENEWED), "the page says that all is stored")

    # Pages for invitations

    def with_only_joined(self):
        """Like with_joined, without the networks of other tests."""
        self.with_joined()
        self.stop()
        for name, file in self.stored.items():
            if name != JOINED.name:
                self.device.as_app("rm -f " + shlex.quote(file))
        return self.open()

    def open_scan(self, screen):
        """From the home screen to the first page for invitations."""
        self.choose(screen, SCAN)
        return self.first_page()

    def first_page(self):
        return self.seek(lambda s: s.usable(FILE) and not s.has(PROTECTED), "the page that offers to open a file")

    def put_file(self, text):
        """Stores a file where Android's file chooser finds it, and returns its name."""
        self.sent += 1
        name = "bok-test-%d-%d.invite" % (os.getpid(), self.sent)
        path = "%s/%s" % (DOWNLOADS, name)
        self.device.shell("mkdir -p %s; rm -f %s/bok-test-*; printf %%s %s > %s"
                          % (DOWNLOADS, DOWNLOADS, shlex.quote(text), path))
        # Android finds it by itself, but this is quicker. Older versions do not know the call.
        self.device.shell("content call --method scan_file --uri content://media --arg "
                          "/storage/emulated/0/Download/%s >/dev/null 2>&1" % name)
        return name

    def pick(self, name):
        """Opens a file with Android's file chooser, from the first page for invitations."""
        def chooser(screen):
            return any(n.package.endswith("documentsui") for n in screen.nodes)

        self.press(FILE)
        self.device.wait_screen(chooser, 15, "the file chooser of Android")
        try:
            self.device.wait_screen(lambda s: s.has(name), 4, "the file in the file chooser")
        except Fail:
            roots = self.device.screen().button("Show roots")
            if roots:
                self.device.tap(roots)
            screen = self.device.wait_screen(lambda s: any(n.shows("Downloads") for n in s.nodes), 6,
                                             "Downloads in the file chooser")
            self.device.tap([n for n in screen.nodes if n.shows("Downloads")][-1])
            self.device.wait_screen(lambda s: s.has(name), 15, "the file in Downloads")
        time.sleep(0.5)  # The list may still move.
        self.device.tap(self.device.screen().label(name))
        self.device.wait_screen(lambda s: not chooser(s) and any(n.package == APP for n in s.nodes), 10,
                                "the app after the choice of a file")

    def password_page(self):
        return self.seek(lambda s: s.has(PROTECTED), "the page asks for the password")

    def type_password(self, password):
        screen = self.password_page()
        self.enter(screen.field("Password"), [password])
        self.press("Continue")

    def result_page(self):
        """The page with the content of an invitation."""
        return self.seek(shows_result, "the page with the content of the invitation")

    def invited(self, screen, text, password=PASSWORD):
        """From the home screen to the content of an invitation."""
        self.open_scan(screen)
        self.pick(self.put_file(text))
        self.type_password(password)
        return self.result_page()

    def name_invited(self, name):
        """Replaces the text in the only field on the page with the content of an invitation."""
        self.enter(only_field(self.device.screen()), [name] if name else [])
        return self.device.wait_screen(lambda s: only_field(s).text == name, 5, "the name %s is in the field" % name)

    def leave(self):
        """Goes to the home screen from any page."""
        for _ in range(6):
            screen = self.device.wait_screen(lambda s: on_home(s) or s.button("Done") or s.button("Back"), 10,
                                             "a way to the home screen")
            if on_home(screen):
                return screen
            self.device.tap(screen.button("Done") or screen.button("Back"))
        return self.home()

    def to_request(self, text=OPEN_JOIN):
        """Goes to the page of an open request, back from a page behind it or from the home screen."""
        for _ in range(6):
            screen = self.device.wait_screen(
                lambda s: on_home(s) or s.has(DEVICE_CODE) or s.button("Back"), 10, "a way to the request")
            if on_home(screen):
                screen = self.device.wait_screen(lambda s: s.has(text), 6, "the open request on the home screen")
                self.device.tap(screen.label(text))
                return self.request_page()
            if screen.has(DEVICE_CODE) and not screen.has(REPLY):
                return self.request_page()
            self.device.tap(screen.button("Back"))
        return self.request_page()

    def with_joined(self, *others):
        """Like with_networks, with a network that has joined with the default reply of the stand-in."""
        if JOINED.name in self.broken:
            raise Fail("the first join has failed: " + self.broken[JOINED.name])
        if JOINED.name in self.stored:
            return self.with_networks(JOINED, *others)
        screen = self.with_networks(*others)
        try:
            before = self.ids()
            self.open_join(screen)
            self.create_request()
            self.type_code(CODE)
            self.open_reply(reply())
            self.can_be_saved()
            self.store()
            self.leave()
            screen = self.device.wait_screen(lambda s: on_home(s) and s.has(JOINED.name), 10,
                                             "the joined network on the home screen")
            new = self.ids() - before
            check(len(new) == 1, "the first join left these files: %s" % sorted(new))
        except Fail as error:
            self.broken[JOINED.name] = str(error)
            raise
        self.stored[JOINED.name] = new.pop()
        self.keep()
        return screen

    def launch(self):
        """Comes back to the app like a tap on its icon."""
        self.device.shell("am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER "
                          "-n %s/.ui.MainActivity" % APP)

    def instances(self):
        """The instances of the screens as Android names them, for example "81b4760 t21"."""
        text = self.device.shell("dumpsys activity activities")
        # Only these lines are living instances. Others can name one that has ended, for example the
        # last that has turned the screen.
        found = re.findall(r"\* Hist +#\d+: ActivityRecord\{(\w+) [^}]*?%s/\S*\.ui\.MainActivity ([^}]*)" % re.escape(APP), text)
        return sorted({" ".join(names) for names in found})

    def end_main_process(self):
        """Ends the main process in the background, as Android does if it needs memory."""
        old = self.device.pid(APP)
        check(old, "there is no main process")
        self.device.shell("input keyevent KEYCODE_HOME")

        def gone():
            self.device.shell("am kill " + APP)
            return self.device.pid(APP) != old

        try:
            wait_until(gone, 10, "Android ends the main process")
        except Fail:
            self.device.shell("kill -9 " + old)
            wait_until(lambda: self.device.pid(APP) != old, 5, "the main process is gone")

    def places_of(self, marks):
        """Files of the app that contain one of these texts."""
        places = "/data/data/%s /data/user_de/0/%s /sdcard/Android/data/%s" % (APP, APP, APP)
        return self.device.shell("grep -rlF %s %s 2>/dev/null"
                                 % (" ".join("-e " + shlex.quote(m) for m in marks), places))

    # Names of hosts

    def with_old(self, *nets, others=()):
        """Like with_networks, but nets were stored by version 1.0.0, without an agreement about names."""
        self.with_networks(*nets, *others)
        self.stop()
        for net in nets:
            answer = self.device.shell("am broadcast --include-stopped-packages -n %s/.OldNetwork --es id %s"
                                       % (APP, file_id(self.stored[net.name])))
            check('data="changed"' in answer, "the stand-in could not change %s: %s" % (net.name, answer[-200:]))
        self.stop()
        return self.open()

    def wait_list(self, net, seconds=15):
        """A list is written at most once in 10 seconds."""
        wait_until(lambda: self.lists(net), seconds, "the list of %s is stored" % net.name)

    def store_list(self, net, screen=None):
        """Connects the network until its list is stored, and ends the connection."""
        self.connect(net, screen)
        self.wait_list(net)
        self.switch(net, False)
        self.wait_no_tun()
        return self.device.screen()

    def tap_device(self, name):
        """Opens the choice for a device, on the page of its network."""
        screen = self.seek(lambda s: s.row(name), "the device %s on the page" % name)
        self.device.tap(next(n for n in screen.nodes if n.names(name) and any(c.clickable for c in n.chain())))
        return self.device.wait_screen(lambda s: s.button(COPY_ADDRESS), 5, "the choice for the device " + name)

    def not_in_browser(self, name, text):
        """The browser is not offered for this device, and this is the reason. Closes the choice again."""
        self.tap_device(name)
        screen = self.device.wait_screen(lambda s: any(text.lower() in t.lower() for t in s.texts()), 6, "%s: %s" % (name, text))
        check(not screen.usable(BROWSER), "%s can be opened in the browser in spite of: %s" % (name, text))
        self.device.shell("input keyevent KEYCODE_BACK")
        self.device.wait_screen(lambda s: not s.button(COPY_ADDRESS), 5, "the choice is closed")

    def set_outside(self, label, outside):
        """Leaves an app out of the VPN or takes it back, from the page of a network and back to it."""
        self.press("Apps outside the VPN")
        screen = self.seek(lambda s: any(n.shows(label) for n in s.nodes) and any(n.checkable for n in s.nodes), "the app " + label)
        box = screen.toggle(label)
        check(box.checked != outside, "%s is already %s the VPN" % (label, "outside" if outside else "in"))
        self.device.tap(box)
        time.sleep(1)
        self.press("Back")
        self.seek(lambda s: s.button("Apps outside the VPN"), "the page of the network")

    # Updates of a network

    def with_fetching(self, *others):
        """Like with_networks, with a network that fetches updates. It comes from an invitation, because an import has no time. What the
        stand-in logs is only counted from here on."""
        if FETCHING.name in self.broken:
            raise Fail("the invitation to the network that fetches updates has failed: " + self.broken[FETCHING.name])
        if FETCHING.name not in self.stored:
            screen = self.with_networks(*others)
            try:
                before = self.ids()
                self.invited(screen, invitation(*settings("old"), ca=FETCHING_CA, network=FETCHING.name, created=OLD))
                self.press("Join")
                wait_until(lambda: self.device.tun(FETCHING.address), 15, "the tun device of the network that fetches updates")
                self.leave()
                screen = self.device.wait_screen(lambda s: s.has(FETCHING.name) and s.toggle(FETCHING.name).checked, 10,
                                                 "the network that fetches updates is on")
                self.switch(FETCHING, False, screen)
                self.wait_no_tun()
                wait_until(lambda: not self.wish(), 5, "the wish is deleted")
                new = self.ids() - before
                check(len(new) == 1, "the invitation left these files: %s" % sorted(new))
            except Fail as error:
                self.broken[FETCHING.name] = str(error)
                raise
            self.stored[FETCHING.name] = new.pop()
            self.keep()
        screen = self.with_networks(FETCHING, *others)
        self.begin_log()
        return screen

    def begin_log(self):
        """What the stand-in logs is only counted from here on."""
        self.logs += 1
        self.device.shell("log -t %s begin-%d-%d" % (TAG, os.getpid(), self.logs))

    def tell(self, *lines):
        """Replaces the lines that the stand-in reads while it runs. They have to be there as a whole at any time."""
        text = base64.b64encode("\n".join(lines).encode()).decode()
        self.device.as_app("mkdir -p files; echo %s | base64 -d > %s.new; mv %s.new %s" % (text, *[STANDIN_FILE] * 3))

    def log(self, complete=False):
        """What the stand-in has logged since the test has begun, or since a restart of the device. complete: fails if a part may be missing."""
        lines = self.device.shell("logcat -d -b main -v brief -s %s" % TAG, timeout=60).splitlines()
        mark = "begin-%d-%d" % (os.getpid(), self.logs)
        begin = max((number for number, line in enumerate(lines) if line.rstrip().endswith(mark)), default=-1)
        check(begin >= 0 or not complete, "the log of Android does not reach back to the begin of the test")
        return lines[begin + 1:]

    def rebinds(self):
        """The times of all calls of rebind since begin_log, in seconds since the start of the device."""
        found = (re.search(r"\brebind at=(\d+)", line) for line in self.log(complete=True))
        return [int(call.group(1)) / 1e9 for call in found if call]

    def starts(self, mark):
        """How often the library was called to start the settings with this mark."""
        return sum("startNames mark=%s " % mark in line for line in self.log())

    def begins(self, **wanted):
        """The calls of updateBegin with these values, the last one at the end."""
        calls = []
        for line in self.log():
            found = re.search(r"updateBegin used=(\S+) seen=(\S+) ask=(\S+) problem=(\S+) with=(\S+)", line)
            if found:
                used, seen, ask, problem, about = (None if value == "null" else value for value in found.groups())
                calls.append(Begin(used, seen, ask == "true", problem, about))
        return [call for call in calls if all(getattr(call, name) == value for name, value in wanted.items())]

    def runs(self, seconds, what, **wanted):
        """Waits until the last call of updateBegin has these values, and returns it."""
        def look():
            calls = self.begins()
            return calls[-1] if calls and all(getattr(calls[-1], name) == value for name, value in wanted.items()) else None

        try:
            return wait_until(look, seconds, what)
        except Fail as error:
            raise Fail("%s. The last calls of updateBegin: %s" % (error, "; ".join(map(str, self.begins()[-4:])))) from None

    def fetch(self, *lines, screen=None, others=()):
        """Connects the network while the lighthouse has these lines."""
        screen = screen or self.with_fetching(*others)
        self.tell(*lines)
        self.connect(FETCHING, screen)

    def fetch_new(self, *lines, others=(), **settings_of):
        """Connects the network, and waits until the settings of an update without a question run. lines: added to them."""
        self.fetch(update(NEWER, settings("new", *lines, **settings_of), ["lighthouses"]), others=others)
        return self.runs(20, "the new settings run", used=NEWER)

    def kill_versions(self, times=1):
        """Kills the VPN process so many times, and waits after each until the next node runs."""
        for number in range(1, times + 1):
            self.wait_guarded()
            before = len(self.begins())
            self.crash()
            wait_until(lambda: len(self.begins()) > before, 25, "a new start after crash %d" % number)

    def fell_back(self, seconds, why):
        """Waits until the previous settings have run again. They lead to the new ones again at once, so this can be over already."""
        try:
            wait_until(lambda: self.begins(used=OLD, problem=why, about=NEWER), seconds, "the previous settings run again: " + why)
        except Fail as error:
            raise Fail("%s. The last calls of updateBegin: %s" % (error, "; ".join(map(str, self.begins()[-4:])))) from None

    def rests(self, seconds, rounds=2, tries=3):
        """Waits until the new settings have failed so often that the previous ones stay in use."""
        def look():
            calls = self.begins()
            return self.starts("new") == rounds * tries and calls and calls[-1].used == OLD

        wait_until(look, seconds, "the previous settings run after %d attempts with the new ones" % (rounds * tries))
        stays(look, 3, "the new settings were tried again")

    def question(self, seconds=15):
        """The question on the home screen."""
        return self.device.wait_screen(lambda s: on_home(s) and s.says(QUESTION), seconds, "the question on the home screen")

    def open_question(self, year, *texts):
        """From the home screen to the page of the question. Returns the page."""
        self.device.tap(self.question().label(QUESTION))
        self.device.wait_screen(lambda s: s.button(DECLINE), 10, "the page of the question")
        self.see("%s" % year, QUESTION_TIME, *texts)
        return self.seek(lambda s: s.button(USE) and s.button(DECLINE), "both answers")

    def question_notifications(self):
        return [record for _, record in self.device.notifications() if QUESTION in record]

    def no_question(self):
        """The question has gone from the notifications and from the home screen."""
        wait_until(lambda: not self.question_notifications(), 8, "the notification of the question is gone")
        return self.device.wait_screen(lambda s: on_home(s) and not s.says(QUESTION), 8, "the home screen without the question")

    def quiet(self):
        """Neither an update that is taken over nor a way back leads to a notification or an error."""
        records = [record for lasting, record in self.device.notifications() if not lasting]
        check(not records, "there is a notification: " + " ".join(records)[:400])
        check(not self.device.screen().button("Dismiss"), "there is an error on the screen")

    def open_choice(self):
        """From the home screen to the choice about updates on the page of the network."""
        self.open_devices(FETCHING)
        return self.seek(lambda s: s.has(CHOICE) and s.has(AUTOMATIC) and s.has(ASK_FIRST) and s.has(NO_FETCH), "the choice about new settings")

    def choose_fetch(self, text):
        """Makes this choice, from the home screen and back to it."""
        screen = self.open_choice()
        check(not screen.toggle(text).checked, "already chosen: " + text)
        self.device.tap(screen.toggle(text))
        self.device.wait_screen(lambda s: s.has(text) and s.toggle(text).checked, 5, "the choice " + text)
        return self.leave()

    # Connection

    def switch(self, net, on, screen=None):
        node = (screen or self.device.screen()).toggle(net.name)
        check(node.checked != on, "the switch of %s is already %s" % (net.name, "on" if on else "off"))
        self.device.tap(node)

    def connect(self, net, screen=None):
        """Switches the network on and returns the name of its tun device."""
        self.switch(net, True, screen)
        return wait_until(lambda: self.device.tun(net.address), 10, "a tun device with " + net.address)

    def wait_no_tun(self, seconds=5):
        wait_until(lambda: not self.device.tuns(), seconds, "the tun device is gone")

    def crash(self):
        """Kills the VPN process and returns its former id."""
        pid = self.device.pid(VPN)
        check(pid, "there is no VPN process")
        self.device.shell("kill -9 " + pid)
        return pid

    def guarded(self):
        """True if the VPN service runs in the foreground and the guard of section 6 exists."""
        text = self.device.shell("dumpsys activity services " + APP)
        records = text.split("* ServiceRecord{")[1:]
        owner = "%s:%s" % (self.device.pid(VPN), VPN)
        service = [r for r in records if "BokVpnService" in r.splitlines()[0]]
        guard = [r for r in records if "GuardService" in r.splitlines()[0]]
        return bool(guard) and any(owner in r and "isForeground=true" in r for r in service)

    def wait_guarded(self):
        wait_until(self.guarded, 6, "the VPN service runs in the foreground with its guard")
        time.sleep(0.3)

    def wait_other_vpn_process(self, old, seconds=8):
        def look():
            pid = self.device.pid(VPN)
            return pid if pid and pid != old else None
        return wait_until(look, seconds, "a new VPN process", 0.1)

    def entry(self, net):
        """The name of a network in its own card on the home screen. A question about it has a card with the same name above."""
        home = self.home()
        return ([n for n in home.nodes if n.text == net.name] or [home.label(net.name)])[-1]

    def open_page(self, net):
        """Opens the page of a network with a tap on its name on the home screen."""
        self.device.tap(self.entry(net))
        return self.device.wait_screen(lambda s: s.button("Delete") and s.button("Apps outside the VPN"), 6,
                                       "the page of the network")

    def open_devices(self, net):
        """Like open_page, for a page whose buttons can be below a long list of devices."""
        self.device.tap(self.entry(net))
        return self.device.wait_screen(lambda s: s.button("Back") and not on_home(s) and s.has(net.name), 10, "the page of the network")

    def answers(self, since):
        """The lengths of the answers to the lookups of the stand-in since this time, in seconds since the start of the device."""
        found = (re.search(r"\banswer length=(-?\d+) at=(\d+)", line) for line in self.log(complete=True))
        return [int(answer.group(1)) for answer in found if answer and int(answer.group(2)) / 1e9 >= since]

    def wait_answer(self, since, when):
        """Waits for a DNS message. The empty answer is none, but it can come before if an address follows later and cancels a lookup."""
        try:
            wait_until(lambda: any(length >= 12 for length in self.answers(since)), 20, "an answer")
        except Fail:
            raise Fail("%s, a foreign name gets no answer with content. Lengths: %s" % (when, self.answers(since) or "none")) from None

    def last_start(self):
        """The time of the last call that started a node, in seconds since the start of the device, or None."""
        found = [re.search(r"\bstartNames .*\bat=(\d+)", line) for line in self.log(complete=True)]
        return max((int(call.group(1)) / 1e9 for call in found if call), default=None)

    def page_texts(self):
        """All texts of the page, from the top to the end."""
        texts, last = [], None
        for _ in range(4):
            self.device.scroll(self.device.screen(), False)
        for _ in range(12):
            screen = self.device.screen()
            if screen.texts() == last:
                break
            last = screen.texts()
            texts += last
            self.device.scroll(screen, True)
        return texts

    def back(self, screen):
        self.device.tap(screen.button("Back"))
        return self.leave()

    def error_is_shown(self, text):
        """The reason of an end is on the home screen and in a notification that can be dismissed."""
        self.wait_no_tun()
        self.device.wait_screen(lambda s: s.has(text) and s.button("Dismiss"), 6,
                                "the reason on the home screen, with Dismiss")
        wait_until(lambda: any(text in r and not lasting for lasting, r in self.device.notifications()), 4,
                   "a notification with the reason that can be dismissed")
        check(not self.wish(), "the wish still exists after an error")


def plain(text):
    return re.sub(r"\s", "", text)


def on_home(screen):
    return bool(screen.button(JOIN)) and not screen.has(CONFIG)


def shows_result(screen):
    """True for the page with the content of an invitation."""
    return screen.has(KNOWN) or any(re.fullmatch(r"(Join|Update) .*\?", text) for text in screen.texts())


def only_field(screen):
    fields = [n for n in screen.nodes if "EditText" in n.kind]
    check(len(fields) == 1, "there are %d input fields instead of one" % len(fields))
    return fields[0]


def in_names(path):
    """True for the file of a list of names."""
    return "/names/" in path


def file_id(path):
    """The id in the name of a file, or None."""
    found = re.search(r"[0-9a-f]{8}-[0-9a-f-]{27}", os.path.basename(path))
    return found.group() if found else None


# Changes of the network

# What Android says about its networks. begin and end: the time before and after it was asked, in seconds since the start of the device.
# default: the number of the network below the VPN, or None. networks: number -> (device, addresses that are not link-local).
Sample = collections.namedtuple("Sample", "begin end default networks")
LATE = 2  # Seconds from the switch until rebind is called. Some switches are only seen by the look a second after the report of Android. The
          # fallback of section 5.4 would need up to 30.


def read_sample(text, begin=0.0, end=0.0):
    """Reads the output of dumpsys connectivity. None if it does not describe the default network."""
    default = re.search(r"^\s*Active default network: (\w+)", text, re.M)
    if not default:
        return None
    default = default.group(1) if default.group(1).isdigit() else None
    networks = {}
    for line in text.splitlines():
        number = re.search(r"\bnetwork\{(\d+)\}", line)
        found = re.search(r"InterfaceName: (\S+) .*?LinkAddresses: \[([^\]]*)\]", line)
        if line.lstrip().startswith("NetworkAgentInfo") and number and found:
            addresses = (ipaddress.ip_address(re.split("[/%]", part)[0]) for part in re.split(r"[\s,]+", found.group(2)) if part)
            networks[number.group(1)] = found.group(1), frozenset(a for a in addresses if not a.is_link_local)
    return Sample(begin, end, default, networks) if default is None or default in networks else None


def below(sample):
    """The network below the VPN with its addresses. A network without any does not count, section 5.4."""
    addresses = sample.networks[sample.default][1] if sample.default else None
    return (sample.default, addresses) if addresses else None


class NetworkWatch:
    """Asks Android for its networks again and again in the background."""

    def __init__(self, device, seconds):
        self.device = device
        self.seconds = seconds

    def __enter__(self):
        command = ("touch %s; end=$(($(date +%%s) + %d)); while [ -e %s ] && [ $(date +%%s) -lt $end ]; do read a x < /proc/uptime; "
                   "d=$(dumpsys connectivity | grep -E '^ *(Active default network: |NetworkAgentInfo)'); read b x < /proc/uptime; "
                   'echo "@ $a $b"; echo "$d"; sleep 0.1; done' % (WATCH, self.seconds, WATCH))
        self.output = tempfile.TemporaryFile()  # A pipe would become full.
        self.process = subprocess.Popen([self.device.adb, "-s", self.device.serial, "shell", command], stdin=subprocess.DEVNULL,
                                        stdout=self.output, stderr=subprocess.DEVNULL)
        try:
            wait_until(lambda: os.fstat(self.output.fileno()).st_size, 15, "the observation of the networks has begun")
        except Fail:
            self.__exit__()
            raise
        return self

    def __exit__(self, *_):
        try:
            self.device.shell("rm -f " + WATCH)
        finally:
            self.process.kill()
            self.process.wait()
            self.output.close()

    def samples(self):
        """Ends the observation and returns what it has seen."""
        check(self.process.poll() is None, "the observation of the networks ended too early")
        self.device.shell("rm -f " + WATCH)
        try:
            self.process.wait(15)
        except subprocess.TimeoutExpired:
            raise Fail("the observation of the networks did not end") from None
        self.output.seek(0)
        result = []
        for part in re.split(r"^@ ", self.output.read().decode("utf-8", "replace"), flags=re.M)[1:]:
            times, _, text = part.partition("\n")
            result.append(read_sample(text, *map(float, times.split())))
        result = [sample for sample in result if sample]
        check(len(result) > 1, "dumpsys connectivity does not describe the networks")
        return result


def check_rebinds(app, samples, connected=None, ready=0.0):
    """5.4: each change of the network below the VPN leads to a call of rebind soon after it, and nothing else does. connected: the time
    when the VPN was connected, if that was during the observation. The first look may lead to a call as well. ready: the end of a start,
    which the looks wait for."""
    calls = [call for call in app.rebinds() if samples[0].begin <= call <= samples[-1].end]
    windows = []  # begin, end, and how many calls there may be
    if connected:
        windows.append((samples[0].begin, connected + LATE, 1))
    told = ["%.1f: %s" % (0, below(samples[0]) and below(samples[0])[0])]
    steps = [(old, new) for old, new in zip(samples, samples[1:]) if below(old) != below(new)]
    for number, (old, new) in enumerate(steps):
        told.append("%.1f: %s" % (new.end - samples[0].begin, below(new) and below(new)[0]))
        if not below(new):
            continue
        # Addresses can have come one after the other between two questions.
        now = below(new)[1]
        had = old.networks.get(new.default, ("", frozenset()))[1]
        if below(old) and old.default == new.default:
            most = len(had ^ now)
        else:
            most = 1 + len(had ^ now) if had else len(now)
        begin, end = old.begin if new.end >= ready else ready, max(new.end, ready) + LATE
        windows.append((old.begin, end, most))
        # What has gone again at once may have been overlooked.
        until = steps[number + 1][0].begin if number + 1 < len(steps) else samples[-1].end
        if until - max(new.begin, ready) >= 1:
            check(any(begin - 0.05 <= call <= end for call in calls), "no call of rebind within %d s after the network %s. %s"
                  % (LATE, new.default, history(samples, calls, told)))
    for call in calls:
        check(any(begin - 0.05 <= call <= end for begin, end, _ in windows), "rebind was called without a change of the network, or before "
              "Android has used the new one, or too late. %s" % history(samples, calls, told))
    most = sum(window[2] for window in windows)
    check(len(calls) <= most, "%d calls of rebind instead of at most %d. %s" % (len(calls), most, history(samples, calls, told)))
    if any(new.end - old.begin > 2 for old, new in steps):
        raise Skip("the device is too slow, the moment of the switch is not known well enough")


def history(samples, calls, told):
    """For the message of a failure."""
    return "Networks: %s. Calls: %s. In seconds since the begin" % (
        ", ".join(told), ", ".join("%.1f" % (call - samples[0].begin) for call in calls) or "none")


class Radios:
    """Switches WLAN and mobile data, and restores them at the end."""

    def __init__(self, device):
        self.device = device
        self.flying = False

    def __enter__(self):
        def setting(name):
            return self.device.shell("settings get global " + name)

        self.radios = [radio for radio, name in (("wifi", "wifi_on"), ("data", "mobile_data")) if setting(name) not in ("0", "null")]
        if setting("airplane_mode_on") == "1" or not self.radios or not self.device.default_network():
            raise Skip("the device has no network that can be switched off")
        if "wifi" in self.radios:
            # After an earlier test it can take a moment until Android uses the WLAN again.
            try:
                wait_until(lambda: (self.device.default_interface() or "").startswith("wlan"), 30, "the device uses its WLAN")
            except Fail:
                pass
        self.interface = self.device.default_interface()
        return self

    def __exit__(self, kind, *_):
        if self.flying:
            self.flight(False)
        self.switch(True)
        try:
            wait_until(lambda: self.device.default_interface() == self.interface, 60, "the device uses its former network again")
        except Fail:
            if kind is None:
                raise

    def need_both(self):
        """For tests of a change from WLAN to mobile data or back."""
        if len(self.radios) < 2 or not (self.interface or "").startswith("wlan"):
            raise Skip("the device does not use its WLAN with mobile data beside it")

    def to_mobile(self):
        """Switches the WLAN off, and returns the number of the network that follows."""
        self.switch(False, "wifi")
        try:
            wait_until(lambda: self.device.default_interface() not in (None, self.interface), 20, "mobile data")
        except Fail:
            raise Skip("the device does not change from WLAN to mobile data") from None
        return self.device.default_network()

    def to_wlan(self):
        """Switches the WLAN on again, and waits until Android uses it."""
        self.switch(True, "wifi")
        try:
            wait_until(lambda: self.device.default_interface() == self.interface, 60, "the WLAN")
        except Fail:
            raise Skip("the device does not return to its WLAN") from None

    def wait_background(self):
        """Waits until Android keeps mobile data only ready in the background, which it does 30 seconds after the change to the WLAN.
        False if it does not do so."""
        def look():
            lines = [line for line in self.device.agents() if line.lstrip().startswith("NetworkAgentInfo") and "Transports: CELLULAR " in line]
            return lines and not any(re.search(r"[ &]FOREGROUND\b", line) for line in lines)

        try:
            return bool(wait_until(look, 50, "mobile data in the background", 1))
        except Fail:
            return False

    def switch(self, on, *radios):
        self.device.shell("; ".join("svc %s %s" % (radio, "enable" if on else "disable") for radio in radios or self.radios))

    def flight(self, on):
        self.flying = on
        if self.device.sdk() >= 29:
            self.device.shell("cmd connectivity airplane-mode " + ("enable" if on else "disable"))
        else:
            self.device.shell("settings put global airplane_mode_on %d; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state %s"
                              % (on, "true" if on else "false"))

    def wait_none(self):
        try:
            wait_until(lambda: self.device.default_network() is None, 20, "the device has no network")
        except Fail:
            raise Skip("the device has a network that cannot be switched off") from None

    def wait_other(self, seconds, *former):
        """Waits for a default network that is none of these."""
        return wait_until(lambda: self.device.default_network() not in (None, *former), seconds, "the device has another network")


class NoWeb:
    """Drops connections to web servers over one network, so that Android's check of its internet access does not end. adb does not use them."""

    def __init__(self, device, interface):
        self.device = device
        self.rules = ["%s -w -%%s OUTPUT -o %s -p tcp --dport %d -j DROP" % (tool, interface, port)
                      for tool in ("iptables", "ip6tables") for port in (80, 443)]

    def change(self, action):
        return self.device.shell("; ".join("%s 2>/dev/null && echo done" % (rule % action) for rule in self.rules)).split().count("done")

    def __enter__(self):
        if self.change("I") != len(self.rules):
            self.__exit__()
            raise Skip("the connections of Android's check cannot be dropped")
        return self

    def __exit__(self, *_):
        self.change("D")


class Lockdown:
    """Always-on VPN and "Block connections without VPN" for the app. Android reads its two settings only when it starts, so this makes the
    same call as the page in Android's settings. The number of the call depends on the version. The call before it only asks whether an
    app supports always-on VPN, and its answers show whether the numbers are right."""

    CALLS = {27: ("connectivity", 48), 28: ("connectivity", 48), 29: ("connectivity", 47), 30: ("connectivity", 43),
             31: ("vpn_management", 12), 32: ("vpn_management", 12), 33: ("vpn_management", 15), 34: ("vpn_management", 15),
             35: ("vpn_management", 15), 36: ("vpn_management", 15)}

    def __init__(self, device):
        self.device = device

    def __enter__(self):
        sdk = self.device.sdk()
        if sdk not in self.CALLS:
            raise Skip("the test does not know how to switch on always-on VPN in this version of Android")
        self.service, self.number = self.CALLS[sdk]
        self.more = " i32 -1" if sdk >= 29 else ""  # no list of apps that are not blocked
        if self.device.shell("settings get secure always_on_vpn_app") not in ("null", ""):
            raise Skip("the device already uses always-on VPN")
        if [self.call(self.number - 1, "i32 0 s16 " + name) for name in (APP, "no.such.app")] != [1, 0]:
            raise Skip("always-on VPN has another number in this version of Android")
        return self

    def __exit__(self, *_):
        # This also ends the connection. An app is null, which is written as the length -1.
        cleared = self.call(self.number, "i32 0 i32 -1 i32 0" + self.more)
        self.device.shell("settings delete secure always_on_vpn_app; settings delete secure always_on_vpn_lockdown; "
                          "settings delete secure always_on_vpn_lockdown_whitelist; appops set %s ACTIVATE_VPN allow" % APP)
        check(cleared == 1, "always-on VPN could not be switched off, the device must be restarted")

    def call(self, number, values):
        """The answer of a call that returns a boolean, or None after an error."""
        answer = self.device.shell("service call %s %d %s" % (self.service, number, values))
        found = re.search(r"Parcel\(\s*00000000 ([0-9a-f]{8})\b", answer)
        return int(found.group(1), 16) if found else None

    def set(self, lockdown):
        """Makes the app the always-on VPN. lockdown: connections without VPN are blocked."""
        done = self.call(self.number, "i32 0 s16 %s i32 %d%s" % (APP, lockdown, self.more))
        found = [self.device.shell("settings get secure always_on_vpn_" + name) for name in ("app", "lockdown")]
        check(done == 1 and found == [APP, "%d" % lockdown], "Android does not take over always-on VPN: %s, %s" % (done, found))


# Tests. The names on the command line are those of the functions without "test_".


def test_import_refused(app):
    """8.1: wrong input cannot be saved, the right one can, and the page shows the result."""
    device = app.device
    app.reset()
    screen = app.open_import(app.open())
    check(not screen.usable("Save"), "Save can be used before the check")
    screen = app.fill({NAME: [ALPHA.name], CONFIG: ["x: 1"], KEYS: [KEY]})
    check(not screen.has(KEY), "the network key is not masked")
    app.check_refused()
    app.fill({CONFIG: ALPHA.lines, KEYS: ["none"]})
    app.check_refused()
    app.fill({KEYS: [KEY]})
    screen = app.check_accepted(ALPHA)
    for text in ("stand-in", "10.20.30.3/24"):
        check(screen.has(text), "the result does not show " + text)
    for text in (ALL_TRAFFIC, ALL_NAMES):
        check(not screen.has(text), "the page claims: " + text)
    app.tap_check()
    time.sleep(1)
    screen = device.wait_screen(lambda s: s.usable("Save") and s.has("stand-in"), 10,
                                "the same result after a second check")
    app.confirm_and_save(ALPHA, screen)
    check(not device.tuns(), "the import has started a VPN")


def test_import_full(app):
    """8.1: routes and DNS are shown, both statements must be confirmed, a change discards them."""
    device = app.device
    app.open_import(app.with_networks())
    app.fill({NAME: [FULL.name], CONFIG: FULL.lines, KEYS: [KEY]})
    screen = app.check_accepted(FULL)
    for text in ("full-phone", "10.20.30.4/24", "2031", "0.0.0.0/0", "192.0.2.0/24", "192.0.2.53", "warning-of-full"):
        check(screen.has(text), "the result does not show " + text)
    names = [t for t in screen.texts() if ALL_NAMES in t]
    check(any("192.0.2.53" in t for t in names), "the statement about names does not contain the server")

    check(not screen.usable("Save"), "Save can be used without confirmations")
    device.tap(screen.toggle(ALL_TRAFFIC))
    screen = device.screen()
    check(screen.toggle(ALL_TRAFFIC).checked, "the first statement cannot be confirmed")
    check(not screen.usable("Save"), "Save can be used with one of two confirmations")
    device.tap(screen.toggle(ALL_NAMES))
    screen = device.wait_screen(lambda s: s.usable("Save"), 5, "Save after both confirmations")

    device.tap(screen.field(NAME))
    device.shell("input text x")
    device.wait_screen(lambda s: not s.usable("Save") and not s.has(ALL_TRAFFIC), 5,
                       "a change of the input discards the result")
    app.fill({NAME: [FULL.name]})
    screen = app.check_accepted(FULL)
    check(not screen.toggle(ALL_TRAFFIC).checked and not screen.toggle(ALL_NAMES).checked,
          "the confirmations are still there after a change")
    check(not screen.usable("Save"), "Save can be used with the old confirmations")
    app.confirm_and_save(FULL, screen)


def test_screenshots(app):
    """8.1: the import page blocks screenshots, the home screen does not."""
    device = app.device
    screen = app.with_networks()
    if device.picture_is_blank():
        raise Skip("a screenshot of the home screen is blank as well, so there is nothing to compare")
    screen = app.open_import(screen)
    wait_until(device.picture_is_blank, 3, "the screenshot of the import page is blank")
    app.back(screen)
    wait_until(lambda: not device.picture_is_blank(), 3, "the home screen can be photographed again")


def test_connect(app):
    """5.1, 5.2, 5.5: tun device, routes, user ids, notification, and the end by the user."""
    device = app.device
    tun = app.connect(ALPHA, app.with_networks(ALPHA))
    check(device.mtu(tun) == 1300, "the MTU is %s" % device.mtu(tun))
    check(device.targets(tun, 4) == {"10.20.30.0/24"}, "IPv4 routes: %s" % device.targets(tun, 4))
    for family in (4, 6):
        # Without a full tunnel the rest may use the network below.
        blocked = [r for r in device.routes(tun, family) if r.startswith(("unreachable", "default"))]
        check(not blocked, "IPv%d is taken from the network below: %s" % (family, blocked))
    check_user_ids(device, tun)
    check(app.wish(), "there is no wish while connected")
    ongoing = [record for lasting, record in device.notifications() if lasting]
    check(ongoing, "there is no lasting notification")
    check(any("Disconnect" in record for record in ongoing), "the notification has no action Disconnect")
    screen = device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    app.switch(ALPHA, False, screen)
    app.wait_no_tun()
    screen = device.wait_screen(lambda s: s.word("Off") and not s.word("Connected"), 6, "Off on the home screen")
    check(not screen.toggle(ALPHA.name).checked, "the switch is still on")
    check(not app.wish(), "the wish still exists")
    wait_until(lambda: not device.notifications(), 3, "no notification is left after the end by the user")


def test_check_crash(app):
    """2, 8.1: a crash during the check is reported and does not touch a running VPN."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA))
    before = (device.pid(VPN), device.pid(APP), device.tuns())
    app.open_import(device.screen())
    app.fill({NAME: ["net-crash"], CONFIG: ["bok: {}", "#crash check"], KEYS: [KEY]})
    app.check_refused()
    check((device.pid(VPN), device.pid(APP), device.tuns()) == before, "the running VPN or the app was touched")


def test_full_tunnel(app):
    """5.2: with a default route for IPv4 only, IPv6 goes into the tunnel as well."""
    device = app.device
    tun = app.connect(FULL, app.with_networks(FULL))
    check(device.mtu(tun) == 1280, "the MTU is %s" % device.mtu(tun))
    wanted = {"default", "10.20.30.0/24", "192.0.2.0/24"}
    check(wanted <= device.targets(tun, 4), "IPv4 routes: %s" % device.targets(tun, 4))
    check("default" in device.targets(tun, 6), "IPv6 routes: %s" % device.routes(tun, 6))
    check_user_ids(device, tun)
    lines = [l for l in device.shell("dumpsys connectivity").splitlines()
             if re.search(r"InterfaceName: %s\b" % tun, l)]
    check(any("192.0.2.53" in l for l in lines), "Android does not know the DNS server of the VPN")
    screen = app.open_page(FULL)
    for text in ("0.0.0.0/0", "::/0", "192.0.2.0/24", "192.0.2.53"):
        check(screen.has(text), "the page of the network does not show " + text)


def test_start_error(app):
    """5.5: an error during the start ends the connection. It is shown until it is dismissed."""
    device = app.device
    reason = "start-refused-by-test"
    app.switch(REFUSED, True, app.with_networks(REFUSED))
    app.error_is_shown(reason)
    check(not device.screen().toggle(REFUSED.name).checked, "the switch is still on")
    # The error survives the end of the processes.
    app.stop()
    screen = app.open()
    check(screen.has(reason), "the reason is gone after a new start of the app")
    screen = app.open_page(REFUSED)
    check(screen.has(reason), "the reason is not on the page of the network")
    screen = app.back(screen)
    device.tap(screen.button("Dismiss"))
    device.wait_screen(lambda s: not s.has(reason) and not s.button("Dismiss"), 4, "the reason is dismissed")


def test_node_error(app):
    """5.5, 7: without a lighthouse nothing claims a connection. A later error is shown."""
    device = app.device
    app.connect(ENDS, app.with_networks(ENDS))
    screen = device.screen()
    if device.tuns():
        check(not screen.word("Connected"), "Connected is shown without a lighthouse")
    wait_until(lambda: not device.tuns(), 12, "the connection ends with the node")
    app.error_is_shown("node-lost-by-test")
    screen = device.screen()
    check(not screen.toggle(ENDS.name).checked, "the switch is still on")
    app.connect(ENDS, screen)
    screen = device.screen()
    if device.tuns():
        check(not screen.has("node-lost-by-test"), "the old error is still shown after the next start")


def test_replace(app):
    """5.1: another network replaces the connected one, and there is a tun device at any time."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA, FULL))
    screen = device.screen()
    watch = device.watch_tun(5)
    try:
        time.sleep(0.5)
        app.connect(FULL, screen)
        counts = watch.communicate(timeout=15)[0].split()
    except subprocess.TimeoutExpired:
        raise Fail("the observation of the tun devices did not end") from None
    finally:
        watch.kill()
    check(counts, "the tun devices could not be observed")
    check(b"0" not in counts, "there was no tun device for a moment")
    wait_until(lambda: [a for t in device.tuns().values() for a in t if "." in a] == [FULL.address], 6,
               "only the new tun device is left")
    device.wait_screen(lambda s: s.toggle(FULL.name).checked and not s.toggle(ALPHA.name).checked, 6,
                       "the switches show the new network")


def refuse_other_result(app, net):
    """The service refuses a network whose check differs from what was confirmed."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA, net))
    pid = device.pid(VPN)
    screen = device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    app.switch(net, True, screen)
    stays(lambda: device.tun(ALPHA.address), 2, "the old tun device is gone")
    screen = device.wait_screen(lambda s: s.button("Dismiss") and s.toggle(ALPHA.name).checked
                                and not s.toggle(net.name).checked, 6, "a reason, and the old network as connected")
    check(device.pid(VPN) == pid, "the VPN process has changed")
    check(not device.targets(device.tun(ALPHA.address), 4) - {"10.20.30.0/24"}, "routes that nobody has confirmed")
    # Without another network, the connection ends with the error.
    app.switch(ALPHA, False, screen)
    app.wait_no_tun()
    app.switch(net, True)
    device.wait_screen(lambda s: s.button("Dismiss") and not s.toggle(net.name).checked, 8, "the error")
    stays(lambda: not device.tuns(), 2, "a network with another result was connected")
    check(not app.wish(), "the wish still exists")


def test_replace_refused(app):
    """5.1: other routes than those confirmed are refused, and the old network stays connected."""
    refuse_other_result(app, OTHER_ROUTES)


def test_quick_toggling(app):
    """5.3: after quick use of the switch, the device does what the switch shows."""
    device = app.device
    screen = app.with_networks(ALPHA)
    for count in (5, 6):
        x, y = screen.toggle(ALPHA.name).center()
        device.shell("; ".join(["input tap %d %d" % (x, y)] * count))
        time.sleep(3)
        screen = device.screen()
        on = screen.toggle(ALPHA.name).checked
        stays(lambda: bool(device.tuns()) == on, 2, "the switch is %s, the VPN is not" % ("on" if on else "off"))
        check(app.wish() == on, "the wish does not fit to the switch")
        check(len(device.tuns()) <= 1, "there are several tun devices")
    if on:
        app.switch(ALPHA, False, screen)
    app.wait_no_tun()
    stays(lambda: not device.tuns(), 2, "the VPN has come back after the last wish")


def test_slow_start(app):
    """5.3: a disconnection ends a start in progress, and nothing is left running."""
    device = app.device
    app.switch(SLOW, True, app.with_networks(SLOW))
    begin = time.monotonic()
    wait_until(lambda: app.wish(), 4, "the start has begun")
    screen = device.wait_screen(lambda s: s.toggle(SLOW.name).checked, 4, "the switch is on")
    check(screen.word("Connecting") and not screen.word("Connected"), "the start is not shown as Connecting")
    app.switch(SLOW, False, screen)
    screen = device.screen()
    check(not screen.toggle(SLOW.name).checked and not screen.word("Connecting"),
          "the network is not shown as off at once")
    app.wait_no_tun(4)
    if time.monotonic() - begin > SLOW_SECONDS:
        raise Skip("the device is too slow, the start had already ended")
    time.sleep(max(0.0, begin + SLOW_SECONDS - time.monotonic()))
    stays(lambda: not device.tuns(), 2, "the VPN has come back after the start")
    check(not app.wish(), "the wish still exists")
    check(not device.screen().toggle(SLOW.name).checked, "the switch is still on")


def test_replace_starting(app):
    """5.1, 5.3: a start is shown as Connecting, and another network ends it."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA, FULL, SLOW))
    screen = device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    app.switch(SLOW, True, screen)
    begin = time.monotonic()
    screen = device.wait_screen(lambda s: s.word("Connecting") and not s.word("Connected")
                                and s.toggle(SLOW.name).checked, 4, "Connecting for the new network")
    app.connect(FULL, screen)
    wait_until(lambda: [a for t in device.tuns().values() for a in t if "." in a] == [FULL.address], 4,
               "only the last network is left")
    device.wait_screen(lambda s: s.word("Connected") and s.toggle(FULL.name).checked, 6, "the last one is Connected")
    time.sleep(max(0.0, begin + SLOW_SECONDS + 1 - time.monotonic()))
    check(device.tun(FULL.address) and len(device.tuns()) == 1, "the slow start has replaced the last wish")


def test_crash_in_foreground(app):
    """6: the VPN returns after a crash, and the screens survive it."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA))
    main = device.pid(APP)
    app.wait_guarded()
    app.wait_other_vpn_process(app.crash())
    wait_until(lambda: device.tun(ALPHA.address), 8, "the tun device is back")
    check(device.pid(APP) == main, "the main process has not survived")
    device.wait_screen(lambda s: s.word("Connected") and s.toggle(ALPHA.name).checked, 8, "Connected again")


def test_crash_in_background(app):
    """6: the same while another app is visible."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA))
    app.wait_guarded()
    device.shell("input keyevent KEYCODE_HOME")
    time.sleep(2)
    app.wait_other_vpn_process(app.crash())
    wait_until(lambda: device.tun(ALPHA.address), 8, "the tun device is back")
    stays(lambda: device.tun(ALPHA.address), 2, "the tun device is gone again")


def check_user_ids(device, tun):
    """5.2: other apps are in the VPN with both families, the app itself with none."""
    uid = device.uid()
    for family in (4, 6):
        ranges = device.uid_ranges(tun, family)
        check(any(a <= 2000 <= b for a, b in ranges), "IPv%d of user id 2000 is not in the VPN" % family)
        check(not any(a <= uid <= b for a, b in ranges), "IPv%d of the app is in the VPN" % family)


def crash_repeatedly(app, count):
    """Crashes the VPN process so many times and waits for the next one after each."""
    for number in range(1, count + 1):
        try:
            app.wait_guarded()
            old = app.crash()
            app.wait_other_vpn_process(old)
        except Fail as error:
            raise Fail("crash %d: %s" % (number, error)) from None


def test_crash_limit(app):
    """6: five crashes are followed by a new attempt, the sixth is not, and the user is told."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA))
    crash_repeatedly(app, 5)
    wait_until(lambda: any(lasting and "Reconnecting" in r for lasting, r in device.notifications()), 3,
               "Reconnecting in the notification during the waiting time")
    app.wait_guarded()
    app.crash()
    wait_until(lambda: not app.wish(), 5, "the wish is deleted at the limit")
    stays(lambda: not device.tuns(), 2, "the VPN runs again after the limit")
    wait_until(lambda: any(not lasting for lasting, _ in device.notifications()), 3, "a notification about the end")


def test_disk(app):
    """4, 10: neither the key nor the configuration is stored in plain text."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA))
    app.switch(ALPHA, False)
    app.wait_no_tun()
    check(app.stored[ALPHA.name] in app.files(), "the file of the network does not exist")
    places = "/data/data/%s /data/user_de/0/%s" % (APP, APP)
    for mark in ("plainkeymark", CONFIG_MARK):
        found = device.shell("grep -rlF %s %s 2>/dev/null" % (mark, places))
        check(not found, "%s is in: %s" % (mark, found))


# Tests that run only with --all or by name


def test_replace_refused_dns(app):
    """5.1: the same for other DNS servers."""
    refuse_other_result(app, OTHER_DNS)


def test_small_mtu(app):
    """5.2: a full tunnel with an MTU below 1280 is refused at the import."""
    app.open_import(app.with_networks())
    app.fill({NAME: ["net-mtu"], CONFIG: ["bok: {}", check_line("check", ["0.0.0.0/0"], mtu=1279)], KEYS: [KEY]})
    app.check_refused()


def test_remove_unreadable(app):
    """4, 8: unreadable networks can be removed after a question, and the others stay."""
    device = app.device
    app.with_networks(ALPHA, FULL)
    app.stop()
    device.as_app("echo damaged > " + shlex.quote(app.stored[FULL.name]))
    screen = app.open()
    check(not screen.has(FULL.name), "the damaged network is still offered")
    check(screen.button("Remove what cannot be read"), "the button to remove unreadable networks is missing")
    device.tap(screen.button("Remove what cannot be read"))
    screen = device.wait_screen(lambda s: s.button("Delete"), 5, "the question")
    check(app.stored[FULL.name] in app.files(), "the file was removed before the answer")
    device.tap(screen.button("Delete"))
    wait_until(lambda: app.stored[FULL.name] not in app.files(), 5, "the damaged file is removed")
    screen = device.wait_screen(lambda s: s.has(ALPHA.name) and not s.button("Remove what cannot be read"), 5,
                                "the home screen without the button")
    check(app.stored[ALPHA.name] in app.files(), "the readable network was removed as well")


def test_discard(app):
    """8.1: the input is gone when the page is left."""
    device = app.device
    app.open_import(app.with_networks())
    screen = app.fill({NAME: ["net-discard"]})
    screen = app.open_import(app.back(screen))
    check(not screen.has("net-discard"), "the input is still there")


def test_disconnect_while_waiting(app):
    """5.3, 6: a disconnection during the waiting time ends it."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA))
    crash_repeatedly(app, 4)
    screen = device.wait_screen(lambda s: s.toggle(ALPHA.name).checked, 5, "the switch is on while waiting")
    check(not screen.word("Connected"), "Connected is shown while waiting")
    app.switch(ALPHA, False, screen)
    wait_until(lambda: not app.wish(), 5, "the wish is deleted")
    stays(lambda: not device.tuns(), 3, "the VPN has come back")
    wait_until(lambda: not device.notifications(), 3, "no notification is left")


def test_notification_action(app):
    """5.1, 5.5: the action of the notification disconnects."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA))
    device.shell("input keyevent KEYCODE_HOME; cmd statusbar expand-notifications")
    try:
        time.sleep(1)
        screen = device.screen()
        for _ in range(3):
            if screen.button("Disconnect"):
                break
            closed = screen.button("Expand")
            if not closed:
                break
            device.tap(closed)
            time.sleep(0.7)
            screen = device.screen()
        button = screen.button("Disconnect")
        if not button:
            raise Skip("the action could not be found in the notification area")
        device.tap(button)
        app.wait_no_tun()
        wait_until(lambda: not app.wish(), 3, "the wish is deleted")
        wait_until(lambda: not device.notifications(), 3, "the notification is gone, and there is no error")
    finally:
        device.shell("cmd statusbar collapse")


def exclude_first_app(app, net):
    """Leaves the first app of the list out of a network, from the home screen and back to it."""
    device = app.device
    screen = app.open_page(net)
    device.tap(screen.button("Apps outside the VPN"))
    screen = device.wait_screen(lambda s: any(n.checkable for n in s.nodes), 10, "the list of apps")
    device.tap([n for n in screen.nodes if n.checkable and not n.checked][0])
    time.sleep(1)
    device.tap(device.screen().button("Back"))
    screen = device.wait_screen(lambda s: s.button("Apps outside the VPN"), 6, "the page of the network")
    return app.back(screen)


def test_excluded_app(app):
    """5.2, 8: an app chosen by the user is outside the VPN after the next connection."""
    device = app.device
    app.with_networks(ALPHA)

    def outside():
        """User ids of apps and of the system that are not in the VPN."""
        ranges = device.uid_ranges(app.connect(ALPHA), 4)
        app.switch(ALPHA, False)
        app.wait_no_tun()
        return {uid for uid in range(20000) if not any(a <= uid <= b for a, b in ranges)}

    before = outside()
    check(before == {device.uid()}, "outside without a choice: %s" % sorted(before)[:10])
    exclude_first_app(app, ALPHA)
    after = outside()
    check(before < after and len(after) == 2, "outside after the choice: %s" % sorted(after)[:10])


def test_delete(app):
    """8: deleting a connected network disconnects it."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA))
    device.tap(app.open_page(ALPHA).button("Delete"))
    time.sleep(0.7)
    screen = device.screen()
    if screen.button("Delete"):  # A question whether this is meant.
        device.tap(screen.button("Delete"))
    app.wait_no_tun()
    screen = app.home()
    check(not screen.has(ALPHA.name), "the network is still on the home screen")
    check(app.stored[ALPHA.name] not in app.files(), "the file of the network still exists")
    check(not app.wish(), "the wish still exists")


def test_consent(app):
    """5.1: Android's question whether the app may be a VPN is asked, and its answer counts."""
    device = app.device
    screen = app.with_networks(ALPHA)

    def ask(screen, answer):
        app.switch(ALPHA, True, screen)
        dialog = device.wait_screen(lambda s: any(n.package == "com.android.vpndialogs" for n in s.nodes), 6,
                                    "the question of Android")
        button = dialog.button(answer) or dialog.button(answer.upper())
        if not button:
            raise Skip("the button %s is not in the question of Android" % answer)
        device.tap(button)

    device.shell("appops set %s ACTIVATE_VPN default" % APP)
    try:
        ask(screen, "Cancel")
        screen = app.home()
        stays(lambda: not device.tuns(), 2, "a VPN runs without permission")
        check(not screen.toggle(ALPHA.name).checked, "the switch is on without permission")
        ask(screen, "OK")
        wait_until(lambda: device.tun(ALPHA.address), 10, "the tun device after the permission")
    finally:
        device.shell("appops set %s ACTIVATE_VPN allow" % APP)


def install_again(app):
    """Installs the same app over itself, and waits for the VPN process of the new one."""
    device = app.device
    old = device.pid(VPN)
    path = device.shell("pm path " + APP).splitlines()
    if len(path) != 1:
        raise Skip("the app consists of several packages")
    try:
        device.shell("cp %s %s" % (path[0].split(":", 1)[1], APK))
        result = device.shell("pm install -r -t " + APK, timeout=60)
    finally:
        device.shell("rm -f " + APK)
    if "Success" not in result:
        raise Skip("the app cannot be installed again: " + result[:200])
    app.wait_other_vpn_process(old, 20)


def test_update(app):
    """6: the VPN returns after an update of the app."""
    app.connect(ALPHA, app.with_networks(ALPHA))
    install_again(app)
    wait_until(lambda: app.device.tun(ALPHA.address), 10, "the tun device after the update")


def test_reboot(app):
    """5.1, 6: always-on VPN starts the network that was used last after a restart of the device."""
    app.connect(ALPHA, app.with_networks(ALPHA))
    restart_device(app, ALPHA)


def restart_device(app, net):
    """Restarts the device with always-on VPN, and waits for the tun device of the network."""
    device = app.device
    device.shell("settings put secure always_on_vpn_app " + APP)
    device.shell("settings put secure always_on_vpn_lockdown 0")
    try:
        device.shell("sync")
        boot = device.shell(BOOT_ID)
        device.run("reboot")

        def started():
            now = device.shell(BOOT_ID)
            return (re.fullmatch(r"[0-9a-f-]{36}", now) and now != boot
                    and device.shell("getprop sys.boot_completed") == "1")

        wait_until(started, 180, "the device has started again", 2)
        device.become_root()
        device.shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
        wait_until(lambda: device.tun(net.address), 90, "the tun device after the restart", 1)
    finally:
        device.shell("settings delete secure always_on_vpn_app; settings delete secure always_on_vpn_lockdown")


# Joining a network


def not_opened(screen, what):
    """Nothing of the content of a reply is on the screen, and nothing can be saved."""
    check(not screen.has(SENT_NAME), what + ": the name of the network is shown")
    check(not screen.button("Save"), what + ": the content of the reply can be saved")


def test_join(app):
    """9.3, 9.4: a complete first join, with the code of the network typed before the reply."""
    device = app.device
    screen = app.open_join(app.with_networks())
    model = device.shell("getprop ro.product.model")
    # Section 13.5: small letters, and hyphens in place of everything except letters and digits.
    name = re.sub(r"[^a-z0-9]+", "-", model.lower()).strip("-")
    check(name and not name.isdigit() and len(name) < 64, "the model %s is not suited for this test" % model)
    suggested = screen.field(DEVICE_NAME).text
    check(re.sub("-+", "-", suggested) == name, "%s is suggested as name for the model %s" % (suggested, model))
    check(screen.has("letters, digits and hyphens"), "there is no hint about the characters of a name")
    before = app.ids()
    app.create_request("phone-one")
    new = app.ids() - before
    check(len(new) == 1, "the page shows a request, and these new files exist: %s" % sorted(new))
    request = new.pop()
    app.see("phone-one", "Send the request to your administrator", "Call the administrator yourself",
            "Read out the code of your device", "type the code of the network", "QR code", "Share", "Copy", DISCARD)
    # Small letters and L instead of 1 are allowed by section 9.1.
    app.type_code("7w2t-k3n7-rlqp-eb95")
    # The time is in the future: it is shown, but not compared with the clock of the device.
    app.open_reply(reply(network=SENT_NAME, created="2035-06-15T12:00:00Z"))
    app.see(SENT_NAME, "stand-in", "10.20.30.3/24", "2035", "use the latest")
    check(app.ids() == before | {request}, "something was stored before Save")
    screen = app.seek(lambda s: s.has(NETWORK_NAME), "the field for the name of the network")
    check(screen.field(NETWORK_NAME).text == SENT_NAME, "the name in the reply is not suggested")
    app.fill({NETWORK_NAME: []})
    check(not device.screen().usable("Save"), "a network without a name can be saved")
    net = Net("net-joined", [])
    app.fill({NETWORK_NAME: [net.name]})
    app.store()
    check(not device.tuns(), "the network was switched on without a question")
    new = app.ids() - before
    check(len(new) == 1 and request not in new, "files after the join: %s" % sorted(new))
    check(file_id(new.pop()) == file_id(request), "the network has not got the id of its request")
    app.press("Switch on")
    wait_until(lambda: device.tun(net.address), 15, "the tun device of the new network")
    app.leave()
    screen = device.wait_screen(lambda s: s.has(net.name) and s.toggle(net.name).checked and s.word("Connected"), 10,
                                "the new network is Connected on the home screen")
    check(not screen.has(OPEN_JOIN), "the request is still on the home screen")


def test_join_code(app):
    """9.4: the name of the network is hidden until its code fits. A wrong code can be corrected."""
    app.open_join(app.with_networks())
    code = device_code(app.create_request())
    before = app.ids()
    app.open_reply(reply(network=SENT_NAME))
    screen = app.seek(lambda s: s.has(NETWORK_CODE) and not s.has(REPLY) or s.button("Compare"),
                      "the page asks for the code of the network")
    not_opened(screen, "without a code")
    check(not any(bare(CODE) in bare(t) for t in screen.texts()), "the page shows the expected code")
    app.see("on a number that you already have", "Never use a code that came with the reply")
    app.compare(WRONG_CODE)
    screen = app.see(NO_FIT, "If it still does not fit, the reply is not from your administrator. Do not continue.")
    not_opened(screen, "with a wrong code")
    check(not any(bare(CODE) in bare(t) for t in screen.texts()), "the page shows the expected code after a wrong one")
    app.compare(code)
    screen = app.see("code of this device")
    not_opened(screen, "with the code of the device")
    check(app.ids() == before, "something was stored without the right code")
    app.compare(CODE)
    app.see(SENT_NAME)
    app.can_be_saved()


def test_join_killed(app):
    """9.3, 9.4: request and typed code survive the end of the process, an opened reply does not."""
    app.open_join(app.with_networks())
    code = device_code(app.create_request())
    app.type_code(CODE)
    app.open_reply(reply(network=SENT_NAME))
    app.see(SENT_NAME)
    app.end_main_process()
    app.launch()
    screen = app.request_page()
    not_opened(screen, "after the end of the process")
    check(device_code(screen) == code, "the page shows another request after the end of the process")
    # The same after a complete end of the app.
    app.stop()
    check(app.open().has(OPEN_JOIN), "the open request is not on the home screen")
    check(device_code(app.to_request()) == code, "the page shows another request after a new start")
    screen = app.seek(lambda s: s.has(NETWORK_CODE), "the field for the code of the network")
    check(bare(screen.field(NETWORK_CODE).text) == bare(CODE), "the typed code is gone")
    app.open_reply(reply(network=SENT_NAME))
    app.see(SENT_NAME)
    app.can_be_saved()


def test_reply_errors(app):
    """9.4: each error has its text, nothing is stored, and the request stays open."""
    device = app.device
    app.open_join(app.with_networks())
    code = device_code(app.create_request())
    app.type_code(CODE)
    before = app.ids()
    for text, message in (("no reply at all", "damaged or incomplete"),
                          ("bokrep1:other_device", "belongs to another request"),
                          ("bokrep1:version", "different versions"),
                          ("bokrep1:other_ca", "signature is wrong"),
                          ("bokrep1:internal", "refused by the stand-in"),
                          ("bokrep1:crash", "ended unexpectedly")):
        app.open_reply(text)
        not_opened(app.see(message), text)
        check(app.ids() == before, text + ": the stored files have changed")
    # A known CA is an error, because none was passed to the library.
    old = set(app.open_reply(reply(network=SENT_NAME, known=True)).texts())
    screen = device.wait_screen(lambda s: set(s.texts()) - old and (s.usable(OPEN_REPLY) or s.button("Save")), 25,
                                "a message about the known CA")
    not_opened(screen, "with a known CA")
    check(app.ids() == before, "with a known CA: the stored files have changed")
    check(device_code(app.to_request()) == code, "the request has changed")
    app.open_reply(reply(network=SENT_NAME))
    app.see(SENT_NAME)
    app.can_be_saved()


def test_join_secrets(app):
    """9.5, 10: nothing of request, reply, codes and keys is in the log or in readable files."""
    device = app.device
    screen = app.with_networks()
    begin = device.shell("date '+%m-%d %H:%M:%S.000'")
    app.open_join(screen)
    code = device_code(app.create_request())
    marks = ["bokreq1:", "bokrep1:", "bokstate1:", "replykeymark", "replyconfigmark", "replypkimark"]
    for one in (code, bare(CODE)):
        marks += [one, "-".join(one[i:i + 4] for i in range(0, 16, 4))]

    def look(moment):
        found = app.places_of(marks)
        check(not found, "%s, there is plain text in: %s" % (moment, found))
        log = device.shell("logcat -d -b all -T '%s'" % begin, timeout=60)
        check(log, "logcat cannot be read")
        for mark in marks:
            lines = [line for line in log.splitlines() if mark in line]
            check(not lines, "%s, %s is in logcat: %s" % (moment, mark, lines[0][:200] if lines else ""))

    app.type_code(CODE)
    app.open_reply("bokrep1:internal")
    app.see("refused by the stand-in")
    app.open_reply(reply("# replyconfigmark", keys="bok1:replykeymark\n",
                         pki={"ca": CA, "cert": "stand-in cert", "key": "replypkimark"}))
    app.can_be_saved()
    look("with an opened reply")
    app.store()
    app.press("Switch on")
    wait_until(lambda: device.tun(JOINED.address), 15, "the tun device of the new network")
    look("after the join")


def test_renew(app):
    """9.3, 9.4: a renewal keeps id, name and excluded apps, and connects a connected network again."""
    device = app.device
    app.with_joined()
    screen = exclude_first_app(app, JOINED)
    tun = app.connect(JOINED, screen)
    device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    ranges = device.uid_ranges(tun, 4)
    before = app.ids()
    app.renew(JOINED)
    check(len(app.ids() - before) == 1, "the request for the renewal is not stored")
    screen = app.see("Read out the code of your device", DISCARD)
    check(not screen.has(NETWORK_CODE), "a renewal asks for the code of the network")
    check(device.tun(JOINED.address) == tun, "the request has touched the connection")
    # "signed_by" makes the stand-in refuse any other CA than the stored one.
    app.open_reply(reply(NEW_ADDRESS_LINE, network=SENT_NAME, created="2035-06-15T12:00:00Z", signed_by=CA))
    screen = app.can_be_saved()
    check(not screen.has(NETWORK_CODE), "a renewal asks for the code of the network after the reply")
    app.store()
    new = wait_until(lambda: device.tun(NEW_ADDRESS), 15, "a tun device with the new settings")
    wait_until(lambda: not device.tun(JOINED.address), 6, "the old tun device is gone")
    wait_until(lambda: device.uid_ranges(new, 4) == ranges, 4, "the same apps are outside the VPN")
    check(app.ids() == before, "files after the renewal: %s" % sorted(app.ids()))
    app.leave()
    screen = device.wait_screen(lambda s: s.has(JOINED.name) and s.toggle(JOINED.name).checked and s.word("Connected"),
                                10, "the network is Connected again, with its old name")
    check(not screen.has(SENT_NAME), "the renewal has changed the name")
    check(not screen.has(OPEN_RENEWAL), "the request is still on the home screen")


def test_renew_other_ca(app):
    """9.4: a reply from another network is refused, and no way around it is offered."""
    app.with_joined()
    file = app.stored[JOINED.name]
    code = device_code(app.renew(JOINED))
    before, digest = app.ids(), app.digest(file)
    for text, what in ((reply(network=SENT_NAME, known=False), "known is false"),
                       (reply(network=SENT_NAME, signed_by="another ca"), "other_ca")):
        app.open_reply(text)
        screen = app.see("does not come from this network", "on a number that you already have")
        not_opened(screen, what)
        for button in ("Delete", JOIN, "Compare"):
            check(not screen.button(button), "%s: the page offers %s" % (what, button))
        check(not screen.has(NETWORK_CODE), what + ": the page asks for a code")
        check(app.ids() == before and app.digest(file) == digest, what + ": the stored files have changed")
        check(device_code(app.to_request(OPEN_RENEWAL)) == code, what + ": the request has changed")


# The following tests run only with --all or by name.


def wait_clipboard_window(device):
    """Newer versions of Android show what was copied in a window that could take the next taps."""
    time.sleep(1)
    wait_until(lambda: "ClipboardOverlay" not in device.shell("dumpsys window windows"), 20,
               "Android hides its window about the clipboard", 1)


def test_join_paste(app):
    """9.3, 9.4: Copy does not contain the code of the device, the code of the network cannot be pasted."""
    device = app.device
    app.open_join(app.with_networks())
    code = device_code(app.create_request())
    app.press("Copy")
    wait_clipboard_window(device)
    device.tap(app.open_reply_page().field(REPLY))
    app.hide_keyboard()
    device.shell("input keyevent 279")  # Paste. This also shows that the key works.
    screen = device.wait_screen(lambda s: "bokreq1:" in s.field(REPLY).text, 6, "the copied request can be pasted")
    check(code not in bare(screen.field(REPLY).text), "Copy contains the code of the device")
    # Better than the request is the right code. Where Ctrl+A is not possible, the request stays copied.
    app.fill({REPLY: [CODE]})
    device.shell("input keycombination 113 29; input keyevent 278")
    wait_clipboard_window(device)

    def try_to_paste(place):
        app.type_code("7")  # The field has the focus.
        device.shell("input keyevent 123 279")
        stays(lambda: bare(device.screen().field(NETWORK_CODE).text) == "7", 2, "a text was pasted " + place)
        app.type_code("")

    app.to_request()
    try_to_paste("before the reply")
    app.open_reply(reply(network=SENT_NAME))
    not_opened(app.seek(lambda s: s.button("Compare") or s.has(NETWORK_CODE) and not s.has(REPLY),
                        "the page asks for the code of the network"), "without a code")
    try_to_paste("after the reply")
    not_opened(device.screen(), "after an attempt to paste")


def test_join_kept(app):
    """9.4: another app, the lock and a rotation keep an opened reply. Back discards it."""
    device = app.device
    app.open_join(app.with_networks())
    code = device_code(app.create_request())
    app.type_code(CODE)
    before = app.ids()
    app.open_reply(reply(network=SENT_NAME))
    app.see(SENT_NAME)

    device.shell("am start -W -a android.settings.SETTINGS")
    device.wait_screen(lambda s: all(n.package != APP for n in s.nodes), 10, "another app is visible")
    app.launch()
    app.see(SENT_NAME)
    app.can_be_saved()
    if device.is_emulator():  # On other devices the lock may need a PIN.
        device.shell("input keyevent KEYCODE_SLEEP")
        wait_until(lambda: "mWakefulness=Awake" not in device.shell("dumpsys power"), 10, "the screen is off")
        device.shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
        app.see(SENT_NAME)

    names = ("accelerometer_rotation", "user_rotation")
    settings = [(name, device.shell("settings get system " + name)) for name in names]

    def wide(screen):
        width, height = screen.size()
        return width > height

    was = wide(device.screen())
    turned = True
    try:
        rotation = settings[1][1] if settings[1][1] in ("0", "1", "2", "3") else "0"
        device.shell("settings put system accelerometer_rotation 0; settings put system user_rotation %d"
                     % ((int(rotation) + 1) % 4))
        try:
            device.wait_screen(lambda s: wide(s) != was, 10, "the screen has turned")
        except Fail:
            turned = False
        app.see(SENT_NAME)
        app.can_be_saved()
    finally:
        for name, value in settings:
            device.shell("settings delete system " + name if value in ("null", "") else
                         "settings put system %s %s" % (name, shlex.quote(value)))
    app.see(SENT_NAME)

    app.press("Back")
    screen = app.to_request()
    check(device_code(screen) == code and app.ids() == before, "Back has changed the request")
    not_opened(app.open_reply_page(), "after Back")
    if not turned:
        raise Skip("the screen did not turn, everything else is right")


def tap_notification(app, text):
    """Opens the notification area and taps the notification with this text, which can be the name of a connected network."""
    device = app.device
    device.shell("cmd statusbar expand-notifications")

    def find(screen):
        shade = [n for n in screen.nodes if n.package == "com.android.systemui"]
        found = [n for n in shade if text in n.text] or [n for n in shade if n.text == "Bok"]
        return found[0] if found else None

    try:
        node = find(device.wait_screen(find, 8, "the notification"))
    except Fail:
        device.shell("cmd statusbar collapse")
        raise Skip("the notification could not be found in the notification area") from None
    device.tap(node)
    device.wait_screen(lambda s: any(n.package == APP for n in s.nodes), 10, "the notification opens the app")


def test_join_notification(app):
    """9.4: the notification of a network leads to the one instance of the app, with the opened reply."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA))
    app.open_join(device.screen())
    app.create_request()
    app.type_code(CODE)
    app.open_reply(reply(network=SENT_NAME))
    app.see(SENT_NAME)
    for place in ("over the app", "over the start screen"):
        if place == "over the start screen":
            device.shell("input keyevent KEYCODE_HOME")
            device.wait_screen(lambda s: all(n.package != APP for n in s.nodes), 10, "the start screen is visible")
        tap_notification(app, ALPHA.name)
        app.see(SENT_NAME)
        app.can_be_saved()
        try:
            wait_until(lambda: len(app.instances()) == 1, 4, "one instance")
        except Fail:
            raise Fail("there is not one instance of the app %s, but: %s" % (place, app.instances())) from None
    check(device.tun(ALPHA.address), "the connection has ended")


def test_join_screenshots(app):
    """9.5: every page for joining blocks screenshots."""
    device = app.device
    screen = app.with_networks()
    if device.picture_is_blank():
        raise Skip("a screenshot of the home screen is blank as well, so there is nothing to compare")

    def blocked(page):
        wait_until(device.picture_is_blank, 4, "the screenshot is blank: " + page)

    app.open_join(screen)
    blocked("name of the device")
    app.create_request()
    blocked("request")
    app.open_reply_page()
    blocked("reply")
    app.open_reply(reply(network=SENT_NAME))
    app.compare(CODE)
    app.see(SENT_NAME)
    blocked("content of the reply")
    app.leave()
    wait_until(lambda: not device.picture_is_blank(), 4, "the home screen can be photographed again")


def test_join_confirm(app):
    """9.4: the statements of the import must be confirmed, and an existing name is pointed out."""
    device = app.device
    app.open_join(app.with_networks(ALPHA))
    before = app.ids()
    digest = app.digest(app.stored[ALPHA.name])
    app.create_request()
    app.type_code(CODE)
    app.open_reply(reply(FULL.lines[1], network=SENT_NAME))
    app.see("full-phone", FULL.address, "0.0.0.0/0", "192.0.2.53", "warning-of-full", *FULL.confirm)
    app.seek(lambda s: s.has(NETWORK_NAME), "the field for the name of the network")
    app.fill({NETWORK_NAME: [ALPHA.name]})
    app.see("This is another one")
    for text in FULL.confirm:
        check(not device.screen().usable("Save"), "Save can be used without: " + text)
        screen = app.see(text)
        check(not screen.toggle(text).checked, "already confirmed: " + text)
        device.tap(screen.toggle(text))
    app.store()
    check(len(app.ids() - before) == 1 and before <= app.ids(), "files after the join: %s" % sorted(app.ids()))
    check(app.digest(app.stored[ALPHA.name]) == digest, "the network with the same name has changed")


def test_reply_refused(app):
    """9.4: a content that the check refuses is not stored. It can be checked again."""
    device = app.device
    app.open_join(app.with_networks())
    code = device_code(app.create_request())
    app.type_code(CODE)
    before = app.ids()
    app.open_reply(reply(check_line("check", ["0.0.0.0/0"], mtu=1279)))
    screen = app.see("1280", "new reply")
    check(not screen.usable("Save"), "a full tunnel with a small MTU can be saved")
    check(device_code(app.to_request()) == code and app.ids() == before, "the refusal has changed the request")

    # The certificate becomes valid after some seconds, as if the clock was set.
    def clock():
        return int(device.shell("date +%s"))

    begin = clock() + 25
    app.open_reply(reply("#valid-from %d" % begin))
    screen = app.seek(lambda s: s.usable("Check again") or s.usable("Save"), "an answer of the check")
    if screen.usable("Save"):
        check(clock() >= begin, "a certificate that is not valid yet can be saved")
        raise Skip("the device is too slow, the certificate was already valid")
    app.see("not valid yet", "new reply")
    check(app.ids() == before, "something was stored after a refusal")
    wait_until(lambda: clock() > begin, 40, "the certificate is valid")
    app.press("Check again")
    app.can_be_saved()
    app.store()
    check(len(app.ids() - before) == 1, "the network was not stored after the second check")


def test_request_refused(app):
    """9.1, 9.3: without a request from the library nothing is stored, and it can be tried again."""
    device = app.device
    app.open_join(app.with_networks())
    before = app.ids()
    app.fill({DEVICE_NAME: ["crash"]})
    old = set(app.press(CREATE).texts())
    screen = device.wait_screen(lambda s: set(s.texts()) - old and s.usable(CREATE), 25, "a message about the crash")
    check(not device_code(screen) and app.ids() == before, "a request exists after the crash")
    # The field may stop at 64 characters, the button may be off, or the library refuses the name.
    app.enter(screen.field(DEVICE_NAME), ["n" * 65])
    screen = device.screen()
    if len(screen.field(DEVICE_NAME).text) > 64 and screen.usable(CREATE):
        old = set(app.press(CREATE).texts())
        screen = device.wait_screen(lambda s: set(s.texts()) - old and s.usable(CREATE), 25,
                                    "a message about the long name")
        check(not device_code(screen), "there is a request with a name of 65 characters")
    check(app.ids() == before, "something was stored for a name of 65 characters")
    app.create_request("phone-two")
    app.see("phone-two")


def test_request_questions(app):
    """9.2, 9.3: a request is replaced or discarded only after a question."""
    device = app.device
    app.open_join(app.with_networks())
    before = app.ids()
    code = device_code(app.create_request())
    request = app.ids() - before

    def ask_to_replace():
        """Returns whether the question came already before the name."""
        app.choose(app.leave(), ASK)
        screen = device.wait_screen(lambda s: s.button("Replace") or s.has(DEVICE_NAME), 10, "the page or a question")
        if screen.button("Replace"):
            return True
        app.press(CREATE)
        device.wait_screen(lambda s: s.button("Replace"), 25, "a question before the request is replaced")
        return False

    ask_to_replace()
    check(app.ids() - before == request, "the request was replaced before the answer")
    app.press("Cancel")
    app.leave()
    check(device_code(app.to_request()) == code, "the request was replaced in spite of Cancel")
    early = ask_to_replace()
    app.press("Replace")
    new = device_code(app.create_request() if early else app.request_page())
    check(new != code, "the request was not replaced")
    replaced = app.ids() - before
    check(len(replaced) == 1 and replaced != request, "files after the replacement: %s" % sorted(replaced))

    app.press(DISCARD)
    device.wait_screen(lambda s: s.button("Cancel"), 5, "a question before the request is discarded")
    check(app.ids() - before == replaced, "the request was discarded before the answer")
    app.press("Cancel")
    check(device_code(app.request_page()) == new, "the request has changed in spite of Cancel")
    app.press(DISCARD)
    screen = device.wait_screen(lambda s: s.button("Cancel"), 5, "a question before the request is discarded")
    device.tap(screen.button(DISCARD))
    wait_until(lambda: app.ids() == before, 5, "the request is discarded")
    check(not app.leave().has(OPEN_JOIN), "the discarded request is still on the home screen")


def test_request_gone(app):
    """9.4: nothing is stored if the request does not exist any more."""
    device = app.device
    app.open_join(app.with_networks())
    before = app.ids()
    app.create_request()
    request = (app.ids() - before).pop()
    app.type_code(CODE)
    app.open_reply(reply())
    app.can_be_saved()
    device.as_app("rm " + shlex.quote(request))
    app.press("Save")
    screen = app.see("Nothing was stored")
    check(not screen.has(READY) and app.ids() == before, "a network was stored without its request")


def test_request_remains(app):
    """9.2: a request whose result was stored is deleted at the next start."""
    device = app.device
    copy = "request.test"

    def finish(before, answer, home_text):
        """Stores the result, and brings the request back as if the app had crashed before its deletion."""
        request = (app.ids() - before).pop()
        app.open_reply(answer)
        app.can_be_saved()
        device.as_app("cp %s %s" % (shlex.quote(request), copy))
        app.store()
        stored = app.ids()
        check(request not in stored, "the request still exists after the end")
        app.stop()
        device.as_app("cp %s %s" % (copy, shlex.quote(request)))
        check(request in app.ids(), "the test could not bring the request back")
        app.open()
        wait_until(lambda: app.ids() == stored, 6, "the finished request is deleted, and nothing else")
        screen = device.wait_screen(lambda s: on_home(s) and s.has(JOINED.name), 6, "the network on the home screen")
        check(not screen.has(home_text), "the finished request is still on the home screen")

    try:
        app.open_join(app.with_networks())
        before = app.ids()
        app.create_request()
        app.type_code(CODE)
        finish(before, reply(), OPEN_JOIN)
        before = app.ids()
        app.renew(JOINED)
        finish(before, reply(), OPEN_RENEWAL)
    finally:
        device.as_app("rm -f " + copy)


def test_renew_off(app):
    """9.4: a renewal does not connect a network that is off. Equal times are no reason to ask."""
    device = app.device
    app.with_joined()
    app.renew(JOINED)
    app.open_reply(reply(NEW_ADDRESS_LINE))
    screen = app.seek(lambda s: s.usable("Save") or s.button("No"), "the content of the reply")
    check(not screen.button("No"), "the page asks although the times are equal")
    app.store()
    stays(lambda: not device.tuns() and not app.wish(), 4, "the renewal has connected the network")
    screen = app.leave()
    check(not screen.toggle(JOINED.name).checked, "the switch is on after the renewal")
    app.switch(JOINED, True, screen)
    wait_until(lambda: device.tun(NEW_ADDRESS), 15, "a tun device with the new settings")


def test_renew_older(app):
    """9.4: an older reply leads to a question. No keeps network and request."""
    app.with_joined()
    file = app.stored[JOINED.name]
    code = device_code(app.renew(JOINED))
    before, digest = app.ids(), app.digest(file)
    older = reply(NEW_ADDRESS_LINE, created="2025-06-15T12:00:00Z")

    def ask():
        app.open_reply(older)
        app.see("2025", "2026")
        screen = app.seek(lambda s: s.button("No"), "the question about the older reply")
        check(not screen.usable("Save"), "an older reply can be saved without an answer")

    ask()
    app.press("No")
    check(device_code(app.to_request(OPEN_RENEWAL)) == code, "the request has changed after No")
    check(app.ids() == before and app.digest(file) == digest, "the stored files have changed after No")
    ask()
    app.press("Use the older ones")
    app.store()
    check(app.digest(file) != digest, "the older settings were not stored")


def test_renew_refused_start(app):
    """5.1, 9.4: if the start refuses the new settings, the old node goes on and the reason is shown."""
    device = app.device
    tun = app.connect(JOINED, app.with_joined())
    device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    # The number of a tun device differs from that of a former one with the same name.
    old, pid = device.table(tun), device.pid(VPN)
    app.renew(JOINED)
    app.open_reply(reply(OTHER_ROUTES.lines[1]))
    app.can_be_saved()
    app.store()
    app.leave()
    device.wait_screen(lambda s: s.button("Dismiss") and s.toggle(JOINED.name).checked, 15,
                       "a reason, and the network is still on")

    def goes_on():
        now = device.tun(JOINED.address)
        return now and device.table(now) == old

    stays(goes_on, 3, "the old node has not gone on")
    check(device.pid(VPN) == pid, "the VPN process has changed")
    check(device.targets(tun, 4) == {"10.20.30.0/24"}, "routes that nobody has confirmed")
    check(app.wish(), "there is no wish while the old node runs")


def test_renew_without_ca(app):
    """9.4: a network without a stored CA cannot be renewed, and the page says what to do."""
    app.with_networks(ALPHA)
    before = app.ids()
    app.open_page(ALPHA)
    app.press(RENEW)
    screen = app.see("as a new one")
    check(not screen.usable(CREATE), "a request can be created without a CA")
    check(app.ids() == before, "a request was stored")


def test_delete_with_request(app):
    """9.2: deleting a network also deletes its open request."""
    device = app.device
    app.with_joined(ALPHA)
    file = app.stored[JOINED.name]
    before = app.ids()
    app.renew(JOINED)
    check(len(app.ids() - before) == 1, "the request is not stored")
    screen = app.leave()
    check(screen.has(OPEN_RENEWAL), "the open request is not on the home screen")
    app.open_page(JOINED)
    app.press("Delete")
    screen = device.wait_screen(lambda s: s.button("Cancel"), 5, "a question before the network is deleted")
    device.tap(screen.button("Delete"))
    wait_until(lambda: app.ids() == before - {file}, 6, "network and request are deleted, and nothing else")
    screen = app.home()
    check(not screen.has(OPEN_RENEWAL) and not screen.has(JOINED.name), "the home screen still shows the network")


# Joining with an invitation


def not_invited(app, screen, what):
    """Section 9.7: the first page again, with the camera off, and nothing of the invitation."""
    check(not shows_result(screen) and not screen.has(SENT_NAME), what + ": the content is shown")
    for button in ("Join", "Update", "Continue"):
        check(not screen.button(button), "%s: the page offers %s" % (what, button))
    check(screen.usable(FILE), what + ": no other file can be opened")
    if not screen.has("camera cannot be used"):
        check(screen.usable(SCAN_AGAIN), "%s: the page does not offer %s" % (what, SCAN_AGAIN))
    check(not app.device.tuns(), what + ": a network was connected")


def test_invite(app):
    """8, 9.7: a protected file, with a wrong and the right password. The network is stored and connected at once."""
    device = app.device
    screen = app.with_networks()
    check(not screen.has(INVITED.name), "the test needs a new name")
    before = app.ids()
    device.tap(screen.button(JOIN))
    screen = device.wait_screen(lambda s: s.button(SCAN), 10, "the ways to join")
    check(screen.button(ASK) and screen.button(IMPORT), "one of the three ways to join is missing")
    device.tap(screen.button(SCAN))
    screen = app.first_page()
    check(not any("EditText" in n.kind for n in screen.nodes), "an invitation can be typed or pasted")
    app.pick(app.put_file(invitation(INVITED_LINE, network=INVITED.name, created="2035-06-15T12:00:00Z")))
    app.password_page()
    screen = app.see("on a number that you already have", "Never use a password that came with the file")
    check(not screen.has(INVITED.name), "the name of the network is shown without the password")
    for _ in range(2):
        app.type_password(WRONG_PASSWORD)
        screen = app.see(NO_FIT)
        check(not shows_result(screen) and not screen.has(INVITED.name), "a wrong password shows the content")
        check(app.ids() == before, "a wrong password has changed the stored files")
    # Section 14.2 of the library: spaces, small letters, and O and L instead of 0 and 1 are allowed.
    app.type_password("9xk4 tt7m2hpv-codl")
    app.result_page()
    screen = app.see("Join %s?" % INVITED.name, "invited-phone", INVITED.address, "2030", "192.0.2.0/24",
                     "directly from your administrator")
    check(not any("EditText" in n.kind for n in screen.nodes), "the page asks for a name although that in the invitation is free")
    check(not screen.has(KNOWN) and not screen.has(SAME_NAME), "a new network is taken for a known one")
    check(app.ids() == before and not device.tuns(), "something was stored or connected before Join")
    app.press("Join")
    tun = wait_until(lambda: device.tun(INVITED.address), 15, "the tun device of the new network")
    check("192.0.2.0/24" in device.targets(tun, 4), "the route of the invitation is missing")
    new = app.ids() - before
    check(len(new) == 1 and before <= app.ids(), "files after the join: %s" % sorted(new))
    app.leave()
    screen = device.wait_screen(lambda s: s.has(INVITED.name) and s.toggle(INVITED.name).checked and s.word("Connected"), 10,
                                "the new network is Connected on the home screen")
    check(not screen.has(OPEN_JOIN), "there is a request on the home screen")


def test_invite_file_refused(app):
    """9.7: a file without protection is refused, also with the known CA. The refusal stays, and another file can follow."""
    app.open_scan(app.with_joined())
    before = app.ids()
    for ca in (FOREIGN_CA, CA):
        app.pick(app.put_file(invitation(password=None, ca=ca, network=SENT_NAME)))
        screen = app.see("not protected with a password", "Do not use it", "Ask your administrator for a new invitation")
        check(not screen.has(PROTECTED), "the page asks for a password")
        not_invited(app, screen, "an open file")
        time.sleep(2)
        check(app.device.screen().has("not protected with a password"), "the refusal has disappeared by itself")
        check(app.ids() == before, "an open file has changed the stored files")
    app.pick(app.put_file(invitation(network=INVITED.name)))
    screen = app.password_page()
    check(not screen.has("not protected with a password"), "the refusal is still there with the next file")
    app.type_password(PASSWORD)
    app.result_page()


def test_invite_errors(app):
    """9.7: each error has its text and leads back to the first page. Nothing is stored."""
    app.open_scan(app.with_networks())
    before = app.ids()
    for text, messages in (
            ("no invitation at all", ("damaged or incomplete",)),
            ("bokreq1:standin", ("not an invitation",)),
            ("bokinv1:version", ("different versions",)),
            ("bokrep1:standin", ("not an invitation",)),
            (invitation(refuse="other_ca"), ("signature is wrong", "on a number that you already have")),
            (invitation(refuse="internal"), ("refused by the stand-in",)),
            (invitation(refuse="crash"), ("ended unexpectedly",)),
            (invitation(refuse="ca"), ("refused by the stand-in",))):
        app.pick(app.put_file(text))
        if text.startswith("bokinv1:eyJ"):
            app.type_password(PASSWORD)
        what = messages[0]
        not_invited(app, app.see(*messages), what)
        check(app.ids() == before, what + ": the stored files have changed")


def test_invite_statements(app):
    """9.7, 8.1: the page shows everything that the network carries. There is nothing to confirm but the button."""
    device = app.device
    app.invited(app.with_networks(), invitation(FULL.lines[1], network=INVITED.name))
    screen = app.see("full-phone", FULL.address, "2031", "0.0.0.0/0", "192.0.2.0/24", "192.0.2.53", "warning-of-full",
                     "Block connections without VPN", *FULL.confirm)
    check(not any(n.checkable for n in screen.nodes), "there is a check box")
    names = [t for t in screen.texts() if ALL_NAMES in t]
    check(any("192.0.2.53" in t for t in names), "the statement about names does not contain the server")
    app.press("Join")
    tun = wait_until(lambda: device.tun(FULL.address), 15, "the tun device of the new network")
    check("default" in device.targets(tun, 4), "the network does not carry all traffic")
    app.invited(app.leave(), invitation(check_line("check", ["0.0.0.0/0"]), network="net-without-dns"))
    screen = app.see(ALL_TRAFFIC, "Names are looked up outside the VPN")
    check(not screen.has(ALL_NAMES), "the page claims: " + ALL_NAMES)
    app.invited(app.leave(), invitation(check_line("check", [], ["203.0.113.53"]), network="net-other-dns"))
    screen = app.see(ALL_NAMES, "outside this network", "203.0.113.53")
    check(not screen.has(ALL_TRAFFIC), "the page claims: " + ALL_TRAFFIC)


def test_invite_update(app):
    """9.7: an update keeps id, name and excluded apps, replaces the rest, and connects a connected network again."""
    device = app.device
    app.with_only_joined()
    screen = exclude_first_app(app, JOINED)
    tun = app.connect(JOINED, screen)
    screen = device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    ranges = device.uid_ranges(tun, 4)
    before, file = app.ids(), app.stored[JOINED.name]
    digest = app.digest(file)
    app.invited(screen, invitation(check_line("check", ["198.51.100.0/24"]), ca=CA, network=SENT_NAME, created="2035-06-15T12:00:00Z"))
    screen = app.see(KNOWN, UPDATE_JOINED + "?", ADD, "198.51.100.0/24")
    check(screen.toggle(UPDATE_JOINED).checked and not screen.toggle(ADD).checked, "the update is not preselected")
    check(not screen.has(REPLACE), "the page asks although device and time fit")
    check(not screen.has(INCOMPARABLE), "the page claims that a network could not be compared")
    check(app.digest(file) == digest and device.tun(JOINED.address) == tun, "something has changed before Update")
    app.press("Update")
    wait_until(lambda: any("198.51.100.0/24" in device.targets(name, 4) for name in device.tuns()), 15,
               "a tun device with the new route")
    wait_until(lambda: len(device.tuns()) == 1, 6, "the old tun device is gone")
    new = device.tun(JOINED.address)
    wait_until(lambda: device.uid_ranges(new, 4) == ranges, 4, "the same apps are outside the VPN")
    check(app.ids() == before and app.digest(file) != digest, "files after the update: %s" % sorted(app.ids()))
    app.leave()
    screen = device.wait_screen(lambda s: s.has(JOINED.name) and s.toggle(JOINED.name).checked and s.word("Connected"), 10,
                                "the network is Connected again, with its old name")
    check(not screen.has(SENT_NAME), "the update has changed the name")


def test_invite_other_device(app):
    """9.7: another name or address of the device is shown and needs the check box. Another choice clears it."""
    device = app.device
    home = app.with_joined()
    file, before = app.stored[JOINED.name], app.ids()
    digest = app.digest(file)
    other = invitation(device_line("other-phone", "10.20.30.9/24"), ca=CA)
    for line, texts in ((device_line("other-phone", JOINED.address), ("other-phone", "stand-in", "10.20.30.3")),
                        (device_line("stand-in", "10.20.30.9/24"), ("stand-in", "10.20.30.9", "10.20.30.3"))):
        app.invited(home, invitation(line, ca=CA))
        app.see("This invitation is for the device", "Until now, this device is", *texts)
        screen = app.see(REPLACE)
        check(not screen.toggle(REPLACE).checked and not screen.usable("Update"), "%s and %s: Update needs no check box" % texts[:2])
        home = app.leave()
    app.invited(home, other)
    app.see("other-phone", "stand-in", "10.20.30.9", "10.20.30.3")
    device.tap(app.see(REPLACE).toggle(REPLACE))
    screen = app.seek(lambda s: s.usable("Update"), "Update after the check box")
    device.tap(screen.toggle(ADD))
    screen = device.wait_screen(lambda s: not s.has(REPLACE) and s.toggle(ADD).checked, 5, "another network needs no check box")
    device.tap(screen.toggle(UPDATE_JOINED))
    screen = device.wait_screen(lambda s: s.has(REPLACE) and s.toggle(UPDATE_JOINED).checked, 5, "the check box again")
    check(not screen.toggle(REPLACE).checked and not screen.usable("Update"), "the check box survives another choice")
    check(app.digest(file) == digest and app.ids() == before, "something was stored before Update")
    device.tap(screen.toggle(REPLACE))
    app.press("Update")
    wait_until(lambda: app.digest(file) != digest, 10, "the update is stored")
    check(app.ids() == before, "files after the update: %s" % sorted(app.ids()))
    # The new name and address are those of this device now.
    app.invited(app.leave(), other)
    app.seek(lambda s: s.usable("Update"), "Update for the same device")
    check(not device.screen().has(REPLACE), "the name and the address of the update were not stored")


def test_invite_older(app):
    """9.7: for an invitation older than the settings both times are shown, and Update needs the check box."""
    device = app.device
    app.invited(app.with_joined(), invitation(ca=CA, created="2025-06-15T12:00:00Z"))
    file = app.stored[JOINED.name]
    digest = app.digest(file)
    app.see("This invitation was made on", "2025", "2026")
    screen = app.see(REPLACE)
    check(not screen.has("This invitation is for the device"), "the page claims that it is for another device")
    check(not screen.toggle(REPLACE).checked and not screen.usable("Update"), "older settings can be stored without the check box")
    device.tap(screen.toggle(REPLACE))
    app.press("Update")
    wait_until(lambda: app.digest(file) != digest, 10, "the older settings are stored")


def test_invite_foreign(app):
    """9.7: another CA is another network, also with the same name. A name in use or an empty one is not accepted."""
    device = app.device
    home = app.with_joined()
    file, before = app.stored[JOINED.name], app.ids()
    digest = app.digest(file)
    app.invited(home, invitation(INVITED_LINE, network=JOINED.name))
    screen = app.see(SAME_NAME)
    check(not screen.has(KNOWN) and not screen.has(UPDATE_JOINED), "a foreign invitation can update the network")
    check(only_field(screen).text == "", "the field for the name is not empty")
    check(not screen.usable("Join"), "Join can be used without a name")
    for name in (JOINED.name, JOINED.name.upper()):
        check(not app.name_invited(name).usable("Join"), "the name in use is accepted: " + name)
    app.name_invited(INVITED.name)
    app.press("Join")
    wait_until(lambda: device.tun(INVITED.address), 15, "the tun device of the new network")
    check(len(app.ids() - before) == 1 and before <= app.ids(), "files after the join: %s" % sorted(app.ids()))
    check(app.digest(file) == digest, "the network with the same name has changed")
    # Without a name in the invitation.
    app.invited(app.leave(), invitation(NEW_ADDRESS_LINE, network="", ca="third ca"))
    screen = device.screen()
    check(not screen.has(SAME_NAME) and only_field(screen).text == "", "a missing name counts as one in use")
    check(not screen.usable("Join"), "a network without a name can be joined")
    app.name_invited("net-named")
    app.press("Join")
    wait_until(lambda: device.tun(NEW_ADDRESS), 15, "the tun device of the network without a name")
    app.leave()
    device.wait_screen(lambda s: s.has("net-named") and s.has(INVITED.name) and s.has(JOINED.name), 10, "all three networks")


def test_invite_choice(app):
    """9.7: a known network can be added again. With several that fit, the name of the device preselects one, or none."""
    device = app.device
    home = app.with_joined()
    file, before = app.stored[JOINED.name], app.ids()
    digest = app.digest(file)
    second = "net-second"
    app.invited(home, invitation(device_line("second-phone", "10.20.30.9/24"), ca=CA))
    device.tap(app.see(KNOWN, ADD).toggle(ADD))
    screen = app.see(SAME_NAME)
    check(only_field(screen).text == "" and not screen.usable("Join"), "the name in use is accepted")
    app.name_invited(second)
    app.press("Join")
    wait_until(lambda: device.tun("10.20.30.9/24"), 15, "the tun device of the added network")
    check(len(app.ids() - before) == 1 and app.digest(file) == digest, "files after adding: %s" % sorted(app.ids()))

    for name, address, chosen in (("second-phone", "10.20.30.9/24", second), ("stand-in", JOINED.address, JOINED.name)):
        app.invited(app.leave(), invitation(device_line(name, address), ca=CA))
        screen = app.see("Update " + second, UPDATE_JOINED, ADD)
        for choice in ("Update " + second, UPDATE_JOINED, ADD):
            check(screen.toggle(choice).checked == (choice == "Update " + chosen), "%s: wrong preselection of %s" % (name, choice))
        app.seek(lambda s: s.usable("Update"), "Update for " + chosen)
    app.invited(app.leave(), invitation(device_line("third-phone", "10.20.30.10/24"), ca=CA))
    screen = app.see("Update " + second, UPDATE_JOINED, ADD)
    for choice in ("Update " + second, UPDATE_JOINED, ADD):
        check(not screen.toggle(choice).checked, "preselected although nothing decides: " + choice)
    check(not screen.usable("Update") and not screen.usable("Join"), "the button can be used without a choice")
    device.tap(screen.toggle(UPDATE_JOINED))
    screen = app.see(REPLACE)
    check(not screen.usable("Update"), "Update can be used for another device")


def test_invite_connected(app):
    """9.7: the page names the network that will be disconnected, and says that one could not be compared."""
    device = app.device
    home = app.with_networks(ALPHA)  # It was imported without a CA.
    app.connect(ALPHA, home)
    app.invited(device.screen(), invitation(INVITED_LINE, network=INVITED.name))
    app.see(ALPHA.name + " will be disconnected", INCOMPARABLE)
    check(device.tun(ALPHA.address), "the network was disconnected before Join")
    app.press("Join")
    wait_until(lambda: [a for t in device.tuns().values() for a in t if "." in a] == [INVITED.address], 15,
               "only the tun device of the new network")
    app.leave()
    device.wait_screen(lambda s: s.toggle(INVITED.name).checked and not s.toggle(ALPHA.name).checked, 8,
                       "the switches show the new network")


def test_invite_check_refused(app):
    """9.7: what an import refuses is not stored. It can be checked again."""
    device = app.device
    home = app.with_networks()
    before = app.ids()
    for line, message in ((check_line("check", ["0.0.0.0/0"], mtu=1279), "1280"), ("#crash check", "ended unexpectedly")):
        app.open_scan(home)
        app.pick(app.put_file(invitation(line, network=INVITED.name)))
        app.type_password(PASSWORD)
        screen = app.see(message, "Check again", SCAN_AGAIN)
        check(not screen.usable("Join") and app.ids() == before and not device.tuns(), message + ": the network can be joined")
        home = app.leave()

    # The certificate becomes valid after some seconds, as if the clock was set.
    def clock():
        return int(device.shell("date +%s"))

    begin = clock() + 45
    app.open_scan(home)
    app.pick(app.put_file(invitation("#valid-from %d" % begin, network=INVITED.name)))
    app.type_password(PASSWORD)
    screen = app.seek(lambda s: s.usable("Check again") or s.usable("Join"), "an answer of the check")
    if screen.usable("Join"):
        check(clock() >= begin, "a certificate that is not valid yet can be used")
        raise Skip("the device is too slow, the certificate was already valid")
    app.see("not valid yet")
    check(app.ids() == before, "something was stored after a refusal")
    wait_until(lambda: clock() > begin, 60, "the certificate is valid")
    app.press("Check again")
    app.press("Join")
    wait_until(lambda: device.tun(JOINED.address), 15, "the tun device after the second check")
    check(len(app.ids() - before) == 1, "the network was not stored after the second check")


def test_invite_back(app):
    """9.7: Back discards password and invitation, and the camera stays off."""
    device = app.device
    app.open_scan(app.with_networks())
    before = app.ids()
    text = invitation(network=SENT_NAME)

    def by_button():
        app.press("Back")

    def by_key():
        # If the keyboard is there, Android closes it first.
        shown = "mInputShown=true" in device.shell("dumpsys input_method")
        device.shell("input keyevent KEYCODE_BACK")
        if shown:
            time.sleep(1)
            device.shell("input keyevent KEYCODE_BACK")

    for back in (by_button, by_key):
        app.pick(app.put_file(text))
        app.enter(app.password_page().field("Password"), [PASSWORD])
        back()
        not_invited(app, app.first_page(), "Back from the password")
        app.pick(app.put_file(text))
        check(not only_field(app.password_page()).text, "the password is still there after Back")
        app.type_password(PASSWORD)
        app.result_page()
        back()
        not_invited(app, app.first_page(), "Back from the content")
        check(app.ids() == before, "Back has stored something")
    screen = app.open_scan(app.leave())
    check(not screen.has(PROTECTED) and not screen.has(SENT_NAME), "something is left after leaving the pages")


def test_invite_killed(app):
    """9.7: neither the invitation nor its password is in Android's saved state."""
    device = app.device
    app.open_scan(app.with_networks())
    before = app.ids()
    text = invitation(network=SENT_NAME)

    def end(what):
        app.end_main_process()
        app.launch()
        screen = device.wait_screen(lambda s: any(n.package == APP and n.text for n in s.nodes), 15, "the app after its end")
        time.sleep(1)
        screen = device.screen()
        check(not shows_result(screen) and not screen.has(SENT_NAME), what + ": the content has survived the end of the process")
        check(not screen.has(PROTECTED), what + ": the invitation has survived the end of the process")
        check(not any("EditText" in n.kind and n.text for n in screen.nodes), what + ": there is an input after the end of the process")
        check(app.ids() == before and not device.tuns(), what + ": something was stored or connected")

    app.pick(app.put_file(text))
    app.enter(app.password_page().field("Password"), [PASSWORD])
    end("with the password")
    app.invited(app.leave(), text)
    end("with the content")


def test_invite_secrets(app):
    """9.5, 9.7, 10: nothing of the invitation, its password and its keys is in the log or in readable files."""
    device = app.device
    screen = app.with_networks()
    marks = ["bokinv1:", "invitekeymark", "inviteconfigmark", "invitepkimark"]
    for one in (PASSWORD, WRONG_PASSWORD):
        marks += [one, bare(one), one.lower()]
    text = invitation(INVITED_LINE, "# inviteconfigmark", network=INVITED.name, keys="bok1:invitekeymark\n",
                      pki={"ca": FOREIGN_CA, "cert": "stand-in cert", "key": "invitepkimark"})
    name = app.put_file(text)
    # The invitation as it is written, too.
    marks.append(text[len("bokinv1:"):][:60])
    begin = device.shell("date '+%m-%d %H:%M:%S.000'")

    def look(moment):
        found = app.places_of(marks)
        check(not found, "%s, there is plain text in: %s" % (moment, found))
        log = device.shell("logcat -d -b all -T '%s'" % begin, timeout=60)
        check(log, "logcat cannot be read")
        for mark in marks:
            lines = [line for line in log.splitlines() if mark in line]
            check(not lines, "%s, %s is in logcat: %s" % (moment, mark, lines[0][:200] if lines else ""))

    app.open_scan(screen)
    app.pick(name)
    app.type_password(WRONG_PASSWORD)
    app.see(NO_FIT)
    look("after a wrong password")
    app.type_password(PASSWORD)
    app.result_page()
    look("with the content on the screen")
    app.press("Join")
    wait_until(lambda: device.tun(INVITED.address), 15, "the tun device of the new network")
    look("after the join")


def test_invite_update_off(app):
    """9.7: an update does not connect a network that is off. Equal times are no reason to ask."""
    device = app.device
    app.invited(app.with_joined(), invitation(check_line("check", ["198.51.100.0/24"]), ca=CA))
    file = app.stored[JOINED.name]
    digest = app.digest(file)
    check(not app.device.screen().has(REPLACE), "the page asks although device and time are the same")
    app.press("Update")
    wait_until(lambda: app.digest(file) != digest, 10, "the update is stored")
    stays(lambda: not device.tuns() and not app.wish(), 4, "the update has connected the network")
    screen = app.leave()
    check(not screen.toggle(JOINED.name).checked, "the switch is on after the update")
    tun = app.connect(JOINED, screen)
    check("198.51.100.0/24" in device.targets(tun, 4), "the network has the old settings")


def test_invite_request_stays(app):
    """9.7, 9.2: an open request for the same network stays open after an update, also after a new start."""
    app.with_joined()
    file = app.stored[JOINED.name]
    code = device_code(app.renew(JOINED))
    before, digest = app.ids(), app.digest(file)
    app.invited(app.leave(), invitation(ca=CA))
    app.press("Update")
    wait_until(lambda: app.digest(file) != digest, 10, "the update is stored")
    app.leave()
    app.stop()
    check(app.open().has(OPEN_RENEWAL), "the open request is not on the home screen any more")
    check(app.ids() == before, "files after the update: %s" % sorted(app.ids()))
    check(device_code(app.to_request(OPEN_RENEWAL)) == code, "the request has changed")


def test_invite_screenshots(app):
    """9.5: every page for invitations blocks screenshots."""
    device = app.device
    screen = app.with_networks()
    if device.picture_is_blank():
        raise Skip("a screenshot of the home screen is blank as well, so there is nothing to compare")

    def blocked(page):
        wait_until(device.picture_is_blank, 4, "the screenshot is blank: " + page)

    app.open_scan(screen)
    blocked("first page")
    app.pick(app.put_file(invitation(network=INVITED.name)))
    app.password_page()
    blocked("password")
    app.type_password(PASSWORD)
    app.result_page()
    blocked("content of the invitation")
    app.leave()
    wait_until(lambda: not device.picture_is_blank(), 4, "the home screen can be photographed again")


# Names of hosts. Networks without a word about names are those of the tests above.


def import_result(app, *lines, first=False):
    """Checks this configuration on the import page, and returns the page with the result."""
    if first:
        app.open_import(app.with_networks())
        app.fill({NAME: ["net-page"], CONFIG: ["bok: {}", *lines], KEYS: [KEY]})
    else:
        app.fill({CONFIG: ["bok: {}", *lines]})
    app.tap_check()
    return app.device.wait_screen(lambda s: s.has("lead into this network"), 10, "the result of the check, with the names")


def requires_public(app, zone, button):
    """13.2: for a public zone, the text of its check box takes the place of the sentence about the zone."""
    screen = app.see(BARE % zone, PUBLIC % zone)
    check(not screen.has(ZONE % zone), "the page has both sentences about the zone " + zone)
    return requires(app, PUBLIC % zone, button)


def requires(app, text, button):
    """A statement has a check box of its own, and the button needs it. Confirms it."""
    screen = app.see(text)
    check(any(n.checkable for n in screen.nodes), "there is no check box for: " + text)
    check(not screen.toggle(text).checked, "already confirmed: " + text)
    check(not screen.usable(button), "%s can be used without: %s" % (button, text))
    app.device.tap(screen.toggle(text))
    return app.seek(lambda s: s.usable(button), "%s after the confirmation" % button)


def test_names_import(app):
    """13.2: the import shows zone, bare names, fixed names, DNS. A public zone has a check box, which a change clears."""
    device = app.device
    dns = {"servers": ["10.20.30.9"], "match_domains": ["example.com"]}
    import_result(app, check_line("check", [], dns, names=names_of(printer="192.0.2.10", camera="10.20.30.91")), first=True)
    screen = app.see(ZONE % "bok", BARE % "bok", DNS_DOMAIN % ("example.com", "10.20.30.9"))
    for text in ("printer.bok", "192.0.2.10", "camera.bok", "10.20.30.91"):
        app.seek(lambda s: s.says(text), "the fixed names with " + text)
    requires(app, DNS_DOMAIN % ("example.com", "10.20.30.9"), "Save")
    check(not screen.has(ALL_NAMES) and not screen.has(PUBLIC % "bok"), "the page claims too much: " + " | ".join(screen.texts())[:600])

    line = check_line("check", [], names=names_of())
    screen = import_result(app, line)
    check(screen.has(ZONE % "bok") and screen.usable("Save"), "a network with the zone bok cannot be saved")
    check(not any(n.checkable for n in screen.nodes), "there is a check box for the zone bok")

    import_result(app, check_line("check", [], names=names_of("example.org")))
    screen = requires_public(app, "example.org", "Save")
    device.tap(screen.field(NAME))
    device.shell("input text x")
    device.wait_screen(lambda s: not s.usable("Save") and not s.has(PUBLIC % "example.org"), 5,
                       "a change of the input discards the result")
    app.tap_check()
    requires_public(app, "example.org", "Save")


def test_names_connect(app):
    """13.1: with lookups on, Android gets exactly the servers and search domains of names, not those of dns."""
    device = app.device
    app.connect(NAMES_DNS, app.with_networks(NAMES_DNS))
    found = device.dns(NAMES_DNS.address)
    check(found == (["10.20.30.5"], ["bok", "example.com"]), "servers and domains: %s, %s" % found)
    screen = device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    for text in (NOT_AGREED, NO_SERVERS, WITH_PROVIDER):
        check(not screen.has(text), "the home screen claims: " + text)


def test_names_without_servers(app):
    """13.1, 13.6: without servers in names those of dns are used, and home screen and page say that names do not work."""
    device = app.device
    app.connect(WITHOUT_SERVERS_DNS, app.with_networks(WITHOUT_SERVERS_DNS))
    found = device.dns(WITHOUT_SERVERS_DNS.address)
    check(found == (["203.0.113.53"], ["example.com"]), "servers and domains: %s, %s" % found)
    device.wait_screen(lambda s: s.word("Connected") and s.has(NO_SERVERS), 8, "Connected, and the reason on the home screen")
    app.open_devices(WITHOUT_SERVERS_DNS)
    app.see(NO_SERVERS)


def test_names_old(app):
    """13.2: a network of 1.0.0 gets lookups without a question only with the zone bok and without fixed names and dns."""
    device = app.device
    app.connect(LIST, app.with_old(LIST, NAMES_DNS))
    found = device.dns(LIST.address)
    check(found == (["10.20.30.1"], ["bok"]), "servers and domains with the zone bok alone: %s, %s" % found)
    screen = device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    check(not screen.has(NOT_AGREED), "the home screen asks for an agreement")
    app.open_devices(LIST)
    time.sleep(2)
    check(not device.screen().button(USE_NAMES), "the page offers " + USE_NAMES)
    app.switch(LIST, False, app.leave())
    app.wait_no_tun()
    app.connect(NAMES_DNS)
    found = device.dns(NAMES_DNS.address)
    check(found == (DNS["servers"], DNS["search_domains"]), "servers and domains with dns: %s, %s" % found)
    device.wait_screen(lambda s: s.word("Connected") and s.has(NOT_AGREED), 8, "Connected, and the offer on the home screen")


def test_use_names(app):
    """13.2: Use names shows the same statements. Cancel changes nothing, the agreement connects a connected network again."""
    device, address = app.device, PUBLIC_ZONE.address
    app.connect(PUBLIC_ZONE, app.with_old(PUBLIC_ZONE))
    check(device.dns(address) == ([], []), "servers and domains without an agreement: %s, %s" % device.dns(address))
    device.wait_screen(lambda s: s.word("Connected") and s.has(NOT_AGREED), 8, "Connected, and the offer on the home screen")
    file, index = app.stored[PUBLIC_ZONE.name], device.index(address)
    digest = app.digest(file)

    def ask():
        app.press(USE_NAMES)
        device.wait_screen(lambda s: s.button("Cancel"), 10, "the statements about names, with Cancel")
        app.see(BARE % "example.org", PUBLIC % "example.org")

    app.open_devices(PUBLIC_ZONE)
    app.see(NOT_AGREED)
    ask()
    app.press("Cancel")
    stays(lambda: device.index(address) == index and app.digest(file) == digest, 4, "Cancel has changed something")
    check(device.dns(address) == ([], []), "lookups are on after Cancel")
    ask()
    requires_public(app, "example.org", USE_NAMES)
    check(app.digest(file) == digest, "the agreement was stored before the answer")
    app.press(USE_NAMES)
    wait_until(lambda: device.index(address) not in (None, index), 15, "the network connects again")
    wait_until(lambda: len(device.tuns()) == 1, 6, "the old tun device is gone")
    found = device.dns(address)
    check(found == (["10.20.30.1"], ["example.org"]), "servers and domains after the agreement: %s, %s" % found)
    check(app.digest(file) != digest, "the agreement was not stored")
    device.wait_screen(lambda s: not s.button(USE_NAMES) and not s.has(NOT_AGREED), 8, "the offer has gone from the page")
    screen = app.leave()
    check(not screen.has(NOT_AGREED), "the offer is still on the home screen")


# Fixed provider for Private DNS


class PrivateDns:
    """Takes back every change of the provider at the end, and what the test tells the stand-in."""

    def __init__(self, device):
        self.device = device

    def __enter__(self):
        if int(self.device.shell("getprop ro.build.version.sdk")) < 28:
            raise Skip("this version of Android has no Private DNS")
        if not re.search(r"Active default network: \d+", self.device.shell("dumpsys connectivity")):
            raise Skip("the device has no network connection")
        self.set(None)
        return self

    def __exit__(self, *_):
        self.tell(False)
        self.device.private_dns(None)

    def set(self, provider):
        self.device.private_dns(provider)
        name = "PrivateDnsServerName: " + PROVIDER
        wait_until(lambda: any(name in line for line in self.device.agents()) == bool(provider), 10,
                   "Android uses the setting for Private DNS")

    def tell(self, refuse):
        self.device.shell("setprop debug.bok.standin %d" % refuse)


def numbers(watch, seconds):
    """What watch_tuns has seen."""
    try:
        return set(watch.communicate(timeout=seconds)[0].split())
    except subprocess.TimeoutExpired:
        raise Fail("the observation of the tun devices did not end") from None
    finally:
        watch.kill()


def test_private_dns_before(app):
    """13.1, 13.6: with a fixed provider the VPN sets neither servers nor search domains. It is connected, and the reason is shown."""
    device = app.device
    screen = app.with_networks(NAMES_DNS, NO_NAMES_DNS)
    with PrivateDns(device) as private:
        private.set(PROVIDER)
        for net in (NAMES_DNS, NO_NAMES_DNS):
            app.connect(net, screen)
            found = device.dns(net.address)
            check(found == ([], []), "%s: servers and domains: %s, %s" % (net.name, *found))
            index = device.index(net.address)
            screen = device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
            if net is NAMES_DNS:
                check(screen.has(WITH_PROVIDER), "the home screen does not name the provider")
            app.open_devices(net)
            if net is NAMES_DNS:
                app.see(WITH_PROVIDER, "Addresses work", "set Private DNS to Automatic")
            else:
                time.sleep(2)
            check(not device.screen().has(ALL_NAMES), net.name + ": the page claims: " + ALL_NAMES)
            stays(lambda: device.index(net.address) == index, 4, net.name + " connects again without a change")
            app.switch(net, False, app.leave())
            app.wait_no_tun()
            screen = device.screen()


def test_private_dns_changes(app):
    """13.1: a provider that appears or goes while connected leads to one new connection each."""
    device, address = app.device, LIST.address
    screen = app.with_networks(LIST)
    with PrivateDns(device) as private:
        app.connect(LIST, screen)
        device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
        watch = device.watch_tuns(45)
        try:
            for provider, wanted in ((PROVIDER, ([], [])), (None, (["10.20.30.1"], ["bok"]))):
                index = device.index(address)
                private.set(provider)
                wait_until(lambda: device.index(address) not in (None, index) and len(device.tuns()) == 1, 12, "a new connection")
                found = device.dns(address)
                check(found == wanted, "servers and domains with the provider %s: %s, %s" % (provider, *found))
                new = device.index(address)
                stays(lambda: device.index(address) == new, 6, "the network connects once more")
                screen = device.wait_screen(lambda s: s.word("Connected") and s.has(WITH_PROVIDER) == bool(provider), 8,
                                            "Connected, and the provider %s on the home screen" % ("named" if provider else "not named"))
                check(not screen.button("Dismiss"), "there is an error on the home screen")
        except Fail:
            watch.kill()
            raise
        found = numbers(watch, 60)
        check(len(found) == 3, "%d tun devices instead of three" % len(found))


def test_private_dns_flip(app):
    """13.1: a value that lasts less than two seconds has no effect, neither a provider nor its absence."""
    device, address = app.device, LIST.address
    screen = app.with_networks(LIST)
    with PrivateDns(device) as private:
        for provider in (None, PROVIDER):
            private.set(provider)
            app.connect(LIST, screen)
            time.sleep(4)  # Also compared directly after the start.
            index = device.index(address)
            watch = device.watch_tuns(12)
            begin = int(device.shell("date +%s%N")) // 1000000
            if provider:
                device.private_dns(None, "sleep 0.5", "settings put global private_dns_mode hostname")
            else:
                device.private_dns(PROVIDER, "sleep 0.5", "settings put global private_dns_mode opportunistic")
            lasted = int(device.shell("date +%s%N")) // 1000000 - begin
            found = numbers(watch, 30)
            if lasted > 1800:
                raise Skip("the device is too slow, the change lasted %d ms" % lasted)
            check(len(found) == 1 and device.index(address) == index, "a short change has led to a new connection")
            app.switch(LIST, False)
            app.wait_no_tun()
            screen = device.screen()


def test_private_dns_refused(app):
    """13.1: if the new connection is refused, the old node goes on, once. An error is stored only if a provider has appeared."""
    device, address = app.device, TOLD.address
    screen = app.with_networks(TOLD)

    def goes_on(index, seconds):
        stays(lambda: device.index(address) == index, seconds, "the old node has not gone on")

    with PrivateDns(device) as private:
        app.connect(TOLD, screen)
        device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
        index, pid = device.index(address), device.pid(VPN)
        private.tell(True)
        private.set(PROVIDER)
        device.wait_screen(lambda s: s.button("Dismiss") and s.toggle(TOLD.name).checked, 15, "a reason, and the network is still on")
        app.open_devices(TOLD)
        app.see("No names can be looked up")
        # From now on it would be accepted, but there is no further attempt.
        private.tell(False)
        goes_on(index, 8)
        check(device.pid(VPN) == pid and app.wish(), "the VPN process has changed, or there is no wish")
        screen = app.leave()
        device.tap(screen.button("Dismiss"))
        screen = device.wait_screen(lambda s: not s.button("Dismiss"), 5, "the reason is dismissed")
        app.switch(TOLD, False, screen)
        app.wait_no_tun()

        app.connect(TOLD)
        check(device.dns(address) == ([], []), "the network has DNS servers in spite of the provider")
        index = device.index(address)
        time.sleep(2)
        errors = [record for lasting, record in device.notifications() if not lasting]
        private.tell(True)
        private.set(None)
        goes_on(index, 8)
        screen = device.screen()
        check(not screen.button("Dismiss") and screen.toggle(TOLD.name).checked, "there is an error although the provider has gone")
        now = [record for lasting, record in device.notifications() if not lasting]
        check(len(now) <= len(errors), "there is a notification about an error")
        private.tell(False)
        goes_on(index, 6)


def test_private_dns_waiting(app):
    """13.1: during the waiting time after a crash a new provider has no effect of its own. The start that follows uses it."""
    device = app.device
    screen = app.with_networks(LIST)
    with PrivateDns(device) as private:
        app.connect(LIST, screen)
        crash_repeatedly(app, 4)  # The next start comes after 30 seconds.
        private.set(PROVIDER)
        stays(lambda: not device.tuns(), 6, "the change has ended the waiting time")
        wait_until(lambda: device.tun(LIST.address), 40, "the tun device after the waiting time")
        index = device.index(LIST.address)
        check(device.dns(LIST.address) == ([], []), "the start has not used the new provider")
        stays(lambda: device.index(LIST.address) == index, 6, "the network connects once more")


# List of the devices


def test_names_list(app):
    """13.4, 13.5: the list is stored while connected, shown without a connection, and passed to the next node."""
    device = app.device
    app.with_networks(LIST)
    app.open_devices(LIST)
    app.see(FROM_LIGHTHOUSE)
    app.store_list(LIST, app.leave())
    # Nothing comes from the memory of a process.
    app.stop()
    app.open()
    app.open_devices(LIST)
    screen = app.see("lista1.bok", "10.20.30.101")
    check(not screen.has(FROM_LIGHTHOUSE) and not screen.has("lista2.bok"), "the page does not show the stored list")
    # The stand-in adds a device to the list that it was started with.
    app.connect(LIST, app.leave())
    device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    app.open_devices(LIST)
    app.see("lista1.bok", "lista2.bok", "10.20.30.102")


def test_names_page(app):
    """13.5: name, address and way to each device, this device, fixed names, devices that are not in the list, and each problem."""
    app.connect(SHOWN, app.with_networks(SHOWN))
    app.wait_list(SHOWN)
    app.open_devices(SHOWN)

    def row(name):
        return app.seek(lambda s: s.row(name, whole=True), "all of the device %s on the page" % name).row(name, whole=True)

    app.seek(lambda s: "direct" in (s.row("nas.bok") or ""), "nas.bok with its connection")
    for name, address, wanted in (("nas.bok", "10.20.30.5", "direct"), ("tv.bok", "10.20.30.6", "relay"),
                                  ("visitor", "10.20.30.77", "direct"), ("phone.bok", "10.20.30.3", "this device"),
                                  ("off.bok", "10.20.30.7", ""), ("camera.bok", "10.20.30.8", "")):
        text = row(name)
        check(address in text and wanted in text, "%s without %s or %s: %s" % (name, address, wanted, text))
        for other in {"direct", "relay", "this device"} - {wanted}:
            check(other not in text, "%s: the page claims %s: %s" % (name, other, text))
    # Nothing is said about a connection to a fixed name, so the connected device has an entry of its own.
    check("direct" in row("camera"), "the device behind a fixed name is missing")
    for problem, sentence in PROBLEMS.items():
        text = row("bad-" + problem)
        check(sentence.lower() in text, "%s: %s" % (problem, text))


def test_names_two(app):
    """13.4: each network keeps its own list, also if one replaces the other while connected."""
    app.connect(LIST, app.with_networks(LIST, LIST_TWO))
    app.wait_list(LIST)
    app.connect(LIST_TWO)
    app.wait_list(LIST_TWO)
    app.connect(LIST)
    time.sleep(2)
    app.switch(LIST, False)
    app.wait_no_tun()
    check(len(app.lists()) == 2, "files with lists: %s" % sorted(app.lists()))
    for net, own, other in ((LIST, "lista", "listb"), (LIST_TWO, "listb", "lista")):
        app.open_devices(net)
        screen = app.see(own + "1.bok")
        time.sleep(1)
        check(not screen.has(other) and not app.device.screen().has(other), "%s shows the list of the other network" % net.name)
        app.leave()


def test_names_crash(app):
    """6, 13.4: after a crash the network has the same DNS servers, and its node gets the stored list."""
    device = app.device
    app.connect(LIST, app.with_networks(LIST))
    before = device.dns(LIST.address)
    app.wait_list(LIST)
    app.wait_guarded()
    app.wait_other_vpn_process(app.crash())
    wait_until(lambda: device.tun(LIST.address), 8, "the tun device is back")
    found = device.dns(LIST.address)
    check(found == before and found[0], "servers and domains after the crash: %s, %s" % found)
    device.wait_screen(lambda s: s.word("Connected"), 8, "Connected again")
    app.open_devices(LIST)
    app.see("lista1.bok", "lista2.bok")


def test_names_secrets(app):
    """10, 13.3, 13.4: neither fixed names, lists nor lookups are in the log or in readable files."""
    device = app.device
    screen = app.with_networks()
    marks = ["fixedmark", "listmark", "lookupmark", "boknames1:"]
    lines = (check_line("check", [], names=names_of(fixedmark="192.0.2.10")), hosts_line(device_of("listmark.bok", "10.20.30.5")),
             "#query lookupmark.example.com")
    name = app.put_file(invitation(*lines, network=INVITED.name))
    begin = device.shell("date '+%m-%d %H:%M:%S.000'")

    def look(moment):
        found = app.places_of(marks)
        check(not found, "%s, there is plain text in: %s" % (moment, found))
        log = device.shell("logcat -d -b all -T '%s'" % begin, timeout=60)
        check(log, "logcat cannot be read")
        for mark in marks:
            found = [line for line in log.splitlines() if mark in line]
            check(not found, "%s, %s is in logcat: %s" % (moment, mark, found[0][:200] if found else ""))

    before = app.ids()
    app.open_scan(screen)
    app.pick(name)
    app.type_password(PASSWORD)
    app.result_page()
    app.see("fixedmark.bok")
    app.press("Join")
    wait_until(lambda: device.tun(JOINED.address), 15, "the tun device of the new network")
    joined = Net(INVITED.name, [])
    app.stored[joined.name] = (app.ids() - before).pop()
    try:
        app.wait_list(joined)
        app.leave()
        app.open_devices(joined)
        app.see("fixedmark.bok", "listmark.bok")
        # The stand-in ends the connection if the lookup has no answer.
        stays(lambda: device.tun(JOINED.address), 13, "the node has ended, perhaps without an answer to its lookup")
        look("while connected")
        app.wait_guarded()
        app.wait_other_vpn_process(app.crash())
        wait_until(lambda: device.tun(JOINED.address), 8, "the tun device is back")
        look("after a crash")
        app.switch(joined, False, app.leave())
        app.wait_no_tun()
        look("after the end")
    finally:
        del app.stored[joined.name]  # It is not in the copy of the files.


def test_names_refused(app):
    """5.1, 13.2: if a start finds another fixed name than the one that was agreed to, the network is refused."""
    other = check_line("recheck", [], names=names_of(printer="192.0.2.66"))
    refuse_other_result(app, named("net-other-fixed", other, printer="192.0.2.10"))


# Joining with names


def test_names_reply(app):
    """9.4, 13.2: a reply shows the names as well, and a public zone needs its check box."""
    device = app.device
    app.open_join(app.with_networks())
    before = app.ids()
    app.create_request()
    app.type_code(CODE)
    app.open_reply(reply(check_line("check", [], names=names_of("example.org", printer="192.0.2.10")), network=SENT_NAME))
    app.see("printer.example.org", "192.0.2.10")
    requires_public(app, "example.org", "Save")
    app.store()
    check(len(app.ids() - before) == 1, "the network was not stored")
    app.press("Switch on")
    wait_until(lambda: device.tun(JOINED.address), 15, "the tun device of the new network")
    found = device.dns(JOINED.address)
    check(found == (["10.20.30.1"], ["example.org"]), "servers and domains: %s, %s" % found)


def test_names_invite(app):
    """9.7, 13.2: an invitation shows the names. Only a public zone needs a check box."""
    device = app.device
    app.invited(app.with_networks(), invitation(check_line("check", [], names=names_of(printer="192.0.2.10")), network=INVITED.name))
    app.see(ZONE % "bok", BARE % "bok", "printer.bok", "192.0.2.10")
    screen = app.seek(lambda s: s.usable("Join"), "Join without a check box")
    check(not any(n.checkable for n in screen.nodes), "there is a check box for the zone bok")
    app.invited(app.leave(), invitation(check_line("check", [], names=names_of("example.org")), network=INVITED.name))
    requires_public(app, "example.org", "Join")
    app.press("Join")
    wait_until(lambda: device.tun(JOINED.address), 15, "the tun device of the new network")
    found = device.dns(JOINED.address)
    check(found == (["10.20.30.1"], ["example.org"]), "servers and domains: %s, %s" % found)


# Groups


def group_nodes(screen, heading):
    """The texts of the groups below this heading, or None without it. Their marks are not among the texts, because screen readers
    skip them. But they take up space, so groups begin further right than the heading and what follows. Buttons can be tapped."""
    nodes = [n for n in screen.nodes if n.text.strip() and "EditText" not in n.kind]
    begin = next((i for i, n in enumerate(nodes) if n.text.strip() == heading), None)
    if begin is None:
        return None
    groups = []
    for node in nodes[begin + 1:]:
        if node.left <= nodes[begin].left or any(c.clickable for c in node.chain()):
            break
        check(node.top >= (groups or [nodes[begin]])[-1].bottom, "the group %s has no line of its own" % node.text)
        groups.append(node)
    return groups


def group_texts(screen, heading):
    groups = group_nodes(screen, heading)
    return None if groups is None else [n.text for n in groups]


def first_groups(app, wanted, cut=False, heading=OWN_GROUPS):
    """The screen shows the first 10 of these groups, and says whether they are cut and whether there are more. Returns the screen."""
    screen = app.seek(lambda s: group_nodes(s, heading) is not None, "the heading " + heading)
    found = group_texts(screen, heading)
    check(found == wanted[:10], "groups %s instead of %s" % (found, wanted[:10]))
    none = OWN_NO_GROUPS if heading == OWN_GROUPS else NO_GROUPS
    check(not screen.says(none), "the heading for groups, and: " + none)
    if cut:
        app.see(GROUPS_CUT)
    else:
        check(not screen.says(GROUPS_CUT), "the screen claims: " + GROUPS_CUT)
    if len(wanted) > 10:
        app.see(SHOW_ALL % len(wanted))
    else:
        check(not screen.says("Show all"), "%d groups, but not all are shown" % len(wanted))
    return screen


def see_groups(app, wanted, cut=False, heading=OWN_GROUPS):
    """The screen shows exactly these groups, those after the first 10 after a tap. Returns the screen."""
    screen = first_groups(app, wanted, cut, heading)
    if len(wanted) > 10:
        app.press(SHOW_ALL % len(wanted))
        screen = app.seek(lambda s: group_texts(s, heading) == wanted, "all %d groups after the tap" % len(wanted))
    return screen


def no_word_of_groups(screen):
    return not any(screen.says(text) for text in (OWN_GROUPS, OWN_NO_GROUPS, GROUPS_HINT, GROUPS_CUT))


def test_groups_import(app):
    """14.2: the import shows the groups of this device, that there are none, or nothing if they are not known. Nothing to confirm."""
    def result(first=False, **fields):
        return import_result(app, check_line("check", [], names=names_of(), **fields), first=first)

    device = app.device
    result(groups=[], first=True)
    screen = app.see(OWN_NO_GROUPS)
    check(group_nodes(screen, OWN_GROUPS) is None and not screen.says(GROUPS_CUT), "the page says more than that there are no groups")
    check(screen.usable("Save") and not any(n.checkable for n in screen.nodes), "a device without groups needs a confirmation")
    result(groups=[], cut=True)
    see_groups(app, [], cut=True)
    result()
    screen = app.see(BARE % "bok")
    check(screen.usable("Save") and no_word_of_groups(screen), "groups that are not known: " + " | ".join(screen.texts())[:600])

    # So many that the page becomes longer than the screen. The longest text comes last, because deleting it takes long.
    more = ["g%d" % number for number in range(75)]
    wanted = ["phones, tablets", "office", "(empty)", "(empty)", "office", *more]
    result(groups=["phones, tablets", "office", "", "   ", "office", *more])
    first_groups(app, wanted)
    app.see(GROUPS_HINT)
    before = group_nodes(app.press(SHOW_ALL % len(wanted)), OWN_GROUPS)
    check(before, "the first group and the button are not on the screen together")
    # Without scrolling, and not only for a moment.
    device.wait_screen(lambda s: len(group_nodes(s, OWN_GROUPS) or []) > 10, 6, "more groups below the first ones, which stay in place")
    time.sleep(1)
    after = group_nodes(device.screen(), OWN_GROUPS)
    check(after and after[0].text == wanted[0] and abs(after[0].top - before[0].top) <= 2, "the tap has moved the page")
    check([n.text for n in after] == wanted[:len(after)], "wrong groups after the tap: %s" % [n.text for n in after])
    app.seek(lambda s: any(n.text == wanted[-1] for n in s.nodes), "the last group")
    app.seek(lambda s: s.usable("Save"), "Save after all groups were shown")


def test_groups_join(app):
    """14.2: reply and invitation show the groups before anything is stored. Invisible characters are replaced, and the page says so."""
    device = app.device
    app.open_join(app.with_networks())
    app.create_request()
    before = app.ids()
    app.type_code(CODE)
    ten = ["phones, tablets", *("g%d" % number for number in range(9))]
    app.open_reply(reply(check_line("check", [], groups=ten), network=SENT_NAME))
    see_groups(app, ten)
    app.see(GROUPS_HINT)
    check(app.ids() == before, "something was stored before Save")
    app.store()
    home = app.leave()
    before = app.ids()
    # The third one consists of spaces: U+00A0 and U+2003.
    line = check_line("check", [], groups=["line\nbreak", "turn\u202eed", "\u00a0\u2003", *ten[1:]])
    app.invited(home, invitation(line, network=INVITED.name))
    see_groups(app, ["line break", "turn ed", "(empty)", *ten[1:]], cut=True)
    screen = app.seek(lambda s: s.usable("Join"), "Join without a confirmation")
    check(not any(n.checkable for n in screen.nodes), "there is a check box")
    check(app.ids() == before and not device.tuns(), "something was stored before Join")


def test_groups_page(app):
    """14.2: the page of a network shows the groups of this device without a connection, also for a network of 1.0.0, and with one."""
    device = app.device
    app.with_old(IN_GROUPS, others=(IN_NONE, ALPHA))
    app.open_page(IN_GROUPS)
    screen = see_groups(app, ["phones, tablets", "office"], cut=True)
    app.see(GROUPS_HINT)
    check(screen.label("192.0.2.0/24").top < screen.label(OWN_GROUPS).top, "the groups are above what the network carries")
    app.leave()
    app.open_devices(IN_NONE)
    screen = device.wait_screen(lambda s: s.row("printer.bok"), 15, "the list of devices")
    check(no_word_of_groups(screen), "the list has waited for the check of the network")
    screen = app.see(OWN_NO_GROUPS)
    check(group_nodes(screen, OWN_GROUPS) is None and not screen.says(GROUPS_CUT), "the page says more than that there are no groups")
    app.leave()
    app.open_page(ALPHA)
    app.see(WITHOUT_NAMES)
    stays(lambda: no_word_of_groups(device.screen()), 5, "the page mentions groups that are not known")
    # Other groups than at the import do not lead to a refusal.
    app.connect(IN_GROUPS, app.leave())
    device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    app.open_page(IN_GROUPS)
    see_groups(app, ["phones, tablets", "office"], cut=True)


def test_groups_devices(app):
    """14.1, 14.2: groups in one line of the list, and all in the choice for a device. This device has those of its own certificate."""
    device = app.device
    app.connect(GROUPS_LIST, app.with_networks(GROUPS_LIST))
    app.wait_list(GROUPS_LIST)
    app.open_devices(GROUPS_LIST)
    app.seek(lambda s: s.row("some.bok") and s.row("visitor"), "the devices of the list and the connected one")
    # They come with the check, after the list.
    app.seek(lambda s: "present" in (s.row("phone.bok") or ""), "the groups of this device in the list")

    heights = {}
    for name, (groups, _) in DEVICE_GROUPS.items():
        screen = app.seek(lambda s: s.row(name, whole=True), "all of the device %s on the page" % name)
        text = screen.row(name, whole=True)
        check(GROUPS_CUT.lower() not in text and NO_GROUPS.lower() not in text, "%s: the list says too much: %s" % (name, text))
        check("previous" not in text, "this device has the groups of its previous certificate: " + text)
        if groups:
            check(GROUPS.lower() in text and groups[0] in text, "%s: groups are missing: %s" % (name, text))
        else:
            check("groups" not in text, "%s: the list mentions groups: %s" % (name, text))
        if name == "odd.bok":
            check("\u2068%s\u2069" % HEBREW in text, "a group from right to left is not enclosed: %s" % ascii(text))
        entry = next(c for n in screen.nodes if n.names(name) for c in n.chain() if c.clickable)
        heights[name] = entry.bottom - entry.top
        if name == "many.bok":
            line = next((n.text for n in screen.nodes if entry in n.chain() and n.text.startswith(GROUPS + " ")), "")
            found = re.fullmatch(r"(.*?)\s*(\u2026|\.\.\.)", line[len(GROUPS) + 1:])
            check(found and len(found.group(1)) <= 100, "no ellipsis after 100 characters at the latest: " + line)
    check(abs(heights["many.bok"] - heights["some.bok"]) <= 2, "many groups need more than one line: %s" % heights)

    for name, (groups, cut) in DEVICE_GROUPS.items():
        screen = app.tap_device(name)
        if groups or cut:
            see_groups(app, groups, cut, GROUPS)
        else:
            check(group_nodes(screen, GROUPS) is None and not screen.says(GROUPS_CUT), "%s: the choice claims groups" % name)
            check(screen.says(NO_GROUPS) == (groups == []), "%s: wrong about %s: %s" % (name, NO_GROUPS, " | ".join(screen.texts())[:600]))
        device.shell("input keyevent KEYCODE_BACK")
        device.wait_screen(lambda s: not s.button(COPY_ADDRESS), 5, "the choice is closed")


# Choice for a device


def test_device_copy(app):
    """13.5: Copy name and Copy address, also without a connection."""
    device = app.device
    app.store_list(LIST, app.with_networks(LIST))
    for button, wanted in ((COPY_NAME, "lista1.bok"), (COPY_ADDRESS, "10.20.30.101")):
        app.open_devices(LIST)
        app.tap_device("lista1.bok")
        app.press(button)
        wait_clipboard_window(device)
        if device.screen().button(COPY_ADDRESS):
            device.shell("input keyevent KEYCODE_BACK")
        screen = app.open_import(app.leave())
        device.tap(screen.field(NAME))
        app.hide_keyboard()
        device.shell("input keyevent 279")  # Paste
        device.wait_screen(lambda s: s.field(NAME).text == wanted, 6, "%s has copied %s" % (button, wanted))
        app.leave()


def need_browser(device):
    browser = device.default_browser()
    if not browser:
        raise Skip("the device has no default browser")
    return browser


class NoBrowser:
    """Switches all browsers off, and on again at the end."""

    ROLE = "android.app.role.BROWSER"

    def __init__(self, device):
        self.device = device
        self.default = None
        self.off = []

    def __enter__(self):
        self.default = self.device.default_browser()
        try:
            for package in self.device.browsers():
                self.off.append(package)
                self.device.shell("pm disable-user --user 0 " + package)
            if self.device.browsers():
                raise Skip("the browsers of this device cannot be switched off")
        except (Fail, Skip):
            self.__exit__()
            raise
        return self

    def __exit__(self, *_):
        for package in self.off:
            self.device.shell("pm enable --user 0 " + package)
        if self.default and self.device.default_browser() != self.default:
            self.device.shell("cmd role add-role-holder %s %s" % (self.ROLE, self.default))


def test_browser(app):
    """13.5: Open in browser gives exactly http://NAME/ to the default browser, and only while this network is connected."""
    device = app.device
    browser = need_browser(device)
    screen = app.store_list(LIST, app.with_networks(LIST, LIST_TWO))
    app.open_devices(LIST)
    app.not_in_browser("lista1.bok", "connect first")
    app.connect(LIST_TWO, app.leave())
    device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    app.open_devices(LIST)
    app.not_in_browser("lista1.bok", "connect first")
    app.connect(LIST, app.leave())
    device.wait_screen(lambda s: s.word("Connected") and s.toggle(LIST.name).checked, 8, "Connected on the home screen")
    app.open_devices(LIST)
    app.tap_device("lista1.bok")
    device.shell("am force-stop " + browser)
    begin = device.shell("date '+%m-%d %H:%M:%S.000'")
    try:
        app.press(BROWSER)
        present = []

        def whole():
            present.extend(device.opened(begin)[1])
            return any(not address.endswith("...") for _, address in present)

        try:
            wait_until(whole, 10, "Android opens an address and shows all of it")
        except Fail as error:
            raise Fail("%s. Seen: %s" % (error, present)) from None
        time.sleep(3)  # For a second start.
        whole()
        starts = device.opened(begin)[0]
        # Chrome starts itself once more, so only the starts by the app are counted.
        own = [one for one in starts if one[0] == device.uid()]
        check(len(own) == 1, "the app has opened %d addresses: %s" % (len(own), starts))
        for component, address in [one[1:] for one in own] + present:
            check(address in ("http://lista1.bok/", "http://lista1.bok/..."), "opened: %s" % address)
            check(component.startswith(browser + "/"), "opened with another app than %s: %s" % (browser, component))
    finally:
        device.shell("am force-stop " + browser)


def test_browser_conditions(app):
    """13.5: the first condition that is missing is named: connection, lookups, name, browser."""
    device = app.device
    need_browser(device)
    screen = app.store_list(SHOWN, app.with_networks(SHOWN))
    with NoBrowser(device), PrivateDns(device) as private:
        app.open_devices(SHOWN)
        app.not_in_browser("bad-dots", "connect first")
        private.set(PROVIDER)
        app.connect(SHOWN, app.leave())
        device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
        app.open_devices(SHOWN)
        app.not_in_browser("bad-dots", WITH_PROVIDER)
        app.not_in_browser("nas.bok", WITH_PROVIDER)
        index = device.index(SHOWN.address)
        private.set(None)
        wait_until(lambda: device.index(SHOWN.address) not in (None, index), 12, "a new connection without the provider")
        app.leave()
        device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
        app.open_devices(SHOWN)
        app.not_in_browser("bad-dots", PROBLEMS["dots"])
        app.not_in_browser("nas.bok", NO_BROWSER)
        app.not_in_browser("camera.bok", NO_BROWSER)
    # The condition is tested at the moment of the tap.
    wait_until(device.default_browser, 10, "the default browser is back")
    app.tap_device("nas.bok")
    check(device.screen().usable(BROWSER), "the browser is not offered although all conditions are met")


# The following tests run only with --all or by name.


def test_names_import_zones(app):
    """13.2: internal, home.arpa and zones below it need no check box, all others do. With dns, "all lookups" must be confirmed as well."""
    first = True
    for zone, public in (("internal", False), ("home.arpa", False), ("lan.home.arpa", False), ("lan", True), ("nas.bok", True)):
        screen = import_result(app, check_line("check", [], names=names_of(zone)), first=first)
        first = False
        if public:
            requires_public(app, zone, "Save")
        else:
            screen = app.see(ZONE % zone, BARE % zone)
            check(not any(n.checkable for n in screen.nodes) and not screen.has(PUBLIC % zone), "there is a check box for the zone " + zone)
            check(screen.usable("Save"), "a network with the zone %s cannot be saved" % zone)
    import_result(app, NAMES_DNS.lines[1])
    screen = app.see(ZONE % "bok", ALL_NAMES)
    check(any("10.20.30.9" in t for t in screen.texts() if ALL_NAMES in t), "the statement about names does not contain the server")
    requires(app, ALL_NAMES, "Save")


def test_names_without_dns(app):
    """13.1, 13.5: neither names without servers nor a network without names gives Android a server that dns does not contain."""
    device = app.device
    screen = app.with_networks(WITHOUT_SERVERS, NO_NAMES_DNS)
    app.connect(WITHOUT_SERVERS, screen)
    check(device.dns(WITHOUT_SERVERS.address) == ([], []), "servers and domains without any: %s, %s" % device.dns(WITHOUT_SERVERS.address))
    app.switch(WITHOUT_SERVERS, False)
    app.wait_no_tun()
    app.connect(NO_NAMES_DNS)
    found = device.dns(NO_NAMES_DNS.address)
    check(found == (DNS["servers"], DNS["search_domains"]), "servers and domains without names: %s, %s" % found)
    app.open_devices(NO_NAMES_DNS)
    app.see(WITHOUT_NAMES)


def test_names_old_others(app):
    """13.2: a network of 1.0.0 with another zone or with fixed names is not changed, and its page offers Use names."""
    device = app.device
    screen = app.with_old(INTERNAL, FIXED)
    for net in (INTERNAL, FIXED):
        app.connect(net, screen)
        found = device.dns(net.address)
        check(found == ([], []), "%s: servers and domains: %s, %s" % (net.name, *found))
        app.open_devices(net)
        app.seek(lambda s: s.button(USE_NAMES), "%s: the page offers %s" % (net.name, USE_NAMES))
        app.switch(net, False, app.leave())
        app.wait_no_tun()
        screen = device.screen()


def test_use_names_off(app):
    """13.2: an agreement does not connect a network that is off. The next connection has lookups."""
    device = app.device
    app.with_old(FIXED)
    app.open_devices(FIXED)
    app.press(USE_NAMES)
    device.wait_screen(lambda s: s.button("Cancel"), 10, "the statements about names, with Cancel")
    app.see(ZONE % "bok", "printer.bok", "192.0.2.10")
    app.press(USE_NAMES)
    device.wait_screen(lambda s: not s.button("Cancel") and not s.button(USE_NAMES), 8, "the offer has gone")
    stays(lambda: not device.tuns() and not app.wish(), 4, "the agreement has connected the network")
    app.connect(FIXED, app.leave())
    found = device.dns(FIXED.address)
    check(found == (["10.20.30.1"], ["bok"]), "servers and domains after the agreement: %s, %s" % found)


def test_names_later(app):
    """13.3, 13.5: a list that comes while the page is open appears there by itself."""
    net = named("net-later", "#hosts-grow late", "#hosts-delay 15")
    app.connect(net, app.with_networks(net))
    begin = time.monotonic()
    app.open_devices(net)
    app.see(FROM_LIGHTHOUSE)
    if time.monotonic() - begin > 13:
        raise Skip("the device is too slow, the list has already come")
    app.seek(lambda s: s.has("late1.bok"), "the new device appears", 45)


def test_names_rate(app):
    """13.4: a list is written at most once in 10 seconds, and the last one before the service ends."""
    device = app.device
    net = named("net-rate", "#hosts-grow rate", "#hosts-every 1")
    app.connect(net, app.with_networks(net))
    app.wait_list(net)
    file = "/data/data/%s/%s" % (APP, app.lists(net).pop())
    # A file is replaced, so each version has a number and a time of its own.
    seen = device.shell("end=$(($(date +%%s) + 35)); while [ $(date +%%s) -lt $end ]; do stat -c '%%i %%y' %s; sleep 0.1; done"
                        % shlex.quote(file), timeout=50)
    versions = set(line for line in seen.splitlines() if re.match(r"\d+ \d{4}-", line))
    check(2 <= len(versions) <= 5, "the list was written %d times in 35 seconds" % (len(versions) - 1))
    count = len(versions)
    time.sleep(3)
    before = app.digest(app.lists(net).pop())
    app.switch(net, False)
    app.wait_no_tun()
    wait_until(lambda: app.digest(app.lists(net).pop()) != before, 5, "the last list is stored after the end (%d versions before)" % count)


def test_names_not_stored(app):
    """13.4: neither a list with another certificate nor an empty one is stored."""
    other = named("net-other-node", "#hosts-grow wrong", "#node " + "cd" * 32)
    screen = app.with_networks(other, FIXED)
    for net in (other, FIXED):
        app.connect(net, screen)
        stays(lambda: not app.lists(net), 12, "a list of %s is stored" % net.name)
        app.switch(net, False)
        app.wait_no_tun()
        time.sleep(1)
        check(not app.lists(), "after the end there is a list: %s" % sorted(app.lists()))
        screen = app.device.screen()


def test_names_deleted(app):
    """13.4: a list is removed with its network. One whose network does not exist is removed later."""
    device = app.device
    app.store_list(LIST, app.with_networks(LIST, LIST_TWO))
    app.store_list(LIST_TWO)
    lost = app.lists(LIST).pop()
    device.as_app("cp %s list.test" % shlex.quote(lost))
    try:
        app.open_page(LIST)
        app.press("Delete")
        screen = device.wait_screen(lambda s: s.button("Cancel"), 5, "a question before the network is deleted")
        device.tap(screen.button("Delete"))
        wait_until(lambda: app.stored[LIST.name] not in app.files() and not app.lists(LIST), 6, "network and list are deleted")
        check(len(app.lists(LIST_TWO)) == 1, "the list of the other network is gone")
        app.stop()
        device.as_app("cp list.test %s" % shlex.quote(lost))
        check(lost in app.files(), "the test could not bring the list back")
        app.open()
        wait_until(lambda: lost not in app.files(), 10, "the list without a network is removed")
        check(len(app.lists(LIST_TWO)) == 1, "the list of the other network was removed as well")
    finally:
        device.as_app("rm -f list.test")


def test_names_many(app):
    """13.5, 13.7: 2000 devices neither hang the page nor end the app."""
    device = app.device
    net = named("net-many", "#hosts-count 2000")
    app.store_list(net, app.with_networks(net))
    main = device.pid(APP)
    begin = device.shell("date '+%m-%d %H:%M:%S.000'")
    app.open_devices(net)
    app.seek(lambda s: s.row("h1.bok"), "the first device", 20)
    for _ in range(5):
        before = device.screen().texts()
        device.scroll(device.screen(), True)
        device.wait_screen(lambda s: s.texts() != before, 5, "the page moves")
    names = [found.group() for found in (re.match(r"h\d+\.bok", t) for t in device.screen().texts()) if found]
    check(names, "there is no device on the screen after scrolling")
    app.tap_device(names[len(names) // 2])
    device.shell("input keyevent KEYCODE_BACK")
    start = time.monotonic()
    app.leave()
    check(time.monotonic() - start < 10, "the way back takes %.0f s" % (time.monotonic() - start))
    check(device.pid(APP) == main, "the app has ended")
    frozen = [l for l in device.shell("logcat -d -b events -T '%s'" % begin, timeout=60).splitlines() if "am_anr" in l and APP in l]
    check(not frozen, "the app did not answer: %s" % frozen[:1])


def test_browser_lookups_off(app):
    """13.5, 13.6: without an agreement or without servers, the reason of section 13.6 is named, also while a connection is made."""
    device = app.device
    empty = named("net-fixed-no-servers", servers=[], printer="192.0.2.10")
    slow = named("net-names-slow", "#start-delay 25", printer="192.0.2.10")
    screen = app.with_old(FIXED, others=(empty, slow))
    for net, reason in ((FIXED, NOT_AGREED), (empty, NO_SERVERS)):
        app.connect(net, screen)
        device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
        app.open_devices(net)
        app.not_in_browser("printer.bok", reason)
        app.switch(net, False, app.leave())
        app.wait_no_tun()
        screen = device.screen()
    app.switch(slow, True, screen)
    begin = time.monotonic()
    device.wait_screen(lambda s: s.word("Connecting"), 5, "Connecting on the home screen")
    app.open_devices(slow)
    app.tap_device("printer.bok")
    screen = device.screen()
    if time.monotonic() - begin > 22:
        raise Skip("the device is too slow, the start had already ended")
    check(not screen.usable(BROWSER) and any("connect first" in t.lower() for t in screen.texts()), "the browser is offered during a start")


def test_browser_excluded(app):
    """13.5: a browser that the running connection leaves out is not used. A newer choice counts only after the next connection."""
    device = app.device
    label = {"com.android.chrome": "Chrome", "org.mozilla.firefox": "Firefox"}.get(need_browser(device))
    if not label:
        raise Skip("the test does not know the name of the browser of this device")
    reason = label + " is left out of the VPN. Change it under"
    app.store_list(LIST, app.with_networks(LIST))

    def connect_again():
        screen = app.leave()
        if screen.toggle(LIST.name).checked:
            app.switch(LIST, False, screen)
            app.wait_no_tun()
        app.connect(LIST)
        device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
        app.open_devices(LIST)

    def offered():
        screen = app.tap_device("lista1.bok")
        check(screen.usable(BROWSER), "the browser is not offered: " + " | ".join(screen.texts())[:400])
        device.shell("input keyevent KEYCODE_BACK")
        device.wait_screen(lambda s: not s.button(COPY_ADDRESS), 5, "the choice is closed")

    connect_again()
    app.set_outside(label, True)
    offered()
    connect_again()
    app.not_in_browser("lista1.bok", reason)
    app.set_outside(label, False)
    app.not_in_browser("lista1.bok", reason)
    connect_again()
    offered()


def test_browser_other_zone(app):
    """13.5: names of newer settings with another zone than that of the running node are not opened."""
    device = app.device
    app.with_joined()

    def renew(*lines):
        app.renew(JOINED)
        app.open_reply(reply(*lines))
        app.can_be_saved()
        app.store()
        return app.leave()

    app.connect(JOINED, renew(check_line("check", [], names=names_of(printer="192.0.2.10"))))
    device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
    index = device.index(JOINED.address)
    # The service refuses the new settings, so the old node goes on.
    renew(check_line("check", [], names=names_of("internal", scanner="192.0.2.11")),
          check_line("recheck", ["198.51.100.0/24"], names=names_of("internal", scanner="192.0.2.11")))
    device.wait_screen(lambda s: s.button("Dismiss") and s.toggle(JOINED.name).checked, 15, "a reason, and the network is still on")
    check(device.index(JOINED.address) == index, "the old node has not gone on")
    app.open_devices(JOINED)
    app.not_in_browser("scanner.internal", OUTDATED)
    with NoBrowser(device):
        app.not_in_browser("scanner.internal", OUTDATED)


def test_names_refused_others(app):
    """5.1, 13.2: the same for another zone, for names that are gone or new, and for other domains of dns."""
    changed = {"servers": DNS["servers"], "search_domains": DNS["search_domains"], "match_domains": ["example.net"]}
    for net in (named("net-other-zone", check_line("recheck", [], names=names_of("internal"))),
                named("net-names-gone", check_line("recheck", [])),
                named("net-names-new", check_line("recheck", [], names=names_of()), names=None),
                named("net-other-domains", check_line("recheck", [], {**DNS, "search_domains": ["example.net"]}, names=names_of()),
                      dns=DNS, confirm=(ALL_NAMES,)),
                named("net-other-match", check_line("recheck", [], changed, names=names_of()), dns=DNS, confirm=(ALL_NAMES,))):
        try:
            refuse_other_result(app, net)
        except Fail as error:
            raise Fail("%s: %s" % (net.name, error)) from None


def test_groups_expired(app):
    """13.5, 14.2: if the check refuses a network of 1.0.0, its page says nothing about groups, nor whether it has names."""
    device = app.device

    def clock():
        return int(device.shell("date +%s"))

    end = clock() + 100
    net = Net("net-expiring", [check_line("check", [], groups=["office"]), "#valid-until %d" % end])
    app.with_old(net)
    app.open_page(net)
    if clock() > end - 10:
        raise Skip("the device is too slow, the certificate expires too early")
    see_groups(app, ["office"])
    app.leave()
    wait_until(lambda: clock() > end, 110, "the certificate has expired", 1)
    app.open_page(net)

    def silent():
        screen = device.screen()
        return no_word_of_groups(screen) and not screen.says(WITHOUT_NAMES) and not screen.says(FROM_LIGHTHOUSE)

    stays(silent, 6, "the page says something about groups or names that is not known")


# Updates of a network, section 15. The lighthouse is the file that App.tell writes. "old", "new" and "newest" are the marks of versions in
# the log of the stand-in, made in 2041, 2042 and 2043.


def says_from(screen, text, year):
    """One text on the screen contains both."""
    return any(text in t and str(year) in t for t in screen.texts())


def without_update(screen):
    """15.6: the word is not used, because it would be understood as an update of the app."""
    found = [text for text in screen.texts() if re.search(r"\bupdate", text, re.I)]
    check(not found, "the screen speaks of updates: %s" % found)


def test_settings_used(app):
    """15.3, 15.5, 15.6: settings without a difference that matters are used by themselves, and without a notification."""
    lines = settings("new", names=names_of(printer="192.0.2.10"), groups=["new-group"])
    app.fetch(update(NEWER, lines))
    app.runs(20, "the new settings run", used=NEWER)
    calls = app.begins()
    check(calls[0] == Begin(OLD, OLD, True, None, None), "the first call of updateBegin: %s" % (calls[0],))
    check(calls[-1] == Begin(NEWER, NEWER, True, None, None), "the last call of updateBegin: %s" % (calls[-1],))
    app.device.wait_screen(lambda s: s.toggle(FETCHING.name).checked and s.word("Connected"), 10, "Connected with the new settings")
    stays(lambda: app.starts("new") == 1 and not app.question_notifications(), 3, "a second start, or a question")
    app.quiet()
    screen = app.open_choice()
    check(screen.toggle(AUTOMATIC).checked, "the choice of a new network is not: " + AUTOMATIC)
    app.seek(lambda s: says_from(s, SETTINGS_FROM, 2042), "the time of the new settings")
    screen = app.see("new-group")
    check(not screen.has(DID_NOT_WORK), "the page claims that they did not work")
    without_update(screen)


def test_settings_question(app):
    """15.3: other routes lead to a question on home screen and page, which comes back with the next start. Use takes the settings over."""
    device = app.device
    app.fetch(update(NEWER, settings("new", routes=(OTHER_ROUTE,))))
    app.runs(15, "the library is told about the question", used=OLD, seen=OLD, problem="asking", about=NEWER)
    without_update(app.question())
    records = wait_until(app.question_notifications, 5, "the notification of the question")
    check(not any(FETCHING.name in record for record in records), "the notification names the network")

    app.switch(FETCHING, False)
    app.wait_no_tun()
    app.no_question()
    tun = app.connect(FETCHING)
    app.question()
    wait_until(app.question_notifications, 5, "the notification of the question after the next start")
    check(device.targets(tun, 4) == {"10.20.30.0/24", "192.0.2.0/24"}, "routes before the answer: %s" % device.targets(tun, 4))
    check(app.starts("new") == 0, "the new settings were started before the answer")
    app.open_devices(FETCHING)
    app.seek(lambda s: s.says(QUESTION), "the question on the page of the network")
    app.leave()

    screen = app.open_question(2042, UNTIL_NOW, NEW, "192.0.2.0/24", OTHER_ROUTE)
    check(not screen.has(QUESTION_SAME), "the page claims that nothing changes")
    check(not any(n.checkable for n in screen.nodes), "other routes need a check box")
    without_update(screen)
    app.press(USE)
    app.runs(20, "the new settings run", used=NEWER, seen=NEWER)
    wait_until(lambda: any(OTHER_ROUTE in device.targets(name, 4) for name in device.tuns()), 6, "a tun device with the new route")
    app.leave()
    app.no_question()
    app.quiet()


def test_settings_choices(app):
    """15.3: the three choices, and the change between them while settings wait: a question, nothing, and used at once."""
    app.fetch()
    app.runs(10, "the library is told to fetch", used=OLD, ask=True)
    app.choose_fetch(NO_FETCH)
    app.runs(10, "the library is told not to fetch", ask=False)
    app.tell(update(NEWER, settings("new")))
    app.choose_fetch(ASK_FIRST)
    app.runs(15, "a question without a difference", used=OLD, ask=True, problem="asking", about=NEWER)
    screen = app.open_question(2042, QUESTION_SAME)
    check(not screen.has(UNTIL_NOW), "the page shows a difference")
    app.leave()
    app.choose_fetch(NO_FETCH)
    app.runs(10, "the library is told not to fetch again", ask=False)
    app.no_question()
    check(app.starts("new") == 0, "the new settings were started without an answer")
    app.choose_fetch(AUTOMATIC)
    app.runs(20, "the settings that have waited run", used=NEWER, seen=NEWER, ask=True)
    app.no_question()


def test_settings_replaced(app):
    """15.3: newer settings replace those of an open question. An answer that belongs to the former ones has no effect."""
    device = app.device
    first, route = update(NEWER, settings("new", routes=(OTHER_ROUTE,))), "203.0.113.0/24"
    app.fetch(first)
    app.open_question(2042, OTHER_ROUTE)
    app.tell(first, update(NEWEST, settings("newest", routes=(route,))))

    def present():
        screen = device.screen()
        return not screen.button(DECLINE) or screen.has("2043") and not screen.has("2042")

    try:
        wait_until(present, 8, "the page shows the present question or closes")
    except Fail:  # Then at the latest after an answer.
        app.press(USE)
        wait_until(present, 8, "the page shows the present question or closes after an answer to the former one")
    app.leave()
    screen = app.open_question(2043, UNTIL_NOW, NEW, "192.0.2.0/24", route)
    check(not screen.has(OTHER_ROUTE), "the page still shows the former settings")
    check(app.starts("new") == 0 and app.starts("newest") == 0, "settings were started without an answer that fits")
    app.press(USE)
    app.runs(20, "the newest settings run", used=NEWEST, seen=NEWEST)
    wait_until(lambda: any(route in device.targets(name, 4) for name in device.tuns()), 6, "a tun device with the newest route")
    check(app.starts("new") == 0, "the former settings were started")


def test_settings_refused(app):
    """15.3, 15.6: settings that the check refuses, or whose MTU is too small, are not used. The page says so, and nothing else happens."""
    app.fetch(update(NEWER, settings("new"), keys="no key\n"))
    app.runs(15, "the library is told about the refusal", used=OLD, seen=NEWER, problem="activation", about=NEWER)
    app.tell(update(NEWEST, settings("new", routes=("0.0.0.0/0",), mtu=1279)))
    app.runs(15, "the same for a small MTU", used=OLD, seen=NEWEST, problem="activation", about=NEWEST)
    check(app.starts("new") == 0 and app.starts("old") == 1, "a node was started")
    app.no_question()
    app.quiet()
    app.open_choice()
    app.seek(lambda s: says_from(s, SETTINGS_FROM, 2041) and says_from(s, DID_NOT_WORK, 2043), "both lines about the settings")


def failing(*lines):
    """An update whose node cannot be started."""
    return update(NEWER, settings("new", "#start-error refused-by-test", *lines), ["lighthouses"])


def test_settings_start_error(app):
    """15.4 to 15.6: three errors of the start lead back, twice. The previous settings stay, the page says so, and newer ones are used."""
    app.fetch(failing())
    app.rests(60)
    app.runs(5, "the library is told about the failure", used=OLD, seen=NEWER, problem="activation", about=NEWER)
    app.quiet()
    app.open_choice()
    screen = app.seek(lambda s: says_from(s, SETTINGS_FROM, 2041) and says_from(s, DID_NOT_WORK, 2042), "both lines about the settings")
    check(not screen.has(LIGHTHOUSES_CHANGED), "the page claims that the lighthouses were changed")
    app.leave()
    app.tell(update(NEWEST, settings("newest")))
    app.runs(20, "newer settings run", used=NEWEST, seen=NEWEST)
    app.open_choice()
    screen = app.seek(lambda s: says_from(s, SETTINGS_FROM, 2043), "the time of the newest settings")
    check(not screen.has(DID_NOT_WORK), "the page still says that the former ones did not work")


def test_settings_process_dies(app):
    """15.4, 15.5: settings with which the process dies after each contact with a lighthouse lead back after three crashes."""
    app.fetch_new("#die-after 2")
    app.fell_back(40, "activation")
    check(app.starts("new") >= 3, "back after %d starts of the new settings" % app.starts("new"))
    check(app.wish(), "the wish was given up")


def test_settings_sentence(app):
    """15.6: import and invitation say that a network gets new settings, only if it does. Its page has the choice only then."""
    device = app.device
    import_result(app, check_line("check", [], names=names_of(), updates=True), first=True)
    app.see(FETCHES)
    for updates in (False, None):
        import_result(app, check_line("check", [], names=names_of(), updates=updates))
        screen = app.see(BARE % "bok")
        check(screen.usable("Save") and not screen.says(FETCHES), "with updates=%s, the page says: %s" % (updates, FETCHES))
    app.invited(app.leave(), invitation(*settings("new"), network=INVITED.name))
    app.see("Join %s?" % INVITED.name, FETCHES)
    app.with_networks(ALPHA)
    app.open_page(ALPHA)
    app.see(WITHOUT_NAMES)
    check(not device.screen().has(CHOICE), "a network without updates has the choice")


def test_settings_invite(app):
    """15.2, 15.6: after an invitation nothing of earlier updates is left, but the choice of the user is. Declined settings come again."""
    app.fetch(update(NEWER, settings("new", routes=(OTHER_ROUTE,))))
    app.open_question(2042, OTHER_ROUTE)
    app.press(DECLINE)
    app.runs(10, "the library is told about the answer", used=OLD, seen=NEWER, problem="declined", about=NEWER)
    app.leave()
    app.no_question()
    screen = app.choose_fetch(ASK_FIRST)
    count = len(app.begins())
    app.invited(screen, invitation(*settings("invited"), ca=FETCHING_CA, network=FETCHING.name, created=OLD))
    screen = app.see(KNOWN, "Update " + FETCHING.name)
    check(not screen.says(FETCHES), "the page promises new settings although the user wants to be asked")
    app.press("Update")
    wait_until(lambda: Begin(OLD, OLD, True, None, None) in app.begins()[count:], 20, "the first call after the invitation knows no update")
    check(app.starts("invited") == 1, "the settings of the invitation were not started once")
    app.leave()
    app.question()
    check(app.open_choice().toggle(ASK_FIRST).checked, "the invitation has changed the choice")


def test_settings_secrets(app):
    """15.1, 10: nothing of an update, also of one that cannot be read, is in the log or in readable files."""
    device = app.device
    marks = ["updateconfigmark", "updatekeymark", "updatepkimark"]
    parts = '"event":"update","config":"# updateconfigmark","keys":"bok1:updatekeymark","pki":{"key":"updatepkimark"}'
    good = update(NEWER, settings("new", "# updateconfigmark", routes=(OTHER_ROUTE,)), keys="bok1:updatekeymark\n",
                  pki=pki_of(key="updatepkimark"))
    begin = device.shell("date '+%m-%d %H:%M:%S.000'")

    def look(moment):
        found = [file for file in app.places_of(marks).splitlines() if not file.endswith(STANDIN_FILE)]
        check(not found, "%s, there is plain text in: %s" % (moment, found))
        log = device.shell("logcat -d -b all -T '%s'" % begin, timeout=60)
        check(log, "logcat cannot be read")
        for mark in marks:
            lines = [line for line in log.splitlines() if mark in line]
            check(not lines, "%s, %s is in logcat: %s" % (moment, mark, lines[0][:200] if lines else ""))

    # The first one ends too early, the second one has no time, the third one has a wrong type.
    app.fetch("#event 0 {" + parts, "#event 0 {%s}" % parts, '#event 0 {%s,"created":["updatekeymark"]}' % parts, good)
    app.open_question(2042, OTHER_ROUTE)
    look("with an open question")
    app.press(USE)
    app.runs(20, "the new settings run", used=NEWER)
    look("with the new settings")
    app.crash()
    wait_until(lambda: len(app.begins(used=NEWER)) > 1, 15, "a new start after a crash")
    look("after a crash")


# The following tests run only with --all or by name.


def test_settings_questions(app):
    """13.2, 15.3: the question for each kind of difference, with the check boxes for what is new. Decline keeps the present settings."""
    app.fetch()
    kinds = [
        (dict(routes=()), ["192.0.2.0/24"], None),
        (dict(routes=("0.0.0.0/0",)), ["0.0.0.0/0", "::/0"], ALL_TRAFFIC),
        (dict(dns=("10.20.30.9",)), ["10.20.30.9"], ALL_NAMES),
        (dict(names=names_of(search=["bok", "example.net"])), ["example.net"], None),
        (dict(names=names_of("example.org")), [BARE % "example.org"], PUBLIC % "example.org"),
    ]
    for year, (changed, texts, box) in enumerate(kinds, 2042):
        app.tell(update(made(year), settings("kind", **changed)))
        screen = app.open_question(year, UNTIL_NOW, NEW, *texts)
        check(not screen.has(QUESTION_SAME), "%s: the page claims that nothing changes" % changed)
        if box:
            requires(app, box, USE)
        else:
            check(screen.usable(USE) and not any(n.checkable for n in screen.nodes), "%s: Use needs a check box" % changed)
        app.press(DECLINE)
        app.runs(10, "the library is told about the answer", used=OLD, seen=made(year), problem="declined", about=made(year))
        app.leave()
        app.no_question()
    check(app.starts("kind") == 0, "declined settings were started")
    app.quiet()


def test_settings_notification(app):
    """15.3: the notification of the question leads to its page."""
    device = app.device
    app.fetch(update(NEWER, settings("new", routes=(OTHER_ROUTE,))))
    device.shell("input keyevent KEYCODE_HOME")
    wait_until(app.question_notifications, 15, "the notification of the question")
    tap_notification(app, QUESTION)
    device.wait_screen(lambda s: s.button(DECLINE) and s.has(OTHER_ROUTE), 10, "the page of the question")


def test_settings_node_ends(app):
    """15.5: a node that ends without an order counts like a crash, with or without a reason."""
    for reason in ("lost-by-test", ""):
        app.fetch_new("#end-after 1 " + reason)
        app.fell_back(50, "activation")
        check(app.starts("new") >= 3, "back after %d starts of the new settings" % app.starts("new"))


def test_settings_given_up(app):
    """15.4: another network ends the rest, the third failure gives the new settings up, and they are never tried again."""
    app.fetch(failing())
    app.rests(60)
    app.device.change_network()
    app.rests(60, rounds=3)
    app.device.change_network()
    stays(lambda: app.starts("new") == 9, 6, "the new settings were tried again after they were given up")
    app.runs(5, "the library is told about the failure", used=OLD, seen=NEWER, problem="activation", about=NEWER)
    check(app.device.tun(FETCHING.address), "the network is not connected")
    app.quiet()
    app.open_choice()
    app.seek(lambda s: says_from(s, DID_NOT_WORK, 2042), "the line about the settings that did not work")


def test_settings_interrupted(app):
    """15.4, 15.5: switching off and on, another network and another choice neither end a change nor count as a crash."""
    app.fetch_new(others=(FULL,))
    app.kill_versions(2)

    def on_again():
        count = len(app.begins(used=NEWER))
        app.connect(FETCHING, app.home())
        wait_until(lambda: len(app.begins(used=NEWER)) > count, 10, "the new settings run again")
        check(not app.begins(used=OLD, about=NEWER), "the previous settings were started after two crashes")

    app.switch(FETCHING, False, app.home())
    app.wait_no_tun()
    on_again()
    app.connect(FULL, app.home())
    on_again()
    app.choose_fetch(NO_FETCH)
    app.runs(10, "the library is told not to fetch", used=NEWER, ask=False)
    app.kill_versions()
    app.fell_back(5, "activation")


def test_settings_expired(app):
    """15.4, 15.5: if the app refuses the new settings at a start, the previous ones are used, and the new ones are given up."""
    device = app.device
    screen = app.with_fetching()
    end = device.clock() + 25
    app.fetch(update(NEWER, settings("new", "#valid-until %d" % end)), screen=screen)
    app.runs(20, "the new settings run", used=NEWER)
    if device.clock() > end - 3:
        raise Skip("the device is too slow, the certificate expires too early")
    wait_until(lambda: device.clock() > end, 40, "the certificate has expired", 1)
    app.switch(FETCHING, False, app.home())
    app.wait_no_tun()
    app.connect(FETCHING, app.home())
    app.fell_back(15, "activation")
    stays(lambda: app.starts("new") == 1 and app.begins()[-1].used == OLD, 5, "the new settings were tried again")
    app.quiet()


def test_settings_meanwhile(app):
    """15.2: an invitation is not stored if the network has got new settings since the page was opened. The page says so."""
    app.fetch()
    app.invited(app.home(), invitation(*settings("invited"), ca=FETCHING_CA, network=FETCHING.name, created=NEWEST))
    app.see(KNOWN, "Update " + FETCHING.name)
    app.tell(update(NEWER, settings("new")))
    app.runs(20, "the new settings run", used=NEWER)
    app.press("Update")
    app.see(MEANWHILE)
    stays(lambda: app.starts("invited") == 0 and app.begins()[-1].used == NEWER, 3, "the invitation has replaced the new settings")


def test_settings_renewed(app):
    """15.2, 15.6: a reply during a change ends it. Crashes after that do not lead back to settings from before."""
    app.fetch_new()
    app.renew(FETCHING)
    app.open_reply(reply(*settings("renewed"), created=NEWEST, network=SENT_NAME, signed_by=FETCHING_CA, pki=pki_of()))
    app.see(FETCHES)
    app.store()
    app.runs(20, "the settings of the reply run", used=NEWEST, seen=NEWEST, ask=True, problem=None, about=None)
    app.leave()
    app.kill_versions(3)
    check(app.begins()[-1].used == NEWEST and not app.begins(about=NEWER), "after three crashes: %s" % (app.begins()[-1],))


def test_settings_deleted(app):
    """15.2: a network that is deleted during a change is disconnected and does not come back."""
    device = app.device
    app.fetch_new()
    file = app.stored[FETCHING.name]
    app.open_devices(FETCHING)
    app.press("Delete")
    screen = device.wait_screen(lambda s: s.button("Cancel"), 5, "a question before the network is deleted")
    device.tap(screen.button("Delete"))
    app.wait_no_tun()
    wait_until(lambda: file not in app.files(), 5, "the file of the network is deleted")
    stays(lambda: file not in app.files() and not device.tuns() and not app.wish(), 4, "the network has come back")
    check(not app.home().has(FETCHING.name), "the network is still on the home screen")


def test_settings_storage(app):
    """15.5: if the settings cannot be stored, nothing changes, the library is told, and it is tried again."""
    app.fetch()
    file = app.stored[FETCHING.name]
    digest, directory = app.digest(file), shlex.quote(os.path.dirname(file))
    app.device.as_app("chmod 500 " + directory)
    try:
        app.tell(update(NEWER, settings("new")))
        app.runs(20, "the library is told that the storage failed", used=OLD, seen=OLD, problem="storage", about=NEWER)
        check(app.starts("new") == 0 and app.digest(file) == digest, "something has changed although it cannot be stored")
    finally:
        app.device.as_app("chmod 700 " + directory)
    app.runs(45, "the new settings run after the next look", used=NEWER, seen=NEWER)


def test_settings_app_update(app):
    """15.5: an update of the app during a change is no crash, and the change goes on after it."""
    app.fetch_new()
    app.kill_versions(2)
    count = len(app.begins(used=NEWER))
    install_again(app)
    wait_until(lambda: len(app.begins(used=NEWER)) > count, 15, "the new settings run after the update of the app")
    check(not app.begins(used=OLD, about=NEWER), "the update of the app was counted as a crash")
    app.kill_versions()
    app.fell_back(5, "activation")


def test_settings_unreached(app):
    """15.4, 15.5: settings that reach no lighthouse lead back. After two crashes, only one of the five minutes is left to wait."""
    app.fetch_new(reached=False)
    app.kill_versions(2)
    app.fell_back(130, "unreached")


def both_versions(app, line, reason):
    """After a change has begun, nothing works any more. The VPN ends at the limit of section 6, although two versions take turns."""
    app.fetch_new()
    before = app.starts("old")
    app.tell("#reached 600", line)
    app.wait_guarded()
    app.crash()
    wait_until(lambda: not app.wish() and not app.device.tuns(), 240, "the VPN ends at the limit", 1)
    check(app.starts("old") >= before + 3 and app.starts("new") >= 4, "one of the versions was not tried three times")
    app.error_is_shown(reason)
    stays(lambda: not app.device.tuns(), 3, "the VPN runs again after the limit")


def test_settings_both_crash(app):
    """15.5: two versions with which the process dies reach the limit, and a notification tells the user."""
    both_versions(app, "#die-after 1", CRASHED_REPEATEDLY)


def test_settings_both_fail(app):
    """15.5: the same for two versions that cannot be started. The connection ends with the error."""
    both_versions(app, "#start-error refused-by-test", "refused-by-test")


def test_settings_finished(app):
    """15.2 to 15.6: two minutes after the contact the change is finished. The page says what has changed. Newer settings wait until then."""
    app.fetch(update(NEWER, settings("new", routes=("0.0.0.0/0",)), ["lighthouses", "ca"]))
    app.open_question(2042)
    requires(app, ALL_TRAFFIC, USE)
    app.press(USE)
    app.runs(20, "the new settings run", used=NEWER)
    begin = time.monotonic()
    app.tell(update(NEWEST, settings("newest")))
    app.leave()
    app.no_question()
    screen = app.open_choice()
    check(not screen.has(LIGHTHOUSES_CHANGED) and not screen.has(AUTHORITY_CHANGED), "the page tells about a change that is not finished")
    app.leave()
    wait_until(app.question_notifications, 170, "the question about the newest settings after the change", 3)
    check(time.monotonic() - begin > 110, "the change was finished after %.0f s" % (time.monotonic() - begin))
    screen = app.open_question(2043, NOT_ALL_TRAFFIC)
    check(not any(n.checkable for n in screen.nodes), "less traffic needs a check box")
    app.leave()
    app.open_choice()
    screen = app.see(LIGHTHOUSES_CHANGED, AUTHORITY_CHANGED)
    check(not screen.has(DID_NOT_WORK), "the page claims that the settings did not work")
    check(app.begins()[-1].used == NEWER, "not the settings of 2042 run: %s" % (app.begins()[-1],))


def test_settings_reboot(app):
    """15.5: a restart of the device during a change is no crash, and the change goes on after it."""
    app.fetch_new()
    app.kill_versions(2)
    restart_device(app, FETCHING)
    app.runs(20, "the new settings run after the restart", used=NEWER, seen=NEWER)
    check(not app.begins(used=OLD), "the restart was counted as a crash")
    app.kill_versions()
    app.fell_back(5, "activation")


# Change of the network


def test_rebind_switch(app):
    """5.4: from WLAN to mobile data that Android keeps in the background, and back. One call of rebind, within two seconds of each switch."""
    device = app.device
    with Radios(device) as radios:
        radios.need_both()
        app.connect(ALPHA, app.with_networks(ALPHA))
        index = device.index(ALPHA.address)
        time.sleep(5)  # The first look.
        app.begin_log()
        with NetworkWatch(device, 300) as watch:
            time.sleep(35)
            background = radios.wait_background()
            mobile = radios.to_mobile()
            time.sleep(LATE + 2)
            radios.switch(True, "wifi")
            try:
                returned = radios.wait_other(60, mobile)
            except Fail:
                returned = False
            time.sleep(LATE + 2)
            samples = watch.samples()
        check_rebinds(app, samples)
        check(device.index(ALPHA.address) == index, "the VPN was connected again")
        if not background:
            raise Skip("Android does not keep mobile data in the background, the rest is right")
        if not returned:
            raise Skip("the device does not return to its WLAN, the change to mobile data is right")


def test_rebind_checked(app):
    """5.4: Android uses a new WLAN only after the check of its internet access. rebind is called then, and not when the WLAN appears."""
    device = app.device
    with Radios(device) as radios:
        radios.need_both()
        app.with_networks(ALPHA)
        mobile = radios.to_mobile()
        app.connect(ALPHA, app.home())
        time.sleep(5)  # The first look.
        app.begin_log()

        def present(sample):
            return any(name == radios.interface and addresses for name, addresses in sample.networks.values())

        def appeared():
            sample = read_sample(device.shell("dumpsys connectivity"))
            return sample and present(sample)

        with NetworkWatch(device, 240) as watch:
            time.sleep(1)
            with NoWeb(device, radios.interface):
                radios.switch(True, "wifi")
                try:
                    wait_until(appeared, 40, "the WLAN")
                except Fail:
                    raise Skip("the device does not return to its WLAN") from None
                time.sleep(5)
            try:
                returned = radios.wait_other(60, mobile)
            except Fail:
                returned = False
            time.sleep(LATE + 2)
            samples = watch.samples()
        check_rebinds(app, samples)
        if not returned:
            raise Skip("Android does not use the WLAN, its check did not succeed")
        first = next(sample for sample in samples if present(sample))
        used = next(sample for sample in samples if sample.default == samples[-1].default)
        if used.begin - first.end < LATE + 1:
            raise Skip("Android has used the WLAN without waiting for its check")


def test_rebind_starting(app):
    """5.4: a change during a start is told to the library directly after the start, and not before."""
    device = app.device
    with Radios(device) as radios:
        radios.need_both()
        screen = app.with_networks(SLOW)
        app.begin_log()
        with NetworkWatch(device, 120) as watch:
            time.sleep(1)
            app.connect(SLOW, screen)
            begin = wait_until(app.last_start, 10, "the start of the node")
            ready = begin + SLOW_SECONDS
            radios.to_mobile()
            time.sleep(max(0.0, ready - device.uptime()) + LATE + 2)
            samples = watch.samples()
        switched = next(sample for sample in samples if sample.default == samples[-1].default)
        if switched.end > ready - 0.5:
            raise Skip("the device is too slow, the start had already ended")
        early = [call for call in app.rebinds() if begin + 0.05 < call < ready - 0.05]
        check(not early, "rebind was called during the start, where it does nothing")
        check_rebinds(app, samples, ready, ready)


def test_rebind_idle(app):
    """5.4: while nothing changes, the looks every 30 seconds lead to no call of rebind."""
    device = app.device
    with Radios(device):
        screen = app.with_networks(ALPHA)
        app.begin_log()
        with NetworkWatch(device, 150) as watch:
            app.connect(ALPHA, screen)
            connected = device.uptime()
            time.sleep(65)
            samples = watch.samples()
        check(below(samples[-1]), "the device has no network")
        check_rebinds(app, samples, connected)


def test_rebind_without_network(app):
    """5.4: connected without a network, the library hears nothing until there is one, and then at once."""
    device = app.device
    with Radios(device) as radios:
        app.with_networks(ALPHA)
        radios.switch(False)
        radios.wait_none()
        app.begin_log()
        with NetworkWatch(device, 180) as watch:
            app.connect(ALPHA, app.home())
            time.sleep(LATE + 2)
            radios.switch(True)
            radios.wait_other(60)
            time.sleep(12)  # The WLAN may follow after mobile data.
            samples = watch.samples()
        check(not below(samples[0]), "there was a network before the connection")
        check_rebinds(app, samples)


def test_rebind_address(app):
    """5.4: another address in the same network leads to a call of rebind, and so does its end. A link-local one does not."""
    device = app.device
    with Radios(device) as radios:
        if not (radios.interface or "").startswith("wlan"):
            raise Skip("Android takes over new addresses only in a WLAN")
        app.connect(ALPHA, app.with_networks(ALPHA))
        time.sleep(5)  # The first look.
        addresses = ("169.254.7.7", "198.51.100.77")

        def known(address):
            return any(re.search(r"InterfaceName: %s .*[\s,\[]%s/32" % (radios.interface, re.escape(address)), line) for line in device.agents())

        app.begin_log()
        try:
            with NetworkWatch(device, 180) as watch:
                time.sleep(1)
                for address in addresses:
                    device.shell("ip addr add %s/32 dev %s" % (address, radios.interface))
                    try:
                        wait_until(lambda: known(address), 10, "Android knows the new address")
                    except Fail:
                        raise Skip("Android does not take over an address that the test adds") from None
                    time.sleep(LATE + 2)
                    device.shell("ip addr del %s/32 dev %s" % (address, radios.interface))
                    wait_until(lambda: not known(address), 10, "Android has forgotten the address")
                    time.sleep(LATE + 2)
                samples = watch.samples()
        finally:
            for address in addresses:
                device.shell("ip addr del %s/32 dev %s 2>/dev/null" % (address, radios.interface))
        check(any(below(s) and ipaddress.ip_address(addresses[1]) in below(s)[1] for s in samples), "the observation has missed the address")
        check_rebinds(app, samples)


def test_rebind_flight_mode(app):
    """5.4: in flight mode there is no call of rebind, and after it one for the network that follows."""
    device = app.device
    with Radios(device) as radios:
        app.connect(ALPHA, app.with_networks(ALPHA))
        time.sleep(5)  # The first look.
        app.begin_log()
        with NetworkWatch(device, 180) as watch:
            time.sleep(1)
            radios.flight(True)
            radios.wait_none()
            time.sleep(LATE + 2)
            radios.flight(False)
            radios.wait_other(60)
            time.sleep(12)  # The WLAN may follow after mobile data.
            samples = watch.samples()
        check_rebinds(app, samples)
        check(device.tun(ALPHA.address), "the network is not connected any more")


def looks_up(device, name):
    """True if the device itself finds the address of a name, without a VPN."""
    try:
        return device.shell("ping -c 1 -W 1 " + name, timeout=40).startswith("PING")
    except Fail:
        return False


def without_dns(device, radios):
    """The reason if no DNS server answers in the WLAN or with mobile data, otherwise None. Begins and ends in the WLAN, without a VPN.
    Uses another name than the stand-in, whose answer would be in Android's cache then."""
    if not looks_up(device, "example.org"):
        return "no DNS server answers in the WLAN"
    radios.to_mobile()
    answered = looks_up(device, "example.org")
    radios.to_wlan()
    return None if answered else "no DNS server answers with mobile data"


def test_names_switch(app):
    """13.3: foreign names are answered by the network below, also after the change to mobile data from the background, and after the way back."""
    device = app.device
    with Radios(device) as radios:
        radios.need_both()
        app.with_networks(FOREIGN)
        reason = without_dns(device, radios)
        if reason:
            raise Skip(reason)
        app.begin_log()
        app.connect(FOREIGN, app.home())
        device.wait_screen(lambda s: s.word("Connected"), 8, "Connected on the home screen")
        time.sleep(5)  # The first look.
        begin = device.uptime()
        app.open_page(FOREIGN)  # Without a list, this leads to a call of rebind, section 13.5.
        app.wait_answer(begin, "before the change")
        app.leave()
        background = radios.wait_background()
        time.sleep(12)  # No lookup is open any more.
        begin = device.uptime()
        radios.to_mobile()
        app.wait_answer(begin, "after the change to mobile data")
        time.sleep(12)
        begin = device.uptime()
        radios.to_wlan()
        app.wait_answer(begin, "after the way back to the WLAN")
        if not background:
            raise Skip("Android does not keep mobile data in the background, the rest is right")


def page_about_lockdown(app, net, when, *wanted):
    """The page of a network, opened from the home screen and left again, has these sentences about what Android blocks and no others."""
    app.open_page(net)
    if wanted:
        app.see(*wanted)
    time.sleep(3)
    texts = app.page_texts()
    for text in (LOCKDOWN, LOCKDOWN_APPS):
        check(any(text in t for t in texts) == (text in wanted), "%s, %s: the page %s: %s"
              % (net.name, when, "does not say" if text in wanted else "says", text))
    app.leave()


def connect_from_home(app, net):
    app.connect(net, app.home())
    app.device.wait_screen(lambda s: s.word("Connected") and s.toggle(net.name).checked, 8, "Connected on the home screen")


def test_lockdown(app):
    """8: with "Block connections without VPN", the page says what Android blocks: while connected, without all traffic, since Android 10."""
    device = app.device
    app.with_networks(ALPHA, FULL)
    with Lockdown(device) as lockdown:
        says = (LOCKDOWN,) if device.sdk() >= 29 else ()
        connect_from_home(app, ALPHA)
        page_about_lockdown(app, ALPHA, "without always-on VPN")
        lockdown.set(False)
        page_about_lockdown(app, ALPHA, "always-on VPN that blocks nothing")
        index = device.index(ALPHA.address)
        if says:
            # An open page changes by itself.
            app.open_page(ALPHA)
            lockdown.set(True)
            app.seek(lambda s: s.has(LOCKDOWN), "the open page says what Android blocks", 12)
            lockdown.set(False)
            device.wait_screen(lambda s: not s.has(LOCKDOWN), 12, "the open page does not say any more that Android blocks")
            app.leave()
        lockdown.set(True)
        page_about_lockdown(app, ALPHA, "blocked since the connection", *says)
        page_about_lockdown(app, FULL, "not connected")
        lockdown.set(False)
        page_about_lockdown(app, ALPHA, "not blocked any more")
        check(device.index(ALPHA.address) == index, "the VPN was connected again")
        lockdown.set(True)
        connect_from_home(app, FULL)
        page_about_lockdown(app, FULL, "all traffic")
        page_about_lockdown(app, ALPHA, "another network is connected")
        app.switch(FULL, False, app.home())
        app.wait_no_tun()
        page_about_lockdown(app, ALPHA, "nothing is connected")
        connect_from_home(app, ALPHA)
        page_about_lockdown(app, ALPHA, "blocked before the connection", *says)


def test_lockdown_apps(app):
    """8: the page says that apps outside the VPN have no connection: with lockdown, whatever the network carries, if the connection has such apps."""
    device = app.device
    app.with_networks(ALPHA, FULL)
    with Lockdown(device) as lockdown:
        since_10 = device.sdk() >= 29
        connect_from_home(app, FULL)
        lockdown.set(True)
        exclude_first_app(app, FULL)
        page_about_lockdown(app, FULL, "the choice is newer than the connection")
        app.switch(FULL, False, app.home())
        app.wait_no_tun()
        page_about_lockdown(app, FULL, "not connected")
        connect_from_home(app, FULL)
        page_about_lockdown(app, FULL, "all traffic, and an app outside", *((LOCKDOWN_APPS,) if since_10 else ()))
        lockdown.set(False)
        page_about_lockdown(app, FULL, "an app outside, but nothing is blocked")
        lockdown.set(True)
        exclude_first_app(app, ALPHA)
        connect_from_home(app, ALPHA)
        page_about_lockdown(app, ALPHA, "not all traffic, and an app outside", *((LOCKDOWN, LOCKDOWN_APPS) if since_10 else ()))


def test_lockdown_switch(app):
    """5.4, 13.3: with lockdown, Android before 12 does not name the network below. The home screen, rebind and foreign names work all the same."""
    device = app.device

    def still_connected(when):
        def right(screen):
            return screen.word("Connected") and not screen.says(NO_NETWORK)

        device.wait_screen(right, 10, when + ": Connected on the home screen")
        stays(lambda: right(device.screen()), 4, when + ": the home screen does not say Connected any more")

    with Radios(device) as radios, Lockdown(device) as lockdown:
        radios.need_both()
        app.with_networks(FOREIGN)
        reason = without_dns(device, radios)
        connect_from_home(app, FOREIGN)
        time.sleep(5)  # The first look.
        app.begin_log()
        with NetworkWatch(device, 240) as watch:
            time.sleep(1)
            lockdown.set(True)  # This is no change of the network.
            still_connected("with lockdown")
            for change, when in ((radios.to_mobile, "after the change to mobile data"), (radios.to_wlan, "after the way back to the WLAN")):
                begin = device.uptime()
                change()
                if not reason:
                    app.wait_answer(begin, when)
                still_connected(when)
            samples = watch.samples()
        check_rebinds(app, samples)
        if reason:
            raise Skip(reason + ", the rest is right")


USUAL = [test_import_refused, test_import_full, test_screenshots, test_connect, test_check_crash,
         test_full_tunnel, test_start_error, test_node_error, test_replace, test_replace_refused,
         test_quick_toggling, test_slow_start, test_replace_starting, test_crash_in_foreground,
         test_crash_in_background, test_crash_limit, test_disk,
         test_join, test_join_code, test_join_killed, test_reply_errors, test_join_secrets, test_renew,
         test_renew_other_ca,
         test_invite, test_invite_file_refused, test_invite_errors, test_invite_update, test_invite_other_device,
         test_invite_foreign, test_invite_check_refused, test_invite_back, test_invite_killed, test_invite_secrets,
         test_names_import, test_names_connect, test_names_without_servers, test_names_old, test_use_names,
         test_private_dns_before, test_private_dns_changes, test_names_list, test_names_page, test_names_two,
         test_names_crash, test_names_secrets, test_names_refused, test_names_reply, test_names_invite,
         test_groups_import, test_groups_join, test_groups_page, test_groups_devices,
         test_device_copy, test_browser, test_browser_conditions,
         test_settings_used, test_settings_question, test_settings_choices, test_settings_replaced, test_settings_refused,
         test_settings_start_error, test_settings_process_dies, test_settings_sentence, test_settings_invite, test_settings_secrets,
         test_rebind_switch, test_rebind_checked, test_rebind_idle, test_rebind_without_network, test_rebind_address,
         test_names_switch, test_lockdown, test_lockdown_apps, test_lockdown_switch]
MORE = [test_replace_refused_dns, test_small_mtu, test_remove_unreadable, test_discard,
        test_disconnect_while_waiting, test_notification_action,
        test_excluded_app, test_delete, test_consent, test_update,
        test_join_paste, test_join_kept, test_join_notification, test_join_screenshots, test_join_confirm,
        test_reply_refused, test_request_refused, test_request_questions, test_request_gone,
        test_request_remains, test_renew_off, test_renew_older, test_renew_refused_start,
        test_renew_without_ca, test_delete_with_request,
        test_invite_statements, test_invite_older, test_invite_choice, test_invite_connected, test_invite_update_off,
        test_invite_request_stays, test_invite_screenshots,
        test_names_import_zones, test_names_without_dns, test_names_old_others, test_use_names_off,
        test_private_dns_flip, test_private_dns_refused, test_private_dns_waiting, test_names_later, test_names_rate,
        test_names_not_stored, test_names_deleted, test_names_many, test_browser_lookups_off, test_browser_excluded,
        test_browser_other_zone, test_names_refused_others,
        test_groups_expired,
        test_settings_questions, test_settings_notification, test_settings_node_ends, test_settings_given_up, test_settings_interrupted,
        test_settings_expired, test_settings_meanwhile, test_settings_renewed, test_settings_deleted, test_settings_storage,
        test_settings_app_update, test_settings_unreached, test_settings_both_crash, test_settings_both_fail, test_settings_finished,
        test_rebind_starting, test_rebind_flight_mode]
SLOWEST = [test_reboot, test_settings_reboot]


# Settings of the device


class Settings:
    """Changes settings for the tests and restores them."""

    WANTED = [("secure", "show_ime_with_hard_keyboard", "0"),
              ("global", "stay_on_while_plugged_in", "7"),
              ("global", "window_animation_scale", "0"),
              ("global", "transition_animation_scale", "0"),
              ("global", "animator_duration_scale", "0"),
              ("global", "private_dns_mode", "opportunistic"),
              ("global", "private_dns_specifier", None)]  # Only restored.

    def __init__(self, device):
        self.device = device
        self.before = []
        self.density = None

    def change(self):
        shell = self.device.shell
        for space, name, value in self.WANTED:
            self.before.append((space, name, shell("settings get %s %s" % (space, name))))
            if value is not None:
                shell("settings put %s %s %s" % (space, name, value))
        text = shell("wm density")
        physical = re.search(r"Physical density: (\d+)", text)
        override = re.search(r"Override density: (\d+)", text)
        if physical:
            # Small enough that every page fits on the screen without scrolling.
            self.density = override.group(1) if override else "reset"
            shell("wm density %d" % max(120, int(physical.group(1)) // 2))
        shell("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")

    def restore(self):
        shell = self.device.shell
        if self.density:
            shell("wm density " + self.density)
        for space, name, value in self.before:
            if value in ("null", ""):
                shell("settings delete %s %s" % (space, name))
            else:
                shell("settings put %s %s %s" % (space, name, shlex.quote(value)))


def run_test(test, app):
    name = test.__name__[len("test_"):]
    begin = time.monotonic()
    try:
        test(app)
        result, reason = "PASS", ""
    except Skip as error:
        result, reason = "SKIP", str(error)
    except Fail as error:
        result, reason = "FAIL", str(error)
    except Exception as error:  # An error of the script must not hide the other results.
        result, reason = "FAIL", "error in the test: %s: %s" % (type(error).__name__, error)
    print("%s %s (%.0f s)%s" % (result, name, time.monotonic() - begin, ": " + reason if reason else ""), flush=True)
    return result


def main():
    parser = argparse.ArgumentParser(description="Tests of the app with the stand-in from outside.")
    parser.add_argument("serial", nargs="?", help="serial number of the device as in 'adb devices'")
    parser.add_argument("tests", nargs="*", help="names of tests, otherwise the usual ones")
    parser.add_argument("--all", action="store_true", help="also the slower and less important tests")
    parser.add_argument("--reboot", action="store_true", help="also the tests that restart the device")
    parser.add_argument("--wipe", action="store_true", help="allow a device that is not an emulator")
    parser.add_argument("--list", action="store_true", help="show the names of the tests")
    options = parser.parse_args()

    known = {t.__name__[len("test_"):]: t for t in USUAL + MORE + SLOWEST}
    if options.list:
        for name, test in known.items():
            print("%-26s %s" % (name, test.__doc__))
        return 0
    if not options.serial:
        parser.error("the serial number of the device is missing")
    unknown = [name for name in options.tests if name not in known]
    if unknown:
        parser.error("unknown tests: " + ", ".join(unknown))
    if options.tests:
        tests = [known[name] for name in options.tests]
    else:
        tests = USUAL + (MORE if options.all else []) + (SLOWEST if options.reboot else [])

    device = Device(options.serial)
    settings = Settings(device)
    app = App(device)
    begin = time.monotonic()
    results = []
    # Nothing is changed or deleted before these checks.
    try:
        device.become_root()
        # After a restart, Android 8 and 9 end the app once more when the user is unlocked, if its data were deleted before.
        wait_until(lambda: "RUNNING_UNLOCKED" in device.shell("am get-started-user-state 0"), 120,
                   "the user of the device is unlocked. Is there a screen lock?", 1)
        emulator = "1" in (device.shell("getprop ro.kernel.qemu"), device.shell("getprop ro.boot.qemu"))
        if not emulator and not options.wipe:
            sys.exit("this is not an emulator. --wipe allows to delete the data of the app on it")
        device.uid()
        if not device.shell("run-as %s id" % APP).startswith("uid="):
            sys.exit("the installed app is not a debug build")
        if "-standin" not in device.shell("dumpsys package %s | grep versionName" % APP):
            sys.exit("the installed app contains the real library, install the build type standin")
    except Fail as error:
        sys.exit("the device cannot be used: %s" % error)
    try:
        device.shell("pm clear " + APP)
        device.shell("pm grant %s android.permission.POST_NOTIFICATIONS" % APP)
        # Without this, Android would ask in front of the page for invitations.
        device.shell("pm grant %s android.permission.CAMERA" % APP)
        device.shell("appops set %s ACTIVATE_VPN allow" % APP)
        settings.change()
        results = [run_test(test, app) for test in tests]
    except Fail as error:
        print("the device cannot be prepared: %s" % error)
        return 2
    finally:
        try:
            app.show_keyboard()
            settings.restore()
            device.shell("setprop debug.bok.standin 0; am force-stop " + APP)
            device.shell("pm clear " + APP)
            device.shell("appops set %s ACTIVATE_VPN default; rm -f %s %s %s/bok-test-*" % (APP, DUMP, WATCH, DOWNLOADS))
        except Fail as error:
            print("the device could not be restored completely: %s" % error)
    print("%d passed, %d failed, %d skipped, %.0f s" % (
        results.count("PASS"), results.count("FAIL"), results.count("SKIP"), time.monotonic() - begin))
    return 1 if "FAIL" in results else 0


if __name__ == "__main__":
    sys.exit(main())
