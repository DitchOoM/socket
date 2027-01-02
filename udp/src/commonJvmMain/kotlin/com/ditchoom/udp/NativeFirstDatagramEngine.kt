@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(
    InternalIoApi::class,
    InternalSocketApi::class,
    InternalDatagramLoopApi::class,
    ExperimentalSansIoApi::class,
    InternalQnetApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.EngineFellBack
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.tell
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetLoadRefusal
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The engine a JVM or Android app opens its links with: [QnetDatagramEngine] where the host has `libditchoom_qnet` (macOS, Linux,
 * Android: one datagram batch per system call, watched by qnet's own poller), the JDK engine where it does not (Windows, or a classpath
 * without the `udp-natives-<host>` artifact). Falling back is not silent: the first open that has a watch tells an [EngineFellBack] that
 * names what to add; the opens after it do not tell it again.
 *
 * Making the engine does nothing yet: the library is looked for, unpacked and loaded by the first [open] or [linksWaitBy], both of which are
 * called on a thread that may wait. Which of the two engines it is, is settled once, by the first link it hands out or by the first
 * [linksWaitBy]: a loop waits for one kind of link, so its links and its way of waiting are always of the same engine.
 */
internal class NativeFirstDatagramEngine(
    private val load: () -> QnetEngineLoad = { QnetDatagramEngine.ofThisHost() },
    private val fallback: DatagramEngine = JdkDatagramEngine(),
) : DatagramEngine {
    /** Over the library of this host, with [factory] giving the native memory the engine's records and blocks live in. */
    constructor(factory: BufferFactory) : this({ QnetDatagramEngine.ofThisHost(factory) })

    private val told = AtomicBoolean(false)
    private val settled = AtomicReference<Settled>(Settled.NotYet)

    private sealed interface Settled {
        data object NotYet : Settled

        /** For good: what opens every link, and so what the loop waits for. */
        sealed class On(
            val engine: DatagramEngine,
        ) : Settled

        class Native(
            engine: DatagramEngine,
        ) : On(engine)

        class Fallback(
            engine: DatagramEngine,
            val absent: QnetEngineLoad.Absent,
        ) : On(engine)
    }

    /** What a look at the host says now. Kept only by [settle]. */
    private fun look(): Settled.On =
        when (val found = load()) {
            is QnetEngineLoad.Ready -> Settled.Native(found.engine)
            is QnetEngineLoad.Absent -> Settled.Fallback(fallback, found)
        }

    /** Threads that look at the same time all go on with the answer that was kept first. */
    private fun settle(on: Settled.On): Settled.On {
        while (true) {
            when (val seen = settled.get()) {
                is Settled.On -> return seen
                Settled.NotYet -> if (settled.compareAndSet(Settled.NotYet, on)) return on
            }
        }
    }

    override val linksWaitBy: LinksWaitBy
        get() =
            when (val seen = settled.get()) {
                is Settled.On -> seen
                Settled.NotYet -> settle(look())
            }.engine.linksWaitBy

    /** Any thread: an engine that opened nothing has read no limit that could be old. */
    override fun networkChanged() =
        when (val seen = settled.get()) {
            is Settled.On -> seen.engine.networkChanged()
            Settled.NotYet -> Unit
        }

    override fun openWithoutWaiting(spec: LinkSpec): Opening = Opening.Settled(open(spec))

    override fun open(spec: LinkSpec): Opened =
        when (val seen = settled.get()) {
            is Settled.On -> openOn(seen, spec)
            Settled.NotYet -> {
                val found = look()
                if (found.mayPass()) openBeforeSettled(found, spec) else openOn(settle(found), spec)
            }
        }

    /**
     * The load failed in a way that may pass ([QnetLoadRefusal.MayPass]), which is no answer about the host: [found] is settled only by a link
     * that it opened. When it opened none, the next open looks again.
     */
    private fun openBeforeSettled(
        found: Settled.On,
        spec: LinkSpec,
    ): Opened =
        when (val opened = openOn(found, spec)) {
            is Opened.Refused -> opened
            is Opened.Link -> {
                val kept = settle(found)
                if (kept.engine === found.engine) {
                    opened
                } else {
                    // Another thread settled on the other engine meanwhile: nobody would wait for this link.
                    val _ = opened.link.close()
                    openOn(kept, spec)
                }
            }
        }

    private fun Settled.On.mayPass(): Boolean = this is Settled.Fallback && absent.why is QnetLoadRefusal.MayPass

    private fun openOn(
        on: Settled.On,
        spec: LinkSpec,
    ): Opened {
        if (on is Settled.Fallback) tellOnce(spec, on.absent)
        return on.engine.open(spec)
    }

    private fun tellOnce(
        spec: LinkSpec,
        absent: QnetEngineLoad.Absent,
    ) {
        if (spec.watch === Watch.Off || !told.compareAndSet(false, true)) return
        spec.watch.tell(
            DatagramLayer,
            Level.Warning,
        ) { EngineFellBack("qnet", "jdk", absent.why.message ?: absent.why.toString(), spec.at) }
    }
}
