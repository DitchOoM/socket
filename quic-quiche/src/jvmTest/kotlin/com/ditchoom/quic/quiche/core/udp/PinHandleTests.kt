package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.nativeRefusalOf
import com.ditchoom.transport.NetworkBinding
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A JVM [PinHandle] is a network handle, which a link is bound to as [NetworkBinding.Handle]. */
class PinHandleTests {
    @Test
    fun aNetworkHandleBindsALinkToThatHandle() {
        val binds = assertIs<PinBinding.Binds>(PinHandle.NetworkHandle(HANDLE).binding())
        assertEquals(NetworkBinding.Handle(HANDLE), binds.binding)
    }

    /** `qnet.h`'s two pin codes are read as the refusals they name, not as an unmapped error. */
    @Test
    fun theLibrarysPinCodesAreTypedRefusals() {
        val header = File("../udp-natives/src/qnet/qnet.h").readText()

        fun code(name: String): Int =
            Regex("#define QN_$name (\\d+)")
                .find(header)
                ?.groupValues
                ?.get(1)
                ?.toInt()
                ?: throw AssertionError("qnet.h has no QN_$name")
        assertEquals(SocketRefusal.EUnpinnable, SocketRefusal.of(code("EUNPINNABLE")))
        assertEquals(SocketRefusal.EPinRefused, SocketRefusal.of(code("EPINREFUSED")))
        assertEquals(SocketRefusal.CAUSE_SHIFT, code("CAUSE_SHIFT"))
        val refused = nativeRefusalOf(code("EPINREFUSED") or (code("EPERM") shl code("CAUSE_SHIFT")))
        assertEquals(SocketRefusal.EPinRefused, refused.refusal)
        assertEquals(SocketRefusal.EPerm, refused.reason, "a refused pin lost the platform's reason")
        assertEquals(SocketRefusal.EAgain, nativeRefusalOf(code("EAGAIN")).reason)
    }

    private companion object {
        const val HANDLE = 0x1_0000_0064L
    }
}
