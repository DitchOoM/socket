@file:OptIn(InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.use
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ByteLink
import com.ditchoom.io.Extent
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.ByteLinkContract
import com.ditchoom.io.testkit.ByteLinkRig
import com.ditchoom.io.testkit.FakeFileSystem

/**
 * A read-and-write link over a file: what the peer "sent" is the file's content from the start, and what the link wrote is
 * what lies after it. A file link is held to the rules every [ByteLink] keeps.
 */
class FileLinkContractTests : ByteLinkContract() {
    override suspend fun rig(inbound: List<String>): ByteLinkRig {
        val fake = FakeFileSystem()
        val path = FilePath.of("/log").fold({ it }, { error("$it") })
        val content = inbound.joinToString("")
        val file = fake.openWrite(path).fold({ it }, { error("$it") })
        file.write(FilePosition.Start, content.toReadBuffer()).fold({ }, { error("$it") })
        val written = FilePosition.endOf(content.encodeToByteArray().size.bytes)
        return object : ByteLinkRig {
            override val link: ByteLink =
                file.link(
                    from = FilePosition.Start,
                    extent = Extent.Bytes(written - FilePosition.Start),
                    writeAt = written,
                )

            override suspend fun peerReceived(): String {
                val size = file.size().fold({ it }, { error("$it") })
                val rest = FilePosition.endOf(size) - written
                if (rest.inWholeBytes == 0L) return ""
                return BufferFactory.Default.allocate(rest.toIntOrThrow().bytes).use { into ->
                    file.read(written, into).fold({ }, { error("$it") })
                    into.resetForRead()
                    into.readText(into.remaining())
                }
            }
        }
    }
}
