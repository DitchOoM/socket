@file:OptIn(
    InternalQuicApi::class,
    ExperimentalForeignApi::class,
    DelicateCoroutinesApi::class,
    ExperimentalStdlibApi::class,
    ExperimentalSansIoApi::class,
)

package com.ditchoom.quic.probe

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.Dial
import com.ditchoom.address.InterfaceKind
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.Deadline
import com.ditchoom.io.testkit.echo.DeviceSignals
import com.ditchoom.io.testkit.echo.EchoFailure
import com.ditchoom.io.testkit.echo.EchoLivenessTotals
import com.ditchoom.io.testkit.echo.EchoLivenessVerdict
import com.ditchoom.io.testkit.echo.EchoLoop
import com.ditchoom.io.testkit.echo.EchoLoopEnd
import com.ditchoom.io.testkit.echo.EchoLoopEvent
import com.ditchoom.io.testkit.echo.EchoPace
import com.ditchoom.io.testkit.echo.EchoStream
import com.ditchoom.io.testkit.echo.EchoWrite
import com.ditchoom.io.testkit.echo.LaneGauge
import com.ditchoom.io.testkit.echo.MotionDebounce
import com.ditchoom.io.testkit.echo.RunLiveness
import com.ditchoom.io.testkit.echo.SessionEnd
import com.ditchoom.io.testkit.echo.StreamReply
import com.ditchoom.io.testkit.echo.ago
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.shared
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.Gone
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicRejected
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.describe
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.read
import com.ditchoom.quic.trace.QlogBudget
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QlogDirectory
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.TrafficSecretsLog
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.migration.PoolProbeHistory
import com.ditchoom.testkit.migration.forConnection
import com.ditchoom.testkit.migration.forRun
import com.ditchoom.testkit.osnet.NetworkLabel
import com.ditchoom.testkit.osnet.OsNetWatch
import com.ditchoom.testkit.trace.TraceBudget
import com.ditchoom.testkit.walk.AttemptOutcome
import com.ditchoom.testkit.walk.AttemptTotals
import com.ditchoom.testkit.walk.BuildRevision
import com.ditchoom.testkit.walk.ConnectAttempt
import com.ditchoom.testkit.walk.ConnectFailure
import com.ditchoom.testkit.walk.DiskFree
import com.ditchoom.testkit.walk.LaneRadio
import com.ditchoom.testkit.walk.LaneWatch
import com.ditchoom.testkit.walk.ReconnectBackoff
import com.ditchoom.testkit.walk.StallBounds
import com.ditchoom.testkit.walk.WaitEnd
import com.ditchoom.testkit.walk.WalkLane
import com.ditchoom.testkit.walk.WalkPath
import com.ditchoom.testkit.walk.WalkTargets
import com.ditchoom.testkit.walk.WalkTargetsParse
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.network.withNetworks
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import platform.Foundation.NSDate
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSLibraryDirectory
import platform.Foundation.NSLog
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIDevice
import platform.UIKit.UIDeviceBatteryState
import platform.darwin.KERN_SUCCESS
import platform.darwin.MACH_TASK_BASIC_INFO
import platform.darwin.mach_msg_type_number_tVar
import platform.darwin.mach_task_basic_info
import platform.darwin.mach_task_self_
import platform.darwin.task_info
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import kotlin.concurrent.AtomicArray
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong
import kotlin.concurrent.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The iOS half of the real-handoff rig — the Apple counterpart of `DeviceHandoffProbe`.
 *
 * iOS is not a redundant second data point. Apple is the platform where Network.framework was
 * measured **not to re-home a UDP connection** at all: a network change kills the datapath *under*
 * quiche in ~2s (POSIX 57) and it never recovers, which is why the client's datagrams ride a second
 * `NWConnection`. That datapath is a wholly separate code path from Android's, and it is the one a
 * real handoff exercises.
 *
 * Records what a **real** connection does when the path underneath it dies — a walk into an
 * elevator or a garage, not a Wi-Fi toggle. A toggle takes the old path down cleanly while it is
 * still alive, so every PATH_CHALLENGE is answered and #447 is never exercised; a dying path is the
 * only way to get an *unanswered* probe. See [MigrationLedger] for what that distinction buys.
 *
 * Logs rather than asserts, for the same reason the Android probe does: the recording **is** the
 * deliverable, and a probe that threw on the first read timeout would destroy the evidence at the
 * moment it got interesting.
 *
 * Swift drives it — [start] returns immediately and the walk runs on a background dispatcher, while
 * the app polls [status] for the one line an operator mid-walk can act on. The app is also
 * responsible for staying resident: a coroutine `delay` does not keep iOS from suspending the
 * process, so the host app holds a background location session for the duration.
 *
 * What the OS said about the device's network — the radio, the links, their address families — is
 * recorded once for the whole run, under `lane=run`: see [OsNetWatch] and [IosOsNetworkSource].
 */
object IosHandoffProbe {
    @Volatile
    private var statusLine: String = "not started"

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var locUpdates: Int = 0

    /** The walk's lanes, published once when it starts; each lane writes only its own status. */
    @Volatile
    private var probeLanes: List<ProbeLane> = emptyList()

    /**
     * Called by the host app on every CoreLocation fix.
     *
     * This is the residency proof, not telemetry. A coroutine `delay` does not keep iOS from
     * suspending the process, so the echo loop and the QUIC keepalive both stall the moment the
     * screen locks — i.e. exactly when the phone is in a pocket recording the walk it was sent on.
     * A background location session is what keeps the process scheduled, and `locUpdates > 0` in the
     * log is the only way to know from the recording that it actually was.
     */
    fun noteLocationUpdate() {
        locUpdates++
    }

    /**
     * Called by the host app on every Core Motion activity report, with whether it reads as moving
     * (walking, running, cycling, driving) and its own description. Not location fixes: at the 3 km
     * accuracy residency runs on, a still phone gets fixes too. The classifier flaps, so the walk acts
     * on [MotionDebounce]'s steadier answer, which [tickMotion] delivers.
     */
    fun noteMotion(
        moving: Boolean,
        activity: String,
    ) {
        motion.report(moving, now())
        motionActivity = activity
    }

    /**
     * Called by the host app about once a second: judges the classifier's standing answer, logs a `MOTION`
     * line only when the debounced answer changes, and keeps the pace fast while the device is moving.
     */
    fun tickMotion() {
        when (val step = motion.settle(now())) {
            MotionDebounce.Step.Same -> Unit
            is MotionDebounce.Step.Changed ->
                runEmit("MOTION ${if (step.moving) "moving" else "still"} $motionActivity folded=${step.rawReports}")
        }
        if (motion.moving) signals.moved(now())
    }

    private val motion = MotionDebounce()

    @Volatile
    private var motionActivity: String = "activity=unknown"

    /** The device's network changes and movement, which every lane's echo pace reads. */
    private val signals = DeviceSignals()

    private val startedAt: Double get() = NSDate().timeIntervalSince1970

    private fun now() = NSDate().timeIntervalSince1970.seconds

