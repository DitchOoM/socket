package app

import com.ditchoom.io.Deadline

suspend fun q(listener: QuicListener) {
    when (val a = listener.accept(Deadline.UntilClosed)) {
        is QuicAccept.Accepted -> use(a.connection)
        QuicAccept.StoppedAccepting -> Unit
    }
    val text = "listener.accept()"
}
