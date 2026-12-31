package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.JsBuffer
import com.ditchoom.buffer.ReadBuffer
import org.khronos.webgl.Int8Array

/**
 * Node's zlib, read as socket's own Node modules are: `process.getBuiltinModule` (Node 20.16, 22.3 and newer) answers in an ES module as in
 * a CommonJS one, where `require` is a ReferenceError; `require` answers on an older Node in a CommonJS build. (socket's `nodeModule` is
 * an internal marker of socket, which this module does not use.)
 */
private fun zlib(): dynamic = loadZlib()

private val loadZlib: dynamic =
    js(
        "(function () {" +
            " var p = typeof process !== 'undefined' ? process : undefined;" +
            " if (p && typeof p.getBuiltinModule === 'function') { var m = p.getBuiltinModule('zlib'); if (m) return m; }" +
            " var load = typeof require === 'function' ? require : undefined;" +
            " if (load) return load('zlib');" +
            " throw new Error('Node module zlib cannot be loaded here: an ES module needs Node 20.16, 22.3 or newer');" +
            " })",
    )

context(memory: BufferFactory)
internal actual fun newInflater(): WsInflater = NodeInflater()

/**
 * Raw inflate on Node's zlib handle, kept open across messages for context takeover. buffer-compression 6.31.5's
 * persistent loop calls `writeSync` again after a corrupt block made Node close the handle, and Node's native assertion
 * then aborts the process; this loop stops at the first error and answers [WsInflater.CORRUPT].
 */
private class NodeInflater : WsInflater {
    private var stream: dynamic = open()

    private fun open(): dynamic {
        val s = zlib().createInflateRaw()
        // Node reports the error again as an 'error' event on the next tick; unheard, that event kills the process.
        s.on("error", { _: dynamic -> })
        return s
    }

    override fun inflate(
        input: ReadBuffer,
        out: Growable,
    ): Int {
        val n = input.remaining()
        if (n == 0) return WsInflater.INFLATED
        val chunk = bytesOf(input, n)
        val s = stream
        val chunkSize: Int = s._chunkSize as Int
        val state = s._writeState
        var inOff = 0
        var availIn = n
        while (true) {
            val handle = s._handle ?: return WsInflater.CORRUPT
            val outBuf = js("Buffer").allocUnsafe(chunkSize)
            handle.writeSync(Z_SYNC_FLUSH, chunk, inOff, availIn, outBuf, 0, chunkSize)
            // A corrupt block: Node's error hook destroyed the stream and closed the handle during writeSync.
            if (s._handle == null || s.destroyed == true) return WsInflater.CORRUPT
            val availOutAfter: Int = state[0] as Int
            val availInAfter: Int = state[1] as Int
            val have = chunkSize - availOutAfter
            if (have > 0) {
                if (!out.ensure(have)) return WsInflater.TOO_BIG
                val produced = Int8Array(outBuf.buffer as org.khronos.webgl.ArrayBuffer, outBuf.byteOffset as Int, have)
                out.writeView().write(JsBuffer(produced))
                out.wrote()
            }
            inOff += availIn - availInAfter
            availIn = availInAfter
            if (availOutAfter != 0) break
        }
        input.position(input.limit())
        return WsInflater.INFLATED
    }

    override fun reset() {
        if (stream._handle == null) {
            stream = open()
        } else {
            stream.reset()
        }
    }

    override fun close() {
        stream.destroy()
    }

    private companion object {
        val Z_SYNC_FLUSH: Int = zlib().constants.Z_SYNC_FLUSH as Int
    }
}