    private fun documents(): String = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).first() as String

    /** The app's Library: private, unlike Documents, which this app shares with the Files app. */
    private fun library(): String = NSSearchPathForDirectoriesInDomains(NSLibraryDirectory, NSUserDomainMask, true).first() as String

    /** Absolute path of the newline-delimited log, so Swift can offer it to the Files app. */
    fun logPath(): String = "${documents()}/quic-handoff-probe.log"

    /** Directory holding this walk's per-connection replay traces, alongside the log. */
    fun traceDir(): String = "${documents()}/traces"

    /** Directory quiche writes this walk's qlog into, alongside the traces. */
    fun qlogDir(): String = "${documents()}/qlog"

    /** Directory quiche appends each connection's TLS secrets to: they decrypt the traces, so not Documents. */
    fun keysDir(): String = "${library()}/keys"

    /**
     * For the UI, read on the main thread while the walk writes on [Dispatchers.Default]: the walk's own
     * state, the network it is on and how long ago that last changed, then per lane its live counts and
     * path and what its connection is doing. Every figure is read from a volatile immutable value (a
     * [LaneGauge] reading, a string, a clock reading), so this allocates only its own text and takes no lock.
     */
    fun status(): String {
        val at = now()
        val changedAt = signals.networkChangedAt
        val changed = if (!changedAt.isFinite()) "no change yet" else "changed ${ago(at - changedAt)} ago"
        val network = netNow.ifEmpty { "(not read yet)" }
        val lines = ArrayList<String>(2 + probeLanes.size * 3)
        lines += statusLine
        lines += "net: $network | $changed"
        for (lane in probeLanes) {
            lines += "${lane.lane.label}: ${lane.gauge.read().line(at)}"
            lines += "   path ${lane.path} | ${lane.status}"
        }
        return lines.joinToString("\n")
    }

    /** What [status] shows for the network: `Wi-Fi wifi/private/3fa91c v4+v6`; set when the OS facts change. */
    @Volatile
    private var netNow: String = ""

    fun isRunning(): Boolean = running

    /**
     * Begin a walk. Returns immediately; the recording runs on [Dispatchers.Default].
     *
     * [hosts] is a comma-separated list, one lane per host, all running at once: each lane keeps its
     * own connection to its own target for the whole walk, so every family is exercised on every
     * network the phone crosses. Lanes, and why a lane never falls back to another family: see
     * [WalkTargets].
     *
     * [echoIntervalMs] defaults to 100ms rather than something leisurely on purpose: at one echo
     * every 2s the connection is essentially **idle** when a handoff lands, and an idle connection
     * has nothing in flight to strand on the path it is leaving — the easy case, reported as a pass.
     */
    fun start(
        hosts: String,
        port: Int,
        minutes: Int,
        echoIntervalMs: Long = 100,
        pinned: String = "",
    ) = launchWalk(hosts, port, minutes, echoIntervalMs, pinned, WalkBegin.Fresh)

    /**
     * Continue a walk the process lost — a crash, iOS terminating it, a relaunch for a location event —
     * for the [minutes] it has left. Nothing is rotated: the log is appended to, its `t=` keeps counting
     * from [startedAtEpoch] (the walk's first START), a `RESUME` line says why, and each lane's
     * connections are numbered on from the files already there.
     */
    fun resume(
        hosts: String,
        port: Int,
        minutes: Int,
        echoIntervalMs: Long,
        startedAtEpoch: Double,
        reason: String,
        pinned: String = "",
    ) = launchWalk(hosts, port, minutes, echoIntervalMs, pinned, WalkBegin.Resume(startedAtEpoch, reason))

    /** A run line from the host app (location authorization, why it launched); dropped while no walk runs. */
    fun noteRun(line: String) = runEmit(line)

    @Volatile
    private var runEmit: (String) -> Unit = {}

    private fun launchWalk(
        hosts: String,
        port: Int,
        minutes: Int,
        echoIntervalMs: Long,
        pinned: String,
        begin: WalkBegin,
    ) {
        if (running) return
        running = true
        stopReason = "time-up"
        stopEmitted.value = 0
        plannedMinutes = minutes
        walkJob =
            GlobalScope.launch(Dispatchers.Default) {
                try {
                    walk(hosts, port, minutes, echoIntervalMs, pinned, begin)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    stopReason = "error:${e::class.simpleName}"
                    throw e
                } finally {
                    emitStop(stopReason)
                    runEmit = {}
                    running = false
                }
            }
    }

    private var walkJob: Job? = null

    /** Why the walk ended, for the `STOP` line: the deadline unless something said otherwise. */
    @Volatile
    private var stopReason: String = "time-up"

    private val stopEmitted = AtomicInt(0)

    @Volatile
    private var plannedMinutes: Int = 0

    /**
     * End the walk now, at the operator's request. The walk's scope is cancelled, its `STOP reason=user-stop`
     * line written, and it is not resumed: the host app forgets the walk's record.
     */
    fun stop() {
        stopReason = "user-stop"
        walkJob?.cancel()
    }

    /**
     * The host app was told iOS is about to terminate it (`willTerminate`): the one end of a walk that
     * can be caught from inside. A kill from outside (jetsam, a debugger, `devicectl`'s SIGKILL) leaves
     * no `STOP` line at all, which is itself the record that the process did not end by itself.
     */
    fun noteTerminating() = emitStop("terminated")

    private fun emitStop(reason: String) {
        if (!stopEmitted.compareAndSet(0, 1)) return
        // The line's own `t=` is how long into the walk it ended; `minutes` is what this run was planned for.
        runEmit("STOP reason=$reason minutes=$plannedMinutes")
    }

    private suspend fun walk(
        hosts: String,
        port: Int,
        minutes: Int,
        echoIntervalMs: Long,
        pinned: String,
        begin: WalkBegin,
    ) {
        val targets =
            when (val parsed = WalkTargets.parse(hosts, port)) {
                // Nothing to walk to, so nothing is recorded: inventing a host would record a walk
                // against a server the operator never named.
                WalkTargetsParse.NoHost -> {
                    statusLine = "no host — launch with -host <ip>[,<ip>]"
                    return
                }
                is WalkTargetsParse.Parsed -> WalkTargets(parsed.targets.first, parsed.targets.rest, WalkTargets.radios(pinned))
            }
        // A previous run is never deleted here: it moves under previous/<stamp>/ until pull.sh
        // collects it. Tapping Start used to delete the log, and the trace files would have been
        // appended to across walks.
        val diskFreeAtStart = diskFree()
        val log =
            when (begin) {
                WalkBegin.Fresh -> {
                    val kept = rotatePreviousRun(documents(), listOf("quic-handoff-probe.log", "traces", "qlog"))
                    val keptKeys = rotatePreviousRun(library(), listOf("keys"))
                    Logger(logPath(), startedAt).also {
                        it.emit(
                            "START device=ios ${targets.line} minutes=$minutes echoIntervalMs=$echoIntervalMs qlog=${qlogDir()} " +
                                "keys=${keysDir()} ${BuildRevision.parse(PROBE_BUILD_STAMP).line} ${diskFreeAtStart.line}",
                        )
                        it.emit(kept)
                        it.emit("KEYS $keptKeys")
                    }
                }
                is WalkBegin.Resume ->
                    Logger(logPath(), begin.startedAtEpoch).also {
                        it.emit(
                            "RESUME reason=${begin.reason} minutesLeft=$minutes ${targets.line} " +
                                "${BuildRevision.parse(PROBE_BUILD_STAMP).line} ${diskFreeAtStart.line}",
                        )
                    }
            }
        runEmit = log::emit
        log.emit(targets.lanesLine(echoIntervalMs.milliseconds))
        // quiche's own frame-level record: evidence written by quiche itself, not by this library's
        // code. Each connection writes a run of .sqlog segments named from the same stem as its trace
        // (conn-v6-0003.sqlog beside conn-v6-0003.trace).
        NSFileManager.defaultManager.createDirectoryAtPath(qlogDir(), true, null, null)
        // The TLS secrets that let a lane's traces be decrypted without this library (Wireshark reads
        // conn-v6-0003.keys beside conn-v6-0003.trace), in the app's private Library; pull.sh collects them.
        NSFileManager.defaultManager.createDirectoryAtPath(keysDir(), true, null, null)

        // The record of the walk: one file per connection, appended as it happens, replayable through
        // `TraceToFixture` without re-walking anything. Per connection because the v1 grammar carries
        // no connection id and each connection stamps against its own clock origin — one shared sink
        // interleaves every reconnect into something no fixture can be built from.
        // Sized from this run's own duration, cadence and lanes (see [TraceBudget]) and shared by every
        // lane: at 250 ms the trace is ~8 MB/hour per lane on this phone.
        val budget = TraceBudget.forWalk(minutes, echoIntervalMs.milliseconds, lanes = targets.lanes.size)
        log.emit(budget.line)
        // Each lane keeps its own qlog budget, derived like the trace's and together held to half of
        // what the disk has left once the trace's budget is set aside — this phone's free space cannot
        // be read from outside it, and a full disk would drop qlog writes silently, and this log with
        // them. Every drop is a line of the lane that made it.
        val perLane = QlogBudget.forWalk(minutes, echoIntervalMs.milliseconds, lanes = 1)
        val laneBudget =
            when (diskFreeAtStart) {
                is DiskFree.Known -> perLane.fittedTo((diskFreeAtStart.bytes - budget.bytes) / 2 / targets.lanes.size)
                DiskFree.Unknown -> perLane
            }
        val qlog =
            targets.lanes.associate { lane ->
                val laneEmit = log.forLane(lane)
                laneEmit(laneBudget.line)
                lane.label to QlogDirectory(pathTo(qlogDir()), laneBudget) { event -> laneEmit(event.line) }
            }
        val traceFiles =
            WalkTraceFiles(traceDir(), qlog, keysDir(), targets.lanes, budget.bytes.inWholeBytes) { spent ->
                log.emit(
                    "TRACE-BUDGET-SPENT bytes=$spent — trace capture stopped; the walk continues but is no " +
                        "longer replayable past this point.",
                )
            }

        val deadline = startedAt + minutes * 60.0
        log.emit("MOTION-DEBOUNCE ${motion.line}")

        // One lane per target, all at once (see [WalkTargets]). Everything a lane counts is its own —
        // attempts, sessions, migration ledgers, backoff, watchdog, stall ring — so one lane's trouble
        // cannot hide in the other's numbers, and nothing is shared between lanes but the log and the
        // trace budget.
        val lanes = targets.lanes.map { ProbeLane(it, log, startsAfter = it.stagger(echoIntervalMs.milliseconds, targets.lanes.size)) }
        probeLanes = lanes
        statusLine = "walking · ${lanes.size} lane(s)"

        // What iOS itself says about this device's network — the radio technology, the links and their
        // address families — recorded once for the whole run under `lane=run`, because it is one fact
        // about the phone rather than one per lane (see [OsNetWatch]). Every lane's live connection
        // trace gets a copy, so an offline replay of any one connection carries the network it was on.
        val monitor = NetworkMonitor.shared()
        val osSource = IosOsNetworkSource()
        // The network is named in each OS-NET line (`net=`) and on the screen: its kind, its IPv4 class and, for
        // a Wi-Fi, a token hashed from the interface and subnet under this install's own salt (see [NetworkLabel]).
        val osNet =
            OsNetWatch(
                osSource,
                ::now,
                log::emit,
                TraceSink { event -> lanes.forEach { it.trace.value.emit(event) } },
                signals,
                label = NetworkLabel(networkSalt()),
                onChange = { _, named -> if (named != null) netNow = "${kindName(named.kind)} ${named.text} ${named.families}" },
            )
        osSource.register { osNet.sample(monitor.state.value) }

        // A heartbeat once a minute whatever the connections are doing: residency (locUpdates), the
        // process's resident memory, and the battery — the trend line a multi-day log needs, and the
        // one line that says the probe was alive at 03:00 even while the network was gone. One per
        // lane, each beating that lane's own silence watchdog: a live process is not a live echo loop,
        // and one lane going round is not the other going round.
        val heartbeat =
            GlobalScope.launch(Dispatchers.Default) {
                while (NSDate().timeIntervalSince1970 < deadline) {
                    delay(HEARTBEAT_INTERVAL_MS)
                    // Once per beat, whatever the platform did or did not push: nothing is written
                    // unless something actually moved.
                    osNet.sample(monitor.state.value)
                    val vitals = "locUpdates=$locUpdates ${residentMemory()} ${battery()} ${diskFree().line}"
                    lanes.forEach { probe ->
                        probe.emit("HEARTBEAT attempt=${probe.watch.attempt} $vitals")
                        when (val beat = probe.watch.beat()) {
                            LaneWatch.Beat.OnTime,
                            LaneWatch.Beat.Unwatched,
                            LaneWatch.Beat.StillStalled,
                            is LaneWatch.Beat.Overdue,
                            -> Unit
                            is LaneWatch.Beat.Stalled -> {
                                probe.emit(beat.line(probe.ring.size()))
                                probe.ring.drain().forEach { probe.emit("STALL-TRACE $it") }
                                probe.emit("STALL-TRACE-END")
                                probe.status = "⚠ STALL SUSPECTED — ${beat.phase.name} overdue"
                            }
                            is LaneWatch.Beat.Recovered -> probe.emit(beat.line)
                        }
                    }
                }
            }
        // Every platform observation is a sample, including the ones NetworkMonitor.state de-dupes
        // away — a link flapping while the rung folds back to itself is when the OS has most to say.
        val osFollow = GlobalScope.launch(Dispatchers.Default) { osNet.follow(monitor) }
        try {
            coroutineScope {
                lanes
                    .map { probe ->
                        launch {
                            delay(probe.startsAfter)
                            runLane(probe, traceFiles, osNet, minutes, echoIntervalMs, deadline)
                        }
                    }.joinAll()
            }
        } finally {
            // Also when the operator stops the walk: these are not children of the lanes' scope.
            osFollow.cancel()
            heartbeat.cancel()
            osSource.unregister()
        }

        // Each lane's totals and verdicts are its own; the run's line is their sum.
        val run = MigrationTotals()
        val runAttempts = AttemptTotals()
        lanes.forEach { probe ->
            probe.emit(probe.attempts.line)
            probe.totals.report(probe.emit, probe.liveness.verdict())
            run.add(probe.totals)
            runAttempts.add(probe.attempts)
        }
        log.emit(runAttempts.line)
        log.emit(run.line)
        log.emit("DONE attempts=${lanes.sumOf { it.watch.attempt }} lanes=${lanes.size} log=${logPath()}")
        statusLine = "done — ${run.attempts} migration attempt(s), ${run.succeeded} succeeded"
    }

    /** One lane's attempts, back to back, until the walk's deadline: its own connection, its own family. */
    private suspend fun runLane(
        probe: ProbeLane,
        traceFiles: WalkTraceFiles,
        osNet: OsNetWatch,
        minutes: Int,
        echoIntervalMs: Long,
        deadline: Double,
    ) {
        val lane = probe.lane
        val target = lane.target
        val emit = probe.emit
        val options =
            QuicClientOptions.Default
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withTrace(
                    Tracing.Captured(
                        QuicTraceCapture.minting({
                            val connection = traceFiles.next(lane)
                            // The network the phone is already on, so a fixture cut from this connection
                            // starts from it rather than from whatever changed later.
                            osNet.seed(connection.sink)
                            probe.trace.value = connection.sink
                            // Tee: the lane's ring keeps the cross-connection tail its watchdog needs, the
                            // file keeps this connection's own replayable trace. The qlog rides along.
                            QuicConnectionCapture(
                                qlog = connection.qlog,
                                trafficSecrets = connection.trafficSecrets,
                                sink =
                                    TraceSink { event ->
                                        probe.ring.emit(event)
                                        connection.sink.emit(event)
                                        // The qlog directory reports its own events; a key log has only this one.
                                        if (event is TraceEvent.TrafficSecretsRefused) {
                                            emit(
                                                "TRAFFIC-SECRETS-REFUSED path=${event.path}",
                                            )
                                        }
                                        // The core's own path marks, read as the earlier walks' PATH states.
                                        if (event is TraceEvent.PathState) probe.pathFeed.value(WalkPath.of(event))
                                    },
                            )
                        }, QlogDeclaration.NotBudgeted),
                    ),
                )
// Keepalive keeps an idle connection honest.
                .withIdleTimeout(
                    (IdleTimeout.After.of(IDLE_TIMEOUT) as IdleTimeout.After.Made.Ok).timeout,
                ).withKeepAlive((KeepAlivePolicy.Every.of(5.seconds) as KeepAlivePolicy.Every.Made.Ok).policy)
        val reconnect = ReconnectBackoff(signals, ::now)
        while (NSDate().timeIntervalSince1970 < deadline) {
            val attempt = probe.watch.nextAttempt()
            val attemptStarted = NSDate().timeIntervalSince1970
            emit("CONNECT-ATTEMPT n=$attempt ${target.line}")
            probe.path = "-"
            // Per CONNECTION, not per walk: a reconnect negotiates a brand-new CID pool, so a pool
            // exhausted on the previous connection says nothing about this one.
            val ledger = MigrationLedger(emit)
            // A connection only once its handshake completes: an attempt that never got there has
            // no stream, no path and no verdict, only a reason.
            val connect = ConnectAttempt()
            val outcome: AttemptOutcome =
                try {
                    // `timeout` bounds the handshake only: the connection's block runs for as long as the walk does.
                    val connected =
                        connectQuic(
                            Quiche,
                            Dial(target.host, target.port),
                            Alpn("test"),
                            options,
                            TransportConfig.Default.withConnectTimeout(IDLE_TIMEOUT).withNetworks(lane.radio.networks),
                        ) {
                            val connection = this
                            emit(
                                "CONNECTED session=${connection.identity.session} wire=${connection.identity.wire} " +
                                    "alpn=${connection.handshake.applicationProtocol}",
                            )
                            // What is still owed when it ends is what failed on it, and how long it went
                            // without an answered echo is its own verdict.
                            val session = connect.established(at = now())

                            val stream = connection.open().getOrElse { error("no stream was opened: $it") }
                            probe.watch.connected()
                            probe.status = "echoing"
                            val pace = EchoPace.Adaptive(signals, fast = echoIntervalMs.milliseconds)

                            // A DEDICATED collector, not a poll: an unanswered path probe is bounded at ~3s
                            // (RFC 9000 §8.2.4), so a whole Probing -> Failed sequence can fall between two
                            // samples of a slow poll and go uncounted. The feed is a queue, so nothing is conflated.
                            coroutineScope {
                                val paths = Channel<WalkPath>(Channel.UNLIMITED)
                                probe.pathFeed.value = { paths.trySend(it) }
                                val collector =
                                    launch {
                                        for (path in paths) {
                                            if (path is WalkPath.Unrelated) continue
                                            emit("PATH $path")
                                            pace.pathChanged(now())
                                            ledger.onPath(path)
                                            probe.path = path.toString()
                                            probe.status = ledger.oneLine(path.toString())
                                        }
                                    }

                                val loop =
                                    EchoLoop(
                                        stream = QuicEchoStream(stream, connection.bufferFactory),
                                        session = session,
                                        pace = pace,
                                        clock = ::now,
                                        emit = emit,
                                        closedBy = ::connectionClosedBy,
                                    ) { event ->
                                        when (event) {
                                            is EchoLoopEvent.Round -> {
                                                // Periodic residency heartbeat: locUpdates==0 after the screen locks
                                                // means the walk is being recorded by a process iOS has stopped
                                                // scheduling, and every gap in the log below is an artefact rather
                                                // than a network event.
                                                if (event.seq % 600 == 0) {
                                                    emit(
                                                        "KEEPALIVE-STATUS echoes=${event.seq} locUpdates=$locUpdates migrations=${ledger.succeeded}",
                                                    )
                                                }
                                            }
                                            is EchoLoopEvent.IntegrityBroken -> {
                                                probe.status = "⚠ STREAM INTEGRITY BROKEN at byte ${event.atByte}"
                                            }
                                            is EchoLoopEvent.Progress -> probe.watch.progressed(event.exchanges)
                                            is EchoLoopEvent.Read -> probe.gauge.answered(event.read.outcomes, now())
                                            is EchoLoopEvent.WriteTimedOut, is EchoLoopEvent.Failed -> probe.gauge.failed()
                                            is EchoLoopEvent.Overdue -> Unit
                                        }
                                    }
                                when (val end = loop.run(until = deadline.seconds)) {
                                    EchoLoopEnd.WalkOver -> Unit
                                    is EchoLoopEnd.Left -> {
                                        probe.status = "${end.step.end.label} — reconnecting"
                                    }
                                    is EchoLoopEnd.ConnectionClosed -> {
                                        probe.status = "connection dead (${end.reason}) — reconnecting"
                                    }
                                }
                                collector.cancel()
                            }
                            session
                        }
                    connected.fold(
                        { session ->
                            emit("SCOPE-EXITED cleanly")
                            AttemptOutcome.Established(session.close(fallback = SessionEnd.WalkOver, at = now()))
                        },
                        { why ->
                            emit("CONNECTION-ENDED err=${why::class.simpleName} msg=$why")
                            connect.failed(connectFailure(why), SessionEnd.ConnectionDead, at = now())
                        },
                    )
                } catch (e: Throwable) {
                    emit("CONNECTION-ENDED err=${e::class.simpleName} msg=${e.message}")
                    // The block threw: the scope failed under the session, which is not the connection dying.
                    connect.failed(ConnectFailure.Threw(e::class.simpleName ?: "Throwable"), SessionEnd.ScopeFailed, at = now())
                }
            probe.pathFeed.value = NoPathFeed
            probe.trace.value = Discarded
            probe.attempts.absorb(outcome)
            when (outcome) {
                is AttemptOutcome.Established -> {
                    // Tagged with the family it happened on, so every verdict is attributable to one.
                    val tag = target.connectionTag(attempt)
                    outcome.report.lines(tag).forEach(emit)
                    ledger.report(tag, outcome.report.liveness)
                    probe.totals.absorb(ledger)
                    probe.liveness.absorb(attempt, outcome.report)
                }
                is AttemptOutcome.NeverEstablished -> emit(outcome.line(attempt, target))
            }
            if (NSDate().timeIntervalSince1970 < deadline) {
                // Back off while attempts die young — a flight in airplane mode is hours of "no
                // route", and a family the network does not carry is a whole walk of it; a fixed 3 s
                // retry would be thousands of connects for nothing. The failures are the measurement,
                // so each is still logged. Right after the device's network changes the retry is
                // fast, and a change mid-wait ends the wait: see [ReconnectBackoff].
                val wait = reconnect.next(lived = (NSDate().timeIntervalSince1970 - attemptStarted).seconds)
                emit(wait.line)
                probe.watch.backingOff(wait.delay)
                when (val end = reconnect.wait(wait)) {
                    WaitEnd.Elapsed -> Unit
                    is WaitEnd.NetworkChanged -> emit(end.line)
                }
            }
        }
        probe.watch.walkOver()
    }
}

