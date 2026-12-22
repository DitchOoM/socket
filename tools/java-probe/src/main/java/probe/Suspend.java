package probe;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.intrinsics.IntrinsicsKt;
import kotlinx.coroutines.Dispatchers;
import kotlinx.coroutines.Job;
import kotlinx.coroutines.JobKt;

/**
 * Hand-written bridge from a Kotlin suspend function to a CompletableFuture: the one piece of Kotlin machinery a Java caller
 * must write to call any suspend function at all. A suspend function is {@code Object f(args..., Continuation)}; it returns
 * COROUTINE_SUSPENDED and later resumes the continuation, or returns the answer at once.
 */
final class Suspend {
    private Suspend() {}

    /** The call, given the continuation to hand the suspend function. */
    interface Call {
        Object start(Continuation<Object> continuation);
    }

    /** Runs {@code call}; the future completes with the raw answer (never unwrapped here). Cancelling the future cancels the call. */
    static CompletableFuture<Object> future(Call call) {
        return future(call, JobKt.Job(null));
    }

    /** As {@link #future(Call)} on a job the caller holds, so it can {@link #cancelAndJoin} (a bare future.cancel only ASKS the call to stop). */
    static CompletableFuture<Object> future(Call call, Job job) {
        CompletableFuture<Object> future = new CompletableFuture<>();
        // Resumption is dispatched off the caller's thread: the library may resume on its own loop thread, and a dependent stage must not run there.
        CoroutineContext context = job.plus(Dispatchers.getDefault());
        future.whenComplete((value, failure) -> {
            if (future.isCancelled()) job.cancel(null);
        });
        Continuation<Object> continuation =
                new Continuation<>() {
                    @Override
                    public CoroutineContext getContext() {
                        return context;
                    }

                    @Override
                    public void resumeWith(Object result) {
                        // Result<T> is a value class: a failure arrives as a Result.Failure wrapper object, a success as the value itself.
                        if (result instanceof kotlin.Result.Failure failure) {
                            future.completeExceptionally(failure.exception);
                        } else {
                            future.complete(result);
                        }
                    }
                };
        try {
            Object direct = call.start(continuation);
            if (direct != IntrinsicsKt.getCOROUTINE_SUSPENDED()) future.complete(direct);
        } catch (Throwable thrown) {
            future.completeExceptionally(thrown);
        }
        return future;
    }

    /** Cancels the job and waits until the call under it really ended: only then is the connection's read free for the next one. */
    static void cancelAndJoin(Job job) {
        job.cancel(null);
        await(future(c -> job.join((kotlin.coroutines.Continuation) c)));
    }

    static <T> T await(CompletableFuture<T> future) {
        try {
            return future.get();
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException("interrupted");
        } catch (java.util.concurrent.ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new RuntimeException(cause);
        }
    }

    static <A, B> Function<A, B> unused() {
        return null;
    }
}
