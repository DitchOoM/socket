package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.quic.quiche.core.observe.ServerCounts

/**
 * How loaded the server is with handshakes, read from the load it is given: calm below a quarter of the handshake bound,
 * busy from a quarter of it, calm again only below an eighth (so the state does not flap around one number). The server
 * tells each change once. Loop thread only. Beyond busy, [sharing] says from when one address's share is kept.
 */
@LoopOnly
internal class Busyness private constructor(
    bound: Int,
    private val begins: Begins,
    private val counts: ServerCounts,
) {
    sealed interface Level {
        data object Calm : Level

        data object Busy : Level
    }

    /** Where busy begins: at a load, or never (validation is not WhenBusy). */
    private sealed interface Begins {
        data object Never : Begins

        class At(
            val load: Long,
            /** From this load on, an address that holds its share is refused more. */
            val sharing: Long,
        ) : Begins
    }

    private val ends = maxOf(1, bound / END_DIVISOR).toLong()
    private var level: Level = Level.Calm

    /**
     * Whether the share of one address is kept at [load]: only from three quarters of the bound on, so a quarter of the slots
     * always stays for others, and one address may use all the rest while nobody else needs it. Many honest clients can share
     * one address (a carrier's NAT, a company, a layer-4 load balancer that hides its clients behind its own address), and the
     * Retry above already keeps made-up addresses out: the share is only against one real address that wants every slot.
     */
    fun sharing(load: Long): Boolean =
        when (begins) {
            is Begins.Never -> false
            is Begins.At -> load >= begins.sharing
        }

    /** The level as of the last [read]. */
    fun level(): Level = level

    /** The level with [load] unfinished or held handshakes, telling a change. */
    fun read(load: Long): Level {
        when (level) {
            is Level.Calm ->
                when (begins) {
                    is Begins.Never -> Unit
                    is Begins.At -> if (load >= begins.load) level = Level.Busy.also { counts.busyBegan(load) }
                }
            is Level.Busy -> if (load < ends) level = Level.Calm.also { counts.busyEnded(load) }
        }
        return level
    }

    companion object {
        /**
         * The server's busyness under [validation]: only [AddressValidation.WhenBusy] has a busy level; with validation off,
         * or a Retry for everyone, the server is never busy and no share is kept.
         */
        fun of(
            validation: AddressValidation,
            bound: Int,
            counts: ServerCounts,
        ): Busyness =
            when (validation) {
                is AddressValidation.WhenBusy ->
                    Busyness(
                        bound,
                        Begins.At(
                            maxOf(1, bound / BEGIN_DIVISOR).toLong(),
                            maxOf(
                                1,
                                bound / SHARING_DENOMINATOR * SHARING_NUMERATOR,
                            ).toLong(),
                        ),
                        counts,
                    )
                is AddressValidation.Off, is AddressValidation.Retry -> Busyness(bound, Begins.Never, counts)
            }

        /** Busy begins at this fraction of the bound: 1/4. */
        const val BEGIN_DIVISOR = 4

        /** The share of an address is kept from this part of the bound on: 3/4 (numerator over denominator). */
        const val SHARING_NUMERATOR = 3
        const val SHARING_DENOMINATOR = 4

        /** Busy ends below this fraction: 1/8. */
        const val END_DIVISOR = 8
    }
}