/** What one lane of the walk owns, apart from the connection in flight. */
private class ProbeLane(
    val lane: WalkLane,
    log: Logger,
    val startsAfter: Duration,
) {
    val emit: (String) -> Unit = log.forLane(lane)
    val watch = LaneWatch(lane, STALL_BOUNDS, clock = PROBE_CLOCK::elapsedNow, startsAfter = startsAfter)

    /**
     * Where a device-level record goes right now: this lane's live connection's trace, or [Discarded]
     * between connections. The OS network facts are one fact about the phone that every lane's trace
     * needs a copy of, and a lane with no connection open has nowhere to put it.
     */
    val trace = AtomicReference<TraceSink>(Discarded)

    /** Where the core's path marks go right now: this lane's live connection's queue, or [NoPathFeed] between connections. */
    val pathFeed = AtomicReference<(WalkPath) -> Unit>(NoPathFeed)

    // The in-memory tail the lane's stall watchdog dumps inline. It is NOT the record of the walk: it
    // holds about a minute and is drained only when the echo loop stops.
    val ring =
        RingTraceSink(
            RING_CAPACITY,
        ) { emit("SEND-STALLED $it — the driver bounded a wedged send and closed the path; a reconnect should follow") }

    // Per-handoff migration capture, rolled up per lane: a walk in which every probe is answered
    // proves #445 and says nothing about #447. See [MigrationLedger].
    val totals = MigrationTotals()

    // ...and whether the stream those migrations carried was actually being echoed (#620): a path
    // layer that keeps validating while every echo goes unanswered must not read as a pass.
    val liveness = EchoLivenessTotals()

    // Every connect attempt, established or not: only the established ones feed the two above.
    val attempts = AttemptTotals()

    /** The lane's line in the app: what its connection is doing right now. */
    @Volatile
    var status: String = "connecting"

    /** The lane's live echo counts, which the app reads every second. */
    val gauge = LaneGauge()

    /** The last path state the core reported on the lane's connection (`Migrated`, `Probing(mark=Moved)`, ...). */
    @Volatile
    var path: String = "-"
}

