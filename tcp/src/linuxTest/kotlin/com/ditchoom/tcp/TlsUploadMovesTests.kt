package com.ditchoom.tcp

/** The same through TLS, whose engine encrypts what it is given before the socket takes it. */
class TlsUploadMovesTests : UploadMovesSuite(LoopbackPairs(tls = true))
