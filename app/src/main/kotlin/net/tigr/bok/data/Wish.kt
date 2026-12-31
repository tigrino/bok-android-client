package net.tigr.bok.data

import android.content.Context
import android.provider.Settings
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The network that is supposed to be connected. It is deleted by everything that ends a
 * connection on purpose or with an error, so if it still exists after the process of the VPN
 * has gone, that process has crashed. It is valid until the device restarts.
 */
class Wish(private val context: Context) {
    private val file = File(context.noBackupFilesDir, "wish")

    val id: String? get() = read()?.optString("id")?.takeIf { it.isNotEmpty() }

    /** The instance of the service that has written the wish. */
    val owner: String? get() = read()?.optString("owner")

    /** When the user gave the command, in the time that [command] of the service uses. */
    val command: Long get() = read()?.optLong("command") ?: 0

    fun set(id: String, owner: String = "", command: Long = 0) {
        // Restarts of the same network keep counting, otherwise a crash at every start
        // would never reach the limit.
        val old = read()?.takeIf { it.optString("id") == id }
        write(id, owner, command, old.times())
    }

    fun clear() {
        file.delete()
    }

    /** After the network got another version, whose crashes are its own. Does nothing without a wish. */
    fun forgetCrashes() {
        read()?.let { write(it.getString("id"), it.optString("owner"), it.optLong("command"), emptyList()) }
    }

    /**
     * Call it after a crash. Returns how long to wait before the next attempt in milliseconds,
     * or null if nothing is to be restarted.
     */
    fun nextAttempt(now: Long): Long? {
        val old = read() ?: return null
        val delay = restartDelay(old.times(), now)
        if (delay == null) clear() else write(old.getString("id"), old.optString("owner"), old.optLong("command"), old.times() + now)
        return delay
    }

    private fun read(): JSONObject? = try {
        JSONObject(file.readText()).takeIf { it.optInt("boot", -1) == boot() }
    } catch (e: IOException) {
        null
    } catch (e: JSONException) {
        null
    }

    private fun write(id: String, owner: String, command: Long, times: List<Long>) {
        val data = JSONObject().put("id", id).put("owner", owner).put("command", command).put("boot", boot()).put("crashes", JSONArray(times))
        file.replace(data.toString().encodeToByteArray())
    }

    private fun boot() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    private fun JSONObject?.times(): List<Long> {
        val list = this?.optJSONArray("crashes") ?: return emptyList()
        return (0 until list.length()).map { list.getLong(it) }.takeLast(DELAYS_MS.size)
    }
}

private const val PERIOD_MS = 10 * 60_000L
private val DELAYS_MS = listOf(0L, 1_000L, 5_000L, 30_000L, 60_000L)

/** Waits longer after every crash and gives up after five within ten minutes. */
fun restartDelay(crashes: List<Long>, now: Long): Long? =
    DELAYS_MS.getOrNull(crashes.count { now - it in 0 until PERIOD_MS })