/**
 * The last [capacity] trace events, and nothing older.
 *
 * Exists because the walk's recording could not answer the one question it was there to answer. When
 * the probe froze, the log's final line was an ordinary successful echo — the transport-level detail
 * of what happened next was never captured anywhere, so the failure had to be reconstructed from its
 * own absence. A ring is the shape that fits a multi-day run: unbounded capture is gigabytes, and
 * capture that starts *after* something goes wrong has already missed it.
 */
private class RingTraceSink(
    private val capacity: Int,
    /**
     * Called the instant a stall is recorded, not when the ring is dumped.
     *
     * Without this the most interesting event in the run is the one thing the log cannot show. A
     * stall the driver *recovers from* never trips the silence watchdog — the loop is running again
     * within seconds — so the ring holding the evidence is never dumped, and the recovery reads as
     * one more ordinary reconnect among hundreds. The whole point of this run is to catch the fix
     * working, which means the stall has to announce itself when it happens.
     */
    private val onStall: (String) -> Unit,
) : TraceSink {
    // Lock-free: the transport's trace thread writes while the heartbeat drains.
    private val slots = AtomicArray<String>(capacity) { "" }
    private val written = AtomicLong(0)

    override fun emit(event: TraceEvent) {
        // Rendered on arrival: the event's own encoding is what a post-mortem reads, and holding the
        // objects would keep their buffers alive for the life of the ring.
        val rendered = event.toString()
        val slot = written.getAndIncrement()
        slots[(slot % capacity).toInt()] = rendered
        if (event is TraceEvent.Error && event.type.contains("SendStalled")) onStall(rendered)
    }

    fun size(): Int = minOf(written.value, capacity.toLong()).toInt()

    /** Oldest first, so the dump reads forwards into the moment things stopped. */
    fun drain(): List<String> {
        val total = written.value
        val count = minOf(total, capacity.toLong())
        val start = total - count
        return (0 until count).map { slots[((start + it) % capacity).toInt()] }
    }
}

