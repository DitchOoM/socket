package com.ditchoom.transport

import com.ditchoom.address.Host
import android.annotation.SuppressLint
import android.net.DnsResolver
import android.net.InetAddresses
import android.os.Build
import android.os.CancellationSignal
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.InetAddress
import kotlin.coroutines.resume

internal actual fun platformHostResolver(): HostResolver = AndroidResolverStrategy.chosen.resolver

/** How this device resolves, chosen once: the system's asynchronous resolver where it has one. */
internal sealed interface AndroidResolverStrategy {
    val resolver: HostResolver

    /** API 29 and later: [DnsResolver] queries on the default network and calls back; no thread waits. */
    data object SystemAsync : AndroidResolverStrategy {
        override val resolver: HostResolver = SystemDnsResolver
    }

    /** API 28, which has only the blocking `InetAddress` lookup, run detached. */
    data object Detached : AndroidResolverStrategy {
        override val resolver: HostResolver = JvmHostResolver
    }

    companion object {
        val chosen: AndroidResolverStrategy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) SystemAsync else Detached
    }
}

@SuppressLint("NewApi")
private object SystemDnsResolver : HostResolver {
    override suspend fun resolve(name: Host.Name): Resolution = query(name)

    private const val RCODE_NOERROR = 0
    private const val RCODE_SERVFAIL = 2
    private const val RCODE_NXDOMAIN = 3

    private suspend fun query(name: Host.Name): Resolution =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            DnsResolver.getInstance().query(
                null,
                name.ascii,
                DnsResolver.FLAG_EMPTY,
                Runnable::run,
                signal,
                object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(
                        answer: List<InetAddress>,
                        rcode: Int,
                    ) {
                        val records = ipAddressesOf(answer.map { it.hostAddress.orEmpty() })
                        // An NXDOMAIN arrives here, as an answer with no records and rcode 3, not as onError: the name does not
                        // exist, which is not "exists and has no address" (NOERROR with no records, NoAddress).
                        continuation.resume(
                            when {
                                records.isNotEmpty() || rcode == RCODE_NOERROR -> resolvedInOrder(records, name)
                                rcode == RCODE_NXDOMAIN -> Resolution.Failed(name, ResolveFailure.NotFound)
                                rcode == RCODE_SERVFAIL -> Resolution.Failed(name, ResolveFailure.TimedOut)
                                else -> Resolution.Failed(name, ResolveFailure.Os(rcode))
                            },
                        )
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        continuation.resume(Resolution.Failed(name, failureOf(error)))
                    }
                },
            )
        }

    /** A system failure names its errno; a response the resolver could not parse is how an NXDOMAIN arrives. */
    private fun failureOf(error: DnsResolver.DnsException): ResolveFailure {
        val errno = (error.cause as? ErrnoException)?.errno
        return when {
            error.code == DnsResolver.ERROR_PARSE -> ResolveFailure.NotFound
            errno == OsConstants.ETIMEDOUT -> ResolveFailure.TimedOut
            errno == OsConstants.ENETUNREACH || errno == OsConstants.ENONET || errno == OsConstants.EHOSTUNREACH -> ResolveFailure.NoNetwork
            errno != null -> ResolveFailure.Os(errno)
            else -> ResolveFailure.Os(error.code)
        }
    }
}
