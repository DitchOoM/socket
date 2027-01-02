package probe;

import com.ditchoom.address.Dial;
import com.ditchoom.outcome.End;
import com.ditchoom.outcome.Failure;
import com.ditchoom.outcome.FailureKind;
import com.ditchoom.outcome.FailureKindKt;
import com.ditchoom.outcome.Retry;
import com.ditchoom.tcp.ClientTls;
import com.ditchoom.tcp.TlsConfig;
import com.ditchoom.transport.NoCommonProtocol;
import com.ditchoom.transport.ScopeEnded;
import com.ditchoom.transport.NotOpened;
import com.ditchoom.transport.Untrusted;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/**
 * The thin Java slice: TCP connect with and without TLS, send, receive to the end, handle each failure, cancel, close; then one HTTP
 * request. A plain Java 17 program over the published API, with only {@link Suspend}, {@link Reflect} and {@link Net} written by hand.
 */
public final class Slice {
    static int checks = 0;

    static void check(boolean ok, String what) {
        checks++;
        System.out.println((ok ? "ok    " : "FAIL  ") + what);
        if (!ok) failed.set(true);
    }

    static final java.util.concurrent.atomic.AtomicBoolean failed = new java.util.concurrent.atomic.AtomicBoolean();

    public static void main(String[] args) throws Throwable {
        System.out.println("java " + Runtime.version() + " module=" + Slice.class.getModule());
        String keystore = args.length > 0 ? args[0] : System.getProperty("probe.keystore");
        try (Net net = new Net();
                ServerSocket plain = new ServerSocket(0, 1024);
                SSLServerSocket secure = tlsServer(keystore)) {
            serve(plain, "plain");
            serve(secure, "tls");
            plaintextRoundTrip(net, plain.getLocalPort());
            tlsRoundTrips(net, secure.getLocalPort());
            failures(net, plain.getLocalPort());
            cancelAndClose(net, plain.getLocalPort());
            Http.oneRequest(net, plain.getLocalPort());
            virtualThreads(net, plain.getLocalPort());
            Quic.connectToNobody(net);
            Quic.closeCodes();
        }
        System.out.println(checks + " checks, " + (failed.get() ? "FAILED" : "all ok"));
        System.exit(failed.get() ? 1 : 0);
    }

    // 1. plaintext: connect, send, receive to the end (the server echoes, then closes after "bye")
    static void plaintextRoundTrip(Net net, int port) throws Exception {
        try (Net.Connection c = net.connectBlocking(Dial.Companion.invoke("127.0.0.1", port), ClientTls.Plaintext.INSTANCE)) {
            StringBuilder got = new StringBuilder();
            c.sendBlocking("hello\nbye\n");
            End end = c.receiveToEndBlocking(got::append);
            check(got.toString().equals("hello\nbye\n"), "plaintext echo: " + got.toString().replace("\n", "\\n"));
            check(end instanceof End.ByPeer, "ended by the peer: " + end);
        }
        // the future form
        Net.Connection c = net.connect("127.0.0.1", port, false).get(10, TimeUnit.SECONDS);
        StringBuilder got = new StringBuilder();
        CompletableFuture<End> ended = c.send("again\nbye\n").thenCompose(v -> c.receiveToEnd(got::append));
        End end = ended.get(10, TimeUnit.SECONDS);
        check(got.toString().equals("again\nbye\n"), "future form echo: " + got.toString().replace("\n", "\\n") + " end=" + end);
        c.close();
    }