/**
 * Newline-delimited log in the app's Documents directory, where the Files app and `devicectl` can
 * both reach it.
 *
 * Appends through [NSFileHandle] rather than rewriting the file: at a 100ms cadence a two-hour walk
 * is tens of thousands of lines, and an atomic whole-file write per line would be quadratic.
 */
private class Logger(
    private val path: String,
    private val startedAt: Double,
) {
    /**
     * A line of the whole run's. Every line names who it belongs to, so an analyzer that does not know
     * lanes reads nothing it recognises instead of two lanes merged into one.
     */
    fun emit(line: String) = write("${WalkLane.RUN_TOKEN} $line")

    /** [lane]'s own lines. */
    fun forLane(lane: WalkLane): (String) -> Unit = lane.log(::write)

    private fun write(line: String) {
        val t = ((NSDate().timeIntervalSince1970 - startedAt) * 1000).toLong()
        val rendered = "t=${t}ms $line"
        // Console.app / `log stream` too, so a tethered start is watchable before the walk begins.
        NSLog("QuicHandoffProbe %s", rendered)
        // POSIX append rather than Foundation: `NSFileHandle`'s class factories are not exposed by
        // the Kotlin/Native Foundation bindings, and an atomic whole-file rewrite per line would be
        // quadratic — a two-hour walk at a 100ms cadence is tens of thousands of lines.
        val file = fopen(path, "a") ?: return
        fputs(rendered + "\n", file)
        fclose(file)
    }
}

