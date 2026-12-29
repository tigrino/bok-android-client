package io.github.tigrino.bok.data

import android.content.Context
import java.io.File
import java.io.IOException
import org.json.JSONException
import org.json.JSONObject

/** Why the last connection failed or ended. */
data class Problem(
    /** Of the network, null if no network was involved. */
    val id: String?,
    val text: String,
)

/** Keeps the last problem in a file, because the process that knows it may be gone. */
class LastError(context: Context) {
    private val file = File(context.noBackupFilesDir, "error")

    fun read(): Problem? = try {
        val o = JSONObject(file.readText())
        Problem(if (o.isNull("id")) null else o.getString("id"), o.getString("text"))
    } catch (e: IOException) {
        null
    } catch (e: JSONException) {
        null
    }

    fun write(problem: Problem) = try {
        file.replace(JSONObject().put("id", problem.id).put("text", problem.text).toString().encodeToByteArray())
    } catch (e: IOException) {
        // The notification still tells the user.
    }

    fun clear() {
        file.delete()
    }
}
