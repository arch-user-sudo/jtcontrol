package dev.jt.control

import android.graphics.Color
import android.os.SystemClock
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.LinkedBlockingDeque

/**
 * Line-based connection to one jtcontrold instance.
 *
 * Commands are queued from any thread and written by a dedicated writer
 * thread; a reader thread parses the greeting and any replies. The queue
 * coalesces consecutive pointer motion, so a slow link can never build up
 * seconds of stale deltas: motion collapses to its running sum while
 * clicks and keys keep their exact order. A heartbeat detects half-dead
 * connections and a hard close guarantees the socket never outlives the
 * client object.
 */
class ControlClient(
    private val host: String,
    private val port: Int,
    private val token: String,
    private val callback: Callback,
) {

    interface Callback {
        fun onGreeting(
            id: String,
            name: String,
            accent: Int?,
            authRequired: Boolean,
            systemRainbow: Boolean,
        )
        fun onLine(line: String)
        fun onDisconnected(reason: String)
    }

    private sealed interface Entry {
        data class Motion(val dx: Float, val dy: Float, val scroll: Boolean) : Entry
        data class Line(val text: String) : Entry
        data object Stop : Entry
    }

    private val queue = LinkedBlockingDeque<Entry>()
    @Volatile private var closed = false
    @Volatile private var finished = false
    @Volatile private var lastInbound = 0L
    @Volatile private var socket: Socket? = null
    @Volatile private var writer: BufferedWriter? = null

    fun start() {
        Thread({ readLoop() }, "jtcontrol-reader").apply { isDaemon = true }.start()
        Thread({ writeLoop() }, "jtcontrol-writer").apply { isDaemon = true }.start()
        Thread({ heartbeatLoop() }, "jtcontrol-heartbeat").apply { isDaemon = true }.start()
    }

    fun send(line: String) {
        if (!closed) {
            queue.offerLast(Entry.Line(line))
        }
    }

    fun sendMotion(dx: Float, dy: Float, scroll: Boolean) {
        if (closed || finished) {
            return
        }
        synchronized(queue) {
            val tail = queue.peekLast()
            if (tail is Entry.Motion && tail.scroll == scroll) {
                queue.pollLast()
                queue.offerLast(Entry.Motion(tail.dx + dx, tail.dy + dy, scroll))
            } else {
                queue.offerLast(Entry.Motion(dx, dy, scroll))
            }
        }
    }

    fun close() {
        closed = true
        queue.offerLast(Entry.Stop)
        // Hard close: a writer stuck in flush() on a dead Wi-Fi link would
        // otherwise keep the socket alive forever.
        runCatching { socket?.close() }
    }

    /** Keeps the connection honest: the daemon answers PING with PONG, so a
     * silent link is detected instead of accepting input for minutes. */
    private fun heartbeatLoop() {
        while (!closed && !finished) {
            try {
                Thread.sleep(HEARTBEAT_MS)
            } catch (_: InterruptedException) {
                return
            }
            if (closed || finished) {
                return
            }
            val last = lastInbound
            if (last != 0L && SystemClock.uptimeMillis() - last > LINK_TIMEOUT_MS) {
                finish("link timeout")
                return
            }
            send("PING")
        }
    }

    private fun readLoop() {
        try {
            val connection = Socket()
            socket = connection
            connection.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            connection.tcpNoDelay = true
            // DSCP EF: the AP's Wi-Fi voice queue serves input ahead of
            // best-effort traffic instead of behind it.
            runCatching { connection.trafficClass = LOW_LATENCY_TOS }
            // A small send buffer bounds how much stale input the kernel can
            // hold when the link stalls.
            connection.sendBufferSize = SEND_BUFFER
            if (closed) {
                connection.close()
                return
            }
            val reader = BufferedReader(InputStreamReader(connection.getInputStream()))
            val out = BufferedWriter(OutputStreamWriter(connection.getOutputStream()))
            writer = out

            val greeting = reader.readLine()
                ?: throw IllegalStateException("empty greeting")
            parseGreeting(greeting, out)
            lastInbound = SystemClock.uptimeMillis()

            while (!closed) {
                val line = reader.readLine() ?: break
                lastInbound = SystemClock.uptimeMillis()
                callback.onLine(line)
            }
            finish("connection closed")
        } catch (e: Exception) {
            finish(e.message ?: "connection failed")
        }
    }

    private fun parseGreeting(line: String, out: BufferedWriter) {
        // JTCONTROL 1 <id> <name> <port> <accent> <auth> <rainbow> <session>
        val parts = line.trim().split(' ')
        if (parts.size < 4 || parts[0] != "JTCONTROL") {
            throw IllegalStateException("not a jtcontrold greeting")
        }
        val id = parts[2]
        val name = parts[3]
        val accent = parts.getOrNull(5)
            ?.takeIf { it.startsWith("#") }
            ?.let { runCatching { Color.parseColor(it) }.getOrNull() }
        val authRequired = parts.getOrNull(6) == "1"
        val systemRainbow = parts.getOrNull(7) == "1"
        callback.onGreeting(id, name, accent, authRequired, systemRainbow)
        if (authRequired && token.isNotEmpty()) {
            out.write("AUTH $token\n")
            out.flush()
        }
    }

    private fun writeLoop() {
        val batch = ArrayList<Entry>(32)
        val motion = StringBuilder(48)
        try {
            while (true) {
                val first = queue.takeFirst()
                if (first == Entry.Stop) {
                    break
                }
                // Write everything already queued in one go: a burst costs
                // one flush instead of one per line.
                batch.clear()
                batch.add(first)
                // Same lock as sendMotion's peekLast/pollLast pair: a
                // concurrent drain could otherwise remove a Line that
                // sendMotion is about to replace with a coalesced Motion.
                synchronized(queue) {
                    queue.drainTo(batch)
                }
                var stop = false
                for (entry in batch) {
                    if (entry == Entry.Stop) {
                        stop = true
                        break
                    }
                }
                val out = writer
                if (out != null) {
                    for (entry in batch) {
                        when (entry) {
                            is Entry.Stop -> break
                            is Entry.Line -> {
                                out.write(entry.text)
                                out.write("\n")
                            }
                            is Entry.Motion -> {
                                motion.setLength(0)
                                motion.append(
                                    if (entry.scroll) "pointer scroll " else "pointer move ",
                                )
                                appendHundredths(motion, entry.dx)
                                motion.append(' ')
                                appendHundredths(motion, entry.dy)
                                out.write(motion.toString())
                                out.write("\n")
                            }
                        }
                    }
                    out.flush()
                }
                if (stop) {
                    break
                }
            }
        } catch (_: Exception) {
            // The reader reports the disconnect.
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun finish(reason: String) {
        if (finished) {
            return
        }
        finished = true
        closed = true
        queue.offerLast(Entry.Stop)
        runCatching { socket?.close() }
        callback.onDisconnected(reason)
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 4000
        private const val HEARTBEAT_MS = 1000L
        private const val LINK_TIMEOUT_MS = 6000L
        private const val SEND_BUFFER = 8192
        private const val LOW_LATENCY_TOS = 0xB8

        /** Appends [value] like "%.2f" without the cost of a Formatter. */
        private fun appendHundredths(builder: StringBuilder, value: Float) {
            // Out of the touch delta range, or not finite: let the
            // Formatter handle it (exact, and never on the hot path).
            if (!value.isFinite() || value > 1.0e9f || value < -1.0e9f) {
                builder.append(String.format(Locale.US, "%.2f", value))
                return
            }
            var magnitude = value
            if (magnitude < 0f || (magnitude == 0f && 1f / magnitude < 0f)) {
                builder.append('-')
                magnitude = -magnitude
            }
            val scaled = Math.round(magnitude.toDouble() * 100.0)
            builder.append(scaled / 100)
            builder.append('.')
            val fraction = scaled % 100
            if (fraction < 10) {
                builder.append('0')
            }
            builder.append(fraction)
        }
    }
}