/**
 * What each migration attempt on ONE connection actually did — the capture that keeps a green walk
 * from being over-read. Mirrors the Android probe's ledger deliberately, so the two platforms'
 * recordings can be read side by side.
 *
 * A walk exercises **#445** on any handoff at all, but **#447** only bites when a PATH_CHALLENGE
 * goes **unanswered**. So a walk in which every probe is answered proves #445 and says *nothing*
 * about #447 — while reading exactly as if it had validated both. This says so out loud instead.
 *
 * The verdict keys on the `NoSpareConnectionId` failure rather than on "a later
 * attempt reached `Probing`": which failure a given attempt reports is timing, but whether the
 * connection can *ever* migrate again is not. It is also the conflation-robust signal — the path feed
 * is a `StateFlow`, so a `Probing` can be conflated away, whereas `NoSpareConnectionId` is emitted
 * *instead of* probing and is therefore never the state that got skipped.
 */
private class MigrationLedger(
    private val emit: (String) -> Unit,
) {
    /**
     * One attempt in flight, or none. The old `open` + `openedAt` pair made "closed, with a live
     * timestamp" representable; [lostBefore] additionally records how many probes had already gone
     * unanswered when this attempt opened, which is what makes "after a lost probe" answerable per
     * attempt instead of by a global flag.
     */
    private sealed interface Attempt {
        data object Idle : Attempt

        data class InFlight(
            val n: Int,
            val openedAt: Double,
            val lostBefore: Int,
            val answered: Boolean = false,
        ) : Attempt
    }

    var attempts = 0
        private set
    var succeeded = 0
        private set
    private var attempt: Attempt = Attempt.Idle
    private val leaves = mutableMapOf<String, Int>()
    private var unanswered = 0
    private var probedAfterUnanswered = 0
    private var answeredAfterUnanswered = 0
    private var succeededAfterUnanswered = 0
    private var noSpareAfterUnanswered = 0

    fun onPath(state: WalkPath) {
        when (state) {
            WalkPath.Unrelated -> Unit
            is WalkPath.Probing -> {
                // A move is probed once per attempt: the mark that opens it can be told twice (the network change and the move).
                val fresh = attempt !is Attempt.InFlight
                openAttempt()
                if (fresh && unanswered > 0) probedAfterUnanswered++
            }
            // The probe was ANSWERED, even though the active path has not switched yet — and being
            // answered is the whole question after a probe has gone unanswered.
            is WalkPath.Validated -> markAnswered()
            is WalkPath.Migrated -> {
                openAttempt()
                markAnswered()
                succeeded++
                close("Succeeded")
            }
            is WalkPath.Failed -> {
                openAttempt()
                when (state.result) {
                    is WalkPath.Unmoved.PathNotValidated -> unanswered++
                    is WalkPath.Unmoved.NoSpareConnectionId ->
                        if (unanswered > 0) noSpareAfterUnanswered++
                    is WalkPath.Unmoved.Other -> Unit
                }
                close(state.result.leaf)
            }
            // The carrying path answered first: an attempt already probing ends where it started; none opens for it.
            WalkPath.GaveUp -> close("GaveUp")
            // Printed by the lane as it came; the ledger cannot say what it does to a move.
            is WalkPath.Unknown -> Unit
        }
    }

    /**
     * A terminal state with no `Probing` in front of it still counts as an attempt: `StateFlow`
     * conflates, and the failures that never probe at all resolve before a probe is ever armed.
     */
    private fun openAttempt() {
        if (attempt is Attempt.InFlight) return
        attempts++
        attempt = Attempt.InFlight(n = attempts, openedAt = NSDate().timeIntervalSince1970, lostBefore = unanswered)
    }

    /** Counted once per attempt: a conflated `Validated` -> `Migrated` is one answered probe, not two. */
    private fun markAnswered() {
        val inFlight = attempt as? Attempt.InFlight ?: return
        if (inFlight.answered) return
        attempt = inFlight.copy(answered = true)
        if (inFlight.lostBefore > 0) answeredAfterUnanswered++
    }

    private fun close(leaf: String) {
        val inFlight = attempt as? Attempt.InFlight ?: return
        leaves[leaf] = (leaves[leaf] ?: 0) + 1
        if (inFlight.lostBefore > 0 && leaf == "Succeeded") succeededAfterUnanswered++
        val took = ((NSDate().timeIntervalSince1970 - inFlight.openedAt) * 1000).toLong()
        emit("MIGRATION-ATTEMPT n=${inFlight.n} outcome=$leaf tookMs=$took")
        attempt = Attempt.Idle
    }

    private fun history() =
        PoolProbeHistory(
            attempts = attempts,
            unanswered = unanswered,
            probedAfterUnanswered = probedAfterUnanswered,
            answeredAfterUnanswered = answeredAfterUnanswered,
            succeededAfterUnanswered = succeededAfterUnanswered,
            noSpareAfterUnanswered = noSpareAfterUnanswered,
        )

    /** The one line an operator mid-walk can act on: has it moved, and has the new path carried traffic. */
    fun oneLine(path: String): String = "$succeeded migration(s) · path=${path.substringBefore('(')} · unanswered probes=$unanswered"

    /** The path layer's verdict, gated by whether the stream it carried was actually echoed (#620). */
    fun report(
        tag: String,
        liveness: EchoLivenessVerdict,
    ) {
        val breakdown = leaves.entries.joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { "none" }
        emit("MIGRATION-LEDGER $tag attempts=$attempts succeeded=$succeeded outcomes=[$breakdown]")
        emit("447-VERDICT $tag ${history().verdict().forConnection(liveness).line}")
    }

    fun fold(into: MigrationTotals) {
        into.connections++
        into.attempts += attempts
        into.succeeded += succeeded
        into.unanswered += unanswered
        into.probedAfterUnanswered += probedAfterUnanswered
        into.answeredAfterUnanswered += answeredAfterUnanswered
        into.succeededAfterUnanswered += succeededAfterUnanswered
        into.noSpareAfterUnanswered += noSpareAfterUnanswered
        leaves.forEach { (k, v) -> into.leaves[k] = (into.leaves[k] ?: 0) + v }
    }
}

/** One lane's roll-up of every connection's [MigrationLedger], or the walk's sum of them. */
private class MigrationTotals {
    var connections = 0
    var attempts = 0
    var succeeded = 0
    var unanswered = 0
    var probedAfterUnanswered = 0
    var answeredAfterUnanswered = 0
    var succeededAfterUnanswered = 0
    var noSpareAfterUnanswered = 0
    val leaves = mutableMapOf<String, Int>()

    fun absorb(ledger: MigrationLedger) = ledger.fold(this)

    /** Another lane's totals, summed in: every counter is per connection, so the sum is the run's. */
    fun add(other: MigrationTotals) {
        connections += other.connections
        attempts += other.attempts
        succeeded += other.succeeded
        unanswered += other.unanswered
        probedAfterUnanswered += other.probedAfterUnanswered
        answeredAfterUnanswered += other.answeredAfterUnanswered
        succeededAfterUnanswered += other.succeededAfterUnanswered
        noSpareAfterUnanswered += other.noSpareAfterUnanswered
        other.leaves.forEach { (k, v) -> leaves[k] = (leaves[k] ?: 0) + v }
    }

    val line: String
        get() {
            val breakdown = leaves.entries.joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { "none" }
            return "MIGRATION-TOTALS connections=$connections attempts=$attempts succeeded=$succeeded " +
                "unansweredProbes=$unanswered probedAfterUnanswered=$probedAfterUnanswered " +
                "answeredAfterUnanswered=$answeredAfterUnanswered " +
                "noSpareAfterUnanswered=$noSpareAfterUnanswered outcomes=[$breakdown]"
        }

