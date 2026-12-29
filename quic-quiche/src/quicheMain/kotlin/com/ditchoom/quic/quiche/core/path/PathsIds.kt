package com.ditchoom.quic.quiche.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.quiche.MultipathId
import com.ditchoom.quic.quiche.RETIRED_SCID_SLOT_BYTES
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.life.RetiredId
import com.ditchoom.quic.quiche.core.life.SpareId
import com.ditchoom.quic.quiche.core.observe.DriverActions
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlin.jvm.JvmInline

/** How many ids a client handed quiche at once. */
@JvmInline
internal value class Issued(
    val count: Int,
)

/** Whether quiche may take an id while the peer already holds its `active_connection_id_limit` of ours (RFC 9000 §5.1.1). */
internal enum class AtLimit {
    /** quiche refuses the id. */
    Refuse,

    /** quiche takes it and asks the peer to retire the lowest id not yet asked for (Retire Prior To, RFC 9000 §5.1.2). */
    PushOut,
}

/** What quiche did with an id handed to it. */
internal sealed interface Taken {
    /** quiche took it as sequence number [seq]. */
    class Seq(
        val seq: Long,
    ) : Taken

    /** quiche refused it, or no native scratch could be made. */
    data object Refused : Taken
}

/**
 * Hands quiche the source connection ids its peer may use for a new path (quiche issues none itself): what a client
 * needs to probe a path from a new local address, and what the server needs to follow it there. Each id is
 * [QUIC_ISSUED_CONN_ID_LEN] bytes, as the server routes them. The scratch the ids are written through is the
 * issuer's own, made on the first issue and freed with the connection.
 */
internal class IdIssuer(
    private val factory: BufferFactory,
    /** Where each id quiche takes is recorded. */
    private val actions: DriverActions,
) {
    private val scratch = ArrayList<NativeBytes>(1)

    /** Hands quiche [id], refused at the peer's limit unless [atLimit] pushes the lowest id out. */
    fun issue(
        q: QuicheConnRef,
        id: SpareId,
        atLimit: AtLimit = AtLimit.Refuse,
    ): Taken {
        val bytes =
            when (val written = written(id)) {
                is Addressed.Native -> written.bytes
                is Addressed.NotAddressable -> return Taken.Refused
            }
        val at = bytes.address
        val pushOut =
            when (atLimit) {
                AtLimit.Refuse -> false
                AtLimit.PushOut -> true
            }
        val rc = q.api.connNewScid(q.handle, at + CID, QUIC_ISSUED_CONN_ID_LEN, at + TOKEN, pushOut, at + SEQ)
        if (rc < 0) return Taken.Refused
        // quiche writes the sequence number out as a native `uint64_t`.
        val seq = bytes.longAt(SEQ)
        actions.idIssued(seq, atLimit.ordinal)
        return Taken.Seq(seq)
    }

    /** Hands quiche [id] for [path], one of several (RFC 10069) and not the handshake's. */
    fun issueOn(
        q: QuicheConnRef,
        path: MultipathId,
        id: SpareId,
    ): Taken {
        val at =
            when (val written = written(id)) {
                is Addressed.Native -> written.bytes.address
                is Addressed.NotAddressable -> return Taken.Refused
            }
        return q.api.connNewScidOnPath(q.handle, path, at + CID, QUIC_ISSUED_CONN_ID_LEN, at + TOKEN).fold(
            { seq ->
                actions.idIssued(seq, AtLimit.Refuse.ordinal)
                Taken.Seq(seq)
            },
            { Taken.Refused },
        )
    }

    /** The scratch with [id] written: big-endian, as the server's routes read an id's bytes into its two halves. */
    private fun written(id: SpareId): Addressed {
        val held = held()
        if (held is Addressed.Native) {
            val out = held.bytes.owner
            out.resetForWrite()
            out.writeLong(id.c0)
            out.writeLong(id.c1)
            out.writeLong(id.token0)
            out.writeLong(id.token1)
        }
        return held
    }

    fun free() {
        for (bytes in scratch) bytes.free()
        scratch.clear()
    }

    private fun held(): Addressed {
        if (scratch.isNotEmpty()) return Addressed.Native(scratch[0])
        val made = NativeBytes.of(factory.allocate(BYTES.bytes))
        when (made) {
            is Addressed.Native -> scratch.add(made.bytes)
            is Addressed.NotAddressable -> Unit
        }
        return made
    }

    companion object {
        private const val CID = 0
        private const val TOKEN = 16
        private const val SEQ = 32

        /** The size of the scratch an issuer writes ids through. */
        const val BYTES = 40
    }
}

/**
 * Reads the ids the peer retired out of quiche, which drops them as it reads: the native slots they are written into
 * are the connection's own, made when the first id is retired and freed with the connection.
 */
@Confined
internal class RetiredReader(
    private val factory: BufferFactory,
) {
    private val scratch = ArrayList<NativeBytes>(1)
    private var slots = 0

    /**
     * Every id the peer retired since the last read, however many quiche holds: the slots grow to the count quiche
     * reports before it drains them all. Each is [QUIC_ISSUED_CONN_ID_LEN] bytes, as every id a connection here hands
     * quiche is (the handshake id included); a slot of another length is no id of ours and is passed over.
     */
    fun read(q: QuicheConnRef): List<RetiredId> {
        val count = q.api.connRetiredScids(q.handle)
        if (count == 0) return emptyList()
        val bytes =
            when (val held = held(maxOf(count, SLOTS))) {
                is Addressed.Native -> held.bytes
                is Addressed.NotAddressable -> return emptyList()
            }
        val yielded = minOf(q.api.connDrainRetiredScids(q.handle, bytes.address, slots), slots)
        val ids = ArrayList<RetiredId>(yielded)
        for (slot in 0 until yielded) {
            val at = slot * RETIRED_SCID_SLOT_BYTES
            if (bytes.byteAt(at) == QUIC_ISSUED_CONN_ID_LEN) ids.add(RetiredId(bigEndian(bytes, at + 1), bigEndian(bytes, at + 1 + WORD)))
        }
        return ids
    }

    fun free() {
        for (bytes in scratch) bytes.free()
        scratch.clear()
        slots = 0
    }

    /** Scratch of at least [wanted] slots: the one held, or a larger one in its place. */
    private fun held(wanted: Int): Addressed {
        if (scratch.isNotEmpty() && slots >= wanted) return Addressed.Native(scratch[0])
        free()
        val made = NativeBytes.of(factory.allocate((wanted * RETIRED_SCID_SLOT_BYTES).bytes))
        when (made) {
            is Addressed.Native -> {
                scratch.add(made.bytes)
                slots = wanted
            }
            is Addressed.NotAddressable -> Unit
        }
        return made
    }

    private fun bigEndian(
        bytes: NativeBytes,
        from: Int,
    ): Long {
        var value = 0L
        for (i in from until from + WORD) value = (value shl BITS) or bytes.byteAt(i).toLong()
        return value
    }

    private companion object {
        const val SLOTS = 32
        const val WORD = 8
        const val BITS = 8
    }
}
