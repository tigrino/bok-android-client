#!/usr/bin/env python3
"""Tests of the installed app of the build type "standin" from outside: as a user of the screens,
and as an observer of the device. They follow doc/DESIGN.md, sections 5, 6 and 8.

    run.py SERIAL             the usual tests, about four minutes
    run.py SERIAL --all       also the slower and less important ones
    run.py SERIAL --reboot    also always-on VPN after a restart of the device
    run.py SERIAL NAME...     only these tests
    run.py --list             names of the tests

The device must allow "adb root", as an emulator does, and be set to English. THE SCRIPT DELETES
ALL DATA OF THE APP. On anything but an emulator it therefore demands --wipe.

adb is taken from PATH or from $ANDROID_HOME/platform-tools. Every network is entered through the
import page once. After that the script keeps a copy of the encrypted files and puts it back before
each test.
"""

import argparse
import json
import os
import re
import shlex
import shutil
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ElementTree

APP = "net.tigr.bok"
VPN = APP + ":vpn"
CHECK = APP + ":check"
DUMP = "/data/local/tmp/bok-test-screen.xml"
APK = "/data/local/tmp/bok-test.apk"
BASE = "no_backup.test"
BOOT_ID = "cat /proc/sys/kernel/random/boot_id"

NAME = "Name on this device"
CONFIG = "Configuration (YAML)"
KEYS = "Network key"

KEY = "bok1:plainkeymark"
CONFIG_MARK = "plainconfigmark"
ALL_TRAFFIC = "All internet traffic of this device goes through this network"
ALL_NAMES = "All name lookups go to"

FULL_CHECK = {
    "certificate": {"name": "full-phone", "not_after": "2031-06-15T12:00:00Z"},
    "networks": ["10.20.30.4/24"],
    "unsafe_routes": [{"route": "0.0.0.0/0"}, {"route": "192.0.2.0/24"}],
    "mtu": 1280,
    "dns": {"servers": ["192.0.2.53"]},
    "warnings": ["warning-of-full"],
}


def check_line(word, routes, dns=(), mtu=1300):
    """An instruction for the stand-in, with a result like its default but for these values."""
    result = {
        "certificate": {"name": "stand-in", "not_after": "2030-01-01T00:00:00Z"},
        "networks": ["10.20.30.3/24"],
        "unsafe_routes": [{"route": route} for route in routes],
        "mtu": mtu,
    }
    if dns:
        result["dns"] = {"servers": list(dns)}
    return "#%s %s" % (word, json.dumps(result, separators=(",", ":")))


class Net:
    def __init__(self, name, lines, address="10.20.30.3/24", confirm=()):
        self.name = name
        self.lines = ["bok: {}"] + lines
        self.address = address
        self.confirm = confirm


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

    def pid(self, process):
        found = self.shell("pidof " + process).split()
        return found[0] if found else None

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

    def texts(self):
        return [t for n in self.nodes for t in (n.text, n.description) if t]

    def has(self, text):
        return any(text in t for t in self.texts())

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

    def files(self):
        return set(self.device.as_app("find no_backup -type f 2>/dev/null").splitlines())

    def wish(self):
        return any(os.path.basename(f) == "wish" for f in self.files())

    def stop(self):
        self.device.shell("am force-stop " + APP)
        wait_until(lambda: not self.device.tuns(), 10, "the VPN has ended with the app")

    def reset(self):
        """Stops the app and gives it exactly the networks that the script has imported."""
        self.stop()
        copy = "; cp -R %s no_backup" % BASE if self.stored else ""
        self.device.as_app("rm -rf no_backup" + copy)

    def keep(self):
        self.device.as_app("rm -rf %s; cp -R no_backup %s" % (BASE, BASE))

    def open(self):
        self.device.shell("am start -W -n %s/.ui.MainActivity" % APP)
        return self.home()

    def home(self):
        return self.device.wait_screen(
            lambda s: s.button("Import network") and not s.has(CONFIG), 15, "the home screen is shown")

    def with_networks(self, *nets):
        """Home screen of an app that is not connected and has at least these networks."""
        for net in nets:
            if net.name in self.broken:
                raise Fail("%s could not be imported: %s" % (net.name, self.broken[net.name]))
        missing = [n for n in nets if n.name not in self.stored]
        self.reset()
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
        self.device.tap(screen.button("Import network"))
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
        self.device.wait_screen(lambda s: s.has(net.name) and s.button("Import network")
                                and not s.has(CONFIG), 10, "the new network is on the home screen")
        new = [f for f in self.files() - before if re.search(r"[0-9a-f]{8}-[0-9a-f-]{27}", f)]
        check(len(new) == 1, "the import created %d network files" % len(new))
        self.stored[net.name] = new[0]
        self.keep()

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

    def open_page(self, net):
        """Opens the page of a network with a tap on its name on the home screen."""
        self.device.tap(self.home().label(net.name))
        return self.device.wait_screen(lambda s: s.button("Delete") and s.button("Apps outside the VPN"), 6,
                                       "the page of the network")

    def back(self, screen):
        self.device.tap(screen.button("Back"))
        return self.home()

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
    device.tap(screen.button("Back"))
    app.home()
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
    check(screen.button("Remove unreadable networks"), "the button to remove unreadable networks is missing")
    device.tap(screen.button("Remove unreadable networks"))
    screen = device.wait_screen(lambda s: s.button("Delete"), 5, "the question")
    check(app.stored[FULL.name] in app.files(), "the file was removed before the answer")
    device.tap(screen.button("Delete"))
    wait_until(lambda: app.stored[FULL.name] not in app.files(), 5, "the damaged file is removed")
    screen = device.wait_screen(lambda s: s.has(ALPHA.name) and not s.button("Remove unreadable networks"), 5,
                                "the home screen without the button")
    check(app.stored[ALPHA.name] in app.files(), "the readable network was removed as well")