    fun report(
        emit: (String) -> Unit,
        liveness: RunLiveness,
    ) {
        emit(line)
        emit(liveness.line)
        // Every "after" counter only ever advanced inside the connection whose probe was lost, so
        // summing them cannot let a RECONNECT's fresh pool answer for the old one.
        val history =
            PoolProbeHistory(
                attempts = attempts,
                unanswered = unanswered,
                probedAfterUnanswered = probedAfterUnanswered,
                answeredAfterUnanswered = answeredAfterUnanswered,
                succeededAfterUnanswered = succeededAfterUnanswered,
                noSpareAfterUnanswered = noSpareAfterUnanswered,
            )
        emit("447-VERDICT run ${history.verdict().forRun(connections, liveness).line}")
    }
}

private const val HEARTBEAT_INTERVAL_MS = 60_000L

/** Free space on the volume holding this app's Documents, as the file system reports it. */
private fun diskFree(): DiskFree {
    val documents = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).first() as String
    val free = NSFileManager.defaultManager.attributesOfFileSystemForPath(documents, null)?.get(NSFileSystemFreeSize) as? NSNumber
    return if (free == null) DiskFree.Unknown else DiskFree.ofReading(free.longLongValue.bytes)
}

/** Why a connect that never completed its handshake failed; no usable route is named, anything else by its type. */
private fun connectFailure(why: Failure): ConnectFailure =
    when (why) {
        is Unreachable ->
            when (why.why) {
                is TransportFailure.Connect.NetworkUnreachable, is TransportFailure.UnknownHost -> ConnectFailure.UnresolvedRoute
                else -> ConnectFailure.Threw(why.why.toString())
            }
        is QuicRejected -> ConnectFailure.Threw("Refused(${why.refusal})")
        else -> ConnectFailure.Threw(why.toString())
    }

/** The connection ended under a stream call: the exchange cannot go on, and the connection is gone. */
private class ConnectionEndedUnderStream(
    val end: QuicConnectionEnd,
) : Exception("the connection ended: $end")

/** A stream the peer reset or that broke fails one exchange; the connection may carry the next. */
private class ExchangeFailed(
    detail: String,
) : Exception(detail)

/** The connection's own account of how it ended: the typed close reason when it has one, else the end itself. */
private fun endText(end: QuicConnectionEnd): String = end.describe()

/** A [ConnectionEndedUnderStream] is the connection closing under the stream; anything else fails one exchange. */
private fun connectionClosedBy(e: Throwable): EchoFailure =
    if (e is ConnectionEndedUnderStream) EchoFailure.ConnectionClosed(endText(e.end)) else EchoFailure.Exchange

/** Nothing listens for path marks: the lane has no connection open. */
private val NoPathFeed: (WalkPath) -> Unit = { }

/** The probe's QUIC stream as the [EchoLoop] sees it. */
private class QuicEchoStream(
    private val stream: QuicStream,
    private val factory: BufferFactory,
) : EchoStream {
    override suspend fun write(
        payload: String,
        deadline: Duration,
    ): EchoWrite {
        // The write copies what it is given, so this one IS ours to free — and on a multi-hour walk a
        // 10-byte-per-round leak is still a leak.
        val out = factory.allocate(payload.length.bytes)
        try {
            out.writeText(payload, Utf8.Strict)
            out.resetForRead()
            val total = out.remaining()
            // Never a bare write: a partial one dropped this record's tail on the 10-26 walk. The stream's own
            // bounded write says how far it got when the deadline wins.
            return when (val written = stream.send.seam.write(out, policy = Deadline.Within(deadline))) {
                StreamWrite.Written -> EchoWrite.Written
                is Gone.DeadlinePassed ->
                    if (written.bytesTaken ==
                        0L
                    ) {
                        EchoWrite.TimedOut
                    } else {
                        EchoWrite.Torn(written.bytesTaken.toInt(), total - written.bytesTaken.toInt())
                    }
                is Gone.ConnectionEnded -> throw ConnectionEndedUnderStream(written.end)
                is Gone.PeerStopped -> throw ExchangeFailed("the peer stopped the stream: $written")
                Gone.Finished -> throw ExchangeFailed("the probe wrote after it finished the stream")
                NotNow.SenderBusy -> throw ExchangeFailed("the probe wrote while another write was sending on the stream")
                is NeverThis.TooLarge -> throw ExchangeFailed("the probe's record is past the stream's bound: $written")
            }
        } finally {
            out.freeIfNeeded()
        }
    }

    // Scoped read (#538): the echoed bytes are decoded inside the block and the buffer is released on
    // the way out. The deadline is where "late" begins, not where an exchange fails: the reply is still
    // owed and is judged when it arrives.
    override suspend fun read(deadline: Duration): StreamReply =
        stream.receive
            .seam
            .read(Deadline.Within(deadline)) { it.readText(it.remaining()) }
            .fold(
                { StreamReply.Echoed(it) },
                { noData ->
                    when (noData) {
                        ScopedRead.End.PeerFinished -> StreamReply.PeerEnded
                        is ScopedRead.End.PeerReset -> StreamReply.PeerReset
                        is ScopedRead.End.ConnectionEnded -> throw ConnectionEndedUnderStream(noData.end)
                        ScopedRead.DeadlinePassed -> StreamReply.StillOwed
                        is ScopedRead.Broken, is ScopedRead.EndedShort -> throw ExchangeFailed("the stream broke: $noData")
                    }
                },
            )
}

/**
 * How many trace events the post-mortem ring keeps. At this cadence roughly the last minute of
 * transport activity — enough to show what the datapath was doing as it stopped, without holding
 * megabytes of hex for a run measured in days.
 */
private const val RING_CAPACITY = 256

/** A lane with no connection open: a device-level record has nowhere to land, so it lands nowhere. */
private val Discarded = TraceSink { }

/**
 * One file-backed [TraceSink] per connection, under a byte budget every lane shares, and beside it the
 * qlog and key log quiche writes for that connection — all named by the lane and its own connection count,
 * `conn-v6-0003`, so a connection's records pair by name.
 *
 * Appends per event rather than holding a writer open: a walk reconnects hundreds of times, and a run
 * killed by a reboot or a pulled cable must not lose its tail. The budget here covers the trace; the
 * qlog's is each lane's [QlogDirectory]'s, keyed by lane label in [qlog].
 */
