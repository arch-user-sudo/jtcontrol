package dev.jt.control

import android.graphics.Color
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/** One PC running jtcontrold, as announced on the local network. */
data class Peer(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val accent: Int?,
    val rainbow: Boolean,
)

/**
 * Finds jtcontrold instances on the Wi-Fi network: broadcasts a probe to
 * UDP port 4713 and collects the replies. Every PC has its own stable id,
 * so several machines answering at once stay distinct.
 */
object Discovery {

    const val DEFAULT_PORT = 4713

    fun scan(timeoutMs: Int = 1500): List<Peer> {
        val peers = LinkedHashMap<String, Peer>()
        val socket = DatagramSocket()
        try {
            socket.broadcast = true
            socket.soTimeout = 250
            val probe = "JTCONTROL-DISCOVER 1\n".toByteArray(Charsets.UTF_8)
            for (target in broadcastTargets()) {
                runCatching {
                    socket.send(DatagramPacket(probe, probe.size, target, DEFAULT_PORT))
                }
            }
            val buffer = ByteArray(512)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val line = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    parse(line, packet.address.hostAddress)?.let { peers[it.id] = it }
                } catch (_: SocketTimeoutException) {
                    // keep waiting until the deadline
                }
            }
        } finally {
            socket.close()
        }
        return peers.values.toList()
    }

    private fun broadcastTargets(): Set<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (address in nif.interfaceAddresses) {
                    address.broadcast?.let { targets.add(it) }
                }
            }
        }
        return targets
    }

    private fun parse(line: String, host: String): Peer? {
        // JTCONTROL-HERE 1 <id> <name> <port> <accent> <rainbow>
        val parts = line.split(' ')
        if (parts.size < 5 || parts[0] != "JTCONTROL-HERE") {
            return null
        }
        val port = parts[4].toIntOrNull() ?: DEFAULT_PORT
        val accent = parts.getOrNull(5)
            ?.takeIf { it.startsWith("#") }
            ?.let { runCatching { Color.parseColor(it) }.getOrNull() }
        return Peer(
            id = parts[2],
            name = parts[3],
            host = host,
            port = port,
            accent = accent,
            rainbow = parts.getOrNull(6) == "1",
        )
    }
}