def test_discard(app):
    """8.1: the input is gone when the page is left."""
    device = app.device
    app.open_import(app.with_networks())
    screen = app.fill({NAME: ["net-discard"]})
    device.tap(screen.button("Back"))
    screen = app.open_import(app.home())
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
    screen = app.open_page(ALPHA)
    device.tap(screen.button("Apps outside the VPN"))
    screen = device.wait_screen(lambda s: any(n.checkable for n in s.nodes), 10, "the list of apps")
    device.tap([n for n in screen.nodes if n.checkable and not n.checked][0])
    time.sleep(1)
    device.tap(device.screen().button("Back"))
    screen = device.wait_screen(lambda s: s.button("Apps outside the VPN"), 6, "the page of the network")
    app.back(screen)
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


def test_update(app):
    """6: the VPN returns after an update of the app."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA))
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
    wait_until(lambda: device.tun(ALPHA.address), 10, "the tun device after the update")


def test_reboot(app):
    """5.1, 6: always-on VPN starts the network that was used last after a restart of the device."""
    device = app.device
    app.connect(ALPHA, app.with_networks(ALPHA))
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
        wait_until(lambda: device.tun(ALPHA.address), 90, "the tun device after the restart", 1)
    finally:
        device.shell("settings delete secure always_on_vpn_app; settings delete secure always_on_vpn_lockdown")


USUAL = [test_import_refused, test_import_full, test_screenshots, test_connect, test_check_crash,
         test_full_tunnel, test_start_error, test_node_error, test_replace, test_replace_refused,
         test_quick_toggling, test_slow_start, test_replace_starting, test_crash_in_foreground,
         test_crash_in_background, test_crash_limit, test_disk]
MORE = [test_replace_refused_dns, test_small_mtu, test_remove_unreadable, test_discard,
        test_disconnect_while_waiting, test_notification_action,
        test_excluded_app, test_delete, test_consent, test_update]
SLOWEST = [test_reboot]


# Settings of the device


class Settings:
    """Changes settings for the tests and restores them."""

    WANTED = [("secure", "show_ime_with_hard_keyboard", "0"),
              ("global", "stay_on_while_plugged_in", "7"),
              ("global", "window_animation_scale", "0"),
              ("global", "transition_animation_scale", "0"),
              ("global", "animator_duration_scale", "0")]

    def __init__(self, device):
        self.device = device
        self.before = []
        self.density = None

    def change(self):
        shell = self.device.shell
        for space, name, value in self.WANTED:
            self.before.append((space, name, shell("settings get %s %s" % (space, name))))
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
    parser.add_argument("--reboot", action="store_true", help="also the test that restarts the device")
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
            device.shell("am force-stop " + APP)
            device.shell("pm clear " + APP)
            device.shell("appops set %s ACTIVATE_VPN default; rm -f %s" % (APP, DUMP))
        except Fail as error:
            print("the device could not be restored completely: %s" % error)
    print("%d passed, %d failed, %d skipped, %.0f s" % (
        results.count("PASS"), results.count("FAIL"), results.count("SKIP"), time.monotonic() - begin))
    return 1 if "FAIL" in results else 0


if __name__ == "__main__":
    sys.exit(main())
