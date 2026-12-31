package com.ditchoom.tcp

import com.ditchoom.transport.tls.TlsVersion

internal actual suspend fun startAskingTlsServer(version: TlsVersion): AskingTlsServer =
    throw UnsupportedOperationException("no TCP in the browser")

internal actual val clientCertificateOver: ClientCertificateOver = ClientCertificateOver.Tls13Only
