package com.ditchoom.tcp

import java.nio.ByteBuffer

/** What the server's own first flight says of the session: it cannot depend on a clock, as a session's creation time does. */
internal enum class SessionOnTheWire {
    /** The part of the flight that says it has not passed. */
    NotSeen,

    /** The server went on without a certificate because it took up a session the client offered. */
    Resumed,

    /** The server made a new session. */
    New,
}

/**
 * Reads the server's first flight as it passes (what a client receives, what a server sends) and says whether it resumes a session, which no
 * engine tells. The part it needs is never encrypted:
 * - TLS 1.3: the ServerHello that settles the handshake carries `pre_shared_key` when the server took the client's ticket (RFC 8446 section
 *   4.2.11), and nothing else resumes. A HelloRetryRequest is a ServerHello too, by its `random` (section 4.1.3), and settles nothing.
 * - TLS 1.2: after the ServerHello of a resumed session comes a new ticket or change_cipher_spec, and of a new one the server's certificate
 *   (RFC 5246 section 7.3, RFC 5077 section 3.1).
 *
 * Fed any pieces of the stream of records, in order. It keeps no bytes, and looks at none once it knows.
 */
internal class ServerFlight {
    var session: SessionOnTheWire = SessionOnTheWire.NotSeen
        private set

    // The record: its header's bytes so far, its content type, and how much of it is left.
    private var headerAt = 0
    private var recordType = 0
    private var recordLeft = 0

    // The handshake message, which may span records: its header's bytes so far, its type, its length, and where in it the next byte is.
    private var messageHeaderAt = 0
    private var messageType = 0
    private var messageLength = 0
    private var at = 0

    // The ServerHello under way.
    private var isRetry = true
    private var sessionIdLength = 0
    private var extensionHeaderAt = 0
    private var extensionType = 0
    private var extensionLeft = 0
    private var tls13 = false
    private var preShared = false

    /** A TLS 1.2 ServerHello has passed: what comes next says it. */
    private var helloSettled = false

    /** Looks at the bytes of [records] in [from] until [to], and moves nothing. */
    fun passes(
        records: ByteBuffer,
        from: Int,
        to: Int,
    ) {
        var i = from
        while (i < to && session == SessionOnTheWire.NotSeen) record(records.get(i++).toInt() and 0xff)
    }

    private fun record(byte: Int) {
        if (headerAt < RECORD_HEADER) {
            when (headerAt++) {
                0 -> recordType = byte
                3 -> recordLeft = byte shl 8
                4 -> recordLeft = recordLeft or byte
            }
            if (headerAt == RECORD_HEADER) {
                // TLS 1.3 sends the record for old middleboxes, after a ServerHello that settled it already or a HelloRetryRequest.
                if (recordType == CHANGE_CIPHER_SPEC && helloSettled) session = SessionOnTheWire.Resumed
                if (recordLeft == 0) headerAt = 0
            }
            return
        }
        if (recordType == HANDSHAKE) message(byte)
        if (--recordLeft == 0) headerAt = 0
    }

    private fun message(byte: Int) {
        if (messageHeaderAt < MESSAGE_HEADER) {
            if (messageHeaderAt++ == 0) {
                messageType = byte
                messageLength = 0
                if (helloSettled) session = if (byte == NEW_SESSION_TICKET) SessionOnTheWire.Resumed else SessionOnTheWire.New
            } else {
                messageLength = (messageLength shl 8) or byte
            }
            if (messageHeaderAt == MESSAGE_HEADER) {
                at = 0
                startHello()
                if (messageLength == 0) messageHeaderAt = 0
            }
            return
        }
        if (messageType == SERVER_HELLO) hello(byte)
        if (++at == messageLength) {
            messageHeaderAt = 0
            if (messageType == SERVER_HELLO && !isRetry) settled()
        }
    }

    private fun startHello() {
        isRetry = true
        sessionIdLength = 0
        extensionHeaderAt = 0
        tls13 = false
        preShared = false
    }

    private fun settled() {
        when {
            !tls13 -> helloSettled = true
            preShared -> session = SessionOnTheWire.Resumed
            else -> session = SessionOnTheWire.New
        }
    }

    /** One byte of a ServerHello: version (2), random (32), session id (1 and its length), suite (2), compression (1), extensions (2 and each). */
    private fun hello(byte: Int) {
        val randomAt = at - RANDOM_AT
        when {
            randomAt < 0 -> Unit
            randomAt < RANDOM -> if (byte != RETRY_RANDOM[randomAt].code) isRetry = false
            randomAt == RANDOM -> sessionIdLength = byte
            at >= RANDOM_AT + RANDOM + 1 + sessionIdLength + SUITE_COMPRESSION_AND_LENGTH -> extension(byte)
        }
    }

    private fun extension(byte: Int) {
        if (extensionHeaderAt == EXTENSION_HEADER) {
            if (--extensionLeft == 0) extensionHeaderAt = 0
            return
        }
        when (extensionHeaderAt++) {
            0 -> extensionType = byte shl 8
            1 -> extensionType = extensionType or byte
            2 -> extensionLeft = byte shl 8
            3 -> {
                extensionLeft = extensionLeft or byte
                if (extensionType == SUPPORTED_VERSIONS) tls13 = true
                if (extensionType == PRE_SHARED_KEY) preShared = true
                if (extensionLeft == 0) extensionHeaderAt = 0
            }
        }
    }

    private companion object {
        const val RECORD_HEADER = 5
        const val MESSAGE_HEADER = 4
        const val EXTENSION_HEADER = 4
        const val CHANGE_CIPHER_SPEC = 20
        const val HANDSHAKE = 22
        const val SERVER_HELLO = 2
        const val NEW_SESSION_TICKET = 4
        const val RANDOM_AT = 2
        const val RANDOM = 32
        const val SUITE_COMPRESSION_AND_LENGTH = 5
        const val PRE_SHARED_KEY = 41
        const val SUPPORTED_VERSIONS = 43

        /** The `random` that makes a ServerHello a HelloRetryRequest: SHA-256 of that name (RFC 8446 section 4.1.3), an octet a char. */
        const val RETRY_RANDOM =
            "\u00cf\u0021\u00ad\u0074\u00e5\u009a\u0061\u0011\u00be\u001d\u008c\u0002\u001e\u0065\u00b8\u0091" +
                "\u00c2\u00a2\u0011\u0016\u007a\u00bb\u008c\u005e\u0007\u009e\u0009\u00e2\u00c8\u00a8\u0033\u009c"
    }
}
