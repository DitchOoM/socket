package com.ditchoom.socket.quic

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.CellularStandby
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.installAndroidApplicationContext
import com.ditchoom.socket.quic.trace.QlogBudget
import com.ditchoom.socket.quic.trace.QlogDeclaration
import com.ditchoom.socket.quic.trace.QlogDirectory
import com.ditchoom.socket.quic.trace.QlogTarget
import com.ditchoom.socket.quic.trace.QuicConnectionCapture
import com.ditchoom.socket.quic.trace.QuicTraceCapture
import com.ditchoom.socket.quic.trace.TrafficSecretsLog
import com.ditchoom.socket.shared
import com.ditchoom.socket.testkit.echo.DeviceSignals
import com.ditchoom.socket.testkit.echo.EchoFailure
import com.ditchoom.socket.testkit.echo.EchoLivenessTotals
import com.ditchoom.socket.testkit.echo.EchoLivenessVerdict
import com.ditchoom.socket.testkit.echo.EchoLoop
import com.ditchoom.socket.testkit.echo.EchoLoopEnd
import com.ditchoom.socket.testkit.echo.EchoLoopEvent
import com.ditchoom.socket.testkit.echo.EchoOutcome
import com.ditchoom.socket.testkit.echo.EchoPace
import com.ditchoom.socket.testkit.echo.EchoRead
import com.ditchoom.socket.testkit.echo.EchoStream
import com.ditchoom.socket.testkit.echo.EchoWrite
import com.ditchoom.socket.testkit.echo.RunLiveness
import com.ditchoom.socket.testkit.echo.SessionEnd
import com.ditchoom.socket.testkit.echo.StreamReply
import com.ditchoom.socket.testkit.migration.PoolProbeHistory
import com.ditchoom.socket.testkit.migration.PoolRecoveryVerdict
import com.ditchoom.socket.testkit.migration.forConnection
import com.ditchoom.socket.testkit.migration.forRun
import com.ditchoom.socket.testkit.osnet.OsNetWatch
import com.ditchoom.socket.testkit.trace.TraceBudget
import com.ditchoom.socket.testkit.trace.TraceEvent
import com.ditchoom.socket.testkit.trace.TraceSink
import com.ditchoom.socket.testkit.walk.AttemptOutcome
import com.ditchoom.socket.testkit.walk.AttemptTotals
import com.ditchoom.socket.testkit.walk.BuildRevision
import com.ditchoom.socket.testkit.walk.ConnectAttempt
import com.ditchoom.socket.testkit.walk.ConnectFailure
import com.ditchoom.socket.testkit.walk.DiskFree
import com.ditchoom.socket.testkit.walk.LaneRadio
import com.ditchoom.socket.testkit.walk.LaneWatch
import com.ditchoom.socket.testkit.walk.StallBounds
import com.ditchoom.socket.testkit.walk.WalkLane
import com.ditchoom.socket.testkit.walk.WalkTargets
import com.ditchoom.socket.testkit.walk.WalkTargetsParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.AssumptionViolatedException
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * SCRATCH — a hand-driven on-device probe, not part of the automated suite.
 *
 * Records what a **real** QUIC connection does across a **real** network handoff, which nothing in this
 * repository has ever measured. Every migration test on every platform migrates away from a *healthy*
 * path (`127.0.0.1` never dies), and the impairment suite drops packets in the network, where the local
 * send still succeeds — so the exact condition this campaign exists to fix has never been reproduced.
 *
 * Operator walks: apartment (Wi-Fi) → elevator (signal dies) → outside (cellular) → back in (Wi-Fi).
 *
 * Writes a newline-delimited log to the app's external files dir; `adb pull` it afterwards. It logs
 * rather than asserts on purpose: the recording *is* the deliverable, and a probe that threw on the
 * first read timeout would destroy the evidence at the moment it got interesting.
 *
 * Run (device may be unplugged once it starts — the log lands on the device, not over adb):
 * ```
 * adb -s <serial> shell am instrument -w \
 *   -e class com.ditchoom.socket.quic.DeviceHandoffProbe \
 *   -e probeHost 192.0.2.1,2001:db8::1 -e probePort 44433 -e probeMinutes 12 \
 *   com.ditchoom.socket.quic.quiche.test/com.ditchoom.socket.quic.HeapCheckedTestRunner
 * ```
 *
 * `probeHost` is a comma-separated list, one lane per host, all running at once: each lane keeps its
 * own connection to its own target for the whole walk, so every family is exercised on every network
 * the device crosses. Every line names its lane (`lane=v6 ECHO-OK …`), or `lane=run` for the run's
 * own. Lanes, and why a lane never falls back to another family: see [WalkTargets].
 *
 * What the OS said about the device's network — the radio, the links, their address families — is
 * recorded once for the whole run, under `lane=run`: see [OsNetWatch].
 */
@RunWith(AndroidJUnit4::class)
class DeviceHandoffProbe {
    private fun arg(
        name: String,
        fallback: String,
    ): String = InstrumentationRegistry.getArguments().getString(name) ?: fallback

