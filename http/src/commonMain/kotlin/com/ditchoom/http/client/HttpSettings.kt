package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.http.ClientConnector
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.FieldNames
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Origin
import com.ditchoom.http.Redirects
import com.ditchoom.http.SecretFields
import com.ditchoom.http.Versions
import com.ditchoom.http.checkField
import com.ditchoom.http.h1.H1Settings
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.EvidenceLimits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.SentBytes
import com.ditchoom.tcp.TlsConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** How long a connection may live: for ever, or retired once it is [Bounded.lifetime] old (DNS and load balancers move). */
@ExperimentalHttpApi
public sealed interface Lifetime {
    /** Kept while it works. */
    public object Unbounded : Lifetime {
        override fun toString(): String = "Lifetime.Unbounded"
    }

    /** Retired when idle once it is [lifetime] old, or after the exchange it carries then. */
    public class Bounded private constructor(
        public val lifetime: Duration,
    ) : Lifetime {
        override fun toString(): String = "Lifetime.Bounded($lifetime)"

        public companion object {
            /**
             * A lifetime of [lifetime].
             *
             * @throws HttpSettingOutOfRange when it is zero or below; [Unbounded] keeps a connection while it works.
             */
            public fun of(lifetime: Duration): Bounded {
                if (!lifetime.isPositive()) throw HttpSettingOutOfRange("Lifetime.Bounded", "$lifetime", "more than 0s")
                return Bounded(lifetime)
            }
        }
    }
}

/**
 * The connections of one origin. Of HTTP/1.1 at most [maxConnections] at once, each carrying one exchange at a time; a
 * call that finds them all busy waits its turn (first come, first served) for as long as [wait] allows, then fails
 * [com.ditchoom.outcome.Busy] ([HttpBusy.Connections]). HTTP/2 and HTTP/3 have one connection that carries the calls together; a call that finds
 * every stream running waits as long for one ([HttpBusy.Streams]). A connection idle for [idleFor] is closed, and one the server said it keeps for less
 * (`Keep-Alive: timeout=N`) is retired a second before the server would close it, so a request is not sent into a
 * connection the server is closing. Built from [Default] with one `with…` per field.
 */
@ExperimentalHttpApi
public class PoolLimits private constructor(
    /** Connections per origin at once. */
    public val maxConnections: Int,
    /** How long an idle connection is kept. */
    public val idleFor: Duration,
    /** How long a connection may live. */
    public val lifetime: Lifetime,
    /**
     * How long a call waits for a connection when all are busy, or while the one it would share is still being dialled; then it is
     * [Busy][com.ditchoom.outcome.Busy], and the dial goes on for the others.
     */
    public val wait: Deadline,
) {
    /**
     * These limits with [connections] connections per origin at once.
     *
     * @throws HttpSettingOutOfRange when [connections] is below 1: a pool of none could carry no call.
     */
    public fun withMaxConnections(connections: Int): PoolLimits {
        if (connections < 1) throw HttpSettingOutOfRange("PoolLimits.maxConnections", "$connections", "1 or more")
        return PoolLimits(connections, idleFor, lifetime, wait)
    }

    /**
     * These limits keeping an idle connection for [time]: [Duration.INFINITE] for as long as it works, zero for none.
     *
     * @throws HttpSettingOutOfRange when [time] is below zero.
     */
    public fun withIdleFor(time: Duration): PoolLimits {
        if (time.isNegative()) throw HttpSettingOutOfRange("PoolLimits.idleFor", "$time", "0s or more")
        return PoolLimits(maxConnections, time, lifetime, wait)
    }

    public fun withLifetime(lifetime: Lifetime): PoolLimits = PoolLimits(maxConnections, idleFor, lifetime, wait)

    public fun withWait(policy: Deadline): PoolLimits = PoolLimits(maxConnections, idleFor, lifetime, policy)

    override fun toString(): String = "PoolLimits(max=$maxConnections, idleFor=$idleFor, $lifetime, wait=$wait)"

    public companion object {
        /** 6 connections (the browsers' figure), idle for 55 s (under common 60–75 s server timeouts), 10 min old at most, waiting until closed. */
        public val Default: PoolLimits = PoolLimits(6, 55.seconds, Lifetime.Bounded.of(10.minutes), Deadline.UntilClosed)
    }
}

