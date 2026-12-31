package com.ditchoom.transport.network.recorded

import com.ditchoom.network.BlockReason
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream

/** One network a device was on, with the addresses it had there: only ever compared with each other, never printed. */
internal class Attached(
    val id: NetworkId,
    val v4: Set<String>,
    val v6: Set<String>,
) {
    fun of(family: Char): Set<String> = if (family == '6') v6 else v4
}

/** What a device's log says of its networks from [at] on, in milliseconds of the wall clock. */
internal class DeviceMoment(
    val at: Double,
    val system: NetworkState,
    /** The platform's network, if its addresses are known. */
    val default: Attached?,
    val others: List<Attached>,
)

/** The networks a phone's log names over time, one moment for each line. */
internal class DeviceLog(
    val moments: List<DeviceMoment>,
) {
    /** The last moment at or before [at], or -1. */
    fun indexAt(at: Double): Int {
        var low = 0
        var high = moments.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (moments[mid].at <= at) low = mid + 1 else high = mid
        }
        return low - 1
    }
}

/** Every line of a text file or of a gzip file, also of one that was cut in the middle. */
internal fun File.eachLine(each: (String) -> Unit) {
    val stream: InputStream = inputStream().buffered(1 shl 16)
    try {
        (if (name.endsWith(".gz")) GZIPInputStream(stream, 1 shl 16) else stream).bufferedReader(Charsets.ISO_8859_1).use { reader ->
            while (true) each(reader.readLine() ?: break)
        }
    } catch (_: java.io.EOFException) {
        // The app was stopped while it wrote: what is there counts.
    } catch (_: java.util.zip.ZipException) {
        // As above.
    }
}

/** The walk app's event files on Android: every callback of the default network and of any network, as the platform gave them. */
internal class AndroidEvents(
    files: List<File>,
) {
    /** When each connection was dialled, and by which build. */
    val dials = HashMap<String, Double>()
    val builds = HashMap<String, String>()
    var model = "Android"
        private set
    val log: DeviceLog

    private class Net {
        var kind: NetworkKind? = null
        var internet: InternetAccess = InternetAccess.Observed.Pending
        var v4: Set<String> = emptySet()
        var v6: Set<String> = emptySet()
    }

    init {
        val moments = ArrayList<DeviceMoment>()
        val nets = HashMap<Long, Net>()
        val any = LinkedHashSet<Long>()
        var default = NO_NETWORK
        var build = "?"
        val lines = LinkedHashSet<String>()
        for (file in files) file.eachLine { if (it.isOfInterest()) lines += it }
        for (line in lines.sortedBy { it.substringBefore(' ').toLongOrNull() ?: 0L }) {
            val part = line.split(' ')
            val at = part[0].toDoubleOrNull() ?: continue
            when {
                part[2] == "app" -> {
                    build = part.firstOrNull { it.startsWith("commit=") }?.removePrefix("commit=") ?: build
                    model = part.firstOrNull { it.startsWith("model=") }?.removePrefix("model=") ?: model
                    // Its callbacks are registered anew, and say everything again.
                    nets.clear()
                    any.clear()
                    default = NO_NETWORK
                    continue
                }
                part[3] == "DIAL" -> {
                    val name = "${part[2]}-${part[4].removePrefix("id=")}"
                    dials[name] = at
                    builds[name] = build
                    continue
                }
            }
            val which = part[4]
            val id = part[5].toLongOrNull() ?: continue
            val net = nets.getOrPut(id) { Net() }
            when (part[6]) {
                "available" -> if (which == "default") default = id else any += id
                "lost" -> {
                    if (which == "default") {
                        if (default == id) default = NO_NETWORK
                    } else {
                        any -= id
                    }
                }
                "caps" -> {
                    net.kind = kindOf(part[7])
                    net.internet = internetOf(part[8].split(','))
                }
                "link" -> {
                    val addresses = line.substringAfter("addresses=[", "").substringBefore(']').split(", ")
                    net.v4 = addresses.filter { it.startsWith("v4/") }.toSet()
                    net.v6 = addresses.filter { it.startsWith("v6/") && !it.startsWith("v6/link/") }.toSet()
                }
            }

            fun attached(of: Long): Attached? = nets[of]?.let { n -> n.kind?.let { Attached(NetworkId.Link(it, of), n.v4, n.v6) } }
            val on = attached(default)
            if (default != NO_NETWORK && on == null) continue
            val system = if (on == null) NetworkState.Offline else NetworkState.Routable(on.id, nets.getValue(default).internet)
            moments += DeviceMoment(at, system, on, any.filter { it != default }.mapNotNull(::attached))
        }
        log = DeviceLog(moments)
    }

    private fun String.isOfInterest(): Boolean = " phone NET " in this || " DIAL id=" in this || " app START " in this

    private fun kindOf(name: String): NetworkKind =
        when (name) {
            "wifi" -> NetworkKind.Wifi
            "cellular" -> NetworkKind.Cellular
            "ethernet" -> NetworkKind.Ethernet
            "vpn" -> NetworkKind.Vpn(emptySet())
            else -> NetworkKind.Other(name)
        }

    private fun internetOf(caps: List<String>): InternetAccess =
        when {
            "not-suspended" !in caps -> InternetAccess.Observed.Blocked(BlockReason.Suspended)
            "captive" in caps -> InternetAccess.Observed.Blocked(BlockReason.CaptivePortal)
            "validated" in caps -> InternetAccess.Observed.Confirmed
            else -> InternetAccess.Observed.Pending
        }

    private companion object {
        const val NO_NETWORK = -1L
    }
}

