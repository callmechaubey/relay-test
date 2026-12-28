// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.helper.io

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel

/**
 * A blocking byte channel over a raw socket file descriptor.
 *
 * `Os.read`/`Os.write` accept direct ByteBuffers without copying them onto the Java
 * heap, unlike `LocalSocket`'s streams, which keeps the per-frame video path free of
 * copies and garbage.
 */
class FdChannel(private val fd: FileDescriptor) : ReadableByteChannel, WritableByteChannel {
    @Volatile private var open = true

    override fun read(dst: ByteBuffer): Int {
        if (!dst.hasRemaining()) return 0
        while (true) {
            try {
                val n = Os.read(fd, dst)
                return if (n == 0) -1 else n
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                throw IOException("read failed", e)
            }
        }
    }

    override fun write(src: ByteBuffer): Int {
        while (true) {
            try {
                return Os.write(fd, src)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                throw IOException("write failed", e)
            }
        }
    }

    override fun isOpen() = open

    /** The owning socket closes the descriptor; this only marks the channel closed. */
    override fun close() {
        open = false
    }
}
