package probe;

import com.ditchoom.address.Dial;
import com.ditchoom.outcome.CloseCode;
import com.ditchoom.quic.QuicCloseText;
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

    /** An app's own close codes from Java: an enum that implements CloseCode, whose number is the wire's. */
    enum ChatClose implements CloseCode {
        UserLeft(1),
        TooManyMessages(2);

        private final long code;

        ChatClose(long code) {
            this.code = code;
        }

        @Override
        public long getCode() {
            return code;
        }

        @Override
        public String getName() {
            return name();
        }
    }

    /** The code of a Java enum is the number on the wire, a QUIC app code is one too, and the text's limit is the field's. */
    static void closeCodes() {
        Slice.check(ChatClose.TooManyMessages.getWire() == 2L, "a CloseCode of Java says its number as its wire: " + ChatClose.TooManyMessages.getWire());
        Slice.check(new CloseCodeProbe().wireOf(ChatClose.UserLeft) == 1L, "a CloseCode is taken as a parameter");
        Slice.check(QuicCloseText.MOST_BYTES == 512, "the QUIC close text's limit is 512 bytes: " + QuicCloseText.MOST_BYTES);
    }

    private static final class CloseCodeProbe {
        long wireOf(CloseCode code) {
            return code.getCode();
        }
    }
}