    @Test
    fun walkAroundAndRecordTheHandoff() {
        // Hand-driven only, as the class KDoc says — but a KDoc does not exclude a @Test from
        // connectedAndroidTest. Without this gate the CI emulator ran the probe for its full
        // probeMinutes against an unreachable Tailscale address, silently (it logs, never asserts),
        // which stalled both emulator lanes at 69/153 until the 25m job budget killed them.
        // The documented invocation passes -e probeHost explicitly, so requiring it costs nothing.
        val port = arg("probePort", "14433").toInt()
        val targets =
            when (val parsed = WalkTargets.parse(arg("probeHost", ""), port)) {
                WalkTargetsParse.NoHost ->
                    throw AssumptionViolatedException(
                        "hand-driven probe — pass -e probeHost <ip>[,<ip>] to run it (see class KDoc)",
                    )
                is WalkTargetsParse.Parsed -> parsed.targets.copy(pinned = WalkTargets.radios(arg("probePinned", "")))
            }
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        // -e probeResume 1 (start.sh resume): continue the walk this device is on rather than begin one.
        val begin =
            WalkBegin.of(
                arg("probeResume", ""),
                arg("probeMinutes", "12").toInt(),
                File(dir, WALK_RECORD),
                System.currentTimeMillis(),
            )
        val minutes = begin.minutes
        // The read deadline is not an argument: each connection's [EchoSession] derives it from the
        // round trips it measures, the path's own probe timeout (#599). That keeps the #393 salvage
        // path armed by the path's real tail rather than by a guess about it.
        // Echo cadence, injectable for the same reason the read deadline is. At the 2s default the
        // connection is very nearly IDLE at the instant a handoff lands — and an idle connection has
        // nothing in flight to strand on the path it is leaving, which is precisely the condition #393
        // needed. A 2s probe therefore exercises the easy case and reports it as a pass. Drop this to
        // ~100ms and every migration happens with traffic actually crossing it.
        val echoIntervalMs = arg("probeEchoIntervalMs", "2000").toLong()

        val log = File(dir, "quic-handoff-probe.log")
        val started = begin.startedAt

        fun now() = (System.currentTimeMillis() - started).milliseconds

        fun write(line: String) {
            val t = System.currentTimeMillis() - started
            val rendered = "t=${t}ms $line"
            log.appendText(rendered + "\n")
            // logcat too, so a tethered run is watchable live: adb logcat -s QuicHandoffProbe
            android.util.Log.i("QuicHandoffProbe", rendered)
        }

        // A line of the whole run's. Every line names who it belongs to, so an analyzer that does not
        // know lanes reads nothing it recognises instead of two lanes merged into one.
        fun emit(line: String) = write("${WalkLane.RUN_TOKEN} $line")

        // A previous run is never deleted here: it moves under previous/<stamp>/ until pull.sh
        // collects it. Every walk this rig has lost was lost by a START.
        val kept =
            when (begin) {
                is WalkBegin.Fresh -> PreviousRun.rotate(dir, listOf(log.name, "traces", "qlog")).line
                is WalkBegin.Resume -> "PREVIOUS-RUN none — resuming this walk in place"
            }

        // The replay trace's budget follows this run's own duration, cadence and lanes (see
        // [TraceBudget]) and is shared by every lane; -e probeTraceBudgetMb overrides the ceiling for a
        // run that wants a different one.
        val derived = TraceBudget.forWalk(minutes, echoIntervalMs.milliseconds, lanes = targets.lanes.size)
        val budget = arg("probeTraceBudgetMb", "").let { if (it.isEmpty()) derived else derived.withMegabytes(it.toLong()) }

        // Frame-level evidence, off by default: quiche's own record, a run of .sqlog segments per
        // connection in the app's external files dir where `adb pull` can reach it, named by the same
        // stem as the connection's trace (conn-v6-0003.sqlog beside conn-v6-0003.trace). Each lane keeps
        // its own budget, derived like the trace's and together held to half of what the disk has left
        // once the trace's budget is set aside: a full disk would drop qlog writes silently, and this log
        // with them. Every drop is a line of the lane that made it. Off by default because it is an
        // instrument, not a feature.
        val diskFreeAtStart = DiskFree.ofReading(dir.usableSpace)
        val qlog =
            if (arg("probeQlog", "").isNotEmpty()) {
                val qlogDir = File(dir, "qlog").also { it.mkdirs() }
                val perLane = QlogBudget.forWalk(minutes, echoIntervalMs.milliseconds, lanes = 1)
                val laneBudget =
                    when (diskFreeAtStart) {
                        is DiskFree.Known -> perLane.fittedTo((diskFreeAtStart.bytes - budget.bytes) / 2 / targets.lanes.size)
                        DiskFree.Unknown -> perLane
                    }
                WalkQlog.Into(
                    qlogDir,
                    targets.lanes.associate { lane ->
                        val laneEmit = lane.log(::write)
                        lane.label to QlogDirectory(qlogDir.absolutePath, laneBudget) { event -> laneEmit(event.line) }
                    },
                )
            } else {
                WalkQlog.Off
            }

        // The TLS secrets that let a lane's traces be decrypted without this library: conn-v6-0003.keys
        // beside conn-v6-0003.trace. They decrypt the walk, so they go to the app's PRIVATE files dir,
        // never external storage, and pull.sh collects them through run-as. Off unless -e probeKeyLog.
        val keptKeys =
            when (begin) {
                is WalkBegin.Fresh -> PreviousRun.rotate(ctx.filesDir, listOf("keys")).line
                is WalkBegin.Resume -> "PREVIOUS-RUN none — resuming this walk in place"
            }
        val keyLog =
            when (arg("probeKeyLog", "")) {
                "" -> WalkKeyLog.Off
                else -> WalkKeyLog.Into(File(ctx.filesDir, "keys").also { it.mkdirs() })
            }

        // Which standby link the connections ask for: -e probeStandbyLink OnDemand reproduces the walk
        // before KeepCellularReady existed, for an A/B against the default.
        val standbyLink =
            when (val requested = arg("probeStandbyLink", "KeepCellularReady")) {
                "KeepCellularReady" -> StandbyLink.KeepCellularReady
                "OnDemand" -> StandbyLink.OnDemand
                else -> error("-e probeStandbyLink must be KeepCellularReady or OnDemand, was '$requested'")
            }

        when (begin) {
            is WalkBegin.Fresh -> {
                log.writeText("")
                begin.save()
            }
            is WalkBegin.Resume -> Unit
        }
        emit(kept)
        emit("KEYS $keptKeys")
        emit(
            "${begin.verb} device=${Build.MODEL} sdk=${Build.VERSION.SDK_INT} ${targets.line} " +
                "minutes=$minutes echoIntervalMs=$echoIntervalMs qlog=$qlog keys=$keyLog standbyLink=$standbyLink " +
                "${BuildRevision.parse(PROBE_BUILD_STAMP).line} " +
                diskFreeAtStart.line,
        )
        emit(targets.lanesLine(echoIntervalMs.milliseconds))
        when (qlog) {
            WalkQlog.Off -> Unit
            is WalkQlog.Into ->
                targets.lanes.forEach { lane ->
                    val directory = qlog.byLane.getValue(lane.label)
                    lane.log(::write)(directory.budget.line)
                }
        }

        // The record of the walk: one file per connection, appended as it happens, replayable through
        // `TraceToFixture` without re-walking anything. Per connection rather than one file because
        // the v1 grammar carries no connection id and each connection stamps against its own clock
        // origin — a single shared sink interleaves every reconnect into something no fixture can be
        // built from.
        //
        // Affordable at this rig's cadence, which is the only reason it can be unconditional.
        emit(budget.line)
        val traceDir = File(dir, "traces")
        traceDir.mkdirs()
        val traceFiles =
            WalkTraceFiles(traceDir, qlog, keyLog, targets.lanes, budget.bytes) { spent ->
                emit(
                    "TRACE-BUDGET-SPENT bytes=$spent — trace capture stopped; the walk continues but is no " +
                        "longer replayable past this point. Raise -e probeTraceBudgetMb for the next run.",
                )
            }

        val deadline = begin.endsAt
        // A dead man's switch: an alarm kept a few minutes out and pushed back by every heartbeat. If
        // this process dies nothing pushes it back, and its receiver posts a notification that says so.
        val watchdog = ProbeWatchdog(ctx, arg("probeWatchdogMinutes", "5").toLong() * 60_000L)
        watchdog.feed()

        // A coroutine `delay` does NOT wake the application processor from suspend, so both the echo
        // loop and the QUIC keepalive stall the moment the screen locks — i.e. exactly when this probe
        // is in a pocket recording the walk it exists to record. A Doze whitelist does not help: that
        // governs network policy, not CPU suspend. Acquired WITH a timeout so a probe that dies can
        // never pin the AP awake; that timeout is also why no finally block is needed.
        val power = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "socket:quic-handoff-probe")
        wakeLock.acquire(minutes * 60_000L + 120_000L)
        emit("WAKELOCK acquired held=${wakeLock.isHeld} timeoutMs=${minutes * 60_000L + 120_000L}")

        // One lane per target, all at once (see [WalkTargets]). Everything a lane counts is its own —
        // attempts, sessions, migration ledgers, backoff, watchdog, stall ring — so one lane's trouble
        // cannot hide in the other's numbers, and nothing is shared between lanes but the log and the
        // trace budget.
        val lanes = targets.lanes.map { ProbeLane(it, ::write, startsAfter = it.stagger(echoIntervalMs.milliseconds, targets.lanes.size)) }

