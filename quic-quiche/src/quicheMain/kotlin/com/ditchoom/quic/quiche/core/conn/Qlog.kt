package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.bytes
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Published
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.quiche.EnvironmentSetting
import com.ditchoom.quic.quiche.QlogDeletion
import com.ditchoom.quic.quiche.QlogEnvironment
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.deleteQlogFile
import com.ditchoom.quic.quiche.environmentSetting
import com.ditchoom.quic.quiche.trace.LiveTraces
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.trace.record
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.quic.trace.QlogFile
import com.ditchoom.quic.trace.QlogOpening
import com.ditchoom.quic.trace.QlogRecord
import com.ditchoom.quic.trace.QlogSegment
import com.ditchoom.quic.trace.QlogStep
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.RecordingWrites
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a connection does about its qlog after quiche was told where to write it. */
internal sealed interface Qlog {
    /** What quiche answered to a path: nothing to measure, whichever it is. */
    sealed interface Whole : Qlog

    /** quiche writes no file. */
    data object None : Whole

    /** quiche writes one file, [how]. */
    class File(
        val how: QlogWay,
    ) : Whole

    /** quiche writes the segments of a directory that holds them to its budget, [how]; [watch] measures and cuts them. */
    class Segmented(
        val watch: SegmentWatch,
        val how: QlogWay,
    ) : Qlog
}

/** Whether a record is in its file before the connection goes on, or is written by the qlog's own thread some milliseconds later. */
internal enum class QlogWay { Through, Gathered }

/** Whether the connection's end has records of it to wait for. */
internal fun Qlog.isGathered(): Boolean =
    when (this) {
        is Qlog.None -> false
        is Qlog.File -> how == QlogWay.Gathered
        is Qlog.Segmented -> how == QlogWay.Gathered
    }

/**
 * The segments quiche writes for [record], which holds them to its directory's budget. Every [CHECK_SERVES]-th serve measures
 * the segment quiche writes and hands it the next once the budget says the segment is full; the counting is in serves, not
 * time, so a burst is cut as promptly as a trickle and a run on virtual time cuts at the same points.
 */
@Confined
internal class SegmentWatch(
    private val api: QuicheApi,
    private val conn: QuicheConn,
    private val record: QlogRecord,
    private val role: QuicRole,
    private val session: QuicSessionId,
) {
    private var serves = 0

    /** Inside: the connection was served once more. */
    fun measure() {
        if (++serves < CHECK_SERVES) return
        serves = 0
        when (val step = record.observe(logged().bytes)) {
            is QlogStep.Keep -> deleteDropped(record, step.evicted)
            is QlogStep.RotateDue -> {
                deleteDropped(record, step.evicted)
                val finished = logged()
                if (api.connSetQlogPath(conn, step.next.path.text, titleOf(role), segmentDescriptionOf(session, step.next))) {
                    deleteDropped(record, record.rotated(step.next, finished.bytes))
                } else {
                    record.rotationRefused(step.next)
                }
            }
        }
    }

    /** Inside: the handshake completed, so the record is a connection that carried traffic and not a failed attempt. */
    fun reachedEstablished() = record.established()

    /** The connection is about to be freed and logs no more: settles the record's accounts. */
    fun settle() = deleteDropped(record, record.close(logged().bytes))

    /** What the connection logged to the present segment, counted by quiche: the file holds it a few milliseconds later. */
    private fun logged(): Long = api.connQlogBytes(conn)

    private companion object {
        /**
         * Serves between two looks at the current segment's bytes. A serve writes at most one flush's
         * worth of qlog, so a segment overshoots its size by at most this many flushes.
         */
        const val CHECK_SERVES = 64
    }
}

/** Inside: a serve of the connection ended. */
internal fun Qlog.served() =
    when (this) {
        is Qlog.Whole -> Unit
        is Qlog.Segmented -> watch.measure()
    }

/** Inside: the connection's handshake completed. */
internal fun Qlog.established() =
    when (this) {
        is Qlog.Whole -> Unit
        is Qlog.Segmented -> watch.reachedEstablished()
    }

/** Before the connection's memory is freed, once it logs no more. */
internal fun Qlog.closed() =
    when (this) {
        is Qlog.Whole -> Unit
        is Qlog.Segmented -> watch.settle()
    }

/**
 * Names a core connection's qlog before its first packet in either direction, on the thread that made it: the capture's
 * own [QlogTarget.File], else the target it names for a directory with a budget ([QlogTarget.Budgeted]), else one file per
 * connection in the `QUIC_QLOG_DIR` directory (JVM/Android: the `quic.qlog.dir` property first), `quiche-<role>-<session>.sqlog`
 * and its segments, else none. A path quiche cannot open, one log more than the process has memory for (128 at once, where they are
 * gathered), and a budgeted record the directory refuses, are recorded in the
 * trace as refused, never fatal.
 */