/**
 * Which requests a client sends again by itself, once, though the server may have read them: a connection that had answered before ended, and
 * not one byte of this answer had come. It is what a server closing an unused connection just then looks like, and RFC 9110 section 9.2.2
 * allows it for these. The observer is told each time ([com.ditchoom.http.RequestResent]). A request the server certainly did not act on is
 * sent again whatever this says.
 */
@ExperimentalHttpApi
public sealed interface Resend {
    /** GET, HEAD and OPTIONS without content. */
    public object SafeMethods : Resend {
        override fun toString(): String = "Resend.SafeMethods"
    }

    /** None: such a call is `NoResponse`, and whether to ask again is the application's to say. */
    public object Never : Resend {
        override fun toString(): String = "Resend.Never"
    }
}

/** Whether a client keeps the inputs of its connections, to replay them: nothing, or everything in a recorder. */
internal sealed interface ReplayKept {
    object Off : ReplayKept

    class In(
        val recorder: Recorder<out Replayable>,
        val sent: SentBytes,
        val secretFields: SecretFields,
    ) : ReplayKept

    /** What a connection of HTTP/1.1 hides from its recording; made for each. */
    fun hidingPlain(memory: BufferFactory): FieldHiding =
        when (this) {
            Off -> FieldHiding.Off
            is In -> FieldHiding.Plain(secretFields, memory)
        }

    /** What a connection of HTTP/2 hides from its recording; made for each. */
    fun hidingCompressed(memory: BufferFactory): FieldHiding =
        when (this) {
            Off -> FieldHiding.Off
            is In -> FieldHiding.Compressed(secretFields, memory)
        }
}

/** Whether the app chose where connections are pumped: nothing chosen lets a test's network give its own dispatcher; a chosen one is kept. */
internal sealed interface PumpChoice {
    object Default : PumpChoice

    object Chosen : PumpChoice
}

/** What [HttpSettings] holds beyond its public properties. */
internal class Choices(
    val replay: ReplayKept,
    val pump: PumpChoice,
    val tls: TlsByOrigin,
    val connectors: Connectors,
    val stages: List<HopStage>,
) {
    fun with(
        replay: ReplayKept = this.replay,
        pump: PumpChoice = this.pump,
        tls: TlsByOrigin = this.tls,
        connectors: Connectors = this.connectors,
        stages: List<HopStage> = this.stages,
    ): Choices = Choices(replay, pump, tls, connectors, stages)

    companion object {
        val Default =
            Choices(
                ReplayKept.Off,
                PumpChoice.Default,
                TlsByOrigin(OriginTls.Config(TlsConfig.Default), emptyMap()),
                Connectors.None,
                emptyList(),
            )
    }
}

/**
 * The federal settings of one [HttpClient]: what every call through it shares. Built from [Default] with one `with…` per
 * field.
 */
