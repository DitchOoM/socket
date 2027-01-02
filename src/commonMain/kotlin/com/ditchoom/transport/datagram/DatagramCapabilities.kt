@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.transport.datagram

import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.transport.ExperimentalDatagramApi

/**
 * The capabilities a datagram endpoint actually supports (a keyed context, built once when the endpoint opens) on its platform: the control-plane fields it
 * can set or report, plus the one data-plane requirement its send path imposes
 * ([DatagramCapability.SendBuffers]).
 *
 * Decision §10.2: the full control-plane **surface** ships everywhere ([ReceivedDatagram] read fields,
 * [DatagramSendOptions] send fields), but each field is implemented to the platform's real ceiling
 * and the ceiling is advertised here. Consumers (quiche, ICE) read this **once in commonMain and
 * branch once** — the same code auto-optimizes per platform because the actual's capability set
 * differs. There is no per-platform consumer code.
 *
 * Each flag's absence degrades to a **correct** mode (§7.2):
 * - **Advisory** ([DatagramCapability.DscpSend], [DatagramCapability.HopLimitSend]) absent → the send field is a documented no-op
 *   (unmarked traffic), never wrong bytes.
 * - **Correctness-critical** ([DatagramCapability.DontFragment]) absent → advertised absent here, **never silently
 *   no-op'd**; quiche only grows datagram size past the 1200-byte floor when DF is truly present.
 * - **Read fields** ([DatagramCapability.EcnReceive], [DatagramCapability.HopLimitReceive], [DatagramCapability.LocalAddressReceive]) absent → the
 *   [ReceivedDatagram] carries the typed absent state ([Ecn.Unknown] / [HopLimit.Unknown] / [LocalAddress.Unknown]).
 * - [DatagramCapability.LocalAddressReceive] / [DatagramCapability.SourceAddressSelect] (IP_PKTINFO) absence is the only *functional*
 *   limit, and only for a multi-homed single-socket server; single-homed servers and ICE
 *   (socket-per-candidate) don't need it, and high-scale relays deploy where it exists.
 *
 * [DatagramCapability.SendBuffers] inverts that reading: it is the one field whose **presence**
 * constrains the caller rather than whose absence degrades a feature. It is not a control-plane
 * feature at all — see its own doc.
 *
 * The empirically-measured platform values are:
 *
 * | Feature | Linux native | JVM/Android NIO | Apple POSIX srv | Apple NW client | Node dgram |
 * |---|---|---|---|---|---|
 * | ecnSend | ✅ | ✅ (IP_TOS, unmasked) | ✅ | ❌ | ❌ |
 * | ecnReceive | ✅ | ❌ | ✅ | ❌ | ❌ |
 * | dscpSend | ✅ | ✅ | ✅ | ⚠️ svc-class | ❌ |
 * | dontFragment | ✅ (IP_MTU_DISCOVER v4 / IPV6_DONTFRAG v6) | ✅ (JDK 19+) | ✅ | ❌ | ❌ |
 * | hopLimitSend | ✅ | ❌ (only multicast TTL) | ✅ | ⚠️ | ✅ (setTTL) |
 * | hopLimitReceive | ✅ | ❌ | ✅ | ❌ | ❌ |
 * | localAddressReceive | ✅ | ❌ | ⚠️/✅ | ❌ | ❌ |
 * | sourceAddressSelect | ✅ | ❌ | ⚠️ | ❌ | ❌ |
 */
@ExperimentalDatagramApi
class DatagramCapabilities private constructor(
    private val values: Array<Any>,
) {
    /**
     * What this endpoint says about [key]. Total: a key the endpoint never set answers its [DatagramCapability.absent],
     * which is the conservative, correct mode. Read once when the consumer is built, never per datagram.
     */
    @Suppress("UNCHECKED_CAST")
    operator fun <T : Any> get(key: DatagramCapability<T>): T = values[key.index] as T

    /** These capabilities with [key] answering [value]; this instance is unchanged. */
    fun <T : Any> with(
        key: DatagramCapability<T>,
        value: T,
    ): DatagramCapabilities {
        val next = values.copyOf()
        next[key.index] = value
        return DatagramCapabilities(next)
    }

    override fun toString(): String =
        DatagramCapabilityKeys.all.joinToString(prefix = "DatagramCapabilities(", postfix = ")") {
            "${it.name}=${values[it.index]}"
        }

    /** Builds a [DatagramCapabilities] when an endpoint opens: every key not [set] answers its absent state. */
    @ExperimentalDatagramApi
    class Builder internal constructor() {
        private val values: Array<Any> = Array(DatagramCapabilityKeys.all.size) { DatagramCapabilityKeys.all[it].absent }

        /** [key] answers [value]. */
        fun <T : Any> set(
            key: DatagramCapability<T>,
            value: T,
        ) {
            values[key.index] = value
        }

        /** [key] is [Support.Present]. */
        fun present(key: DatagramCapability<Support>) = set(key, Support.Present)

        internal fun build(): DatagramCapabilities = DatagramCapabilities(values.copyOf())
    }

    @ExperimentalDatagramApi
    companion object {
        /**
         * No control-plane capabilities: the conservative default. A minimal or in-memory endpoint advertises this; every
         * control-plane read yields its typed absent state and every advisory send field is a no-op. Correct on every
         * platform. [DatagramCapability.SendBuffers] is [BufferMemory.AnyBuffer] here, a real claim rather than an absent
         * one: a capability-less endpoint accepts any buffer.
         */
        val None: DatagramCapabilities = DatagramCapabilities { }

        /** Builds the capabilities of one endpoint: `DatagramCapabilities { present(DatagramCapability.EcnSend) }`. */
        operator fun invoke(build: Builder.() -> Unit): DatagramCapabilities = Builder().apply(build).build()
    }
}

