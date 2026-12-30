package net.tigr.bok

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ComponentInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Sections 1, 2, 4, 5.1 and 9.7: what Android knows about the installed app. */
@RunWith(AndroidJUnit4::class)
class ManifestTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = "net.tigr.bok"

    @Suppress("DEPRECATION")
    private val info: PackageInfo = context.packageManager.getPackageInfo(
        context.packageName,
        PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS,
    )

    private val components: List<ComponentInfo> =
        listOf<Array<out ComponentInfo>?>(info.activities, info.services, info.receivers, info.providers)
            .filterNotNull().flatMap { it.asList() }

    private fun component(name: String): ComponentInfo = components.single { it.name == "$app.$name" }

    private fun service(name: String): ServiceInfo = component(name) as ServiceInfo

    @Test
    fun onlyTwoComponentsAreExported() {
        assertEquals(
            setOf("$app.ui.MainActivity", "$app.vpn.BokVpnService"),
            components.filter { it.exported }.map { it.name }.toSet(),
        )
    }

    @Test
    fun componentsOfLibrariesAreRemoved() {
        assertEquals(emptyList<String>(), components.map { it.name }.filterNot { it.startsWith("$app.") })
    }

    @Test
    fun onlyAndroidMayUseTheVpnService() {
        assertEquals(Manifest.permission.BIND_VPN_SERVICE, service("vpn.BokVpnService").permission)
    }

    @Test
    fun componentsRunInTheirProcesses() {
        val main = context.packageName
        assertEquals(main, component("ui.MainActivity").processName)
        assertEquals(main, component("vpn.GuardService").processName)
        assertEquals(main, component("vpn.UpdateReceiver").processName)
        assertEquals("$main:vpn", component("vpn.BokVpnService").processName)
        assertEquals("$main:vpn", component("vpn.ControlService").processName)
        assertEquals("$main:check", component("vpn.CheckService").processName)
    }

    /** Section 9.7: invitations come neither from links nor from other apps. The start screen is the only entrance. */
    @Test
    @Suppress("DEPRECATION")
    fun nothingIsAcceptedFromOtherApps() {
        val texts = listOf(
            "bokinv1:AAAA", "bokpart1:7W2T:1/1:AAAA", "https://example.com/", "content://com.example/invite", "file:///invite",
        )
        val intents = texts.map { Intent(Intent.ACTION_VIEW, Uri.parse(it)) } +
            listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_VIEW, Intent.ACTION_PROCESS_TEXT)
                .flatMap { action -> listOf("text/plain", "application/octet-stream", "image/png").map { Intent(action).setType(it) } }
        for (intent in intents) {
            for (category in listOf(null, Intent.CATEGORY_DEFAULT, Intent.CATEGORY_BROWSABLE)) {
                category?.let { intent.addCategory(it) }
                val found = context.packageManager.queryIntentActivities(intent.setPackage(context.packageName), 0)
                assertEquals("$intent", emptyList<String>(), found.map { it.activityInfo.name })
            }
        }
    }

    @Test
    fun checkRunsIsolated() {
        assertNotEquals(0, service("vpn.CheckService").flags and ServiceInfo.FLAG_ISOLATED_PROCESS)
    }

    @Test
    fun vpnServiceIsSystemExempted() {
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
            service("vpn.BokVpnService").foregroundServiceType,
        )
    }

    @Test
    fun backupsAreOff() {
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
    }
}
