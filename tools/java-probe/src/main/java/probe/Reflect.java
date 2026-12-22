package probe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * What Java cannot write. Kotlin names the methods of a value class and of anything taking one with a '-' (a mangled name:
 * {@code unbox-impl}, {@code readString-impl}), which the Java language does not allow in source. The JVM does, so each call here
 * goes through a MethodHandle looked up by that name. None of this is a design: it shows what is unreachable.
 */
final class Reflect {
    private Reflect() {}

    private static final MethodHandles.Lookup LOOKUP = MethodHandles.publicLookup();

    static MethodHandle handle(Class<?> owner, String name, boolean isStatic, Class<?> returns, Class<?>... args) {
        try {
            MethodType type = MethodType.methodType(returns, args);
            return isStatic ? LOOKUP.findStatic(owner, name, type) : LOOKUP.findVirtual(owner, name, type);
        } catch (ReflectiveOperationException missing) {
            throw new IllegalStateException(owner.getName() + "." + name, missing);
        }
    }

    private static final MethodHandle OUTCOME_UNBOX = handle(com.ditchoom.outcome.Outcome.class, "unbox-impl", false, Object.class);

    /** An {@code Outcome<R>} is a value class: what a suspend function hands over is the boxed class on one path and the raw payload on another. */
    static Object payload(Object answer) {
        try {
            return answer instanceof com.ditchoom.outcome.Outcome o ? (Object) OUTCOME_UNBOX.invoke(o) : answer;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private static final MethodHandle LENT_UNBOX = handle(com.ditchoom.io.Lent.class, "unbox-impl", false, long.class);
    private static final MethodHandle LENT_REMAINING = handle(com.ditchoom.io.Lent.class, "getRemaining-impl", true, int.class, long.class);
    private static final MethodHandle LENT_READ_STRING = handle(com.ditchoom.io.Lent.class, "readString-impl", true, String.class, long.class, int.class);

    /** The bytes a {@code Lent} holds, read as text: no method of {@code Lent} has a Java-writable name. */
    static String readAllText(com.ditchoom.io.Lent lent) {
        try {
            long lease = (long) LENT_UNBOX.invoke(lent);
            int remaining = (int) LENT_REMAINING.invoke(lease);
            return (String) LENT_READ_STRING.invoke(lease, remaining);
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }
}
