package probe;

import com.ditchoom.address.Dial;
import com.ditchoom.buffer.ReadBuffer;
import com.ditchoom.http.Origin;
import com.ditchoom.http.client.Exchange;
import com.ditchoom.http.client.HttpKt;
import com.ditchoom.http.client.HttpSettings;
import com.ditchoom.http.client.Route;
import com.ditchoom.outcome.Failure;
import com.ditchoom.sansio.Transport;
import com.ditchoom.tcp.ClientTls;
import com.ditchoom.tcp.SocketTransportKt;
import com.ditchoom.tcp.TcpConnection;
import com.ditchoom.tcp.TcpOptions;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import kotlin.Unit;
import kotlinx.coroutines.flow.FlowCollector;

/** One HTTP request from Java: GET /, the response body read to its end. */
final class Http {
    private Http() {}

    static void oneRequest(Net net, int port) throws Throwable {
        Transport transport =
                SocketTransportKt.transport(
                        TcpConnection.Companion,
                        Dial.Companion.invoke("127.0.0.1", port),
                        net.scope().getConfig(),
                        ClientTls.Plaintext.INSTANCE,
                        TcpOptions.Companion.getDefault());
        Origin origin = Origin.Companion.invoke("http://127.0.0.1:" + port);
        com.ditchoom.http.client.Http http =
                HttpKt.http(net.scope(), transport, origin, net.scope().getConfig().getBufferFactory(), HttpSettings.Companion.getDefault());
        // Route(Method, ReplaySafety): both are value classes, so the constructor is (String, int, DefaultConstructorMarker) and
        // the two values come from getters named getGet-7RUwbHY and getSafe-WpOZcYg. Only a MethodHandle can name them.
        MethodHandle get = Reflect.handle(com.ditchoom.http.Method.Companion.getClass(), "getGet-7RUwbHY", false, String.class);
        MethodHandle safe = Reflect.handle(com.ditchoom.sansio.call.ReplaySafety.Companion.getClass(), "getSafe-WpOZcYg", false, int.class);
        MethodHandle newRoute =
                MethodHandles.publicLookup()
                        .findConstructor(Route.class, MethodType.methodType(void.class, String.class, int.class, kotlin.jvm.internal.DefaultConstructorMarker.class));
        Route route = (Route) newRoute.invoke((String) get.invoke(com.ditchoom.http.Method.Companion), (int) safe.invoke(com.ditchoom.sansio.call.ReplaySafety.Companion), (kotlin.jvm.internal.DefaultConstructorMarker) null);
        Exchange exchange = http.begin(route);
        exchange.path("/");
        StringBuilder body = new StringBuilder();
        FlowCollector<ReadBuffer> each =
                (piece, continuation) -> {
                    body.append(new String(piece.readByteArray(piece.remaining()), java.nio.charset.StandardCharsets.UTF_8));
                    return Unit.INSTANCE;
                };
        // Exchange.readEach answers an Outcome, a value class: the member's name is mangled to readEach-ogkYw7w.
        MethodHandle readEach = Reflect.handle(Exchange.class, "readEach-ogkYw7w", false, Object.class, FlowCollector.class, kotlin.coroutines.Continuation.class);
        Object answer =
                Suspend.await(
                        Suspend.future(
                                c -> {
                                    try {
                                        return (Object) readEach.invoke(exchange, each, c);
                                    } catch (Throwable t) {
                                        throw new IllegalStateException(t);
                                    }
                                }));
        Object payload = Reflect.payload(answer);
        Slice.check(!(payload instanceof Failure) && body.toString().equals("hi from the probe"), "http GET: body=" + body + " answer=" + payload);
        Suspend.await(Suspend.future(c -> http.shutdown(new com.ditchoom.transport.Shutdown.Graceful(), (kotlin.coroutines.Continuation) c)));
    }
}
