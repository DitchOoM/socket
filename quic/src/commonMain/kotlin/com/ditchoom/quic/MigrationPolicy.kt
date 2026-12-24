package com.ditchoom.quic

import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.outcome.Value

/**
 * Whether — and by whom — this connection's local path may move (RFC 9000 §9 active migration).
 *
 * Replaces two independent booleans on [QuicOptions] (`disableActiveMigration` +
 * `autoMigrateOnNetworkChange`) whose four combinations included one that contradicted itself: setting
 * `disableActiveMigration` **silently forced** auto-migration off, so a caller who asked for both got
 * one of them and no diagnostic. Three cases, one decision, nothing to reconcile.
 */
sealed interface MigrationPolicy {
    /**
     * This endpoint's address is fixed: it never moves its own path, and it says so on the wire.
     * Sets the RFC 9000 §18.2 `disable_active_migration` transport parameter, which tells the **peer**
     * it must not use a new local address either.
     *
     * Both halves are one decision, which is why they are one case: an endpoint that advertises
     * `disable_active_migration` while migrating itself is lying to its peer.
     */
    data object Forbidden : MigrationPolicy

    /**
     * Migration is permitted, but this endpoint never starts it: the connection stays on its path, and a network change
     * that takes the path away ends it. Nothing observes the network on the connection's behalf.
     *
     * On a **server** this is the accurate description of RFC 9000 v1 behaviour (only clients migrate),
     * and it does not advertise `disable_active_migration`, so clients may still migrate to it.
     */
    data object Manual : MigrationPolicy

    /**
     * Migrate automatically when the observed network path changes — the Wi-Fi↔cellular handoff that is
     * the reason to run QUIC over TCP.
     *
     * The connection watches [QuicOptions.networkMonitor]'s identity-keyed path changes. Genuine no-op
     * (and free) wherever the monitor cannot identify the link.
     *
     * A socket that fails for good (its network went, or the system took it from a suspended app) does not end the connection: it lives on
     * without a path, asks for another socket at once, again at growing intervals and at each network change, and ends only when its
     * idle timeout passes ([IdleTimeout.Never]: when it is closed). Meanwhile streams stay open, writes fill their windows and then wait, reads wait, and the observer was told
     * [PathMoveStep.SocketLost]. A peer that forbids migration, or a handshake not yet confirmed, leaves no such way: the
     * connection ends with its socket, as it does under every other policy.
     *
     * **Client-only.** A server-accepted connection has no local client path to move, so this behaves as
     * [Manual] there — the same role-scoping [QuicOptions.closeLinger] already documents in reverse.
     *
     * Takes **no damping parameter**, deliberately. A migration runs until the new path has validated and the active
     * path has switched (or failed), so a second one cannot start while one is in flight, and the rate is bounded by
     * path validation rather than by a guessed constant. The monitor's `StateFlow` conflates meanwhile, so
     * intermediate flaps are dropped and the next migration goes to whichever link is current then. A quiet period on
     * top could only refuse a genuine handoff arriving inside the window, leaving the connection on a dead path.
     */
    data object Automatic : MigrationPolicy

    /**
     * **Client-only.** The connection's path is opened on [radio] instead of the OS default network, and
     * never leaves it: [Forbidden] on one radio, so a process can hold one connection per radio side by
     * side. Advertises `disable_active_migration` like [Forbidden], and holds no [StandbyLink].
     *
     * A radio that is not there fails the connect with a [PinnedRadioUnavailableException]; one that
     * goes away later ends the connection as any dead path does, by idle timeout or a failed send.
     * Where the platform cannot pin [radio], or the connection rides a port it does not own, the connect is refused
     * with a [QuicRefusedException] before any socket opens.
     *
     * | Platform | How the path is pinned |
     * |---|---|
     * | Android | a `ConnectivityManager.requestNetwork` for [radio] + `INTERNET`, held while the connection is open; every socket is bound to that network with `Network.bindSocket` |
     * | Apple | the `NWConnection` requires an interface of [radio]'s type |
     * | JVM, Linux, JS | refused: [PinnedRadioRefusal.EngineCannotPin] |
     *
     * A server binds its own sockets, so it treats this as [Forbidden].
     */
    @Value
    class Pinned(
        val radio: NetworkKind.Radio,
    ) : MigrationPolicy
}

/**
 * Which [NetworkMonitor] a connection observes — for [MigrationPolicy.Automatic], for [NetworkAtClose], and (when
 * [com.ditchoom.quic.trace.QuicTraceCapture] asks) for the trace's NET/NET_CAP lines. One monitor per
 * connection, resolved once at connect and shared by all three, so the observation sequence they report indexes the
 * same stream.
 *
 * Replaces `networkMonitor: NetworkMonitor?`, in which `null` meant *use the process default* rather
 * than the "off" every reader assumed — the meaning was documented, not typed, and the two readings
 * differ by an entire background monitor.
 */
sealed interface NetworkMonitorSource {
    /**
     * [NetworkMonitor.shared], resolved **once per connection, at connect**. One process-shared
     * monitor serves every connection; it is created lazily, so it costs at most a single background
     * socket/thread for the whole process.
     *
     * Functional out of the box on every platform that can identify a link, including Android:
     * `ConnectivityManager` needs a `Context`, and `NetworkMonitorInitializer` supplies the application
     * one via androidx.startup before app code runs. An app that strips that initializer from its merged
     * manifest, and does not call `NetworkMonitor.installAndroidContext(applicationContext)` itself, gets
     * [NetworkMonitor.AlwaysAvailable] — which never changes identity, so automatic migration is a clean
     * no-op and [NetworkAtClose.NotObserved] is the honest correlation.
     */
    data object ProcessDefault : NetworkMonitorSource

    /**
     * A caller-owned monitor — a test double, or a pre-built Android one. **Nothing here closes it.**
     *
     * To observe nothing at all, supply [NetworkMonitor.AlwaysAvailable]: there is no `None` case
     * because it would only duplicate a monitor that already exists, and `Automatic` + `None` would be a
     * fresh cross-field contradiction of exactly the kind this type deletes.
     */
    @Value
    class Supplied(
        val monitor: NetworkMonitor,
    ) : NetworkMonitorSource
}
