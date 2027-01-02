package probe;

import com.ditchoom.address.Dial;
import com.ditchoom.buffer.BufferFactory;
import com.ditchoom.buffer.ReadBuffer;
import com.ditchoom.buffer.BufferFactoryKt;
import com.ditchoom.io.ByteInVerbsKt;
import com.ditchoom.io.ByteOutVerbsKt;
import com.ditchoom.io.Deadline;
import com.ditchoom.outcome.End;
import com.ditchoom.outcome.Failure;
import com.ditchoom.tcp.ClientTls;
import com.ditchoom.tcp.TcpConnection;
import com.ditchoom.tcp.TcpOpenKt;
import com.ditchoom.tcp.TcpOptions;
import com.ditchoom.tcp.TlsConfig;
import com.ditchoom.transport.ConnectionScope;
import com.ditchoom.transport.OnThrow;
import com.ditchoom.transport.Shutdown;
import com.ditchoom.transport.TransportConfig;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import kotlin.Unit;
import kotlin.time.DurationKt;
import kotlin.time.DurationUnit;
import kotlinx.coroutines.CoroutineScopeKt;
import kotlinx.coroutines.Dispatchers;

/**
 * The smallest hand-written wrapper over the TCP calls: connect, send, receive to the end, cancel, close. Two forms of each:
 * a CompletableFuture, and a blocking one for a virtual thread (it parks the carrier, never a selector: the library's loops are its own).
 * A failure is a {@link NetFailure}: the Kotlin {@link Failure} object, unchanged, as the exception's payload.
 */
final class Net implements AutoCloseable {
    /** A typed failure of the library, as an exception. {@link #failure} is the sealed Kotlin value. */
    static final class NetFailure extends Exception {
        final transient Failure failure;

        NetFailure(Failure failure) {
            super(String.valueOf(failure));
            this.failure = failure;
        }
    }

    private final ConnectionScope scope;

    Net() {
        this.scope =
                new ConnectionScope(
                        CoroutineScopeKt.CoroutineScope(Dispatchers.getDefault()),
                        TransportConfig.Companion.getDefault(),
                        OnThrow.Cut.INSTANCE,
                        new Shutdown.Graceful());
    }

    ConnectionScope scope() {
        return scope;
    }

    /** Kotlin's answer to a Java caller: a {@code Failure} object, or the value. */
    static Object orThrow(Object answer) throws NetFailure {
        Object payload = Reflect.payload(answer);
        if (payload instanceof Failure failure) throw new NetFailure(failure);
        return payload;
    }

    CompletableFuture<Connection> connect(String host, int port, boolean tls) {
        Dial dial = Dial.Companion.invoke(host, port);
        ClientTls clientTls = tls ? TlsConfig.Companion.getDefault() : ClientTls.Plaintext.INSTANCE;
        return connect(dial, clientTls);
    }

    CompletableFuture<Connection> connect(Dial dial, ClientTls clientTls) {
        return Suspend.future(
                        continuation ->
                                TcpOpenKt.connectTcp(
                                        scope,
                                        dial,
                                        clientTls,
                                        TcpOptions.Companion.getDefault(),
                                        scope.getConfig(),
                                        scope.getOnThrow(),
                                        (kotlin.coroutines.Continuation) continuation))
                .thenApply(
                        answer -> {
                            try {
                                return new Connection((TcpConnection) orThrow(answer));
                            } catch (NetFailure failed) {
                                throw new java.util.concurrent.CompletionException(failed);
                            }
                        });
    }

    Connection connectBlocking(Dial dial, ClientTls clientTls) throws NetFailure {
        return unwrap(connect(dial, clientTls));
    }

    static <T> T unwrap(CompletableFuture<T> future) throws NetFailure {
        try {
            return Suspend.await(future);
        } catch (RuntimeException wrapped) {
            if (wrapped.getCause() instanceof NetFailure failed) throw failed;
            throw wrapped;
        }
    }

    @Override
    public void close() {
        Suspend.await(Suspend.future(c -> scope.shutdown(new Shutdown.Graceful(), (kotlin.coroutines.Continuation) c)));
    }

    /** One open connection. */
    static final class Connection implements AutoCloseable {
        private final TcpConnection tcp;

        Connection(TcpConnection tcp) {
            this.tcp = tcp;
        }

        TcpConnection raw() {
            return tcp;
        }

        /** Writes the text, all of it, or says why not. */
        CompletableFuture<Void> send(String text) {
            BufferFactory memory = tcp.getMemory();
            ReadBuffer buffer = BufferFactoryKt.toReadBuffer(text, memory);
            return Suspend.future(
                            c ->
                                    ByteOutVerbsKt.write(
                                            tcp, buffer, tcp.getWritePolicy(), (kotlin.coroutines.Continuation) c))
                    .thenApply(
                            answer -> {
                                try {
                                    orThrow(answer);
                                    return null;
                                } catch (NetFailure failed) {
                                    throw new java.util.concurrent.CompletionException(failed);
                                }
                            });
        }

        /** Calls {@code each} with every piece that arrives, until the link ends; completes with how it ended. */
        CompletableFuture<End> receiveToEnd(Consumer<String> each) {
            return receiveToEnd(each, kotlinx.coroutines.JobKt.Job(null));
        }

        CompletableFuture<End> receiveToEnd(Consumer<String> each, kotlinx.coroutines.Job job) {
            return Suspend.future(
                            c ->
                                    ByteInVerbsKt.readEach(
                                            tcp,
                                            Deadline.UntilClosed.INSTANCE,
                                            lent -> {
                                                each.accept(Reflect.readAllText(lent));
                                                return Unit.INSTANCE;
                                            },
                                            (kotlin.coroutines.Continuation) c),
                            job)
                    .thenApply(answer -> (End) answer);
        }

        void sendBlocking(String text) throws NetFailure {
            unwrap(send(text));
        }

        End receiveToEndBlocking(Consumer<String> each) {
            return Suspend.await(receiveToEnd(each));
        }

        /** A reset now: unsent bytes are dropped. Never suspends. */
        void abort() {
            tcp.abort();
        }

        /** Graceful: what was written is delivered, then our FIN, then the peer's rest is drained. */
        CompletableFuture<Object> closeGracefully() {
            return Suspend.future(
                    c -> {
                        try {
                            return (Object) CLOSE_WITHIN.invoke(tcp, TEN_SECONDS, (kotlin.coroutines.Continuation) c);
                        } catch (Throwable t) {
                            throw new IllegalStateException(t);
                        }
                    });
        }

        /** TcpConnection.close takes a kotlin.time.Duration: a bare long and a mangled name for Java (as Quic.java's connect). */
        private static final MethodHandle CLOSE_WITHIN =
                Reflect.handle(
                        TcpConnection.class,
                        "close-VtjQ1oo",
                        false,
                        Object.class,
                        long.class,
                        kotlin.coroutines.Continuation.class);

        private static final long TEN_SECONDS = DurationKt.toDuration(10L, DurationUnit.SECONDS);

        @Override
        public void close() {
            Suspend.await(closeGracefully());
        }
    }
}