internal fun QuicheApi.nameQlog(
    conn: QuicheConn,
    capture: TraceCapture,
    role: QuicRole,
    session: QuicSessionId,
    /** The calendar the directory's notes are stamped on. */
    wall: kotlin.time.Clock,
): Qlog {
    val named =
        when (capture) {
            TraceCapture.Off -> QlogTarget.Off
            is TraceCapture.On -> capture.qlog
        }
    val target =
        when (named) {
            is QlogTarget.Off -> environmentTarget(role, session, wall)
            is QlogTarget.File, is QlogTarget.Budgeted -> named
        }
    return when (target) {
        is QlogTarget.Off -> Qlog.None
        is QlogTarget.File ->
            startQlog(conn, capture, target.path, titleOf(role), descriptionOf(session)).also { started ->
                if (started is Qlog.None) refusedOrUnavailable(capture, target.path, role, session)
            }
        is QlogTarget.Budgeted ->
            when (val opening = target.directory.open(target.name)) {
                is QlogOpening.Refused -> {
                    refused(capture, target.directory.segmentPath(target.name, 1).getOrElse { target.directory.path }, role, session)
                    Qlog.None
                }
                is QlogOpening.Admitted -> {
                    deleteDropped(opening.record, opening.evicted)
                    when (
                        val start =
                            startQlog(conn, capture, opening.head.path, titleOf(role), segmentDescriptionOf(session, opening.head))
                    ) {
                        is Qlog.File -> {
                            println("[qlog] tracing ${role.label} connection $session to ${opening.head.path}, segmented")
                            Qlog.Segmented(SegmentWatch(this, conn, opening.record, role, session), start.how)
                        }
                        is Qlog.None -> {
                            opening.record.refusedByQuiche()
                            refusedOrUnavailable(capture, opening.head.path, role, session)
                            start
                        }
                    }
                }
            }
    }
}

/** quiche logs [conn] to [path] from here on, the way its capture says; its later segments go the same way. */
private fun QuicheApi.startQlog(
    conn: QuicheConn,
    capture: TraceCapture,
    path: FilePath,
    title: String,
    description: String,
): Qlog.Whole {
    val how =
        if (capture is TraceCapture.On && capture.writes is RecordingWrites.Through) QlogWay.Through else QlogWay.Gathered
    if (how == QlogWay.Through) connQlogWriteThrough(conn)
    if (!connSetQlogPath(conn, path.text, title, description)) return Qlog.None
    if (how == QlogWay.Gathered) LiveTraces.qlogStarted()
    return Qlog.File(how)
}

/** The environment's directory, held to its budget; named by the session, which quiche opens with `create_new`. */
private fun environmentTarget(
    role: QuicRole,
    session: QuicSessionId,
    wall: kotlin.time.Clock,
): QlogTarget =
    when (val dir = environmentSetting("quic.qlog.dir", "QUIC_QLOG_DIR")) {
        is EnvironmentSetting.Unset -> QlogTarget.Off
        is EnvironmentSetting.Value ->
            FilePath.of(dir.text).fold({ QlogEnvironment.target(it, "quiche-${role.label}-$session", wall) }, {
                println("[qlog] QUIC_QLOG_DIR names no directory: $it")
                QlogTarget.Off
            })
    }

private fun titleOf(role: QuicRole) = "ditchoom-socket ${role.label}"

private fun descriptionOf(session: QuicSessionId) = "session $session"

/** The first segment is described as the connection, later ones by their number. */
private fun segmentDescriptionOf(
    session: QuicSessionId,
    segment: QlogSegment,
) = if (segment.index == 1) descriptionOf(session) else "${descriptionOf(session)} segment ${segment.index}"

private fun deleteDropped(
    record: QlogRecord,
    files: List<QlogFile>,
) {
    for (file in files) {
        if (deleteQlogFile(file.path) == QlogDeletion.Failed) record.directory.deleteFailed(file)
    }
}

/**
 * quiche answered false: either it could not open [path], or this build has no qlog at all (the shipped library). The second is
 * said as what it is, once on the console per process and in every capture's trace, never as a path that was merely refused.
 */
private fun QuicheApi.refusedOrUnavailable(
    capture: TraceCapture,
    path: FilePath,
    role: QuicRole,
    session: QuicSessionId,
) {
    if (!qlogBuiltOut()) return refused(capture, path, role, session)
    if (QlogUnavailableNotice.first()) {
        println(
            "[qlog] UNAVAILABLE: this build of the QUIC engine has no qlog (the shipped library is built without it); " +
                "$path and every other qlog asked for in this process is not written. Use the diagnostic library (libquiche_diag).",
        )
    }
    capture.record { it.qlogUnavailable(path) }
}

/** The console line for an unavailable qlog is printed once per process: it would otherwise repeat for every connection. */
@OptIn(ExperimentalAtomicApi::class)
@Published
private object QlogUnavailableNotice {
    private val said = AtomicReference<Notice>(Notice.Unsaid)

    fun first(): Boolean = said.compareAndSet(Notice.Unsaid, Notice.Said)

    private sealed interface Notice {
        data object Unsaid : Notice

        data object Said : Notice
    }
}

private fun refused(
    capture: TraceCapture,
    path: FilePath,
    role: QuicRole,
    session: QuicSessionId,
) {
    println("[qlog] refused $path for ${role.label} connection $session")
    capture.record { it.qlogRefused(path) }
}
