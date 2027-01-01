package net.tigr.bok.vpn

import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import net.tigr.bok.core.Question

/**
 * Answers the names that do not belong to the network through the network below, for the library at the other end of [socket].
 * What the user looks up is never logged. Nothing that goes wrong here may end the process, because the VPN runs in it.
 *
 * @param below the network below the VPN at this moment, or null
 * @param newList called in a thread of this class when the library has a new list of names
 */
class ForeignNames(private val socket: ParcelFileDescriptor, private val below: () -> Network?, private val newList: () -> Unit) {
    /** A query that is not answered yet. */
    private class Open(val number: Int) {
        val cancel = CancellationSignal()

        /** The one that is asked. Null before. */
        var network: Network? = null

        /** Ends it when it takes too long. */
        var timeout: Future<*>? = null

        /** Waits for one of the threads for lookups that block. */
        var task: Runnable? = null
    }

    /** Protects the fields. Nothing that can block happens while it is held. */
    private val lock = Any()

    /** Held while something is written, which can block, and while the socket is closed. It is taken before [lock]. */
    private val writing = Any()
    private var closed = false

    /** In the order of their arrival. */
    private val open = LinkedHashMap<Int, Open>()

    private val timer = ScheduledThreadPoolExecutor(1).apply {
        removeOnCancelPolicy = true
        // No thread while nothing is asked.
        setKeepAliveTime(IDLE_SECONDS, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }

    /** For lookups that block and cannot be cancelled. */
    private val blocking = ThreadPoolExecutor(MAX_BLOCKING, MAX_BLOCKING, IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue())
        .apply { allowCoreThreadTimeOut(true) }

    init {
        thread(name = "names") {
            try {
                receive()
            } catch (e: Throwable) {
                // Without this thread, foreign names get no answer, but the VPN goes on.
            } finally {
                end()
            }
        }
    }

    /** Wakes the thread that receives, which then closes the socket. Can be called more than once. */
    fun close() {
        synchronized(lock) {
            if (closed) return
            try {
                Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR)
            } catch (e: ErrnoException) {
                // The other end is gone already, and with it the reason to wait.
            }
        }
    }

    /** What was asked through another network than [now] gets no answer any more. Returns at once. */
    fun networkChanged(now: Network? = null) {
        val asked = synchronized(lock) { open.values.filter { it.network != null && it.network != now } }
        if (asked.isNotEmpty()) quietly { timer.execute { asked.forEach { finish(it, EMPTY) } } }
    }

    private fun receive() {
        val packet = ByteArray(HEADER + MAX_QUERY)
        while (true) {
            val length = try {
                Os.read(socket.fileDescriptor, packet, 0, packet.size)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                return
            }
            if (length <= 0) return
            if (length < HEADER) continue
            when (packet[0].toInt()) {
                QUERY -> ask(ByteBuffer.wrap(packet).getInt(1), packet.copyOfRange(HEADER, length))
                NEW_LIST -> quietly(newList)
            }
        }
    }

    private fun end() {
        // The library reads all the time. If it did not, a thread that writes would wait until it closes its end, and this one as well.
        synchronized(writing) {
            synchronized(lock) {
                closed = true
                try {
                    socket.close()
                } catch (e: IOException) {
                    // Nothing can be done about it.
                }
            }
        }
        synchronized(lock) { open.values.toList() }.forEach { finish(it, EMPTY) }
        timer.shutdownNow()
        blocking.shutdown()
    }

    private fun ask(number: Int, query: ByteArray) {
        val new = Open(number)
        // If new ones were refused, a few names whose servers never answer could block all others.
        val (same, oldest) = synchronized(lock) {
            val same = open.remove(number)
            val oldest = if (open.size >= MAX_OPEN) open.values.first() else null
            open[number] = new
            same to oldest
        }
        same?.let(::release)
        oldest?.let { finish(it, EMPTY) }
        try {
            val network = below()
            val question = Question.parse(query)
            if (network == null || question == null) return finish(new, EMPTY)
            synchronized(lock) { new.network = network }
            val timeout = timer.schedule({ finish(new, EMPTY) }, TIMEOUT_SECONDS, TimeUnit.SECONDS)
            synchronized(lock) {
                new.timeout = timeout
                // It can have ended meanwhile, for example because the network has changed.
                if (open[number] !== new) timeout.cancel(false)
            }
            if (Build.VERSION.SDK_INT >= 29 && !question.isLocal) askRaw(network, query, new) else askAddresses(network, question, new)
        } catch (e: Throwable) {
            finish(new, EMPTY)
        }
    }

    /** It respects the user's setting for Private DNS. */
    @RequiresApi(29)
    private fun askRaw(network: Network, query: ByteArray, asked: Open) = DnsResolver.getInstance().rawQuery(
        network, query, DnsResolver.FLAG_EMPTY,
        // An executor that refuses work would end the process.
        { task -> quietly(task::run) },
        asked.cancel,
        object : DnsResolver.Callback<ByteArray> {
            override fun onAnswer(answer: ByteArray, rcode: Int) = finish(asked, answer)
            override fun onError(error: DnsResolver.DnsException) = finish(asked, EMPTY)
        },
    )

    /** Knows mDNS and the search domains of the network, which the other way does not. */
    private fun askAddresses(network: Network, question: Question, asked: Open) {
        if (question.type != Question.A && question.type != Question.AAAA) return finish(asked, question.answer(emptyList()))
        val task = Runnable {
            if (!isOpen(asked)) return@Runnable
            val answer = try {
                question.answer(network.getAllByName(question.name).asList())
            } catch (e: Throwable) {
                EMPTY
            }
            finish(asked, answer)
        }
        synchronized(lock) { asked.task = task }
        blocking.execute(task)
    }

    private fun isOpen(asked: Open) = synchronized(lock) { open[asked.number] === asked }

    /** Sends the only answer to a query. Every further one is dropped. */
    private fun finish(asked: Open, answer: ByteArray) {
        synchronized(lock) {
            if (open[asked.number] !== asked) return
            open.remove(asked.number)
        }
        synchronized(writing) {
            // After the end, the number of the descriptor can belong to another file.
            if (!synchronized(lock) { closed }) quietly {
                val content = if (answer.size <= MAX_ANSWER) answer else EMPTY
                val packet = ByteBuffer.allocate(HEADER + content.size).put(ANSWER.toByte()).putInt(asked.number).put(content).array()
                Os.write(socket.fileDescriptor, packet, 0, packet.size)
            }
        }
        release(asked)
    }

    /** Otherwise the tasks of answered queries would pile up. */
    private fun release(asked: Open) {
        val (timeout, task) = synchronized(lock) { asked.timeout to asked.task }
        timeout?.cancel(false)
        task?.let(blocking::remove)
        quietly(asked.cancel::cancel)
    }

    private inline fun quietly(action: () -> Unit) {
        try {
            action()
        } catch (e: Throwable) {
            // See the description of the class.
        }
    }

    private companion object {
        const val QUERY = 1
        const val ANSWER = 2
        const val NEW_LIST = 3
        const val HEADER = 5
        const val MAX_QUERY = 1500
        const val MAX_ANSWER = 8192

        /** Android allows 256 for the whole app, and the node needs some for itself. */
        const val MAX_OPEN = 200
        const val MAX_BLOCKING = 32
        const val TIMEOUT_SECONDS = 10L
        const val IDLE_SECONDS = 30L
        val EMPTY = ByteArray(0)
    }
}
