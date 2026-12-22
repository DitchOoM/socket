package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.loop.Loop
import com.ditchoom.quic.quiche.core.loop.LoopPlacing
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.LoopStart
import com.ditchoom.quic.quiche.core.loop.placingOfThisRuntime
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.loop.startLoop
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.sendRuleOfThisRuntime
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.link.NativeLinks
import kotlin.time.Duration

/**
 * A set of client loops whose connections keep their idle read buffers per loop ([IdleReadBank]): the one set production and every
 * test makes. Each loop is made with its bank, and a connection placed on it gets that bank from the loop's [com.ditchoom.quic.quiche.core.loop.RunningLoop],
 * typed, so a connection never meets another loop's.
 */
internal fun LoopSet(
    size: Int,
    clock: LoopClock = MonotonicClock,
    flightArenaBytes: Int = LoopMemory.ARENA_BYTES,
    stack: NetStack,
    sends: SendRule = sendRuleOfThisRuntime,
    datagrams: DatagramClass = DatagramClass.Standard,
    handlerStallBound: Duration = HandlerPool.DEFAULT_STALL_BOUND,
    starter: (Loop, String) -> LoopStart = ::startLoop,
    placing: LoopPlacing = placingOfThisRuntime,
    links: (NetStack) -> NativeLinks = NetStack::platformLinks,
): LoopSet<IdleReadBank> =
    LoopSet(size, IdleReadBank::forLoop, clock, flightArenaBytes, stack, sends, datagrams, handlerStallBound, starter, placing, links)
