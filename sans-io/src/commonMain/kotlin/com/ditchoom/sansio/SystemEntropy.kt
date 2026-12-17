package com.ditchoom.sansio

/**
 * Marks what the library's own modules share and an application must not call: the platform's entropy source
 * ([SystemEntropy]). It is public only so the transports (QUIC, the HTTP machines) can reach one source instead of each carrying a
 * copy; it is not part of the stable API, and the compiler asks for the opt-in so a use shows in review.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@kotlin.annotation.Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
public annotation class InternalSansIoApi

/**
 * The platform's cryptographically secure random source, and the only one the library draws connection ids, stateless-reset
 * tokens, address-token keys, nonces, masking keys and handshake keys from: `SecureRandom` (the JDK's DRBG, or Conscrypt on
 * Android) on the JVM and Android, `/dev/urandom` on Linux, `arc4random_buf` on Apple, `crypto.getRandomValues` on JS and Wasm.
 *
 * A stateless-reset token is a credential: whoever can produce it can end the connection (RFC 9000 section 10.3), and connection
 * ids must not let one connection be linked to another (section 5.1). So the class is final, its constructor is private and takes
 * nothing, and no function that draws takes a source: there is no seed, and no other generator, for a caller to pass. A replay
 * puts recorded values in place of a machine's [RandomSource] only; it has no way to reach this class.
 *
 * Any thread may draw, with no lock of ours: `SecureRandom` synchronises itself, and every native draw is its own system call. A
 * source that cannot produce bytes throws [EntropyUnavailableException]; nothing falls back to a weaker one.
 */
@InternalSansIoApi
public expect class SystemEntropy private constructor() {
    /** 32 fresh random bits. */
    public fun nextInt(): Int

    /** 64 fresh random bits. */
    public fun nextLong(): Long

    public companion object {
        /** The source the client connections of the process share. */
        public val shared: SystemEntropy

        /**
         * A source no other owner draws from, where the platform's source takes a lock: a server's loop draws every id it issues
         * from one of these, so its receive phase never waits for a client thread inside [shared].
         */
        public fun unshared(): SystemEntropy
    }
}

/** Why the operating system's random source could not be read. */
@InternalSansIoApi
public sealed interface EntropyFailure {
    /** The source could not be opened. */
    public object Unopenable : EntropyFailure

    /** A read failed. */
    public object ReadFailed : EntropyFailure

    /** A read returned end of file or fewer bytes than asked for with no error. */
    public object ReadTruncated : EntropyFailure
}

/** The operating system's random source failed with [failure], reporting [errno] (0 when none was set). */
@InternalSansIoApi
public class EntropyUnavailableException(
    public val failure: EntropyFailure,
    public val errno: Int,
) : IllegalStateException()