@ExperimentalHttpApi
public class HttpSettings private constructor(
    /** The connections. */
    public val pool: PoolLimits,
    /** Each HTTP/1.1 connection's own settings (head bounds, 100-continue wait). */
    public val h1: H1Settings,
    /** The most content one response may carry into a decoded value, in unpacked bytes when it came compressed. */
    public val maxContentBytes: ByteCount,
    /**
     * The most memory an HTTP/1.1 connection fills ahead of a block that does not read; then the server waits. An answer larger than that is
     * kept all the same (`retainAll`, `retain()`): what a block keeps is its own to bound, by the limit it gives. The owner's
     * `TransportConfig.heldBytes` counts too when it is smaller. An HTTP/2 connection carries many calls, so each has its own bound there:
     * [H2Settings.streamWindow].
     */
    public val heldBytes: ByteCount,
    /** What the client says it is in each request that does not say it itself. */
    public val userAgent: UserAgent,
    /**
     * Where connections are pumped and where a call made on a main thread decodes. Never a main dispatcher. The default,
     * on the JVM and Android, is the library's pump threads (up to 4, started with the first connection, ended when
     * idle): each connection pinned to one, so its pump's hand-offs stay on that thread, and connections pinned to one
     * thread take turns on it. A main-thread call decodes on `Dispatchers.Default` then. Any other dispatcher pumps
     * each connection one task at a time on it; elsewhere the default is `Dispatchers.Default`.
     */
    public val dispatcher: CoroutineDispatcher,
    /** How much of an error body a failure keeps, and all of a client's failures not yet handled keep together. */
    public val evidence: EvidenceLimits,
    /** Whether redirects are followed, and how far; a single request may say otherwise. */
    public val redirects: Redirects,
    /** Which HTTP versions calls use; a single request may say otherwise. */
    public val versions: Versions,
    /** Which requests the client sends again by itself when a connection ended under them. */
    public val resend: Resend,
    /** Each HTTP/2 connection's own settings (windows, concurrent streams, what it advertises). */
    public val h2: H2Settings,
    /** How long a call may see no progress before the client ends it ([Silence.Default]: 10 s); a single request may say otherwise. */
    public val silence: Silence,
    /** How long connecting may take ([ConnectLimit.Default]: 10 s unless the app's `TransportConfig` set its own); see [ConnectLimit]. */
    public val connect: ConnectLimit,
    internal val choices: Choices,
) {
    internal val replay: ReplayKept get() = choices.replay
    internal val tls: TlsByOrigin get() = choices.tls
    internal val connectors: Connectors get() = choices.connectors
    internal val stages: List<HopStage> get() = choices.stages

    // One place that names every field: each `with…` changes one.
    private fun with(
        pool: PoolLimits = this.pool,
        h1: H1Settings = this.h1,
        maxContentBytes: ByteCount = this.maxContentBytes,
        heldBytes: ByteCount = this.heldBytes,
        userAgent: UserAgent = this.userAgent,
        dispatcher: CoroutineDispatcher = this.dispatcher,
        evidence: EvidenceLimits = this.evidence,
        redirects: Redirects = this.redirects,
        versions: Versions = this.versions,
        resend: Resend = this.resend,
        h2: H2Settings = this.h2,
        silence: Silence = this.silence,
        connect: ConnectLimit = this.connect,
        choices: Choices = this.choices,
    ): HttpSettings =
        HttpSettings(
            pool,
            h1,
            maxContentBytes,
            heldBytes,
            userAgent,
            dispatcher,
            evidence,
            redirects,
            versions,
            resend,
            h2,
            silence,
            connect,
            choices,
        )

    public fun withPool(limits: PoolLimits): HttpSettings = with(pool = limits)

    public fun withH1(settings: H1Settings): HttpSettings = with(h1 = settings)

    public fun withH2(settings: H2Settings): HttpSettings = with(h2 = settings)

    /** These settings ending a call that sees [silence] without progress ([Silence.Off]: never); a single request may say otherwise. */
    public fun withSilence(silence: Silence): HttpSettings = with(silence = silence)

    /** These settings connecting within [connect] ([ConnectLimit.Default]: 10 s unless the owner's `TransportConfig` set its connect timeout). */
    public fun withConnect(connect: ConnectLimit): HttpSettings = with(connect = connect)

    public fun withEvidence(limits: EvidenceLimits): HttpSettings = with(evidence = limits)

    /** These settings following redirects as [redirects] says ([Redirects.Default]: up to ten); [Redirects.Off] hands every 3xx to the caller. */
    public fun withRedirects(redirects: Redirects): HttpSettings = with(redirects = redirects)

    /** These settings using [versions] for every call that names none of its own. */
    public fun withVersions(versions: Versions): HttpSettings = with(versions = versions)

    /** These settings sending requests again as [resend] says ([Resend.SafeMethods] by default). */
    public fun withResend(resend: Resend): HttpSettings = with(resend = resend)

    /**
     * These settings opening every `https` origin with [config], except those given their own. The protocols it offers are the client's to choose.
     *
     * It holds for every HTTP version. HTTP/3 cannot show a client certificate and cannot leave the name alone unchecked
     * ([HostnameCheck.Skipped][com.ditchoom.transport.tls.HostnameCheck.Skipped]): an origin whose [config] asks for that is reached over TCP,
     * and [TlsNotPossible][com.ditchoom.http.TlsNotPossible] says so where a call may use HTTP/3 only.
     */
    public fun withTls(config: TlsConfig): HttpSettings = withTls(OriginTls.Config(config))

    /** These settings opening [origin] with [config], over every HTTP version as [withTls] says: its client certificate, its check. */
    public fun withTls(
        origin: Origin.Https,
        config: TlsConfig,
    ): HttpSettings = withTls(origin, OriginTls.Config(config))

    /** [withTls] for what the module of an HTTP version says of its own. */
    @InternalHttpApi
    public fun withTls(tls: OriginTls): HttpSettings = with(choices = choices.with(tls = choices.tls.withRest(tls)))

    /** [withTls] for what the module of an HTTP version says of its own. */
    @InternalHttpApi
    public fun withTls(
        origin: Origin.Https,
        tls: OriginTls,
    ): HttpSettings = with(choices = choices.with(tls = choices.tls.with(origin, tls)))

    /** These settings with [connector] dialing the version it makes: HTTP/3 is added to a client by its module's connector. */
    @InternalHttpApi
    public fun withConnector(connector: ClientConnector): HttpSettings = withConnector(ConnectorOf(connector.version) { connector })

    /** These settings with the connector [of] makes for the owner of each client made from them. */
    @InternalHttpApi
    public fun withConnector(of: ConnectorOf): HttpSettings = with(choices = choices.with(connectors = choices.connectors.with(of)))

    /** These settings with [stage] innermost of the stages every hop goes through. */
    internal fun withStage(stage: HopStage): HttpSettings = with(choices = choices.with(stages = choices.stages + stage))

    /**
     * These settings keeping every input of every connection (HTTP/1.1 or HTTP/2, whichever the connection speaks) in
     * [recorder], to replay them with `Http1Protocol` or `Http2Protocol` on the test kit: the bytes each connection is offered, the
     * requests sent on it, the room it is given, the time of every turn and how each link ends. The values of [secretFields]
     * (`Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie`, and the ones you add) are never in it: a placeholder of the same
     * length is. Everything else is REAL (targets, other fields, bodies), copied into the transport's memory and counted exactly in [recorder]'s budget; given back with
     * [Recorder.release]. Nothing is written or sent anywhere by itself; the recording is yours to save or drop. Only this
     * protocol's input is kept, not the other layers' facts: those are `observe`'s, and one recorder may serve both. A recorder
     * that does not keep the start cannot replay, so it does not compile here. The content of a request is kept as the connection
     * takes it, piece by piece. Of the bytes a connection writes, [sent] keeps a checksum ([SentBytes.Checksum], the default) or
     * the bytes ([SentBytes.Keep], for a test recording: a replay then says the first byte that differs). With no replay set (the
     * default) a call does one check at each input and nothing else.
     *
     * ```kotlin
     * @OptIn(RecordsRealBytes::class)
     * fun recorded(recorder: Recorder<FromStart>): HttpSettings = HttpSettings.Default.withReplay(recorder, SentBytes.Keep)
     * ```
     */
    @RecordsRealBytes
    @ExperimentalSansIoApi
    public fun withReplay(
        recorder: Recorder<out Replayable>,
        sent: SentBytes = SentBytes.Checksum,
        secretFields: SecretFields = SecretFields.Default,
    ): HttpSettings = with(choices = choices.with(replay = ReplayKept.In(recorder, sent, secretFields)))

    /** @throws HttpSettingOutOfRange when [bytes] is below 0 or above `Int.MAX_VALUE`. */
    public fun withMaxContentBytes(bytes: ByteCount): HttpSettings {
        if (bytes < ByteCount.ZERO || bytes > Int.MAX_VALUE.bytes) {
            throw HttpSettingOutOfRange("HttpSettings.maxContentBytes", "$bytes", "0 to ${Int.MAX_VALUE} bytes")
        }
        return with(maxContentBytes = bytes)
    }

    /**
     * These settings with an HTTP/1.1 connection holding at most [bytes] of memory for a slow block ([heldBytes]). It is held in read buffers
     * (`IoTuning.readBufferSize`, 64 KiB), two at least.
     *
     * @throws HttpSettingOutOfRange when [bytes] is below 1.
     */
    public fun withHeldBytes(bytes: ByteCount): HttpSettings {
        if (bytes < 1.bytes) throw HttpSettingOutOfRange("HttpSettings.heldBytes", "$bytes", "1 byte or more")
        return with(heldBytes = bytes)
    }

    /** These settings saying [userAgent] in each request that has no `User-Agent` of its own. */
    public fun withUserAgent(userAgent: UserAgent): HttpSettings = with(userAgent = userAgent)

    /**
     * These settings pumping connections on [dispatcher], whatever transport the client runs on. A thread of your own is closed after the
     * client: what waits on a closed one may never go on, and neither does who waits for it.
     */
    public fun withDispatcher(dispatcher: CoroutineDispatcher): HttpSettings =
        with(dispatcher = dispatcher, choices = choices.with(pump = PumpChoice.Chosen))

    /** These settings pumping where [dials] says, unless the app chose: a client given a test's network takes that one's. */
    internal fun pumpedOn(dials: Dials): HttpSettings =
        if (choices.pump !== PumpChoice.Default) this else with(dispatcher = dials.pumpedOn(dispatcher))

    override fun toString(): String = "HttpSettings($pool, $h1, maxContentBytes=$maxContentBytes)"

    public companion object {
        /**
         * [PoolLimits.Default], [H1Settings.Default], 8 MiB of content for a decoder and 1 MiB ahead of a
         * slow block, [UserAgent.Library], the library's pump threads (see [dispatcher]),
         * 64 KiB of an error body and 1 MiB of them together, redirects followed, the version the server picks.
         */
        public val Default: HttpSettings =
            HttpSettings(
                PoolLimits.Default,
                H1Settings.Default,
                (8L * 1024 * 1024).bytes,
                1.MiB,
                UserAgent.Library,
                defaultPump(),
                EvidenceLimits.Default.withPerFailureBytes(64 * 1024).withTotalBytes(1024L * 1024),
                Redirects.Default,
                Versions.Auto,
                Resend.SafeMethods,
                H2Settings.Default,
                Silence.Default,
                ConnectLimit.Default,
                Choices.Default,
            )
    }
}

