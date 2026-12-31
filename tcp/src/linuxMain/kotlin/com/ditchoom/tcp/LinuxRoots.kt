@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.tcp.linux.X509_STORE
import com.ditchoom.tcp.linux.X509_STORE_free
import com.ditchoom.tcp.linux.X509_STORE_load_locations
import com.ditchoom.tcp.linux.X509_STORE_new
import com.ditchoom.tcp.linux.X509_STORE_set_default_paths
import com.ditchoom.tcp.linux.x509_store_of
import com.ditchoom.tcp.linux.x509_store_root_count
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsSetupStep
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Something of the TLS library's that connections share: freed by its last holder. The maker is one. */
internal abstract class SharedByHolders {
    private val holders = AtomicInt(1)

    /** Once, when the last holder has left. */
    protected abstract fun free()

    /** Counts one more holder in; false once the last has left. */
    fun hold(): Boolean {
        while (true) {
            val now = holders.load()
            if (now == 0) return false
            if (holders.compareAndSet(now, now + 1)) return true
        }
    }

    fun release() {
        if (holders.addAndFetch(-1) == 0) free()
    }
}

/** What a check needs of the system's roots. */
internal sealed interface SystemRoots {
    /** The check looks at no root of the system's. */
    data object NotAsked : SystemRoots

    /** The system's roots, read once for all the contexts that ask them. A context that does holds them. */
    class Read(
        locations: List<CaLocation>,
        /** Taken before the files were read, so a change while reading is seen. */
        val files: CaFilesAsOf,
    ) : SharedByHolders(),
        SystemRoots {
        val store: CPointer<X509_STORE> = X509_STORE_new() ?: throw TransportException(TlsFault.SetupFailed(TlsSetupStep.Context))

        /** Which they are. The TLS library's own paths are unknown here, so a change to them is too: such roots serve one connection. */
        val used: TrustStoreUsed =
            try {
                load(locations)
            } catch (e: Throwable) {
                X509_STORE_free(store)
                throw e
            }

        /** From the first location this distribution has, then the TLS library's default paths. */
        private fun load(locations: List<CaLocation>): TrustStoreUsed {
            for (location in locations) {
                if (X509_STORE_load_locations(store, location.file, location.directory) == 1) {
                    return location.used(x509_store_root_count(store))
                }
            }
            if (X509_STORE_set_default_paths(store) == 1) return TrustStoreUsed.DefaultPaths(x509_store_root_count(store))
            throw TransportException(TlsFault.TrustStoreNotLoaded(locations.map { it.file }))
        }

        override fun free() = X509_STORE_free(store)
    }
}

/** Certificates a chain may lead to, and what makes one of them its end. */
internal class RootStore(
    val pointer: CPointer<X509_STORE>,
    val ends: Ends,
) {
    enum class Ends {
        /** One that signed itself, as the TLS library has it for the system's. */
        AtSelfSigned,

        /** Any: the app named an authority, and who signed that one does not matter. */
        AtAnyOfThem,
    }
}

/** The roots one check's servers are held to, for as long as its context is held: the system's first, then the app's. */
internal class LinuxRoots private constructor(
    private val system: SystemRoots,
    private val own: Own,
) {
    private sealed interface Own {
        data object None : Own

        class Store(
            val pointer: CPointer<X509_STORE>,
        ) : Own
    }

    /** Each is asked on its own, in this order: a certificate of one is no link of a chain that leads to the other. */
    val stores: List<RootStore> =
        buildList {
            when (system) {
                SystemRoots.NotAsked -> Unit
                is SystemRoots.Read -> add(RootStore(system.store, RootStore.Ends.AtSelfSigned))
            }
            when (own) {
                Own.None -> Unit
                is Own.Store -> add(RootStore(own.pointer, RootStore.Ends.AtAnyOfThem))
            }
        }

    /** Reported when a chain is refused. */
    val used: TrustStoreUsed =
        when (system) {
            SystemRoots.NotAsked ->
                when (own) {
                    Own.None -> TrustStoreUsed.NotReported
                    is Own.Store -> TrustStoreUsed.SuppliedAnchors
                }
            is SystemRoots.Read ->
                when (own) {
                    Own.None -> system.used
                    is Own.Store -> TrustStoreUsed.SystemAndSupplied
                }
        }

    /** Whether these are [other]'s system roots, or neither asks them. */
    fun askTheSameSystem(other: SystemRoots): Boolean = system === other

    fun free() {
        when (own) {
            Own.None -> Unit
            is Own.Store -> X509_STORE_free(own.pointer)
        }
        when (system) {
            SystemRoots.NotAsked -> Unit
            is SystemRoots.Read -> system.release()
        }
    }

    companion object {
        fun askTheSystem(check: CertificateCheck): Boolean = check is CertificateCheck.Required && check.roots !is TrustedRoots.Only

        /** What [check] asks for, over [system], whose hold this takes over once it returned. */
        fun of(
            check: CertificateCheck,
            system: SystemRoots,
        ): LinuxRoots {
            if (check !is CertificateCheck.Required) return LinuxRoots(system, Own.None)
            return when (val roots = check.roots) {
                TrustedRoots.System -> LinuxRoots(system, Own.None)
                is TrustedRoots.Only -> LinuxRoots(system, Own.Store(storeOf(roots.certificates)))
                is TrustedRoots.SystemAnd -> LinuxRoots(system, Own.Store(storeOf(roots.certificates)))
            }
        }

        private fun storeOf(certificates: List<String>): CPointer<X509_STORE> =
            memScoped {
                val pem = certificates.joinToString("")
                x509_store_of(pem.cstr.getPointer(this), pem.length, certificates.size)
                    ?: throw TransportException(TlsFault.SetupFailed(TlsSetupStep.Context))
            }
    }
}
