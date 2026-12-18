package drv;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;
import lib.Handler;
import lib.Reply;
import lib.Tick;

/** Stands for the loop thread: calls the handler like FrameFeed does (handler.onFrame(value, reply, completion)), counts bytes. */
public class Main {
    static final Continuation<Unit> DONE = new Continuation<Unit>() {
        public CoroutineContext getContext() { return EmptyCoroutineContext.INSTANCE; }
        public void resumeWith(Object r) { throw new IllegalStateException(); }
    };
    static final Reply REPLY = new Reply() {
        public Object send(Tick v, Continuation<? super Unit> c) { v.id++; return Unit.INSTANCE; } // finds room: no suspend
    };

    /** Bytes the calling thread allocated so far: ART's Debug on Android, the HotSpot ThreadMXBean on a JVM. */
    static Method counter;
    static Object counterOn;
    static long allocated() throws Exception {
        if (counter == null) {
            try {
                Class<?> d = Class.forName("android.os.Debug");
                d.getMethod("startAllocCounting").invoke(null);
                counter = d.getMethod("getThreadAllocSize");
                counterOn = null;
            } catch (ClassNotFoundException e) {
                Object mx = java.lang.management.ManagementFactory.getThreadMXBean();
                counter = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", long.class);
                counterOn = mx;
            }
        }
        Object r = counterOn == null ? counter.invoke(null) : counter.invoke(counterOn, Thread.currentThread().getId());
        return ((Number) r).longValue();
    }

    public static List<String> measure(String only, int warm, long settleMs) throws Exception {
        List<String> out = new ArrayList<>();
        String[] shapes = {"class-tail-send", "lambda-tail-send", "helper-tail-send"};
        for (String s : shapes) {
            if (!s.equals(only)) continue;
            Handler h = s.startsWith("class") ? (Handler) Class.forName("user.ClassHandler").getDeclaredConstructor().newInstance()
                : s.startsWith("lambda") ? (Handler) Class.forName("user.Handlers").getMethod("lambda").invoke(null)
                : (Handler) Class.forName("user.HelperHandler").getDeclaredConstructor().newInstance();
            Tick t = new Tick(1, 24);
            for (int i = 0; i < warm; i++) h.onFrame(t, REPLY, DONE);
            if (settleMs > 0) Thread.sleep(settleMs); // let ART's JIT finish its queue
            for (int i = 0; i < warm; i++) h.onFrame(t, REPLY, DONE);
            long best = Long.MAX_VALUE;
            long base = allocated(); long base2 = allocated(); long probe = base2 - base; // cost of one reading (boxing), subtracted below
            int n = 100_000;
            for (int w = 0; w < 7; w++) {
                long b = allocated();
                for (int i = 0; i < n; i++) h.onFrame(t, REPLY, DONE);
                best = Math.min(best, Math.max(0, allocated() - b - probe));
            }
            out.add("ALLOC\t" + s + "\t" + (best / (double) n) + "\tB/call\tsmallest=" + best);
        }
        return out;
    }

    public static void main(String[] a) throws Exception {
        for (String l : measure(a[0], 600_000, 0)) System.out.println(l);
    }
}
