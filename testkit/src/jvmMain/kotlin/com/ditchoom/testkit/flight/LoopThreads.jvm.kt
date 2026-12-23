package com.ditchoom.testkit.flight

import java.lang.management.ManagementFactory

internal actual fun loopThreads(betweenReads: () -> Unit): LoopThreads = ManagedLoopThreads(betweenReads)

/**
 * The look through the JVM's thread bean, which also names a contended monitor and who holds it. The id of a loop's thread is kept
 * from its first sighting, so the name is only read once per loop.
 */
internal class ManagedLoopThreads(
    /** Runs between the look at a blocked loop and the read of the monitor's holder: a test forces the holder to move on here. */
    private val betweenReads: () -> Unit,
) : LoopThreads {
    private val ids = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val threads = ManagementFactory.getThreadMXBean()

    override fun blockedOf(names: List<String>): List<BlockedOnLoop> {
        val idsNow = LongArray(names.size)
        var count = 0
        val byId = HashMap<Long, String>()
        for (name in names) {
            val id = ids[name] ?: threadsOfLoop(name).firstOrNull()?.id?.also { ids[name] = it } ?: continue
            idsNow[count++] = id
            byId[id] = name
        }
        if (count == 0) return emptyList()
        val found = ArrayList<BlockedOnLoop>()
        val taken = idsNow.copyOf(count)
        val infos = threads.getThreadInfo(taken, LOOP_STACK_DEPTH)
        for ((index, info) in infos.withIndex()) {
            if (info == null) {
                // The thread ended: a loop of the same name later is another thread.
                ids.values.remove(taken[index])
                continue
            }
            // className.method, without the module prefix StackTraceElement.toString adds (`java.base/`): the rules read names.
            val named = info.stackTrace.map { it.className + "." + it.methodName }
            val monitor = monitorOf(info)
            val call = blockingCallOf(info.threadState, named, monitor) ?: continue
            val block =
                BlockedOnLoop(byId[info.threadId] ?: info.threadName, call, info.stackTrace.map { it.toString() }, evidenceOf(monitor))
            found += block
        }
        return found
    }

    private fun monitorOf(info: java.lang.management.ThreadInfo): MonitorOwner {
        val lock = info.lockInfo?.toString() ?: return MonitorOwner.NoJavaMonitor
        val owner = info.lockOwnerId
        if (owner <
            0
        ) {
            // The JVM names no holder (a j.u.c lock whose holder is not a platform thread, or one released as it looked): every other
            // thread's top frames at this moment are the evidence, so whoever held `System.out` or the lock is on the page.
            val named = "none named (owner ${info.lockOwnerName}); every other thread at that moment follows"
            return MonitorOwner.Held(emptyList(), MonitorEvidence.Held(lock, named, othersAt(info.threadId)))
        }
        betweenReads()
        // One read of both threads: the JVM takes every stack of a call at one safepoint, so the holder's stack is what it was
        // while the loop's thread waited. Read apart, a holder that took the lock to load a class has gone back to its own work
        // by the time its stack is read, and the wait looks like a lock held for work.
        val both = threads.getThreadInfo(longArrayOf(info.threadId, owner), HOLDER_DEPTH)
        val waiting = both[0]
        val holder = both[1]
        if (waiting == null ||
            holder == null ||
            waiting.threadState != Thread.State.BLOCKED ||
            waiting.lockInfo?.toString() != lock ||
            waiting.lockOwnerId != owner
        ) {
            return MonitorOwner.Released
        }
        return MonitorOwner.Held(
            holder.stackTrace.map { it.className + "." + it.methodName },
            MonitorEvidence.Held(lock, holder.threadName, holder.stackTrace.take(REPORTED_FRAMES).map { it.toString() }),
        )
    }

    /** The other live threads, each as its name, its state and its top frames on one line (at most [OTHERS_LIMIT] threads). */
    private fun othersAt(except: Long): List<String> =
        threads
            .dumpAllThreads(false, false, OTHER_DEPTH)
            .filter { it.threadId != except }
            .take(OTHERS_LIMIT)
            .map { thread -> "\"${thread.threadName}\" ${thread.threadState}: " + topFramesOf(thread) }

    private fun topFramesOf(thread: java.lang.management.ThreadInfo): String =
        thread.stackTrace.take(OTHER_DEPTH).joinToString(" <- ") { it.className.substringAfterLast('.') + "." + it.methodName }

    private fun evidenceOf(monitor: MonitorOwner): MonitorEvidence =
        when (monitor) {
            MonitorOwner.NoJavaMonitor -> MonitorEvidence.Unknown
            MonitorOwner.Released -> MonitorEvidence.Unknown
            is MonitorOwner.Held -> monitor.evidence
        }
}

/** A holder inside class loading can be deep in the loader's own recursion: read far, report the top. */
private const val HOLDER_DEPTH = 200
private const val REPORTED_FRAMES = 25
private const val OTHERS_LIMIT = 80
private const val OTHER_DEPTH = 10