    // 2. TLS: insecure config trusts the self-signed server; the default config must say Untrusted
    static void tlsRoundTrips(Net net, int port) throws Exception {
        try (Net.Connection c = net.connectBlocking(Dial.Companion.invoke("localhost", port), TlsConfig.Companion.getInsecure())) {
            StringBuilder got = new StringBuilder();
            c.sendBlocking("secret\nbye\n");
            End end = c.receiveToEndBlocking(got::append);
            check(got.toString().equals("secret\nbye\n"), "tls echo (insecure config): " + got.toString().replace("\n", "\\n") + " end=" + end);
            check(c.raw().getTls() instanceof com.ditchoom.transport.tls.Tls.Negotiated, "tls is Negotiated: " + c.raw().getTls());
        }
        try {
            net.connectBlocking(Dial.Companion.invoke("localhost", port), TlsConfig.Companion.getDefault()).close();
            check(false, "default trust must reject a self-signed server");
        } catch (Net.NetFailure failure) {
            check(failure.failure instanceof Untrusted, "default trust says Untrusted: " + failure.failure);
        }
    }

    // 3. each failure of the connect, told apart the way a Java 17 caller can: instanceof on the sealed Failure
    static void failures(Net net, int port) throws Exception {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }
        try {
            net.connectBlocking(Dial.Companion.invoke("127.0.0.1", closedPort), ClientTls.Plaintext.INSTANCE);
            check(false, "refused");
        } catch (Net.NetFailure failure) {
            check(failure.failure instanceof NotOpened, "refused is NotOpened: " + describe(failure.failure));
            if (failure.failure instanceof NotOpened u) {
                // the kind, read from Java as from Kotlin, and what follows from it
                FailureKind kind = u.getKind();
                check(kind instanceof FailureKind.NoConnection && FailureKindKt.getRetry(kind) == Retry.Soon.INSTANCE, "kind: " + kind + " / " + FailureKindKt.getRetry(kind));
            }
        }
        try {
            net.connectBlocking(Dial.Companion.invoke("no-such-host.invalid", 80), ClientTls.Plaintext.INSTANCE);
            check(false, "no such name");
        } catch (Net.NetFailure failure) {
            check(failure.failure instanceof NotOpened, "unknown name is NotOpened: " + describe(failure.failure));
        }
        try {
            Dial.Companion.invoke("127.0.0.1", 0);
            check(false, "port 0 is refused at once");
        } catch (com.ditchoom.address.InvalidDial invalid) {
            check(true, "port 0 throws InvalidDial: " + invalid);
        }
        Net ended = new Net();
        ended.close();
        try {
            ended.connectBlocking(Dial.Companion.invoke("127.0.0.1", port), ClientTls.Plaintext.INSTANCE);
            check(false, "ended owner");
        } catch (Net.NetFailure failure) {
            check(failure.failure instanceof ScopeEnded, "ended owner says ScopeEnded: " + describe(failure.failure));
        }
        check(NoCommonProtocol.class != null, "NoCommonProtocol is nameable");
    }

    // 5. the blocking form on virtual threads (JDK 21+; the program is Java 17, so the factory is found by name)
    static void virtualThreads(Net net, int port) throws Exception {
        if (Runtime.version().feature() < 21) {
            System.out.println("skip  virtual threads (JDK " + Runtime.version().feature() + ")");
            return;
        }
        Object builder = Thread.class.getMethod("ofVirtual").invoke(null);
        java.lang.reflect.Method start = Class.forName("java.lang.Thread$Builder").getMethod("start", Runnable.class);
        int n = 200;
        // the test's own echo server has the kernel's accept queue (macOS: 128), so no more than 4 dial at once
        java.util.concurrent.Semaphore dialing = new java.util.concurrent.Semaphore(4);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(n);
        java.util.concurrent.atomic.AtomicInteger good = new java.util.concurrent.atomic.AtomicInteger();
        for (int i = 0; i < n; i++) {
            int id = i;
            Runnable job =
                    () -> {
                        try {
                            dialing.acquire();
                            Net.Connection c;
                            try {
                                c = net.connectBlocking(Dial.Companion.invoke("127.0.0.1", port), ClientTls.Plaintext.INSTANCE);
                            } finally {
                                dialing.release();
                            }
                            try (c) {
                            StringBuilder got = new StringBuilder();
                            c.sendBlocking("v" + id + "\nbye\n");
                            c.receiveToEndBlocking(got::append);
                            if (got.toString().equals("v" + id + "\nbye\n")) good.incrementAndGet();
                            }
                        } catch (Throwable t) {
                            t.printStackTrace();
                        } finally {
                            done.countDown();
                        }
                    };
            start.invoke(builder, job);
        }
        check(done.await(60, TimeUnit.SECONDS) && good.get() == n, "blocking form on " + n + " virtual threads: " + good.get() + " good");
    }

    // 4. cancel a receive that is waiting; abort; close
    static void cancelAndClose(Net net, int port) throws Exception {
        try (Net.Connection c = net.connectBlocking(Dial.Companion.invoke("127.0.0.1", port), ClientTls.Plaintext.INSTANCE)) {
            kotlinx.coroutines.Job job = kotlinx.coroutines.JobKt.Job(null);
            CompletableFuture<End> waiting = c.receiveToEnd(piece -> {}, job);
            Thread.sleep(200);
            check(!waiting.isDone(), "a receive with nothing to read waits");
            Suspend.cancelAndJoin(job);
            // the job is over once join returns; the future is completed by that job's last step, a moment later on another thread
            try {
                waiting.get(5, TimeUnit.SECONDS);
                check(false, "a cancelled receive must not answer");
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException cancelled) {
                check(true, "the receive ends with a cancellation: " + cancelled.getClass().getSimpleName());
            }
            // the connection is still usable after the cancel? read again
            StringBuilder got = new StringBuilder();
            c.sendBlocking("after cancel\nbye\n");
            End end = c.receiveToEndBlocking(got::append);
            check(got.toString().equals("after cancel\nbye\n"), "reads again after a cancelled read: " + got.toString().replace("\n", "\\n") + " end=" + end);
        }
        Net.Connection c = net.connectBlocking(Dial.Companion.invoke("127.0.0.1", port), ClientTls.Plaintext.INSTANCE);
        c.abort();
        c.abort();
        check(true, "abort twice is harmless");
        c.close();
        check(true, "close after abort returns");
    }

    static String describe(Failure f) {
        return f.getClass().getSimpleName() + " " + f;
    }

    // ---- echo servers: line echo, closing the connection after a line that says "bye"
    static void serve(ServerSocket server, String name) {
        Thread t =
                new Thread(
                        () -> {
                            while (!server.isClosed()) {
                                try {
                                    Socket s = server.accept();
                                    { Thread h = new Thread(() -> echo(s)); h.setDaemon(true); h.start(); }
                                } catch (IOException e) {
                                    return;
                                }
                            }
                        },
                        name + "-accept");
        t.setDaemon(true);
        t.start();
    }

    static void echo(Socket s) {
        try (s) {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            StringBuilder line = new StringBuilder();
            int b;
            while ((b = in.read()) >= 0) {
                line.append((char) b);
                if (b == '\n') {
                    String text = line.toString();
                    line.setLength(0);
                    if (text.startsWith("GET ")) {
                        // an HTTP request head: read to the blank line, answer once, close
                        while (!(text = readLine(in)).equals("\r\n") && !text.isEmpty()) {}
                        byte[] body = "hi from the probe".getBytes();
                        out.write(("HTTP/1.1 200 OK\r\ncontent-length: " + body.length + "\r\nconnection: close\r\n\r\n").getBytes());
                        out.write(body);
                        out.flush();
                        return;
                    }
                    out.write(text.getBytes());
                    out.flush();
                    if (text.startsWith("bye")) return;
                }
            }
        } catch (IOException ignored) {
        }
    }

    static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) >= 0) {
            sb.append((char) b);
            if (b == '\n') break;
        }
        return sb.toString();
    }

    static SSLServerSocket tlsServer(String keystore) throws Exception {
        if (keystore == null) throw new IllegalStateException("-Dprobe.keystore=<pkcs12 file> (password 'probe') or an argument");
        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        try (var in = java.nio.file.Files.newInputStream(java.nio.file.Path.of(keystore))) {
            ks.load(in, "probess".toCharArray());
        }
        javax.net.ssl.KeyManagerFactory kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "probess".toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(0);
    }
}
