package com.ditchoom.quic.quiche

import com.ditchoom.file.path.FilePath
import com.ditchoom.file.path.InvalidPath
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.trace.record
import com.ditchoom.quic.session.QuicSessionId
import com.ditchoom.quic.trace.TrafficSecretsLog

/**
 * The directory the `QUIC_KEYLOG_DIR` environment (JVM/Android: the `quic.keylog.dir` system property
 * first, as for qlog) names for per-connection TLS key logs.
 */
internal fun keyLogDirectory(): EnvironmentSetting = environmentSetting("quic.keylog.dir", "QUIC_KEYLOG_DIR")

/** The file [name] in the directory this setting names. */
private fun EnvironmentSetting.Value.file(name: String): Outcome<FilePath, InvalidPath> =
    FilePath.of(text).orReturn { return Outcome.failed(it) }.resolve(name)

/**
 * Name [conn]'s TLS key log: the capture's own [TrafficSecretsLog] when it named one, else a file in [directory]
 * (`quiche-<role>-<session>.keys`), else none. Opt-in only, because the file decrypts the connection. Must run before
 * the connection's first packet in either direction, or the handshake's secrets are never written. quiche opens the file
 * in this call, on the calling thread, and writes and flushes each line from inside the connection's own processing, as
 * the TLS secrets are derived. A file quiche cannot open is recorded in the trace, never fatal.
 */
internal fun QuicheApi.nameTrafficSecretsLog(
    conn: QuicheConn,
    capture: TraceCapture,
    role: QuicRole,
    directory: EnvironmentSetting = keyLogDirectory(),
    session: () -> QuicSessionId,
) {
    val named =
        when (capture) {
            TraceCapture.Off -> TrafficSecretsLog.Off
            is TraceCapture.On -> capture.trafficSecrets
        }
    val target =
        when (named) {
            is TrafficSecretsLog.File -> named
            TrafficSecretsLog.Off ->
                when (directory) {
                    EnvironmentSetting.Unset -> TrafficSecretsLog.Off
                    is EnvironmentSetting.Value ->
                        directory.file("quiche-${role.label}-${session()}.keys").fold({ TrafficSecretsLog.File(it) }, {
                            println("[keylog] QUIC_KEYLOG_DIR names no directory: $it")
                            TrafficSecretsLog.Off
                        })
                }
        }
    when (target) {
        TrafficSecretsLog.Off -> Unit
        is TrafficSecretsLog.File ->
            if (connSetKeylogPath(conn, target.path.text)) {
                println("[keylog] ${role.label} connection ${session()}'s TLS secrets go to ${target.path}")
            } else {
                println("[keylog] could not open ${target.path} for ${role.label} connection ${session()}")
                capture.record { it.trafficSecretsRefused(target.path) }
            }
    }
}
