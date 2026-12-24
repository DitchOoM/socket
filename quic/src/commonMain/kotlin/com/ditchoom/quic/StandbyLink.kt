package com.ditchoom.quic

/**
 * Whether a client connection keeps a second link attached while the default one carries its traffic,
 * so that a path which stops answering can move without waiting for the OS to declare the default
 * link lost. Read only under [MigrationPolicy.Automatic], by a client.
 *
 * The OS signal arrives late. On Android a Wi-Fi link can pass nothing for tens of seconds before
 * `ConnectivityManager` reports it lost, and only then does the platform bring cellular data up, which
 * can take tens of seconds more. The connection's own dead-path detection notices within a few
 * seconds, but a migration then has nowhere to go: the default route still points at the dead Wi-Fi
 * link, and cellular is not attached.
 *
 * | Platform | [KeepCellularReady] | [OnDemand], [OnDemandNotRoaming] |
 * |---|---|---|
 * | Android, either socket stack | holds a `ConnectivityManager.requestNetwork` for cellular + `INTERNET` while any such connection is open | the same request, or one for Wi-Fi beside a cellular default, only while an answer is late, the path is silent or that network carries |
 * | iPhone, iPad | refused with [QuicRefusal.Platform.StandbyLinkNotHeld]: a move's second connection can be pinned to the cellular interface, but nothing keeps that link attached | a second connection that requires cellular, or Wi-Fi beside a cellular default, only once an answer is late or the path is silent; [OnDemandNotRoaming] never asks cellular there |
 * | Mac | refused with [QuicRefusal.Platform.StandbyLinkNotHeld]: it has no cellular link | nothing is requested |
 * | JVM, Linux | refused with [QuicRefusal.Platform.StandbyLinkNotHeld]: no standby link is held | nothing is requested |
 *
 * While the platform's default network is a VPN, or one it cannot name, no other network is claimed and none is moved onto,
 * whichever case is asked for: what the connection sends stays in the tunnel. A kept link is held again once the VPN ends.
 *
 * It is also refused under any [MigrationPolicy] but [MigrationPolicy.Automatic], and where the platform refused the
 * request (a missing permission).
 *
 * A live connection changes its link with [QuicConnection.changeStandbyLink], for example [KeepCellularReady] during a
 * call and [OnDemand] after it. [OnDemand] can turn mobile data on in the background too; [DefaultLinkOnly] never does.
 */
sealed interface StandbyLink {
    /**
     * On Android, keep cellular data attached while at least one connection with this policy is open,
     * move onto it once an answer is late or the path has stopped answering, and move back onto the platform's default
     * link once that link answers in time again. Where no standby link can be held
     * (see the table above) a connect is refused with [QuicRefusal.Platform.StandbyLinkNotHeld], and
     * [QuicConnection.changeStandbyLink] answers the same. Changed to [OnDemand] while the standby link carries, the
     * link is held until the way back to the default link validates, then released.
     *
     * **The way back.** The platform usually reports nothing when a link that went quiet for a few
     * seconds recovers, so the connection asks for itself: while it is on cellular and the platform
     * names another link as its default, it probes that link 1s after the move, then at doubling
     * intervals up to once a minute, and migrates back on the first probe answered before an answer would be late on
     * cellular. A failed or late probe leaves the connection on cellular, which is working. Any change the platform
     * reports restarts the schedule from 1s. A link the connection leaves again within 10 minutes of a return is
     * probed later after each such time, up to 5 minutes after the move, unless it only stops now and then.
     *
     * **A link that stops now and then.** One that was back within 15 s of the move, and then carried for 15 s, works: for the
     * 10 minutes after such a return it is left only once it is silent for 2 s, not at the first late answer, and it is
     * probed 1 s after the move each time. A Wi-Fi that stops for 3 s every 2 minutes so spends about half a minute of an
     * hour on cellular, not most of it, and the app waits up to 2.7 s for an answer, or longer if cellular is slow to attach. A link that dies the first time is left
     * at the first late answer.
     *
     * **Cost.** This is the mechanism behind Android's "Mobile data always active" developer setting:
     * the modem keeps a data bearer up instead of detaching while on Wi-Fi. The radio idles in its
     * low-power connected state between packets, so while the connection is on its default link the cost
     * is standby battery drain, not data, but for the probe a late answer sends over cellular. Traffic crosses it only
     * from the move until the way back is taken. The request is shared by every connection in the process and released
     * when the last one closes.
     *
     * **Permission.** Requires `android.permission.CHANGE_NETWORK_STATE`, a normal permission that
     * `com.ditchoom:network-monitor`'s manifest already declares. If an app strips it, the platform refuses the
     * request, and a later connect or [QuicConnection.changeStandbyLink] asking for this is refused with
     * [QuicRefusal.Platform.StandbyLinkNotHeld].
     */
    data object KeepCellularReady : StandbyLink

    /**
     * Keep nothing attached while the path answers. Once an answer to the connection's data is late (three probe
     * timeouts of the path, at least 500 ms) the other network is asked beside it, where this platform can hold one, and
     * the connection stays on whichever answers; the request ends once the default link carries and answers again, or
     * 30 s after it was made if the other network does not carry by then. A connection with nothing unanswered asks for
     * nothing; the pings of its keep-alive, or of a read that waits, do ask once they show that the path is silent.
     *
     * **How often.** A request that proved needless, the default link answering first, holds the next one for a late
     * answer back by a minute, doubled for each needless one after it up to 30 minutes, for all connections of the
     * process together. A path that is silent (at least 2 s) always asks. Nothing is asked while the platform holds the
     * app back (Doze, a background restriction), under Data Saver for mobile, or if the peer allows no move. On an iPhone or
     * iPad a network in Low Data Mode is not moved onto, and nothing stays claimed while the system has the app suspended.
     *
     * Traffic can so move to mobile data, also while roaming abroad, unless the user forbids it (mobile or roaming data
     * switched off, Data Saver, Low Data Mode) or the app sets [OnDemandNotRoaming] or [DefaultLinkOnly]. The way back is that of
     * [KeepCellularReady].
     */
    data object OnDemand : StandbyLink

    /**
     * [OnDemand], but never onto a network that is roaming. One that begins to roam while it carries the connection keeps
     * it until the default link answers in time.
     *
     * iOS tells an app nothing about roaming, so there this never asks for cellular at all, at home either: a dead Wi-Fi is left
     * for cellular only once the system makes it the default. Wi-Fi beside a cellular default is asked as under [OnDemand].
     */
    data object OnDemandNotRoaming : StandbyLink

    /**
     * Ask for no other network, ever. A dead path moves only to the default route, so on Android a Wi-Fi link that dies
     * without the OS noticing is not left until the OS brings cellular up.
     */
    data object DefaultLinkOnly : StandbyLink
}