/** Whether a platform can do one thing. A two-state type, not a Boolean: each capability names what its absence costs. */
@ExperimentalDatagramApi
enum class Support {
    /** The platform cannot: an advisory send field is a no-op, a read field is its typed absent state. */
    Absent,

    /** The platform does it. */
    Present,
}

/** What an endpoint's send path needs of a payload's memory (see [DatagramCapability.SendBuffers]). */
@ExperimentalDatagramApi
enum class BufferMemory {
    /** A heap-backed buffer is accepted too (JVM NIO copies internally; an in-memory endpoint's send is itself a copy). */
    AnyBuffer,

    /** The payload must be backed by native memory: the send hands that address straight to the OS. */
    NativeOnly,
}

/**
 * One key of a [DatagramCapabilities] context; the value type is the key's. Keys are a closed set: an endpoint answers each
 * one, or its [absent] state.
 */
@ExperimentalDatagramApi
sealed class DatagramCapability<T : Any>(
    internal val index: Int,
    val name: String,
    /** What an endpoint that does not set this key answers. */
    val absent: T,
) {
    /** Can stamp an ECN codepoint on outgoing datagrams ([DatagramSendOptions.ecn]). */
    data object EcnSend : DatagramCapability<Support>(0, "ecnSend", Support.Absent)

    /** Can report the received ECN codepoint (`Datagram.ecn`). */
    data object EcnReceive : DatagramCapability<Support>(1, "ecnReceive", Support.Absent)

    /** Can set the DiffServ codepoint on outgoing datagrams ([DatagramSendOptions.dscp]). Advisory. */
    data object DscpSend : DatagramCapability<Support>(2, "dscpSend", Support.Absent)

    /**
     * Can set the IP Don't-Fragment bit ([DatagramSendOptions.fragmentation]). **Correctness-critical:** when absent, a
     * consumer must assume DF is unavailable and hold a conservative MTU floor.
     */
    data object DontFragment : DatagramCapability<Support>(3, "dontFragment", Support.Absent)

    /** Can set the outgoing TTL / hop limit ([DatagramSendOptions.hopLimit]). Advisory. */
    data object HopLimitSend : DatagramCapability<Support>(4, "hopLimitSend", Support.Absent)

    /** Can report the received TTL / hop limit (`Datagram.hopLimit`). */
    data object HopLimitReceive : DatagramCapability<Support>(5, "hopLimitReceive", Support.Absent)

    /** Can report which local IP received a datagram (`Datagram.localAddress`, IP_PKTINFO). */
    data object LocalAddressReceive : DatagramCapability<Support>(6, "localAddressReceive", Support.Absent)

    /** Can pin the source local IP per send ([DatagramSendOptions.source], IP_PKTINFO). */
    data object SourceAddressSelect : DatagramCapability<Support>(7, "sourceAddressSelect", Support.Absent)

    /** Multicast join/leave is available. */
    data object Multicast : DatagramCapability<Support>(8, "multicast", Support.Absent)

    /**
     * What the send path needs of a payload's memory. **Correctness-critical, and a data-plane property**: a consumer that
     * allocates its own outbound datagrams must honour [BufferMemory.NativeOnly] when choosing its
     * [com.ditchoom.buffer.BufferFactory], or the send fails at transmit time. Only the channel can answer this (one process
     * can run an in-memory endpoint and a real socket on the same platform), so it is not a platform-level value. The
     * absent state is [BufferMemory.AnyBuffer]: every endpoint that does not need a raw address stays correct without
     * saying anything.
     */
    data object SendBuffers : DatagramCapability<BufferMemory>(9, "sendBuffers", BufferMemory.AnyBuffer)
}

/**
 * Every key, by its index. Not in [DatagramCapability] itself: its initialiser would then make its subclasses, each of which initialises it
 * first, and a thread that reads one key while another opens an endpoint would each hold the class the other waits for, for ever.
 */
internal object DatagramCapabilityKeys {
    val all: List<DatagramCapability<*>> =
        listOf(
            DatagramCapability.EcnSend,
            DatagramCapability.EcnReceive,
            DatagramCapability.DscpSend,
            DatagramCapability.DontFragment,
            DatagramCapability.HopLimitSend,
            DatagramCapability.HopLimitReceive,
            DatagramCapability.LocalAddressReceive,
            DatagramCapability.SourceAddressSelect,
            DatagramCapability.Multicast,
            DatagramCapability.SendBuffers,
        )
}
