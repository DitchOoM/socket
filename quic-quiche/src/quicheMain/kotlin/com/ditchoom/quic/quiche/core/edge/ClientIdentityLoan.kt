package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.secure
import com.ditchoom.io.copyRemainingTo
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicClientIdentity
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * [OnSetupLane.within] may return on cancellation or timeout while the lane still runs. Only the attempt's
 * private copy crosses that boundary. The caller can wipe its buffers as soon as the connect returns.
 */
internal sealed interface ClientIdentityLoan {
    data object Anonymous : ClientIdentityLoan

    /** The caller can withdraw a queued import. Once the lane has claimed it, the lane alone wipes it. */
    @OptIn(ExperimentalAtomicApi::class)
    @Published
    class Presenting(
        private val copy: TlsIdentity,
        private val wipe: () -> Unit,
    ) : ClientIdentityLoan {
        private enum class Owner { Waiting, Caller, Lane }

        private val owner = AtomicReference(Owner.Waiting)

        fun install(
            api: QuicheApi,
            config: QuicheConfig,
            factory: BufferFactory,
        ) {
            if (!owner.compareAndSet(Owner.Waiting, Owner.Lane)) refuse(QuicRefusal.Identity(TlsIdentityFault.Incomplete))
            try {
                useIdentity(api, config, copy, factory).orRefuse()
            } finally {
                wipe()
            }
        }

        fun finish() {
            if (owner.compareAndSet(Owner.Waiting, Owner.Caller)) wipe()
        }
    }

    companion object {
        fun of(
            identity: QuicClientIdentity,
            factory: BufferFactory,
        ): ClientIdentityLoan =
            when (identity) {
                QuicClientIdentity.None -> Anonymous
                is QuicClientIdentity.Presents ->
                    when (val input = identity.identity) {
                        is TlsIdentity.Pem -> {
                            val chain = input.chain.secureCopy(factory)
                            val key = input.privateKey.secureCopy(factory) { chain.freeNativeMemory() }
                            Presenting(TlsIdentity.pem(chain, key)) {
                                try {
                                    key.freeNativeMemory()
                                } finally {
                                    chain.freeNativeMemory()
                                }
                            }
                        }
                        is TlsIdentity.Pkcs12 -> {
                            val password = input.password.copyOf()
                            val store = input.store.secureCopy(factory) { password.fill('\u0000') }
                            Presenting(TlsIdentity.pkcs12(store, password)) {
                                password.fill('\u0000')
                                store.freeNativeMemory()
                            }
                        }
                    }
            }

        private inline fun ReadBuffer.secureCopy(
            factory: BufferFactory,
            onFailure: () -> Unit = {},
        ): PlatformBuffer =
            runCatching {
                val room = maxOf(remaining(), 1).bytes
                val buffer = factory.secure(maxAllocationBytes = room).whileOpening().allocate(room)
                runCatching {
                    copyRemainingTo(buffer)
                    buffer.resetForRead()
                    buffer
                }.onFailure { buffer.freeNativeMemory() }.getOrThrow()
            }.onFailure { onFailure() }.getOrThrow()
    }
}