        // Live status in the shade, one line per lane, so the walk can be driven by what each
        // connection actually did rather than by a stopwatch. See [ProbeStatus].
        val status = ProbeStatus(ctx, ::emit, targets.lanes)

        // What the OS itself says about this device's network — the radio, the links, their address
        // families — recorded once for the whole run under `lane=run`, because it is one fact about
        // the phone rather than one per lane (see [OsNetWatch]). Every lane's live connection trace
        // gets a copy, so an offline replay of any one connection carries the network it was on.
        // App Startup normally captures the Context before any app code runs, but an instrumented-test
        // process is not an app; without it the process default would be the POLLING monitor and the
        // OS ladder would be recorded on a 5 s cadence instead of on the platform's own callbacks.
        NetworkMonitor.installAndroidApplicationContext(ctx)
        val monitor = runBlocking { NetworkMonitor.shared() }
        val osSource = AndroidOsNetworkSource(ctx)
        // The device's network changes and movement, which every lane's echo pace reads.
        val signals = DeviceSignals()
        val osNet = OsNetWatch(osSource, ::now, ::emit, TraceSink { event -> lanes.forEach { it.trace.value.emit(event) } }, signals)
        val motion =
            SignificantMotion(ctx) {
                emit("MOTION significant-motion")
                signals.moved(now())
            }
        emit(motion.line)
        motion.arm()
        // The radio can move while the connectivity callbacks stay silent — a SIM registering, data
        // roaming coming up — and that is a state the ladder alone cannot tell from airplane mode.
        // Where the platform will push it (API 31+), it is recorded when it happens.
        osSource.register { osNet.sample(monitor.state.value) }

        suspend fun runLane(probe: ProbeLane) {
            val lane = probe.lane
            val target = lane.target
            val laneEmit = probe.emit
            val options =
                QuicOptions(
                    alpnProtocols = listOf("test"),
                    verifyPeer = false,
                    trace =
                        QuicTraceCapture(
                            captureFor = {
                                val connection = traceFiles.next(lane)
                                // The network the device is already on, so a fixture cut from this
                                // connection starts from it rather than from whatever changed later.
                                osNet.seed(connection.sink)
                                probe.trace.value = connection.sink
                                // Tee: the lane's ring keeps the cross-connection tail its watchdog needs,
                                // the file keeps this connection's own replayable trace. The qlog rides
                                // along unchanged; its directory reports every segment, drop and refusal as
                                // a line of this lane.
                                connection.copy(
                                    sink =
                                        TraceSink { event ->
                                            probe.ring.emit(event)
                                            connection.sink.emit(event)
                                            // The qlog directory reports its own events; a key log has only this one.
                                            if (event is TraceEvent.TrafficSecretsRefused) {
                                                laneEmit(
                                                    "TRAFFIC-SECRETS-REFUSED path=${event.path}",
                                                )
                                            }
                                            // The core's own path marks, read as the earlier walks' PATH states.
                                            if (event is TraceEvent.PathState) probe.pathFeed.value(WalkPath.of(event))
                                        },
                                )
                            },
                            qlog = QlogDeclaration.NotBudgeted,
                            // The connectivity stream is half of every migration question — which
                            // trigger fired, and whether the platform had even noticed the link yet.
                            recordNetworkObservations = true,
                        ),
                    // Keepalive keeps an idle connection honest.
                    idleTimeout = IDLE_TIMEOUT,
                    keepAliveInterval = 5.seconds,
                    migration = lane.radio.migration,
                    standbyLink = standbyLink,
                )
            var retryDelayMs = RECONNECT_MIN_MS
            while (System.currentTimeMillis() < deadline) {
                val attempt = probe.watch.nextAttempt()
                val attemptStarted = System.currentTimeMillis()
                laneEmit("CONNECT-ATTEMPT n=$attempt ${target.line}")
                if (attempt > 1) status.onEnded(lane, "reconnecting (attempt $attempt)")
                // Per CONNECTION, not per run: a reconnect negotiates a brand-new CID pool, so a pool
                // exhausted on the previous connection says nothing about this one.
                val ledger = MigrationLedger(laneEmit)
                // A connection only once its handshake completes: an attempt that never got there has
                // no stream, no path and no verdict, only a reason.
                val connect = ConnectAttempt()
                val outcome: AttemptOutcome =
                    try {
                        // `timeout` bounds the handshake only: the connection's block runs for as long as the walk does.
                        val connected =
                            connectQuicOnCore(
                                QuicPeer.Named(target.host, target.port),
                                options,
                                TransportConfig(),
                                IDLE_TIMEOUT,
                            ) { connection ->
                                laneEmit(
                                    "CONNECTED session=${connection.identity.session} wire=${connection.identity.wire} alpn=${connection.handshake.negotiatedAlpn}",
                                )
                                // What is still owed when it ends is what failed on it, and how long it went
                                // without an answered echo is its own verdict.
                                val session = connect.established(at = now())

                                val stream = connection.openStream().getOrElse { error("no stream was opened: $it") }
                                // The core's identity holds the id the connection began on; it is not re-read from quiche, so
                                // this stays the same until the core publishes the id in use (see WIRE-CID-ROTATED below).
                                var lastWire = connection.identity.wire
                                probe.watch.connected()
                                val pace = EchoPace.Adaptive(signals, fast = echoIntervalMs.milliseconds)

                                // A DEDICATED collector rather than a poll inside the echo loop: a whole
                                // Probing -> Failed -> Probing sequence can fall between two samples of a poll and go
                                // UNCOUNTED, which would make a working fix look broken, because the acceptance
                                // criterion here is "N handoffs produce N migration attempts". The feed is a queue,
                                // so nothing is conflated.
                                coroutineScope {
                                    val paths = Channel<WalkPath>(Channel.UNLIMITED)
                                    probe.pathFeed.value = { paths.trySend(it) }
                                    val collector =
                                        launch {
                                            for (path in paths) {
                                                if (path is WalkPath.Unrelated) continue
                                                laneEmit("PATH $path")
                                                pace.pathChanged(now())
                                                status.onPath(lane, path.toString())
                                                ledger.onPath(path)
                                            }
                                        }

                                    val loop =
                                        EchoLoop(
                                            stream = QuicEchoStream(stream, connection.bufferFactory),
                                            session = session,
                                            pace = pace,
                                            clock = ::now,
                                            emit = laneEmit,
                                            // The typed reason, side included: "we sent a frame the peer rejected" and
                                            // "the peer sent us one" are opposite bugs, and a device log is all we get
                                            // from a real handoff (#437).
                                            closedBy = ::connectionClosedBy,
                                        ) { event ->
                                            when (event) {
                                                // A wire CID that rotates while the session id holds is exactly what a
                                                // successful migration looks like.
                                                is EchoLoopEvent.Round ->
                                                    if (connection.identity.wire != lastWire) {
                                                        laneEmit(
                                                            "WIRE-CID-ROTATED session=${connection.identity.session} wire=${connection.identity.wire}",
                                                        )
                                                        lastWire = connection.identity.wire
                                                    }
                                                is EchoLoopEvent.Read -> status.onRead(lane, event.read)
                                                is EchoLoopEvent.IntegrityBroken -> status.onBroken(lane, event.atByte)
                                                is EchoLoopEvent.Progress -> probe.watch.progressed(event.exchanges)
                                                is EchoLoopEvent.WriteTimedOut -> status.onWriteTimeout(lane, event.owedBytes)
                                                is EchoLoopEvent.Overdue -> status.onOverdue(lane)
                                                is EchoLoopEvent.Failed -> status.onFailure(lane, event.owedBytes)
                                            }
                                        }
                                    when (val end = loop.run(until = minutes.minutes)) {
                                        EchoLoopEnd.WalkOver -> Unit
                                        is EchoLoopEnd.Left -> status.onEnded(lane, "${end.step.end.label} — reconnecting")
                                        is EchoLoopEnd.ConnectionClosed ->
                                            status.onEnded(lane, "connection dead (${end.reason}) — reconnecting")
                                    }
                                    collector.cancel()
                                }
                                session
                            }
                        when (connected) {
                            is QuicConnect.Connected -> {
                                laneEmit("SCOPE-EXITED cleanly")
                                AttemptOutcome.Established(connected.value.close(fallback = SessionEnd.WalkOver, at = now()))
                            }
                            is QuicConnect.NotConnected -> {
                                laneEmit("CONNECTION-ENDED err=${connected::class.simpleName} msg=$connected")
                                connect.failed(connectFailure(connected), SessionEnd.ConnectionDead, at = now())
                            }
                        }
                    } catch (e: Throwable) {
                        laneEmit("CONNECTION-ENDED err=${e::class.simpleName} msg=${e.message}")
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
                        outcome.report.lines(tag).forEach(laneEmit)
                        ledger.report(tag, outcome.report.liveness)
                        probe.totals.absorb(ledger)
                        probe.liveness.absorb(attempt, outcome.report)
                    }
                    is AttemptOutcome.NeverEstablished -> laneEmit(outcome.line(attempt, target))
                }
                if (System.currentTimeMillis() < deadline) {
                    // Back off while attempts die young — a flight in airplane mode is hours of
                    // "network unreachable", and a family the network does not carry is a whole walk of
                    // it; a fixed 3 s retry would be thousands of connects for nothing. The failures
                    // are the measurement, so each is still logged. A connection that lived resets the
                    // delay, so the first retry after a real handoff is still prompt.
                    val lived = System.currentTimeMillis() - attemptStarted
                    retryDelayMs = if (lived < SHORT_LIVED_MS) minOf(retryDelayMs * 2, RECONNECT_MAX_MS) else RECONNECT_MIN_MS
                    laneEmit("RECONNECTING in ${retryDelayMs / 1000}s (last attempt lived ${lived}ms)")
                    probe.watch.backingOff(retryDelayMs.milliseconds)
                    delay(retryDelayMs)
                }
            }
            probe.watch.walkOver()
        }

        runBlocking(Dispatchers.IO) {
            // A heartbeat once a minute, whatever the connections are doing: the process's own memory
            // (the #538 walk died of a native leak nothing logged until the OOM), the battery, and the
            // transport the device is on. Over a multi-day run this is the trend line the echo lines
            // cannot give, and the one line a reader can grep to see the probe was alive at 03:00. One
            // per lane, each beating that lane's own silence watchdog: a live process is not a live
            // echo loop, and one lane going round is not the other going round.
            val heartbeat =
                launch {
                    while (isActive && System.currentTimeMillis() < deadline) {
                        delay(HEARTBEAT_INTERVAL_MS)
                        // Once per beat, whatever the platform did or did not signal: a telephony-only
                        // change on a device that cannot push one is recorded within a minute rather
                        // than never. Nothing is written unless something actually moved.
                        osNet.sample(monitor.state.value)
                        watchdog.feed()
                        val vitals = "${processMemory()} ${battery(ctx)} ${DiskFree.ofReading(dir.usableSpace).line}"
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
                                }
                                is LaneWatch.Beat.Recovered -> probe.emit(beat.line)
                            }
                        }
                    }
                }
            // Every platform observation is a sample, including the ones NetworkMonitor.state
            // de-dupes away — a link flapping while the rung folds back to itself is exactly when the
            // OS has most to say.
            val osFollow = launch { osNet.follow(monitor) }
            // The shared cellular standby request, as the connections hold it: requested, attached,
            // withdrawn, or refused (a missing CHANGE_NETWORK_STATE is a line here, never silence).
            val standbyFollow = launch { CellularStandby.processDefault().state.collect { emit("STANDBY state=$it") } }
            lanes
                .map { probe ->
                    launch {
                        delay(probe.startsAfter)
                        runLane(probe)
                    }
                }.joinAll()
            osFollow.cancel()
            motion.cancel()
            watchdog.cancel()
            standbyFollow.cancel()
            heartbeat.cancel()
        }
        osSource.unregister()

        if (wakeLock.isHeld) wakeLock.release()
        emit("WAKELOCK released")
        // Each lane's totals and verdicts are its own; the run's line is their sum.
        val run = MigrationTotals()
        val runAttempts = AttemptTotals()
        lanes.forEach { probe ->
            probe.emit(probe.attempts.line)
            probe.totals.report(probe.emit, probe.liveness.verdict())
            run.add(probe.totals)
            runAttempts.add(probe.attempts)
        }
        emit(runAttempts.line)
        emit(run.line)
        emit("DONE attempts=${lanes.sumOf { it.watch.attempt }} lanes=${lanes.size} log=${log.absolutePath}")
    }
}

