package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramDrop
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramSendError
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlin.test.fail

/**
 * Put [datagram] on the wire for a multicast end-to-end leg, telling "this host will not carry it"
 * apart from a real defect. Returns `null` when the send was accepted, or the reason to skip on.
 *
 * The multicast e2e legs are deliberately conditional: kernel-routed delivery is environment-gated
 * (macOS Local Network Privacy denies an unattended `test.kexe`, a container may have no multicast
 * route or no IPv6 interface at all), so they assert exact bytes when a datagram arrives and log a loud
 * skip when none does. That ladder already treats a refused **join** as unavailability. It did not
 * treat a refused **send** as unavailability until a send reported it. Observed in CI as
 * `OsError(errno=99)` — `EADDRNOTAVAIL`, the source address not being assignable for a group on that
 * interface — on `iosSimulatorArm64` and in a container with no IPv6 interface.
 *
 * [DatagramSend.Dropped.TooBig], [DatagramSend.Dropped.Full], [DatagramSend.Dropped.Closed] and [DatagramSendError.SourceAddressUnavailable] deliberately
 * fail: these payloads are a dozen bytes onto an idle, open socket and this helper names no source address at all, so any of them would
 * be a defect in this module's size accounting, backpressure handling or send options rather than a
 * fact about the host. Everything else is the OS declining, including [DatagramSendError.Transport] — which on the JVM is the residue `jvmSendErrorOf`
 * could not classify — and treating any of them as fatal would make every host without
 * routable multicast fail a test that is explicitly conditional on having one.
 */
@OptIn(ExperimentalDatagramApi::class)
internal suspend fun MulticastDatagramChannel.sendForMulticastE2e(
    datagram: ReadBuffer,
    to: SocketAddress,
): String? =
    when (val answer = send(to, datagram)) {
        DatagramSend.Sent -> null
        is DatagramSend.Dropped ->
            when (answer.reason) {
                DatagramDrop.Unreachable -> "the OS has no path for the send"
                DatagramDrop.TooBig, DatagramDrop.Full, DatagramDrop.Closed -> fail("the send was dropped: ${answer.reason}")
            }
        is DatagramSend.Failed ->
            when (val error = answer.error) {
                is DatagramSendError.NotPermitted,
                is DatagramSendError.BroadcastRefused,
                is DatagramSendError.OsError,
                is DatagramSendError.PlatformError,
                is DatagramSendError.Transport,
                -> "the OS refused the send — ${error.describe()}"
                is DatagramSendError.SourceAddressUnavailable -> fail(error.describe())
            }
    }
