package probe;

import com.ditchoom.address.Dial;
import com.ditchoom.quic.QuicClientOptions;
import com.ditchoom.quic.quiche.Quiche;
import java.lang.invoke.MethodHandle;
import kotlin.time.DurationKt;
import kotlin.time.DurationUnit;

/** QUIC from Java: the engine's connect, to a UDP port nobody listens on, with a 1.5 s handshake bound. It must answer a failure, not hang or throw. */
final class Quic {
    private Quic() {}

    static void connectToNobody(Net net) throws Throwable {
        // QuicEngine.connect takes a kotlin.time.Duration (a value class, so a bare long and a mangled name: connect-zkXUZaI).
        long timeout = DurationKt.toDuration(1500L, DurationUnit.MILLISECONDS);
        MethodHandle connect =
                Reflect.handle(
                        Quiche.class,
                        "connect-zkXUZaI",
                        false,
                        Object.class,
                        Dial.class,
                        QuicClientOptions.class,
                        com.ditchoom.transport.TransportConfig.class,
                        long.class,
                        kotlin.coroutines.Continuation.class);
        Object answer =
                Suspend.await(
                        Suspend.future(
                                c -> {
                                    try {
                                        return (Object) connect.invoke(
                                                Quiche.INSTANCE,
                                                Dial.Companion.invoke("127.0.0.1", 9),
                                                QuicClientOptions.Companion.getDefault(),
                                                net.scope().getConfig(),
                                                timeout,
                                                c);
                                    } catch (Throwable t) {
                                        throw new IllegalStateException(t);
                                    }
                                }));
        Object payload = Reflect.payload(answer);
        Slice.check(payload != null && payload.getClass().getName().contains("Quic"), "quic connect to a closed port answers a typed value: " + payload);
    }
}