/** What one lane of the walk owns, apart from the connection in flight. */
private class ProbeLane(
    val lane: WalkLane,
    write: (String) -> Unit,
    val startsAfter: Duration,
) {
    val emit: (String) -> Unit = lane.log(write)
    val watch = LaneWatch(lane, STALL_BOUNDS, clock = PROBE_CLOCK::elapsedNow, startsAfter = startsAfter)

    /**
     * Where a device-level record goes right now: this lane's live connection's trace, or [Discarded]
     * between connections. The OS network facts are one fact about the phone that every lane's trace
     * needs a copy of, and a lane with no connection open has nowhere to put it — writing it into the
     * file of a connection that already ended would date-stamp a dead record.
     */
    val trace = MutableStateFlow(Discarded)

    /** Where the core's path marks go right now: this lane's live connection's queue, or [NoPathFeed] between connections. */
    val pathFeed = MutableStateFlow(NoPathFeed)

    // The in-memory tail the lane's stall watchdog dumps inline — see [RingTraceSink]. It is NOT the
    // record of the walk: it holds about a minute and is drained only when the echo loop stops.
    val ring =
        RingTraceSink(
            RING_CAPACITY,
        ) { emit("SEND-STALLED $it — the driver bounded a wedged send and closed the path; a reconnect should follow") }

    // Per-handoff migration capture, rolled up per lane. Without it a green run is over-read: #447
    // only bites when a probe goes UNANSWERED, and on a healthy handoff every probe is answered on the
    // first try. See [MigrationLedger].
    val totals = MigrationTotals()

    // ...and whether the stream those migrations carried was actually being echoed (#620): a path
    // layer that keeps validating while every echo goes unanswered must not read as a pass.
    val liveness = EchoLivenessTotals()

    // Every connect attempt, established or not: only the established ones feed the two above.
    val attempts = AttemptTotals()
}