private class WalkTraceFiles(
    private val dir: String,
    private val qlog: Map<String, QlogDirectory>,
    private val keysDir: String,
    lanes: List<WalkLane>,
    private val budgetBytes: Long,
    private val onBudgetSpent: (Long) -> Unit,
) {
    // Numbered on from the files already here: a resumed walk appends to this directory, and reusing a
    // stem would append one connection's events onto another's trace.
    private val connections: Map<String, AtomicInt> = lanes.associate { it.label to AtomicInt(lastConnection(dir, it)) }
    private val budget = AtomicReference<TraceSpend>(TraceSpend.Live(0L))

    init {
        NSFileManager.defaultManager.createDirectoryAtPath(dir, true, null, null)
    }

    /** Lock-free: the thread whose CAS moves the budget to [TraceSpend.Spent] is the one that reports it. */
    private fun charge(n: Int): Boolean {
        while (true) {
            when (val current = budget.value) {
                TraceSpend.Spent -> return false
                is TraceSpend.Live ->
                    if (current.written + n > budgetBytes) {
                        if (budget.compareAndSet(current, TraceSpend.Spent)) {
                            onBudgetSpent(current.written)
                            return false
                        }
                    } else if (budget.compareAndSet(current, TraceSpend.Live(current.written + n))) {
                        return true
                    }
            }
        }
    }

    fun next(lane: WalkLane): QuicConnectionCapture {
        val name = lane.fileStem(connections.getValue(lane.label).incrementAndGet())
        val path = "$dir/$name.trace"
        val sink =
            TraceSink { event ->
                val line = event.toString() + "\n"
                // The walk is the expensive part; the trace is the instrument. It never takes the walk down.
                if (charge(line.length)) {
                    val file = fopen(path, "a")
                    if (file != null) {
                        fputs(line, file)
                        fclose(file)
                    }
                }
            }
        return QuicConnectionCapture(
            sink,
            QlogTarget.Budgeted(qlog.getValue(lane.label), name),
            TrafficSecretsLog.File(pathTo("$keysDir/$name.keys")),
        )
    }
}

private fun pathTo(text: String): FilePath = FilePath.of(text).getOrElse { error("$it") }

/** How a walk begins: from nothing, or continuing one the process lost. */
private sealed interface WalkBegin {
    data object Fresh : WalkBegin

    data class Resume(
        val startedAtEpoch: Double,
        val reason: String,
    ) : WalkBegin
}

/** The highest connection number [lane] already has a trace for in [dir]; 0 when it has none. */
private fun lastConnection(
    dir: String,
    lane: WalkLane,
): Int {
    val prefix = "conn-${lane.label}-"
    val names = NSFileManager.defaultManager.contentsOfDirectoryAtPath(dir, null).orEmpty()
    return names
        .map { it.toString() }
        .filter { it.startsWith(prefix) && it.endsWith(".trace") }
        .maxOfOrNull { it.removePrefix(prefix).removeSuffix(".trace").toIntOrNull() ?: 0 } ?: 0
}

/** Long enough that a dead path is not immediately reaped, short enough that the walk shows a death rather than a hang. */
private val IDLE_TIMEOUT = 30.seconds

/**
 * What each lane phase may take before its watchdog suspects a stall. An echo loop that completes no
 * read for two minutes; a connect that takes longer than the QUIC idle timeout (which bounds the
 * handshake) plus a margin; a backoff that runs past its own deadline by that margin. Not fatal: a
 * false alarm costs one log line, a missed real one costs another multi-day walk.
 */
private val STALL_BOUNDS = StallBounds.forConnect(echoSilence = 120.seconds, handshakeBound = IDLE_TIMEOUT, margin = 10.seconds)

/** The watchdogs' clock: monotonic, so a wall-clock correction is not read as a phase overrunning. */
private val PROBE_CLOCK = TimeSource.Monotonic.markNow()

/** This process's resident set, from Mach, so a leak shows as a trend across heartbeats. */
@OptIn(ExperimentalForeignApi::class)
private fun residentMemory(): String =
    runCatching {
        memScoped {
            val info = alloc<mach_task_basic_info>()
            val count = alloc<mach_msg_type_number_tVar>()
            count.value = (sizeOf<mach_task_basic_info>() / sizeOf<IntVar>()).toUInt()
            val rc = task_info(mach_task_self_, MACH_TASK_BASIC_INFO.toUInt(), info.ptr.reinterpret(), count.ptr)
            if (rc ==
                KERN_SUCCESS
            ) {
                "rss=${info.resident_size / 1024u}kB vsz=${info.virtual_size / (1024u * 1024u)}MB"
            } else {
                "rss=unreadable(kern=$rc)"
            }
        }
    }.getOrElse { "rss=unreadable(${it::class.simpleName})" }

/** Battery level and state; monitoring is switched on once, on first use. */
private fun battery(): String =
    runCatching {
        val device = UIDevice.currentDevice
        if (!device.batteryMonitoringEnabled) device.batteryMonitoringEnabled = true
        val level = (device.batteryLevel * 100).toInt()
        val state =
            when (device.batteryState) {
                UIDeviceBatteryState.UIDeviceBatteryStateCharging -> "charging"
                UIDeviceBatteryState.UIDeviceBatteryStateFull -> "full"
                UIDeviceBatteryState.UIDeviceBatteryStateUnplugged -> "unplugged"
                else -> "unknown"
            }
        "battery=$level% $state"
    }.getOrElse { "battery=unreadable(${it::class.simpleName})" }

/**
 * How much of a walk's trace budget is left.
 *
 * Sealed rather than a `written` counter beside an `announced` flag, because those two admit a state
 * that must not exist: spent-but-not-announced, or announced-then-charged-again. The ceiling is
 * crossed exactly once, and it is the **transition** that announces — so "said so" is not a fact
 * tracked alongside the budget, it is the budget.
 */
private sealed interface TraceSpend {
    /** Room left, [written] bytes used so far. */
    data class Live(
        val written: Long,
    ) : TraceSpend

    /** The ceiling was reached, and reaching it is what reported it. */
    data object Spent : TraceSpend
}

/**
 * Move whatever the previous walk left under [documents] into `previous/<stamp>/`, and say so in the
 * grammar the log is grepped for. Nothing is deleted: `pull.sh` collects it.
 */
private fun rotatePreviousRun(
    documents: String,
    names: List<String>,
): String {
    val fm = NSFileManager.defaultManager
    val leftovers = names.filter { fm.fileExistsAtPath("$documents/$it") }
    if (leftovers.isEmpty()) return "PREVIOUS-RUN none"
    val stamp = NSDate().timeIntervalSince1970.toLong().toString()
    val into = "$documents/previous/$stamp"
    fm.createDirectoryAtPath(into, true, null, null)
    leftovers.forEach { fm.moveItemAtPath("$documents/$it", "$into/$it", null) }
    return "PREVIOUS-RUN kept previous/$stamp/ [${leftovers.joinToString(",")}] — pull.sh collects it"
}

/** A lane's radio as the connection's policy: the default lane migrates with the OS, a pinned lane never leaves its radio. */
private val LaneRadio.networks: AllowedNetworks
    get() =
        when (this) {
            LaneRadio.Default -> AllowedNetworks.All
            is LaneRadio.Pinned ->
                when (radio) {
                    NetworkKind.Wifi -> AllowedNetworks.only(InterfaceKind.Wifi)
                    NetworkKind.Cellular -> AllowedNetworks.only(InterfaceKind.Cellular)
                }
        }

/** The screen's name for a [NetworkLabel] kind. */
private fun kindName(kind: String): String =
    when (kind) {
        "wifi" -> "Wi-Fi"
        "cell" -> "Cellular"
        "eth" -> "Ethernet"
        else -> kind
    }

/** This install's secret for hashing a network's subnet into a token: made once, kept, never logged. */
private fun networkSalt(): String {
    val defaults = NSUserDefaults.standardUserDefaults
    val kept = defaults.stringForKey("net.salt")
    if (kept != null) return kept
    val made = NSUUID().UUIDString()
    defaults.setObject(made, "net.salt")
    return made
}
