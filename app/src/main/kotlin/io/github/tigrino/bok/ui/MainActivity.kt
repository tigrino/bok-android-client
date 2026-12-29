package io.github.tigrino.bok.ui

import android.Manifest
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.tigrino.bok.R
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model: MainViewModel by viewModels()
    private var wanted: String? = null

    private val confirmVpn = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) {
            wanted?.let(model::connect)
        } else {
            Toast.makeText(this, R.string.error_not_confirmed, Toast.LENGTH_LONG).show()
        }
        wanted = null
    }

    // The VPN works without it, only the notification is missing then.
    private val askNotification = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        confirmAndConnect()
    }

    private fun connect(id: String) {
        wanted = id
        if (Build.VERSION.SDK_INT >= 33) {
            askNotification.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            confirmAndConnect()
        }
    }

    private fun confirmAndConnect() {
        val question = VpnService.prepare(this)
        if (question != null) {
            confirmVpn.launch(question)
        } else {
            wanted?.let(model::connect)
            wanted = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // No field of this app is of use to a password manager, and some contain keys.
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        wanted = savedInstanceState?.getString("wanted")
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { model.watch() } }
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColors else lightColors) {
                // home, import, log, network:ID or apps:ID
                var place by rememberSaveable { mutableStateOf("home") }
                val network = model.listing?.networks?.find { it.id == place.substringAfter(':', "") }
                fun back() {
                    if (place == "import") model.discardImport()
                    place = if (place.startsWith("apps:")) "network:" + place.substringAfter(':') else "home"
                }
                BackHandler(place != "home") { back() }
                when {
                    place == "import" -> ImportScreen(model, ::back)
                    place == "log" -> LogScreen(model, ::back)
                    place.startsWith("network:") && network != null ->
                        NetworkScreen(model, network, ::connect, { place = "apps:" + network.id }, ::back)
                    place.startsWith("apps:") && network != null ->
                        AppsScreen(network, { app, excluded -> model.excludeApp(network.id, app, excluded) }, ::back)
                    else -> HomeScreen(model, ::connect) { place = it }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("wanted", wanted)
    }
}

private val darkColors = darkColorScheme(
    primary = Color(0xFFF0DDA8), onPrimary = Color(0xFF2B2300),
    primaryContainer = Color(0xFF4A4020), onPrimaryContainer = Color(0xFFF8EBC4),
    background = Color(0xFF0E1220), surface = Color(0xFF0E1220), surfaceContainerHighest = Color(0xFF232A40),
)
private val lightColors = lightColorScheme(
    primary = Color(0xFF32406B), onPrimary = Color.White,
    primaryContainer = Color(0xFFDDE2F6), onPrimaryContainer = Color(0xFF16203F),
)
