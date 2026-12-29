package probe;

import com.ditchoom.http.api.HttpResult;
import com.ditchoom.http.client.Bodies;
import com.ditchoom.http.client.HttpClient;
import com.ditchoom.http.client.HttpClientKt;
import com.ditchoom.http.client.HttpSettings;
import com.ditchoom.http.client.CallTracking;
import com.ditchoom.http.client.HttpVerbsKt;

/** One HTTP request from Java: GET /, the response's content as text. */
final class Http {
    private Http() {}

    static void oneRequest(Net net, int port) throws Throwable {
        HttpClient http = HttpClientKt.httpClient(net.scope(), HttpSettings.Companion.getDefault());
        Object answer = Suspend.await(Suspend.future(c -> HttpVerbsKt.get(http, "http://127.0.0.1:" + port + "/", Bodies.INSTANCE.getText(), CallTracking.Companion.getDefault(), c)));
        Slice.check(
                answer instanceof HttpResult.Success<?> ok && ok.getValue().equals("hi from the probe"),
                "http GET answered " + answer);
        Suspend.await(Suspend.future(c -> http.shutdown(new com.ditchoom.transport.Shutdown.Graceful(), (kotlin.coroutines.Continuation) c)));
    }
}
