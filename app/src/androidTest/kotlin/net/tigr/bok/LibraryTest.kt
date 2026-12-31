package net.tigr.bok

import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Duration
import java.time.Instant
import net.tigr.bok.core.BokCore
import net.tigr.bok.core.CheckResult
import net.tigr.bok.core.Dns
import net.tigr.bok.core.Names
import net.tigr.bok.core.Prefix
import net.tigr.bok.core.createBok
import net.tigr.bok.core.interfaceError
import net.tigr.bok.core.interfaceOf
import net.tigr.bok.core.inviteError
import net.tigr.bok.core.inviteOf
import net.tigr.bok.core.namesError
import net.tigr.bok.core.namesOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/*
 * Tests of the real library through JNI: LibraryTest (version and check), LibraryNodeTest (a node),
 * LibraryIsolatedTest (in the isolated process), LibraryInviteTest (invitations), LibraryNamesTest and LibraryNamesIsolatedTest
 * (names of hosts). They need files with keys that are made for the tests and never committed. In the directory of the project:
 *
 *     make -C bok build
 *     test/device/make-network
 *     adb shell rm -rf /data/local/tmp/bok-library-test
 *     adb push app/build/library-test /data/local/tmp/bok-library-test
 *     adb shell chmod -R a+rX /data/local/tmp/bok-library-test
 *     ./gradlew :app:connectedDebugAndroidTest -PbokAbis=x86_64 \
 *         -Pandroid.testInstrumentationRunnerArguments.tests_regex='.*[.]Library.*'
 *
 * The clock of the device must be right. The files are valid for one year. Without them the tests
 * fail, they are not skipped.
 */

