@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.testkit.fixtures

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.file.FileSystem
import com.ditchoom.file.System
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.readWhole
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.runBlocking

/**
 * The identity in a test's certificate files, for a test's fields and overrides, which cannot suspend: it blocks the calling thread. A file
 * that is not there fails the test with its path.
 */
fun pemIdentity(
    chainPath: FilePath,
    privateKeyPath: FilePath,
): TlsIdentity = runBlocking { TlsIdentity.pem(testFile(chainPath), testFile(privateKeyPath)) }

private suspend fun testFile(path: FilePath): ReadBuffer =
    FileSystem.System
        .withBufferFactory(BufferFactory.Default)
        .readWhole(path, atMost = 1.MiB)
        .fold({ it }, { throw AssertionError(it.toString()) })
