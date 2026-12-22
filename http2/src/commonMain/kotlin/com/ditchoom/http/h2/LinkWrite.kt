@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.h2.H2Wire.ACK
import com.ditchoom.http.h2.H2Wire.DEFAULT_TABLE
import com.ditchoom.http.h2.H2Wire.FRAME_HEADER
import com.ditchoom.http.h2.H2Wire.GOAWAY
import com.ditchoom.http.h2.H2Wire.PING
import com.ditchoom.http.h2.H2Wire.PREFACE
import com.ditchoom.http.h2.H2Wire.RST_STREAM
import com.ditchoom.http.h2.H2Wire.SETTINGS
import com.ditchoom.http.h2.H2Wire.SETTINGS_ENABLE_CONNECT_PROTOCOL
import com.ditchoom.http.h2.H2Wire.SETTINGS_ENABLE_PUSH
import com.ditchoom.http.h2.H2Wire.SETTINGS_HEADER_TABLE_SIZE
import com.ditchoom.http.h2.H2Wire.SETTINGS_INITIAL_WINDOW_SIZE
import com.ditchoom.http.h2.H2Wire.SETTINGS_MAX_CONCURRENT_STREAMS
import com.ditchoom.http.h2.H2Wire.SETTINGS_MAX_FRAME_SIZE
import com.ditchoom.http.h2.H2Wire.SETTINGS_MAX_HEADER_LIST_SIZE
import com.ditchoom.http.h2.H2Wire.WINDOW_UPDATE
import com.ditchoom.http.h2.H2Wire.frameHeader
import com.ditchoom.http.h2.H2Wire.setting
import com.ditchoom.http.tell
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.after

// What the link writes: the preface, the control frames owed, GOAWAY (RFC 9113 §3.4, §6).

// §3.4: the client writes the magic then SETTINGS; the server writes SETTINGS first. Both raise the connection window.
internal fun H2Link.writePreface(out: Outlet): Boolean {
    // RFC 8441 §3: a server that takes the extended CONNECT method says so; once said it is never unsaid.
    val connect = role == H2Role.Server && extendedConnect == ExtendedConnectUse.On
    val count = if (connect) 6 else 5
    val update = settings.connectionWindow.toIntClamped() - H2Settings.DEFAULT_WINDOW
    val magicSize = if (role == H2Role.Client) PREFACE.length else 0
    val need = magicSize + FRAME_HEADER + 6 * count + if (update > 0) FRAME_HEADER + 4 else 0
    val w = out.buffer()
    if (w.remaining() < need) return false
    if (role == H2Role.Client) for (c in PREFACE) w.writeByte(c.code.toByte())
    val first = if (role == H2Role.Client) SETTINGS_ENABLE_PUSH else SETTINGS_MAX_CONCURRENT_STREAMS
    val firstValue = if (role == H2Role.Client) 0 else settings.maxConcurrentStreams
    watch.tell(Http2, Level.Info) { link ->
        H2SettingsSent(
            link,
            H2Side.Us,
            listOfNotNull(
                H2Setting(H2SettingId(first), firstValue.toLong()),
                H2Setting(H2SettingId(SETTINGS_INITIAL_WINDOW_SIZE), settings.streamWindow.toIntClamped().toLong()),
                H2Setting(H2SettingId(SETTINGS_MAX_FRAME_SIZE), settings.maxFrameSize.toIntClamped().toLong()),
                H2Setting(H2SettingId(SETTINGS_HEADER_TABLE_SIZE), settings.headerTableSize.toIntClamped().toLong()),
                H2Setting(
                    H2SettingId(SETTINGS_MAX_HEADER_LIST_SIZE),
                    settings.headLimits.maxHeadBytes
                        .toIntClamped()
                        .toLong(),
                ),
                if (connect) H2Setting(H2SettingId(SETTINGS_ENABLE_CONNECT_PROTOCOL), 1L) else null,
            ),
        )
    }
    frameHeader(w, 6 * count, SETTINGS, 0, 0)
    setting(w, first, firstValue)
    setting(w, SETTINGS_INITIAL_WINDOW_SIZE, settings.streamWindow.toIntClamped())
    setting(w, SETTINGS_MAX_FRAME_SIZE, settings.maxFrameSize.toIntClamped())
    setting(w, SETTINGS_HEADER_TABLE_SIZE, settings.headerTableSize.toIntClamped())
    setting(w, SETTINGS_MAX_HEADER_LIST_SIZE, settings.headLimits.maxHeadBytes.toIntClamped())
    if (connect) setting(w, SETTINGS_ENABLE_CONNECT_PROTOCOL, 1)
    if (update > 0) {
        frameHeader(w, 4, WINDOW_UPDATE, 0, 0)
        w.writeInt(update)
    }
    // Until the peer acknowledges, it may encode with the default table (RFC 7541 §4.2, RFC 9113 §6.5.3).
    decoder.sizeLimit = maxOf(settings.headerTableSize.toIntClamped(), DEFAULT_TABLE)
    return true
}