/**
 * A live status notification for the walk, one line per lane — because the operator cannot watch
 * logcat while walking, and the one question a walk actually raises is "has it moved yet, and has the
 * new path carried enough traffic that I can go back?", asked of every family.
 *
 * Reactive, not a countdown: every line is driven by an event the probe observed (a path-state change,
 * an echo, an integrity break). The number that answers "can I move on" is **echoes since the last
 * path change** — a migration with two echoes behind it has proven nothing, one with thirty has
 * exercised the new path properly.
 *
 * Best-effort by construction. Notifications need a channel on API 26+ and a runtime grant on API 33+
 * (`adb shell pm grant <test-pkg> android.permission.POST_NOTIFICATIONS`), and this probe's whole
 * contract is that it logs rather than asserts — the recording is the deliverable. So every failure
 * here is swallowed after one line: a device that will not show a notification must still complete the
 * walk it was sent on.
 */
private class ProbeStatus(
    private val ctx: Context,
    private val emit: (String) -> Unit,
    lanes: List<WalkLane>,
) {
    private val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    @Volatile
    private var usable = false
    private val lastPostedAt = AtomicLong()

    /** One lane's line in the shade; each counter is written by that lane's coroutines only. */
    private class LaneStatus {
        val path = AtomicReference("connecting")
        val migrations = AtomicInteger()
        val echoes = AtomicInteger()
        val sinceMove = AtomicInteger()
        val late = AtomicInteger()
        val overdue = AtomicInteger()
        val pending = AtomicInteger()
        val integrity = AtomicReference<Integrity>(Integrity.Intact)
    }

    private sealed interface Integrity {
        data object Intact : Integrity

        data class Broken(
            val atByte: Int,
        ) : Integrity
    }

    private val lanes: Map<String, LaneStatus> = lanes.associate { it.label to LaneStatus() }

    private fun of(lane: WalkLane): LaneStatus = lanes.getValue(lane.label)

    init {
        val mgr = manager
        if (mgr == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            emit("STATUS-NOTIFICATION unavailable (sdk=${Build.VERSION.SDK_INT}) — log only")
        } else {
            usable =
                runCatching {
                    mgr.createNotificationChannel(
                        // DEFAULT, not LOW: One UI files a LOW channel under a collapsed "Silent
                        // notifications" section, where an operator mid-walk will not find it. Paired with
                        // setOnlyAlertOnce so it announces itself once and then updates silently — the
                        // point is to be READABLE at a glance, not to buzz every 2 seconds.
                        NotificationChannel(CHANNEL, "QUIC handoff probe", NotificationManager.IMPORTANCE_DEFAULT),
                    )
                    true
                }.getOrElse {
                    emit("STATUS-NOTIFICATION channel failed: ${it::class.simpleName} ${it.message} — log only")
                    false
                }
        }
        // Post immediately rather than waiting for the first event. A probe that shows nothing until it
        // has connected is indistinguishable, in the shade, from one that never started — and the
        // operator is about to walk away from the machine that could tell them otherwise.
        post()
    }

    fun onPath(
        lane: WalkLane,
        state: String,
    ) {
        val s = of(lane)
        s.path.set(state.substringBefore('(').substringAfterLast('.'))
        if (state.contains("Migrated")) {
            s.migrations.incrementAndGet()
            s.sinceMove.set(0)
        }
        post(force = true)
    }

    fun onRead(
        lane: WalkLane,
        read: EchoRead.Consumed,
    ) {
        val s = of(lane)
        s.echoes.addAndGet(read.outcomes.size)
        s.sinceMove.addAndGet(read.outcomes.size)
        s.late.addAndGet(read.outcomes.count { it is EchoOutcome.Late })
        s.pending.set(read.owedBytes)
        post()
    }

    fun onOverdue(lane: WalkLane) {
        of(lane).overdue.incrementAndGet()
        post()
    }

    fun onWriteTimeout(
        lane: WalkLane,
        owedBytes: Int,
    ) {
        of(lane).pending.set(owedBytes)
        post()
    }

    fun onFailure(
        lane: WalkLane,
        owedBytes: Int,
    ) {
        of(lane).pending.set(owedBytes)
        post(force = true)
    }

    fun onBroken(
        lane: WalkLane,
        atByte: Int,
    ) {
        of(lane).integrity.set(Integrity.Broken(atByte))
        post(force = true)
    }

    fun onEnded(
        lane: WalkLane,
        reason: String,
    ) {
        of(lane).path.set(reason)
        post(force = true)
    }

    /**
     * Repost the shade. Echo-driven updates are rate-limited to one per second: at a 100 ms cadence
     * the first version posted ten notifications a second for the whole run, which the system
     * quietly throttles and which a 72 h run has no business doing. A path change, a break or an
     * end is posted at once — those are what the operator is looking for.
     */
    private fun post(force: Boolean = false) {
        if (!usable) return
        val now = System.currentTimeMillis()
        if (force) {
            lastPostedAt.set(now)
        } else {
            val last = lastPostedAt.get()
            if (now - last < STATUS_MIN_INTERVAL_MS || !lastPostedAt.compareAndSet(last, now)) return
        }
        val breaks =
            lanes.entries.flatMap { (label, s) ->
                when (val integrity = s.integrity.get()) {
                    Integrity.Intact -> emptyList()
                    is Integrity.Broken -> listOf("⚠ STREAM INTEGRITY BROKEN on $label at byte ${integrity.atByte}")
                }
            }
        val title =
            if (breaks.isEmpty()) {
                "QUIC probe · " +
                    lanes.entries.joinToString(" · ") { (label, s) ->
                        val moved = s.migrations.get()
                        if (moved == 0) "$label no migration yet" else "$label $moved migration(s), ${s.sinceMove.get()} echoes since"
                    }
            } else {
                breaks.joinToString(" · ")
            }
        val text =
            lanes.entries.joinToString("\n") { (label, s) ->
                "$label path=${s.path.get()} · echoes=${s.echoes.get()} · late=${s.late.get()} · overdue=${s.overdue.get()} · " +
                    "intact=${if (s.integrity.get() is Integrity.Intact) "yes" else "NO"} · pending=${s.pending.get()}B"
            }
        runCatching {
            val builder =
                Notification
                    .Builder(ctx, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
            manager?.notify(NOTIFICATION_ID, builder.build())
        }.onFailure {
            // Almost always a missing POST_NOTIFICATIONS grant on API 33+. Say so once, then stop
            // trying: a walk must not be spent re-throwing the same SecurityException every 2s.
            usable = false
            emit(
                "STATUS-NOTIFICATION post failed: ${it::class.simpleName} ${it.message} — " +
                    "grant with: adb shell pm grant <test-pkg> android.permission.POST_NOTIFICATIONS",
            )
        }
    }

    private companion object {
        // -v2 because a NotificationChannel's importance is IMMUTABLE once created: raising it under the
        // old id is a silent no-op on any device that already ran the probe, and reinstalling does not
        // reset it (only uninstall does). A new id is the only way the bump actually takes effect.
        private const val CHANNEL = "quic-handoff-probe-v2"
        private const val NOTIFICATION_ID = 0x9C1C
    }
}

/**
 * What each migration attempt on ONE connection actually did — the capture that keeps a green field
 * run from being over-read.
 *
 * The run this exists for forces ~30 real Wi-Fi↔cellular handoffs and asks whether the connection
 * survives. That question alone cannot separate the two defects it is meant to validate:
 *
 * - **#445** (a packet bearing a retired CID is dropped, not fatal) is exercised by *any* handoff.
 * - **#447** (a failed probe leaks its spare CID) only bites when a PATH_CHALLENGE goes
 *   **unanswered** — and on a healthy handoff every probe is answered on the first try. So a run of
 *   thirty clean migrations proves #445 and says *nothing* about #447, while reading as if it had
 *   validated both. Field rates: ~18% for #445, #447 seen once.
 *
 * So the ledger records, per attempt, which [QuicPathState] leaf resolved it, and then answers the
 * one question the deterministic suites cannot answer for a real network: **after a probe really
 * died, could this connection still migrate?**
 *
 * The verdict keys on [MigrationResult.Unmoved.Failed.NoSpareConnectionId] rather than on "a later
 * attempt reached `Probing`", for the same reason [FailedProbeConnectionIdTestSuite] does not assert
 * "attempt N reports PathNotValidated": which failure a given attempt reports is timing, but whether
 * the connection can *ever* migrate again is not. It is also the conflation-robust signal —
 * `pathState` is a `StateFlow`, so a `Probing` can be conflated away, whereas `NoSpareConnectionId`
 * is emitted *instead of* probing and is therefore never the state that got skipped.
 *
 * A run in which no probe ever went unanswered is reported **inconclusive**, out loud. That is the
 * whole point: the failure mode this guards against is a silent pass.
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
            val openedAt: Long,
            val lostBefore: Int,
            val answered: Boolean = false,
        ) : Attempt
    }

    private var attempt: Attempt = Attempt.Idle
    private var attempts = 0
    private var succeeded = 0
    private val leaves = LinkedHashMap<String, Int>()

    /** Attempts resolved by an unanswered PATH_CHALLENGE — the precondition #447 needs to be visible. */
    private var unanswered = 0

    /**
     * …and what happened on the attempts that came AFTER the first one. Only [answeredAfterUnanswered]
     * is recovery: another probe merely being *sent* is the retry ladder of the same failure.
     */
    private var probedAfterUnanswered = 0
    private var answeredAfterUnanswered = 0
    private var succeededAfterUnanswered = 0
    private var noSpareAfterUnanswered = 0

    @Synchronized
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
        }
    }

    /**
     * A terminal state with no `Probing` in front of it still counts as an attempt: `StateFlow`
     * conflates, and the failures that never probe at all ([MigrationResult.Unmoved.Failed
     * .NoSpareConnectionId] above all) are resolved before a probe is ever armed.
     */
    private fun openAttempt() {
        if (attempt is Attempt.InFlight) return
        attempts++
        attempt = Attempt.InFlight(n = attempts, openedAt = System.currentTimeMillis(), lostBefore = unanswered)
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
        emit("MIGRATION-ATTEMPT n=${inFlight.n} outcome=$leaf tookMs=${System.currentTimeMillis() - inFlight.openedAt}")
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

    /** The path layer's verdict, gated by whether the stream it carried was actually echoed (#620). */
    @Synchronized
    fun report(
        tag: String,
        liveness: EchoLivenessVerdict,
    ) {
        val breakdown = leaves.entries.joinToString(",") { "${it.key}=${it.value}" }.ifEmpty { "none" }
        emit("MIGRATION-LEDGER $tag attempts=$attempts succeeded=$succeeded outcomes=[$breakdown]")
        emit("447-VERDICT $tag ${verdict().forConnection(liveness).line}")
    }

    @Synchronized
    fun verdict(): PoolRecoveryVerdict = history().verdict()

    @Synchronized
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

/** One lane's roll-up of every connection's [MigrationLedger], or the run's sum of them — the lines the operator reads at the end. */
private class MigrationTotals {
    var connections = 0
    var attempts = 0
    var succeeded = 0
    var unanswered = 0
    var probedAfterUnanswered = 0
    var answeredAfterUnanswered = 0
    var succeededAfterUnanswered = 0
    var noSpareAfterUnanswered = 0
    val leaves = LinkedHashMap<String, Int>()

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
        // summing them cannot let a RECONNECT's fresh pool answer for the old one — the over-read
        // this roll-up was caught making after the 2026-08-23 walk.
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

/** Why a connect that never completed its handshake failed; no usable route is named, anything else by its type. */
private fun connectFailure(connect: QuicConnect.NotConnected): ConnectFailure =
    when (connect) {
        is QuicConnect.Failed ->
            when (connect.end) {
                QuicConnectionEnd.NoUsablePath -> ConnectFailure.UnresolvedRoute
                else -> ConnectFailure.Threw(connect.end::class.simpleName ?: "QuicConnectionEnd")
            }
        is QuicConnect.Refused -> ConnectFailure.Threw("Refused(${connect.refusal})")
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
private fun endText(end: QuicConnectionEnd): String =
    end.closeReason.let { reason -> if (reason == QuicCloseReason.Unspecified) end.toString() else reason.describe() }

/** A [ConnectionEndedUnderStream] is the connection closing under the stream; anything else fails one exchange. */
private fun connectionClosedBy(e: Throwable): EchoFailure =
    if (e is ConnectionEndedUnderStream) EchoFailure.ConnectionClosed(endText(e.end)) else EchoFailure.Exchange

/** Nothing listens for path marks: the lane has no connection open. */
private val NoPathFeed: (WalkPath) -> Unit = { }

/**
 * A change of a connection's path as the earlier walks' logs name it (`PATH Probing(...)`, `PATH Migrated(...)`,
 * `PATH Failed(...)`), read off the core's own path marks: the core publishes no path state, only the marks in its
 * flight recording, which reach the trace as [TraceEvent.PathState] tokens.
 *
 * | core mark | read as |
 * |---|---|
 * | `Moved` | Probing: a socket on the new address, the path probed |
 * | `Migrated` | Migrated |
 * | `ProbeFailed`, `Abandoned` | Failed, probe unanswered (the precondition of the #447 question) |
 * | `Held`, `Skipped` | Failed, no spare connection id |
 * | `Refused`, `OpenRefused`, `LentRefused`, `NoSecond`, `Unpinnable`, `PinnedRefused`, `Unconfirmed`, `SecondLost` | Failed, named by the mark |
 *
 * Every other token (network changes, id pushes, silence) is [Unrelated] to the ledger. The core has no separate
 * validated mark: a validated path is reported as the move that follows it.
 */
private sealed interface WalkPath {
    data object Unrelated : WalkPath

    data object Probing : WalkPath {
        override fun toString() = "Probing(mark=Moved)"
    }

    data object Validated : WalkPath

    data object Migrated : WalkPath {
        override fun toString() = "Migrated(mark=Migrated)"
    }

    class Failed(
        val result: Unmoved,
    ) : WalkPath {
        override fun toString() = "Failed(result=${result.leaf})"
    }

    sealed interface Unmoved {
        val leaf: String

        /** The probe went unanswered. */
        data object PathNotValidated : Unmoved {
            override val leaf = "PathNotValidated"
        }

        /** The move waited for, or let pass, a spare connection id the peer had not given. */
        data object NoSpareConnectionId : Unmoved {
            override val leaf = "NoSpareConnectionId"
        }

        /** Any other refusal, named by its mark. */
        class Other(
            override val leaf: String,
        ) : Unmoved
    }

    companion object {
        fun of(event: TraceEvent.PathState): WalkPath =
            when (val token = event.phase) {
                "Moved" -> Probing
                "Migrated" -> Migrated
                "ProbeFailed", "Abandoned" -> Failed(Unmoved.PathNotValidated)
                "Held", "Skipped" -> Failed(Unmoved.NoSpareConnectionId)
                "Refused", "OpenRefused", "LentRefused", "NoSecond", "Unpinnable", "PinnedRefused", "Unconfirmed", "SecondLost" ->
                    Failed(Unmoved.Other(token))
                else -> Unrelated
            }
    }
}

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
        val out = factory.allocate(payload.length)
        try {
            out.writeString(payload, Charset.UTF8)
            out.resetForRead()
            val total = out.remaining()
            // Never a bare write: a partial one dropped this record's tail on the 10-26 walk. The stream's own
            // bounded write says how far it got when the deadline wins.
            return when (val written = stream.send.write(out, WritePolicy.Bounded(deadline))) {
                StreamWrite.Written -> EchoWrite.Written
                is StreamWrite.NotWritten.DeadlinePassed ->
                    if (written.bytesTaken ==
                        0L
                    ) {
                        EchoWrite.TimedOut
                    } else {
                        EchoWrite.Torn(written.bytesTaken.toInt(), total - written.bytesTaken.toInt())
                    }
                is StreamWrite.NotWritten.ConnectionEnded -> throw ConnectionEndedUnderStream(written.end)
                is StreamWrite.NotWritten.PeerStopped -> throw ExchangeFailed("the peer stopped the stream: $written")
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
            .read(ReadPolicy.Bounded(deadline)) { it.readString(it.remaining(), Charset.UTF8) }
            .fold(
                { StreamReply.Echoed(it) },
                { noData ->
                    when (noData) {
                        ScopedRead.End.PeerFinished -> StreamReply.PeerEnded
                        is ScopedRead.End.PeerReset -> StreamReply.PeerReset
                        is ScopedRead.End.ConnectionEnded -> throw ConnectionEndedUnderStream(noData.end)
                        ScopedRead.DeadlinePassed -> StreamReply.StillOwed
                        is ScopedRead.Broken -> throw ExchangeFailed("the stream broke: $noData")
                    }
                },
            )
}

/**
 * The last [capacity] trace events, and nothing older.
 *
 * The walk's recording could not answer the question it existed to answer: when the probe froze, the
 * final line was an ordinary successful echo and the transport-level detail of what happened next was
 * captured nowhere. A ring is the shape that fits a multi-day run — unbounded capture is gigabytes,
 * and capture that starts after something goes wrong has already missed it.
 */
private class RingTraceSink(
    private val capacity: Int,
    /**
     * Called the instant a stall is recorded, not when the ring is dumped: a stall the driver recovers
     * from never trips the silence watchdog, so the ring holding the evidence is never drained.
     */
    private val onStall: (String) -> Unit,
) : TraceSink {
    private val slots = AtomicReferenceArray<String?>(capacity)
    private val written = AtomicLong(0)

    override fun emit(event: TraceEvent) {
        // Rendered on arrival: holding the events would keep their buffers alive for the ring's life.
        val rendered = event.toString()
        val slot = written.getAndIncrement()
        slots.set((slot % capacity).toInt(), rendered)
        if (event is TraceEvent.Error && event.type.contains("SendStalled")) onStall(rendered)
    }

    fun size(): Int = minOf(written.get(), capacity.toLong()).toInt()

    /** Oldest first, so the dump reads forwards into the moment things stopped. */
    fun drain(): List<String> {
        val total = written.get()
        val count = minOf(total, capacity.toLong())
        val start = total - count
        return (0 until count).mapNotNull { slots.get(((start + it) % capacity).toInt()) }
    }
}

/** How many trace events the post-mortem ring keeps — roughly the last minute of transport activity. */
private const val RING_CAPACITY = 256

/** A lane with no connection open: a device-level record has nowhere to land, so it lands nowhere. */
private val Discarded = TraceSink { }

/** Whether this walk records quiche's qlog, and each lane's budgeted directory for it. */
private sealed interface WalkQlog {
    data object Off : WalkQlog {
        override fun toString(): String = "off"
    }

    /** Every lane writes into [dir], each under its own [QlogDirectory] budget, keyed by lane label. */
    data class Into(
        val dir: File,
        val byLane: Map<String, QlogDirectory>,
    ) : WalkQlog {
        override fun toString(): String = dir.absolutePath
    }
}

/** Whether this walk records the TLS secrets that decrypt its traces, and into which directory. */
private sealed interface WalkKeyLog {
    data object Off : WalkKeyLog {
        override fun toString(): String = "off"
    }

    data class Into(
        val dir: File,
    ) : WalkKeyLog {
        override fun toString(): String = dir.absolutePath
    }
}

/**
 * One file-backed [TraceSink] per connection, under a byte budget every lane shares, and beside it the
 * qlog and key log quiche writes for that connection — all named by the lane and its own connection count,
 * `conn-v6-0003`, so a connection's records pair by name.
 *
 * Appends per event rather than holding a writer open: a walk reconnects hundreds of times, and a run
 * killed by a reboot or a pulled cable must not lose its tail. The budget here covers the trace; the
 * qlog's is each lane's [QlogDirectory]'s.
 */
private class WalkTraceFiles(
    private val dir: File,
    private val qlog: WalkQlog,
    private val keyLog: WalkKeyLog,
    lanes: List<WalkLane>,
    private val budgetBytes: Long,
    private val onBudgetSpent: (Long) -> Unit,
) {
    // Numbered on from the files already here: a resumed walk appends to this directory, and reusing a
    // stem would append one connection's events onto another's trace.
    private val connections: Map<String, AtomicInteger> = lanes.associate { it.label to AtomicInteger(lastConnection(dir, it)) }
    private val budget = AtomicReference<TraceSpend>(TraceSpend.Live(0L))

    /** Lock-free: the thread whose CAS moves the budget to [TraceSpend.Spent] is the one that reports it. */
    private fun charge(n: Int): Boolean {
        while (true) {
            when (val current = budget.get()) {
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
        val file = File(dir, "$name.trace")
        val sink =
            TraceSink { event ->
                val line = event.toString() + "\n"
                // The walk is the expensive part; the trace is the instrument. It never takes the walk down.
                if (charge(line.length)) runCatching { file.appendText(line) }
            }
        val target =
            when (qlog) {
                WalkQlog.Off -> QlogTarget.Off
                is WalkQlog.Into -> QlogTarget.Budgeted(qlog.byLane.getValue(lane.label), name)
            }
        val secrets =
            when (keyLog) {
                WalkKeyLog.Off -> TrafficSecretsLog.Off
                is WalkKeyLog.Into -> TrafficSecretsLog.File(File(keyLog.dir, "$name.keys").absolutePath)
            }
        return QuicConnectionCapture(sink, target, secrets)
    }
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

private const val HEARTBEAT_INTERVAL_MS = 60_000L

/** The walk this device is on: `<startedAt> <endsAt>` in epoch ms, beside the log. */
private const val WALK_RECORD = "walk-record"

/** How a run begins: a new walk, or the rest of the one [WALK_RECORD] says this device is on. */
private sealed interface WalkBegin {
    val startedAt: Long
    val endsAt: Long

    /** What the run's first line is called. */
    val verb: String

    val minutes: Int get() = ((endsAt - startedAt) / 60_000L).toInt()

    data class Fresh(
        override val startedAt: Long,
        override val endsAt: Long,
        private val record: File,
    ) : WalkBegin {
        override val verb: String get() = "START"

        fun save() = record.writeText("$startedAt $endsAt")
    }

    /** [startedAt] is the walk's first START, so `t=` keeps counting across the gap. */
    data class Resume(
        override val startedAt: Long,
        override val endsAt: Long,
        val now: Long,
    ) : WalkBegin {
        override val verb: String get() = "RESUME minutesLeft=${(endsAt - now) / 60_000L}"
    }

    companion object {
        fun of(
            resume: String,
            minutes: Int,
            record: File,
            now: Long,
        ): WalkBegin =
            when (resume) {
                "" -> Fresh(now, now + minutes * 60_000L, record)
                "1" -> {
                    val fields =
                        record
                            .takeIf { it.exists() }
                            ?.readText()
                            ?.trim()
                            ?.split(" ")
                            ?.mapNotNull { it.toLongOrNull() }
                            .orEmpty()
                    check(fields.size == 2 && fields[1] > now) {
                        "-e probeResume 1, but ${record.path} names no walk still running (${fields.joinToString(" ")})"
                    }
                    Resume(fields[0], fields[1], now)
                }
                else -> error("-e probeResume must be 1 or absent, was '$resume'")
            }
    }
}

/** The highest connection number [lane] already has a trace for in [dir]; 0 when it has none. */
private fun lastConnection(
    dir: File,
    lane: WalkLane,
): Int {
    val prefix = "conn-${lane.label}-"
    return dir
        .list()
        .orEmpty()
        .filter { it.startsWith(prefix) && it.endsWith(".trace") }
        .maxOfOrNull { it.removePrefix(prefix).removeSuffix(".trace").toIntOrNull() ?: 0 } ?: 0
}

/**
 * The probe's dead man's switch: an alarm [after] ms out, moved back by every [feed]. The alarm lives
 * in the system, so it outlives this process; if it fires, [ProbeStoppedReceiver] says the probe
 * stopped. A force-stop cancels it too — but that is an operator's own act, not a failure.
 */
private class ProbeWatchdog(
    private val ctx: Context,
    private val after: Long,
) {
    private val alarms = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val fire =
        PendingIntent.getBroadcast(
            ctx,
            0,
            Intent(ctx, ProbeStoppedReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    fun feed() = alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + after, fire)

    fun cancel() = alarms.cancel(fire)
}

/** Posts "the walk probe stopped" when [ProbeWatchdog]'s alarm was not pushed back in time. */
class ProbeStoppedReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(WATCHDOG_CHANNEL, "QUIC probe stopped", NotificationManager.IMPORTANCE_HIGH))
        manager.notify(
            WATCHDOG_ID,
            Notification
                .Builder(context, WATCHDOG_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("QUIC walk probe stopped")
                .setContentText("No heartbeat for a few minutes. Resume from the Mac: device-probe/start.sh resume")
                .setAutoCancel(true)
                .build(),
        )
    }

    private companion object {
        const val WATCHDOG_CHANNEL = "probe-watchdog"
        const val WATCHDOG_ID = 4242
    }
}

/**
 * Android's significant-motion sensor as the walk's sign of movement. It is a one-shot wake-up
 * trigger — it fires once the device has moved for a few seconds and then disarms — so each trigger
 * re-arms it. No permission is needed.
 */
private class SignificantMotion(
    ctx: Context,
    private val moved: () -> Unit,
) {
    private sealed interface Source {
        data object Absent : Source

        class Present(
            val sensor: Sensor,
        ) : Source
    }

    private val sensors = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val source: Source =
        when (val sensor = sensors.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)) {
            null -> Source.Absent
            else -> Source.Present(sensor)
        }
    private val listener =
        object : TriggerEventListener() {
            override fun onTrigger(event: TriggerEvent) {
                moved()
                arm()
            }
        }

    val line: String
        get() =
            when (source) {
                Source.Absent -> "MOTION-SOURCE none — pace sees no movement on this device"
                is Source.Present -> "MOTION-SOURCE significant-motion"
            }

    fun arm() {
        when (source) {
            Source.Absent -> Unit
            is Source.Present -> sensors.requestTriggerSensor(listener, source.sensor)
        }
    }

    fun cancel() {
        when (source) {
            Source.Absent -> Unit
            is Source.Present -> sensors.cancelTriggerSensor(listener, source.sensor)
        }
    }
}

private const val RECONNECT_MIN_MS = 3_000L
private const val RECONNECT_MAX_MS = 60_000L

/** An attempt that ended sooner than this did not get a usable connection; back off before the next. */
private const val SHORT_LIVED_MS = 30_000L
private const val STATUS_MIN_INTERVAL_MS = 1_000L

/** `VmRSS`/`VmSize` of this process, straight from `/proc`, so a leak shows as a trend across heartbeats. */
private fun processMemory(): String =
    runCatching {
        val wanted = setOf("VmRSS", "VmSize", "VmHWM", "Threads")
        File("/proc/self/status")
            .readLines()
            .filter { line -> wanted.any { line.startsWith("$it:") } }
            .joinToString(" ") { it.replace(Regex("\\s+"), "") }
    }.getOrElse { "mem=unreadable(${it::class.simpleName})" }

/** Battery level and whether the device is on power — the two facts that decide whether 72 h is possible. */
private fun battery(ctx: Context): String =
    runCatching {
        val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return "battery=unknown"
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val pct = if (level >= 0 && scale > 0) (100L * level / scale) else -1
        "battery=$pct% plugged=${if (plugged != 0) "yes" else "no"}"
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

/** What a START found left behind by the run before it, and where it was moved to. */
private sealed interface PreviousRun {
    val line: String

    data object None : PreviousRun {
        override val line: String = "PREVIOUS-RUN none"
    }

    data class Kept(
        val stamp: String,
        val names: List<String>,
    ) : PreviousRun {
        override val line: String get() = "PREVIOUS-RUN kept previous/$stamp/ [${names.joinToString(",")}] — pull.sh collects it"
    }

    companion object {
        fun rotate(
            dir: File,
            names: List<String>,
        ): PreviousRun {
            val leftovers =
                names.map { File(dir, it) }.filter {
                    (it.isFile && it.length() > 0) || (it.isDirectory && !it.listFiles().isNullOrEmpty())
                }
            if (leftovers.isEmpty()) return None
            val stamp =
                java.text
                    .SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", java.util.Locale.US)
                    .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                    .format(java.util.Date())
            val into = File(dir, "previous/$stamp").apply { mkdirs() }
            leftovers.forEach { it.renameTo(File(into, it.name)) }
            return Kept(stamp, leftovers.map { it.name })
        }
    }
}

/** A lane's radio as the connection's policy: the default lane migrates with the OS, a pinned lane never leaves its radio. */
private val LaneRadio.migration: MigrationPolicy
    get() =
        when (this) {
            LaneRadio.Default -> MigrationPolicy.Automatic
            is LaneRadio.Pinned -> MigrationPolicy.Pinned(radio)
        }