/** A setting of the client was given a value it cannot have: [setting] was given [given], and takes [allowed]. */
@ExperimentalHttpApi
public class HttpSettingOutOfRange
    @InternalHttpApi
    constructor(
        public val setting: String,
        public val given: String,
        public val allowed: String,
    ) : IllegalArgumentException() {
        override fun toString(): String = "HttpSettingOutOfRange($setting was given $given: it takes $allowed)"
    }

/**
 * What a client says it is, in the `User-Agent` field of each request that has none of its own ([HttpRequest.withField], a step). Some servers
 * refuse a request without one.
 */
@ExperimentalHttpApi
public sealed interface UserAgent {
    /** This library's name, `ditchoom-http`, with no version and nothing of the device. */
    public object Library : UserAgent {
        override fun toString(): String = "UserAgent.Library"
    }

    /**
     * The app's own [text], such as `Shop/3.1`.
     *
     * @throws com.ditchoom.http.InvalidSyntax when [text] is not a field value (a line end, a space at either end).
     */
    public class Text(
        public val text: String,
    ) : UserAgent {
        init {
            checkField(FieldNames.UserAgent, text)
        }

        override fun equals(other: Any?): Boolean = other is Text && other.text == text

        override fun hashCode(): Int = text.hashCode()

        override fun toString(): String = "UserAgent.Text($text)"
    }

    /** No field: the server is not told. */
    public object None : UserAgent {
        override fun toString(): String = "UserAgent.None"
    }
}

/** The text a client sends for this, or nothing (empty). */
internal fun UserAgent.said(): String =
    when (this) {
        UserAgent.Library -> "ditchoom-http"
        is UserAgent.Text -> text
        UserAgent.None -> ""
    }