// Answers false when the link had no room for everything owed.
internal fun H2Link.writeControl(
    out: Outlet,
    now: Nanos,
): Boolean {
    streams.collectCredit()
    while (acksOwed > 0) {
        val w = out.buffer()
        if (w.remaining() < FRAME_HEADER) return false
        frameHeader(w, 0, SETTINGS, ACK, 0)
        acksOwed--
        watch.tell(Http2, Level.Info) { link -> H2SettingsAcked(link, H2Side.Us) }
    }
    while (pongCount > 0) {
        val w = out.buffer()
        if (w.remaining() < FRAME_HEADER + 8) return false
        frameHeader(w, 8, PING, ACK, 0)
        w.writeLong(pongs[pongFirst])
        pongFirst = (pongFirst + 1) % pongs.size
        pongCount--
    }
    if (ping == PingState.Owed && !writeProbe(out, now)) return false
    // Half the window owed back, as usual; or, once held pieces pin part of the window, as much owed as the peer has
    // left, so the part they pin never stops the other streams.
    if (connConsumed > 0 && connConsumed >= minOf(settings.connectionWindow.inWholeBytes / 2L, connReceive)) {
        val w = out.buffer()
        if (w.remaining() < FRAME_HEADER + 4) return false
        frameHeader(w, 4, WINDOW_UPDATE, 0, 0)
        w.writeInt(connConsumed.toInt())
        connReceive += connConsumed
        connConsumed = 0
    }
    while (owedClosedCount > 0) {
        val w = out.buffer()
        if (w.remaining() < FRAME_HEADER + 4) return false
        frameHeader(w, 4, RST_STREAM, 0, owedClosed[--owedClosedCount])
        w.writeInt(H2Code.StreamClosed.wire.toInt())
    }
    if (!streams.writeControl(out)) return false
    if (pongCount == 0 && acksOwed == 0 && streams.owedRefusals() == 0) holdTold = Owed.No
    return true
}

// Our own PING, the probe: false when [out] has no room yet.
internal fun H2Link.writeProbe(
    out: Outlet,
    now: Nanos,
): Boolean {
    if (ping != PingState.Owed) return true
    val w = out.buffer()
    if (w.remaining() < FRAME_HEADER + 8) return false
    probePayload++
    frameHeader(w, 8, PING, 0, 0)
    w.writeLong(probePayload)
    ping = PingState.Sent
    pingSentAt = now.raw
    watch.tell(Http2, Level.Info) { link -> H2PingSent(link) }
    probeAt = now.after(settings.pingWait).raw
    return true
}

internal fun H2Link.writeGoAway(
    out: Outlet,
    code: H2Code,
    last: Int = streams.lastStreamId(),
): Boolean {
    val w = out.buffer()
    if (w.remaining() < FRAME_HEADER + 8) return false
    frameHeader(w, 8, GOAWAY, 0, 0)
    w.writeInt(last)
    w.writeInt(code.wire.toInt())
    watch.tell(Http2, Level.Warning) { link -> H2GoAwaySent(link, code) }
    return true
}
