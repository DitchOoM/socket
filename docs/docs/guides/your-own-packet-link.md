---
id: your-own-packet-link
title: Your own packet link
sidebar_label: Your own packet link
---

A packet link is what sits under a channel of datagrams: a tunnel, a relay, a radio, a test. Write one, and the same channel
and the same QUIC that run on our sockets run on it, with the same owner, close report, observers and recording.

A link is `DatagramLink` in `com.ditchoom.io.datagram`. Five members are yours to write (`waits`, `maxPayload`, `send`, `receive`,
`close`); `info`, `capability` and `forget` have a true default. It never suspends: a call answers at once, and a link that has
news tells the loop by calling `wake.fire()` from any thread. The loop asks for no datagram before it is told there is one, so a
wake that is not fired is a datagram nobody reads.

The link below is a loopback: what is sent comes back. `sendEach` and `receiveEach` do the bookkeeping of the batch (they settle each
record, and stop at the first "no room"); the lambda only moves one datagram.

```kotlin top
import com.ditchoom.io.datagram.Arrival
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.LoopWake
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.got
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.io.datagram.sendEach
import com.ditchoom.io.datagram.tooLarge
import com.ditchoom.sansio.EngineApi
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(EngineApi::class, ExperimentalAtomicApi::class)
class LoopbackLink(
    private val room: Int = 16,
) : DatagramLink {
    private val wake = LoopWake()
    private val queue = ArrayDeque<ByteArray>()
    private val ended = AtomicInt(0)

    override val waits: LinkWaits = LinkWaits.Callbacks(wake)

    override fun maxPayload(peer: PeerKey): PayloadLimit = PayloadLimit.of(1200)

    override fun send(records: SendRecords): SendResult {
        if (ended.load() == 1) return SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        val took =
            records.sendEach { memory, offset, length, _ ->
                synchronized(queue) {
                    if (queue.size >= room) {
                        RecordOutcome.WouldBlock
                    } else {
                        queue.addLast(ByteArray(length) { memory[offset + it] })
                        RecordOutcome.Sent
                    }
                }
            }
        // News for the loop: a datagram to read. (Room that comes again is polled for: the link says `roomWake = RoomWake.Signalled` to fire for it instead.)
        if (took is SendResult.Took && took.count > 0) wake.fire()
        return took
    }

    override fun receive(into: ReceiveRecords): ReceiveResult {
        if (ended.load() == 1) return ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        val got =
            into.receiveEach { index, memory, offset, roomInSlot ->
                val next = synchronized(queue) { queue.firstOrNull() }
                when {
                    next == null -> Arrival.Nothing
                    next.size > roomInSlot -> {
                        synchronized(queue) { queue.removeFirst() }
                        into.tooLarge(PeerKey.Unknown)
                    }
                    else -> {
                        synchronized(queue) { queue.removeFirst() }
                        for (i in next.indices) memory[offset + i] = next[i]
                        into.got(index, offset, next.size, PeerKey.Unknown)
                    }
                }
            }
        return got
    }

    override fun close(): LinkClosed {
        ended.store(1)
        // Whoever waits on the link is woken, and is answered that it ended.
        wake.fire()
        return LinkClosed.Closed
    }
}
```

Open a channel over it; it ends with the block, and takes the link with it:

```kotlin top
import com.ditchoom.io.datagram.receive
import com.ditchoom.transport.datagram.openDatagrams

@OptIn(EngineApi::class)
suspend fun heardOnTheLoopback() =
    openDatagrams(over = LoopbackLink()) {
        val eight = BufferFactory.Default.allocate(8.bytes).also { it.writeLong(7) }.also { it.resetForRead() }
        send(eight)
        receive { println("heard ${it.payload.remaining} bytes") }
    }
```

`openDatagrams` is the form of `openUdp` that names one fixed peer. The channel belongs to its owner and closes the link when the owner ends.
A link whose `waits` are not `LinkWaits.Callbacks` is answered `DatagramsNotOpened.WaitNotServed`: those are the waits of our own sockets.

## QUIC over the link

`connectQuic(Quiche, over = link, local, peer, ...)` and `bindQuic(Quiche, over = link, local, ...)` run QUIC on the link with
nothing copied between the link and the engine and no thread beside the engine's own loop. `local` is the address QUIC names this end by;
it need not be an address any host has. A link belongs to one connection or one listener at a time, and is the caller's: the connection
does not close it. Each datagram the link receives must say who it came from (`got(index, offset, length, from)`), which is what QUIC
uses to tell paths apart.

## Prove it with the contract

The rules a link must keep are in `com.ditchoom:io-testkit`, and the one you write is held to them by extending `DatagramLinkContract`:

```kotlin skip="a test class: it goes in a test source set"
class LoopbackLinkContractTests : DatagramLinkContract() {
    override suspend fun rig(): DatagramLinkRig = LoopbackRig()
}
```

It checks a wake before, while and after we ask; room again after "no room"; a close while something waits; an arrival larger than the slot;
that the end is told once; and that nothing is touched after the close. A link that breaks one fails with a message that says which. Our own
UDP links run the same rules.
