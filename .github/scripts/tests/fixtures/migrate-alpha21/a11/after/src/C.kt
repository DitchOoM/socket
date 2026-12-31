package app

suspend fun c(connection: QuicConnection, tcp: Any) {
    connection.close(within = 5.seconds)
    connection.close(within = 2.seconds)
    connection.close()
    connection.close(Shutdown.Immediate)
    connection.close(within = 1.seconds)
    val text = "connection.close(Shutdown.Graceful(5.seconds))"
}
