package net.tigr.bok.ui

import android.Manifest
import android.content.Intent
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import net.tigr.bok.R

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

    /** Nothing else of an intent is ever read, because every app can send one to this activity, except by this name. */
    private fun started(intent: Intent?) {
        if (intent?.component?.className == QUESTION) model.questionWanted = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        started(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) started(intent)
        enableEdgeToEdge()
        // No field of this app is of use to a password manager, and some contain keys.
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        wanted = savedInstanceState?.getString("wanted")
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { model.watch() } }
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColors else lightColors) {
                // home, import, log, join (the choice), invite, ask (a new request), network:ID, apps:ID, question:ID, renew:ID or request:ID
                var place by rememberSaveable { mutableStateOf("home") }
                val joining = model.joining
                val id = place.substringAfter(':', "")
                val network = model.listing?.networks?.find { it.id == id }
                fun requested(id: String) = model.requests?.requests.orEmpty().any { it.id == id }
                fun go(to: String) {
                    if (place == "import") model.discardImport()
                    joining.leave()
                    model.inviting.leave()
                    place = to
                }
                fun back() = when {
                    // Only the reply is discarded, the request stays open.
                    joining.step != null -> joining.discardReply()
                    place == "invite" && model.inviting.saving -> Unit
                    place == "invite" && model.inviting.step != Inviting.Step.SCAN -> model.inviting.discard()
                    place in setOf("invite", "ask", "import") -> go("join")
                    place.startsWith("apps:") || place.startsWith("renew:") || place.startsWith("question:") -> go("network:" + place.substringAfter(':'))
                    else -> go("home")
                }
                fun home() = go("home")
                fun renew(id: String) = go(if (requested(id)) "request:$id" else "renew:$id")
                val question = model.question
                if (model.questionWanted && question != null && model.listing != null) LaunchedEffect(question) {
                    model.questionWanted = false
                    // On the other pages, the user would lose what they have begun.
                    if (place == "home" || place == "log" || place.startsWith("network:") || place.startsWith("apps:")) go("question:" + question.id)
                }
                BackHandler(place != "home") { back() }
                when {
                    place == "import" -> ImportScreen(model, ::home, ::back)
                    place == "log" -> LogScreen(model, ::back)
                    place == "join" -> JoinChoiceScreen(::go, ::back)
                    place == "invite" -> InviteScreen(model, ::connect, ::home, ::back)
                    place == "ask" -> JoinScreen(model, null, {}, { go("request:$it") }, ::back)
                    place.startsWith("renew:") && network != null ->
                        JoinScreen(model, id, { go("join") }, { go("request:$it") }, ::back)
                    place.startsWith("request:") && (requested(id) || joining.step != null || joining.ready != null) ->
                        OpenRequestScreen(model, id, ::connect, ::home, ::back)
                    place.startsWith("network:") && network != null ->
                        NetworkScreen(model, network, ::connect, { renew(network.id) }, { go("apps:" + network.id) },
                            { go("question:" + network.id) }, ::back)
                    place.startsWith("apps:") && network != null ->
                        AppsScreen(network, { app, excluded -> model.excludeApp(network.id, app, excluded) }, ::back)
                    place.startsWith("question:") && network != null && model.question?.id == id -> model.question?.let { question ->
                        QuestionScreen(network, question, { use -> model.answer(question, use); go("network:$id") }, ::back)
                    }
                    else -> {
                        // What the page belonged to is gone. Otherwise the first "back" would seem to do nothing.
                        if (model.listing != null) LaunchedEffect(place) { place = "home" }
                        HomeScreen(model, ::connect, ::renew, ::go)
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("wanted", wanted)
    }

    companion object {
        /** The name of this activity in the manifest that only this app can use. */
        const val QUESTION = "net.tigr.bok.ui.QuestionEntry"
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
