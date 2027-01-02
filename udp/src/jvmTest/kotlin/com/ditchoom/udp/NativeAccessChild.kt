@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close

/** A process with the flags [NativeAccessTests] starts it with: prints what opening a link answers, twice. */
internal object NativeAccessChild {
    const val ANSWER = "ANSWER "

    @JvmStatic
    fun main(args: Array<String>) {
        val engine = NativeFirstDatagramEngine()
        repeat(2) {
            val answer =
                runCatching {
                    when (val opened = engine.open(specOf(loopback4()))) {
                        is Opened.Refused ->
                            (opened.refusal as? DatagramRefusal.NativeAccessClosed)?.let { "NativeAccessClosed ${it.flag}" }
                                ?: opened.refusal.toString()
                        is Opened.Link -> "opened".also { opened.link.close() }
                    }
                }.fold({ it }, { "threw $it" })
            println(ANSWER + answer)
        }
        Runtime.getRuntime().halt(0)
    }
}
