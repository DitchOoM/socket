package com.ditchoom.udp.natives

/**
 * A runtime's binding, loaded once on first use. Whatever stops the load is a [QnetLoadRefusal], since a caller that can do without the
 * library goes on without it. A [QnetLoadRefusal.Lasting] one is kept: a binding class whose initialiser failed never says why again. Any
 * other leaves `lazy` unset and the next caller loads again, [PASSING_TRIES] times: what stopped that many loads in a row is kept too.
 */
internal class QnetCallsOnce<T : Any>(
    private val load: () -> T,
) {
    private sealed interface Loaded<out T> {
        class Ready<T>(
            val calls: T,
        ) : Loaded<T>

        class Refused(
            val why: QnetLoadRefusal.Lasting,
        ) : Loaded<Nothing>
    }

    /** Loads that a passing refusal stopped. Touched only by the one load that `lazy` runs at a time. */
    private var stopped = 0

    private val loaded: Loaded<T> by lazy {
        try {
            Loaded.Ready(load())
        } catch (refusal: QnetLoadRefusal.Lasting) {
            Loaded.Refused(refusal)
        } catch (denied: SecurityException) {
            Loaded.Refused(QnetLoadRefusal.LoadStopped(denied))
        } catch (passing: QnetLoadRefusal.MayPass) {
            refusedAfterTries(passing)
        } catch (passing: Exception) {
            refusedAfterTries(QnetLoadRefusal.MayPass(passing))
        } catch (unlinked: LinkageError) {
            Loaded.Refused(QnetLoadRefusal.LoadStopped(unlinked))
        }
    }

    /** Throws [passing], so that the next caller loads; the last try's is kept. */
    private fun refusedAfterTries(passing: QnetLoadRefusal.MayPass): Loaded.Refused {
        if (++stopped < PASSING_TRIES) throw passing
        return Loaded.Refused(QnetLoadRefusal.LoadStopped(passing))
    }

    /** @throws QnetLoadRefusal when the library cannot be made ready. */
    fun ready(): T =
        when (val now = loaded) {
            is Loaded.Ready -> now.calls
            is Loaded.Refused -> throw now.why
        }

    private companion object {
        const val PASSING_TRIES = 8
    }
}