/** Section 3, and sections 12.3, 12.6, 12.7 and 12.10 of the library: version and check. */
@RunWith(AndroidJUnit4::class)
class LibraryTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val library: BokCore = createBok()
    private val keys by lazy { Material.keys }
    private val pki by lazy { Material.pki() }

    @Before
    fun clock() = Material.requireClock()

    private fun check(config: String, keys: String = this.keys, pki: String? = this.pki): String =
        within(20, "check") { library.check(config, keys, pki) }

    private fun valid(what: String, config: String, keys: String = this.keys, pki: String? = this.pki) =
        requireValid(what, check(config, keys, pki))

    @Test
    fun versionNamesTheInterfaces() {
        val version = library.version()
        assertEquals(1, interfaceOf(version))
        assertNull(library.interfaceError())
        val o = JSONObject(version)
        assertEquals(1, o.getInt("interface"))
        assertEquals(1, o.getInt("enroll"))
        assertEquals(1, o.getInt("invite"))
        assertEquals(1, inviteOf(version))
        assertNull(library.inviteError())
        assertEquals(1, o.getInt("names"))
        assertEquals(1, namesOf(version))
        assertNull(library.namesError())
        assertTrue(version, o.getString("bok").isNotBlank())
        assertTrue(version, Regex("""\d+\.\d+\.\d+.*""").matches(o.getString("nebula")))
    }

    @Test
    fun validNetworkGivesEveryField() {
        val result = valid("the phone", Material.text("phone.yml"))
        val expected = CheckResult.Valid(
            networks = listOf(Prefix("10.20.30.7", 24)),
            routes = listOf(Prefix("192.0.2.0", 24)),
            mtu = 1300,
            deviceName = "phone",
            notAfter = result.notAfter,
            dns = null,
            warnings = emptyList(),
            names = Names("bok", listOf("10.20.30.1"), listOf("bok"), emptyList()),
            fingerprint = result.fingerprint,
            groups = NO_GROUPS,
            updates = false,
        )
        assertEquals(expected, result)
        assertTrue("${result.fingerprint}", Regex("[0-9a-f]{64}").matches(result.fingerprint.orEmpty()))
        val created = Instant.ofEpochSecond(Material.text("created").trim().toLong())
        val days = Duration.between(created, Instant.parse(result.notAfter)).toDays()
        assertTrue("valid for $days days", days in 364..366)
    }

    /** Section 14.1. The other certificate shows that each result has its own groups. */
    @Test
    fun groupsAreReported() {
        val phone = valid("the phone", config(), pki = Material.pki(cert = "groups.crt"))
        assertEquals(Material.groups("groups.crt"), phone.groups)
        assertEquals("a long group", true, phone.groups!!.cut)
        val nas = valid("the NAS", config(), pki = Material.pki(cert = "nas.crt", key = "lighthouse.key"))
        assertEquals(Material.groups("nas.crt"), nas.groups)
        assertEquals("exactly as in the certificate", false, nas.groups!!.cut)
    }

    @Test
    fun dnsMtuAndRoutesAreReported() {
        val route = "{route: 198.51.100.77/24, via: 10.20.30.1}"
        val hidden = "{route: 192.0.2.0/24, via: 10.20.30.1, install: false}"
        val result = valid(
            "DNS and routes",
            config(
                tun = "mtu: 1280, unsafe_routes: [$route, $hidden]",
                extra = "dns: {enabled: true, nameservers: [10.20.30.1], search_domains: [example.com]}",
            ),
        )
        assertEquals(1280, result.mtu)
        assertEquals(listOf(Prefix("198.51.100.0", 24)), result.routes)
        assertEquals(Dns(listOf("10.20.30.1"), listOf("example.com"), listOf("example.com")), result.dns)
    }

    @Test
    fun warningsAreReported() {
        val result = valid(
            "warnings",
            config(
                hosts = "\"10.20.30.1\": [\"node.example.com:23817\"]",
                listen = "port: 4242",
                bok = "key_file: /etc/bok/keys",
                extra = "sshd: {enabled: true}",
            ),
        )
        assertEquals(
            setOf(
                "static_host_map contains host names, their DNS queries are not disguised",
                "listen.port 4242 is known as the port of Nebula, use another one",
                "bok.key_file is ignored, the keys are passed separately",
                "sshd is ignored in the library",
            ),
            result.warnings.toSet(),
        )
    }

    @Test
    fun everyCodeIsReported() {
        val all = inputs()
        for (input in all) {
            val answer = check(input.config, input.keys, input.pki)
            if (input.code == null) requireValid(input.name, answer) else requireInvalid(input.name, input.code, answer)
        }
        assertEquals(
            setOf("config", "keys", "ca", "cert", "key", "cert_expired", "cert_not_yet_valid", "internal"),
            all.mapNotNull { it.code }.toSet(),
        )
    }

    @Test
    fun errorsHaveTheTextsOfTheLibrary() {
        fun error(text: String = config(), keys: String = this.keys, pki: String? = this.pki) =
            JSONObject(check(text, keys, pki)).getString("error")
        assertEquals("no bok section in config", error(text = ""))
        assertEquals("keys: line 2: not a bok1 key", error(keys = "# comment\nwrong\n"))
        assertEquals("pki.ca: missing", error(pki = Material.pki(ca = null)))
        assertEquals(
            "pki.ca: must be a PEM text, not a file",
            error(pki = JSONObject(pki).put("ca", "/etc/bok/ca.crt").toString()),
        )
        assertEquals("pki: not a JSON object with the texts ca, cert and key", error(pki = "hello"))
        assertEquals(
            "listen.host: must be an address, not a name",
            error(text = config(listen = "port: 0, host: node.example.com")),
        )
        assertEquals("tun.mtu: must be at least 576", error(text = config(tun = "mtu: 575")))
    }

    @Test
    fun theFirstErrorDecides() {
        requireInvalid("all wrong", "internal", check("bok: [", "wrong", "hello"))
        requireInvalid("configuration, keys and CA wrong", "config", check("bok: [", "wrong", "{}"))
        requireInvalid("keys and CA wrong", "keys", check(config(), "wrong", "{}"))
        requireInvalid("everything of pki missing", "ca", check(config(), keys, "{}"))
    }

    @Test
    fun missingPkiLeavesTheConfigurationAsItIs() {
        val inline = config(extra = Material.pkiSection())
        assertEquals("phone", valid("null", inline, pki = null).deviceName)
        assertEquals("phone", valid("empty object", inline, pki = "{}").deviceName)
        requireInvalid("null without certificates", "ca", check(config(), keys, null))
    }

    @Test
    fun givenPkiReplacesTheConfiguration() {
        val inline = config(extra = Material.pkiSection())
        val other = Material.pki(ca = null, cert = "lighthouse.crt", key = "lighthouse.key")
        val result = valid("certificate and key replaced", inline, pki = other)
        assertEquals("lighthouse", result.deviceName)
        assertEquals(listOf(Prefix("10.20.30.1", 24)), result.networks)
        requireInvalid("only the key replaced", "key", check(inline, keys, Material.pki(null, null, "lighthouse.key")))
    }

    @Test
    fun charactersOfACertificateArrive() {
        val name = Material.text("unicode.name")
        assertTrue("the name has characters outside the basic plane", name.any { it.isSurrogate() })
        assertEquals(name, valid("name", config(), pki = Material.pki(cert = "unicode.crt")).deviceName)
    }

    /** The value goes into the library and comes back in the error of Nebula. */
    @Test
    fun charactersArriveInBothDirections() {
        val answer = check(config(inbound = "{port: any, proto: \"$UNICODE\", host: any}"))
        val error = requireInvalid("unknown protocol", "config", answer).error
        assertTrue("the error quotes the value: $error", UNICODE in error)
    }

    @Test
    fun charactersInKeysAndPkiAreAccepted() {
        valid("comment in the keys", config(), keys = "# $UNICODE\n$keys")
        val ca = "$UNICODE\n" + Material.text("ca.crt")
        // Text in front of a PEM block may be refused as CA, but pki is still JSON.
        val answer = check(config(), keys, JSONObject(pki).put("ca", ca).toString())
        assertTrue("an answer of the library", JSONObject(answer).run { has("certificate") || optString("code") == "ca" })
    }

    /** Such a text has no UTF-8 form. The design does not say what happens, but there must be an answer. */
    @Test
    fun halfOfACharacterGivesAnAnswer() {
        for (half in listOf("\uD842", "\uDFB7", "\uDFB7\uD842")) {
            JSONObject(check(config() + "# $half\n"))
            JSONObject(check(config(), "# $half\n$keys"))
            JSONObject(check(config(), keys, pki.dropLast(1) + ",\"x\":\"$half\"}"))
        }
    }

    @Test
    fun zeroBytesAreRefused() {
        for (input in zeroInputs()) {
            requireInvalid("zero byte ${input.name}", "config", check(input.config, input.keys, input.pki))
        }
    }

    /** Exactly at the limit in bytes, with characters of four bytes. */
    @Test
    fun largestTextsAreAccepted() {
        valid("configuration of 1 MiB", padded(config(), 1024 * 1024))
        valid("keys of 64 KiB", config(), keys = padded(keys, 64 * 1024))
    }

    @Test
    fun largerTextsAreRefused() {
        val error = requireInvalid("configuration", "config", check(padded(config(), 1024 * 1024 + 1))).error
        assertEquals("config: larger than 1 MiB", error)
        requireInvalid("keys", "keys", check(config(), padded(keys, 64 * 1024 + 1)))
        val pki = JSONObject(pki).put("ca", "x".repeat(1024 * 1024)).toString()
        assertEquals("pki: larger than 1 MiB", requireInvalid("pki", "internal", check(config(), keys, pki)).error)
    }

    private fun hosts(count: Int, addresses: Int) = (1..count).joinToString { host ->
        "\"${lighthouse(host)}\": [" + (1..addresses).joinToString { "\"203.0.113.$host:${20000 + it}\"" } + "]"
    }

    private fun lighthouses(count: Int) = (1..count).joinToString { lighthouse(it) }

    /** The first one is that of the other configurations. None is the address of the phone. */
    private fun lighthouse(number: Int) = if (number == 1) "10.20.30.1" else "10.20.30.${100 + number}"

    private fun names(count: Int) = "extra:\n" + (1..count).joinToString("") { "  n$it: 0\n" }

    private fun levels(count: Int) = "extra: " + "{a: ".repeat(count) + "0" + "}".repeat(count)

    private fun rules(count: Int) = List(count) { "{port: any, proto: tcp, host: any}" }.joinToString()

    @Test
    fun largeConfigurationsAreAccepted() {
        valid("64 addresses for one host", config(hosts = hosts(1, 64)))
        valid("256 addresses", config(hosts = hosts(4, 64)))
        valid("16 lighthouses", config(hosts = hosts(16, 1), lighthouses = lighthouses(16)))
        valid("4096 names in a section", config(extra = names(4096)))
        valid("28 levels", config(extra = levels(26)))
        valid("1000 rules", config(inbound = rules(1000)))
        valid("20000 ports", config(inbound = "{port: 1-20000, proto: tcp, host: any}"))
    }

    @Test
    fun tooLargeConfigurationsAreRefused() {
        val all = "{port: 1-65535, proto: tcp, host: any}"
        val cases = listOf(
            config(hosts = hosts(1, 65)) to "static_host_map: more than 64 addresses for one host",
            config(hosts = hosts(4, 64) + ", \"10.20.30.199\": [\"203.0.113.5:20001\"]") to
                "static_host_map: more than 256 addresses in total",
            config(hosts = hosts(17, 1), lighthouses = lighthouses(17)) to
                "lighthouse.hosts: more than 16 entries",
            config(extra = names(4097)) to "more than 4096 names in one section",
            config(extra = levels(40)) to "more than 32 levels",
            config(extra = "extra: {a: 1, a: 2}") to "repeats the name in line",
            config(inbound = rules(1030)) to "firewall: more than 1024 rules",
            config(inbound = "$all, $all") to
                "firewall: the port ranges of all rules contain more than 65536 ports, use \"any\"",
            config(extra = "x: &x " + "a".repeat(1000) + "\ny: [" + List(5000) { "*x" }.joinToString() + "]") to
                "config: larger than 4 MiB when its aliases are expanded",
        )
        for ((tooLarge, text) in cases) {
            val error = requireInvalid(text, "config", check(tooLarge)).error
            assertTrue("$error instead of $text", text in error)
        }
    }

    @Test
    fun noAnswerContainsAKey() {
        val secrets = Secrets()
        for (input in planted()) secrets.requireNone(input.name, check(input.config, input.keys, input.pki))
        for (input in inputs()) secrets.requireNone(input.name, check(input.config, input.keys, input.pki))
    }

    @Test
    fun checksInSeveralThreadsDoNotMix() {
        val phone = Material.pki()
        val lighthouse = Material.pki(cert = "lighthouse.crt", key = "lighthouse.key")
        val tasks = List(4) { n ->
            background {
                List(10) { valid("in parallel", config(), pki = if (n % 2 == 0) phone else lighthouse).deviceName }
            }
        }
        tasks.forEachIndexed { n, task ->
            assertEquals(setOf(if (n % 2 == 0) "phone" else "lighthouse"), task.within(60, "parallel checks").toSet())
        }
    }

    /** Texts in both directions are released: 60 checks move more than 10 MB. */
    @Test
    fun checksLeaveNoMemoryBehind() {
        val routes = (0 until 900).joinToString { "{route: 10.${100 + it / 256}.${it % 256}.0/24, via: 10.20.30.1}" }
        val large = padded(config(tun = "unsafe_routes: [$routes]"), 192 * 1024)
        val keys = padded(keys, 60 * 1024)
        val pki = pki + " ".repeat(60 * 1024)
        assertEquals(900, valid("900 routes", large, keys, pki).routes.size)
        repeat(5) { check(large, keys, pki) }
        val before = Debug.getNativeHeapAllocatedSize()
        repeat(60) { check(large, keys, pki) }
        val growth = Debug.getNativeHeapAllocatedSize() - before
        assertTrue("native memory grew by $growth bytes", growth < 1_000_000)
    }
}
