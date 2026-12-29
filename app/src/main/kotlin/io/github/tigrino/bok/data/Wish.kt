package io.github.tigrino.bok.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The network that is supposed to be connected. It is deleted by everything that ends a
 * connection on purpose or with an error, so if it still exists after the process of the VPN
 * has gone, that process has crashed.
 */
class Wish(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "wish"))

    val id: String? get() = read()?.optString("id")?.takeIf { it.isNotEmpty() }

    fun set(id: String) {
        // Restarts of the same network keep counting, otherwise a crash at every start
        // would never reach the limit.
        val old = read()?.takeIf { it.optString("id") == id }
        write(id, old.times())
    }

    fun clear() = file.delete()

    /**
     * Call it after a crash. Returns how long to wait before the next attempt in milliseconds,
     * or null if nothing is to be restarted.
     */
    fun nextAttempt(now: Long): Long? {
        val old = read() ?: return null
        val delay = restartDelay(old.times(), now)
        if (delay == null) clear() else write(old.getString("id"), old.times() + now)
        return delay
    }

    private fun read(): JSONObject? = try {
        JSONObject(file.readFully().decodeToString())
    } catch (e: IOException) {
        null
    } catch (e: JSONException) {
        null
    }

    private fun write(id: String, times: List<Long>) {
        val data = JSONObject().put("id", id).put("crashes", JSONArray(times)).toString().encodeToByteArray()
        val out = file.startWrite()
        try {
            out.write(data)
            file.finishWrite(out)
        } catch (e: IOException) {
            file.failWrite(out)
        }
    }

    private fun JSONObject?.times(): List<Long> {
        val list = this?.optJSONArray("crashes") ?: return emptyList()
        return (0 until list.length()).map { list.getLong(it) }.takeLast(MAX_RESTARTS)
    }
}

private const val MAX_RESTARTS = 5
private const val PERIOD_MS = 10 * 60_000L

/** Waits longer after every crash and gives up after five within ten minutes. */
fun restartDelay(crashes: List<Long>, now: Long): Long? {
    val recent = crashes.count { now - it in 0 until PERIOD_MS }
    return if (recent >= MAX_RESTARTS) null else (1L shl (2 * recent)) * 250 - 250
}
