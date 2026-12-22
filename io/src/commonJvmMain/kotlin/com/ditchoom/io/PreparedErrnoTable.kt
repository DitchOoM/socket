package com.ditchoom.io

import java.util.concurrent.atomic.AtomicReference

/**
 * A process's [JdkErrnoTable] that is built before the failure that reads it. Building may load a native library (a temporary file,
 * a mapping), and the failure a table is read for may be a full descriptor table, where nothing can be opened: so [current] never
 * builds, and [prepare] is called where a socket is about to be opened, while there still are descriptors.
 *
 * [build] answers the table, [JdkErrnoTable.Unavailable] included when the host will never give one (its library is absent or is
 * not the binding's): that answer is kept. A build begins only while [room] says the process has descriptors for it; without
 * them the table stays unbuilt for the next [prepare]. A build that throws is a failure that may pass (a file that could not be
 * written): the table reads [JdkErrnoTable.Unavailable] with its reason, and the next [prepare] builds again.
 */
@InternalIoApi
class PreparedErrnoTable(
    private val room: () -> Boolean = { descriptorsAreFree(LOAD_DESCRIPTORS) },
    private val build: () -> JdkErrnoTable,
) {
    private sealed interface State {
        data object Unbuilt : State

        /** One thread builds; another [prepare] meanwhile returns without the table, and its failure is read by the English words. */
        data object Building : State

        class Kept(
            val table: JdkErrnoTable,
        ) : State

        class BuildFailed(
            val table: JdkErrnoTable.Unavailable,
        ) : State
    }

    private val state = AtomicReference<State>(State.Unbuilt)

    /** The table as it is now. Opens nothing, loads nothing and throws nothing: safe where a failure is being mapped. */
    val current: JdkErrnoTable
        get() =
            when (val now: State = state.get()) {
                State.Unbuilt, State.Building -> NOT_PREPARED
                is State.Kept -> now.table
                is State.BuildFailed -> now.table
            }

    /** Whether the table is built and kept: no later [prepare] builds again. */
    val kept: Boolean get() = state.get() is State.Kept

    /**
     * Builds the table unless it is kept or being built. Off a caller's thread ([on]): a build opens files and may load a
     * library. Throws nothing. After the first kept answer it is one read of a reference.
     */
    fun prepare(on: OffCaller) {
        while (true) {
            val seen: State = state.get()
            when (seen) {
                is State.Kept, State.Building -> return
                State.Unbuilt, is State.BuildFailed -> {
                    // A build begins only with room for what it opens; without it the table stays as it is for the next prepare.
                    if (!room()) return
                    if (state.compareAndSet(seen, State.Building)) break
                }
            }
        }
        // Whatever leaves the build, the table is not left as being built.
        var next: State = State.BuildFailed(JdkErrnoTable.Unavailable("the build of the errno table did not finish"))
        try {
            next = State.Kept(build())
        } catch (failed: Exception) {
            next = State.BuildFailed(JdkErrnoTable.Unavailable("the errno table could not be built: $failed"))
        } catch (failed: LinkageError) {
            next = State.BuildFailed(JdkErrnoTable.Unavailable("the errno table's natives did not link: $failed"))
        } catch (failed: InternalError) {
            // What the JDK throws for a file of its own it could not open.
            next = State.BuildFailed(JdkErrnoTable.Unavailable("the JDK could not build the errno table: $failed"))
        } finally {
            state.set(next)
        }
    }

    private companion object {
        val NOT_PREPARED = JdkErrnoTable.Unavailable("the errno table was not built before this failure")
    }
}
