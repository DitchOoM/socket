package com.ditchoom.testkit.app

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Handle
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordedConnection
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.Where

/**
 * The recorded other side of one protocol, for [appReplayTest]: it answers the connections of the recording that speak its
 * protocol, on the test's network, as the recorded peer did. A peer is a value built from its protocol's own `Default` with one
 * `with…` per option; the test kit of a protocol ships its peer (`HttpPeer` in `:http-testkit`).
 *
 * The same peer also records and scrubs ([recordApp]): it says which recorded sessions are its own ([claim]), how its file is
 * scrubbed ([scrub]) and what a person reads of it ([describe]). A peer that does none of these keeps the defaults, and a recording
 * of its protocol is held back by name.
 */
@ExperimentalSansIoApi
interface AppPeer {
    /** Whether this peer plays connections that speak [protocol] ([com.ditchoom.sansio.Protocol.name]). */
    fun plays(protocol: String): Boolean

    /**
     * Starts this peer's side of [file] on [run]'s network: the hosts its connections went to answer from now on. Every call it
     * will answer is put in [AppReplay.ledger] before this returns, and a call the app makes that the recording does not hold is
     * [CallLedger.unknown]; the peer never throws for it.
     */
    fun start(
        file: ReadBack.Replayable,
        run: AppReplay,
    )

    /**
     * The connections among [sessions] (the sessions of a recording that [recordApp] made) that this peer's protocol kept, each with the
     * protocol it speaks and where it went; [dialed] are the addresses (`host:port`) the app made transports to. The default claims none.
     */
    fun claim(
        sessions: List<Where.Session>,
        dialed: List<String>,
    ): List<RecordedConnection> = emptyList()

    /**
     * [file] (real bytes) as a new recording with [secrets] gone, made by recording again: what the app asked and was answered is
     * decoded, the secrets are replaced, the result is served to the protocol's own client, and that run is the new recording.
     * Answers [PeerScrub.CouldNotCheck] when some of the content cannot be searched.
     */
    suspend fun scrub(
        file: ReadBack.Replayable,
        secrets: Secrets,
        memory: BufferFactory = BufferFactory.managed(),
    ): PeerScrub = PeerScrub.Unsupported(file.connections.protocols().filter { plays(it) })

    /** What a person reads of [file]'s connections that this peer plays: one line each. The default names the connections. */
    fun describe(
        file: ReadBack.Replayable,
        memory: BufferFactory = BufferFactory.managed(),
    ): List<String> {
        val lines = ArrayList<String>()
        for (i in 0 until file.connections.size) {
            val c = file.connections[i]
            if (plays(c.protocol)) lines += "${c.protocol} connection ${c.session.name} to ${c.origin}"
        }
        return lines
    }
}

/** What a peer's [AppPeer.scrub] answered. */
@ExperimentalSansIoApi
sealed interface PeerScrub {
    /**
     * The new recording, labelled scrubbed (the caller releases it), and [notes]: one line each of what was replaced, for the report.
     * "Scrubbed" means what [com.ditchoom.sansio.RecordingLabel.Scrubbed] says: the places the kit could read were searched.
     */
    @Handle
    class Done(
        val file: ReadBack.Replayable,
        val notes: List<String>,
    ) : PeerScrub

    /** Some of the content could not be searched, so nothing is called scrubbed: [places] say where. */
    @Value
    class CouldNotCheck(
        val places: List<String>,
    ) : PeerScrub

    /** The file could not be decoded: [failure] says how it ended. */
    @Value
    class Unreadable(
        val failure: String,
    ) : PeerScrub

    /** This peer does not scrub the protocols [protocols] (the default of a peer that only replays). */
    @Value
    class Unsupported(
        val protocols: List<String>,
    ) : PeerScrub
}
