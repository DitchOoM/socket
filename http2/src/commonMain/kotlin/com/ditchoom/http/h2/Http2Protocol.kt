@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.Scheme
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession

/**
 * HTTP/2 client connections as a sans-io [Protocol]: each session is one connection, an [H2Client] with [settings], and a
 * recorded request is sent again on it. A recording of these connections is played on the test kit with this:
 *
 * ```
 * replayTest(file, Http2Protocol(memory)) { played -> played.assertSameAsRecorded() }
 * ```
 *
 * What is replayed is each connection's machine, not the pool above it: the recording holds the bytes each connection read and
 * wrote and the requests sent on it, so a change in the connection's parsing or framing shows as the first difference; a change
 * in how the pool picks a connection does not. The peer's header blocks are compressed ([BytesEncoding.Layer] `HPACK`).
 */
@ExperimentalHttpApi
public class Http2Protocol(
    private val memory: BufferFactory,
    private val settings: H2Settings = H2Settings.Default,
    private val scheme: Scheme = Scheme.Https,
    /** Where the fields of the requests a replay repeats and a connection's own tables come from; nobody gives them back, so a factory that counts leaks is not meant for them. */
    private val heads: BufferFactory = memory,
    /** Whether each connection tells facts ([Http2]): every connection of the protocol shares the one link name in it. */
    private val watch: HttpWatch = HttpWatch.Off,
) : Protocol(NAME) {
    override val bytesEncoding: BytesEncoding get() = BytesEncoding.Layer("HPACK")

    override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = Http2Session(settings, scheme, heads, watch)

    public companion object {
        /** The call kind of a request this protocol sends, as it is recorded. */
        public const val SEND: String = "h2.send"
        internal const val NAME: String = "http2-client/1"
    }
}