/** What an iPhone's probe wrote of the device into each connection's own trace (`OS_NET`), one line for each change. */
internal object AppleLines {
    fun moment(
        at: Double,
        fields: String,
        ids: HashMap<NetworkKind, NetworkId>,
    ): DeviceMoment {
        val state = fields.substringAfter("state=").substringBefore(' ').split('|')
        val links =
            fields.substringAfter("links=", "").substringBefore(' ').split(';').associate {
                it.substringBefore('=') to
                    it.substringAfter('=', "")
            }

        fun attached(
            id: NetworkId,
            prefix: String,
        ): Attached {
            val all =
                links
                    .filterKeys { it.startsWith(prefix) }
                    .values
                    .flatMap { it.split(',') }
                    .filter { it.isNotEmpty() && it != "-" }
            return Attached(
                id,
                all.filter { ':' !in it }.toSet(),
                all.filter { ':' in it && !it.startsWith("fe80", ignoreCase = true) }.toSet(),
            )
        }

        fun idOf(token: String): NetworkId {
            val part = token.split(':')
            val kind =
                when (part.getOrNull(1)) {
                    "Wifi" -> NetworkKind.Wifi
                    "Cellular" -> NetworkKind.Cellular
                    "Ethernet" -> NetworkKind.Ethernet
                    else -> NetworkKind.Other(part.getOrNull(1).orEmpty())
                }
            return NetworkId.Link(kind, part.last().toLongOrNull() ?: 0L).also { ids[kind] = it }
        }
        val system =
            when (state[0]) {
                "Routable" -> NetworkState.Routable(idOf(state[1]), InternetAccess.Unobserved)
                "LinkLocal" -> NetworkState.LinkLocal(idOf(state[1]))
                "Offline" -> NetworkState.Offline
                else -> NetworkState.Unknown
            }
        val mobile = attached(ids[NetworkKind.Cellular] ?: NetworkId.KindOnly(NetworkKind.Cellular), "pdp_ip")
        val wifi = attached(ids[NetworkKind.Wifi] ?: NetworkId.KindOnly(NetworkKind.Wifi), "en0")
        val on = system.networkId
        val all = listOf(wifi, mobile).filter { it.v4.isNotEmpty() || it.v6.isNotEmpty() }
        return DeviceMoment(at, system, all.firstOrNull { it.id == on }, all.filter { it.id != on })
    }
}
