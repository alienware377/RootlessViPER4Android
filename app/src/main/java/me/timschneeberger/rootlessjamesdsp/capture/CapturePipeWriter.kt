package me.timschneeberger.rootlessjamesdsp.capture

import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer

/**
 * The two things [CapturePipeWriter] needs from the pipe, so the stall and
 * partial write handling can be tested without a real pipe.
 */
internal interface PipeEnd {
    /**
     * Writes as much of [buffer] as the pipe takes right now and moves its
     * position. Returns the bytes taken, 0 when the pipe is full or the call
     * was interrupted. Throws when the reader is gone or the write failed.
     */
    fun write(buffer: ByteBuffer): Int

    /**
     * Waits up to [timeoutMs] for room in the pipe. True when the pipe can
     * take data (or the wait was interrupted, so the caller looks again),
     * false when the time ran out. Throws when the reader is gone.
     */
    fun awaitWritable(timeoutMs: Int): Boolean
}

/** The real thing: a pipe's write end. */
internal class FdPipeEnd(private val fd: FileDescriptor) : PipeEnd {
    private val pollFd = StructPollfd().apply {
        fd = this@FdPipeEnd.fd
        events = OsConstants.POLLOUT.toShort()
    }
    private val pollFds = arrayOf(pollFd)

    override fun write(buffer: ByteBuffer): Int =
        try {
            Os.write(fd, buffer)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EINTR || e.errno == OsConstants.EAGAIN) 0
            else throw IOException("write to capture pipe failed", e)
        }

    override fun awaitWritable(timeoutMs: Int): Boolean {
        pollFd.revents = 0
        val ready = try {
            Os.poll(pollFds, timeoutMs)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EINTR) return true
            throw IOException("poll on capture pipe failed", e)
        }
        if (ready == 0) return false

        val gone = OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL
        if (pollFd.revents.toInt() and gone != 0)
            throw IOException("capture pipe reader went away (revents=${pollFd.revents})")
        return true
    }

    companion object {
        /**
         * Makes writes to [fd] return at once when the pipe is full instead of
         * waiting. False when that did not work, and the writer then has to
         * wait for room before every write.
         */
        fun makeNonBlocking(fd: FileDescriptor): Boolean = try {
            val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
            Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
            true
        } catch (e: Throwable) {
            false
        }
    }
}

/**
 * Writes captured PCM into the app's pipe without ever blocking for long.
 *
 * This is the watchdog for a frozen app. While the loopback route is
 * registered, every matched app plays into it and nothing else, so if the app
 * is alive but has stopped reading (stuck, frozen, debugger) the phone goes
 * silent. Its binder never dies in that case, so death notifications do not
 * help. A pipe that stays full for [stallTimeoutMs] is taken as that state,
 * and the caller drops the route so music falls back to the speaker.
 *
 * With a non-blocking write end ([nonBlocking]) a whole block goes in with a
 * single write while there is room, which is nearly always: the pipe is much
 * bigger than a block. Only a full pipe sends the writer to wait. Without it
 * the writer waits for room before every write and keeps each write to
 * PIPE_BUF bytes, the most a blocking write is guaranteed not to hang on.
 *
 * Adapted from PipeWriter in ViPER4Shizuku's capture-shizuku module,
 * Copyright (C) 2026 TheIceJi, GPL-3.0. See THIRD_PARTY_NOTICES.md.
 */
internal class CapturePipeWriter(
    private val pipe: PipeEnd,
    private val stallTimeoutMs: Long,
    private val nonBlocking: Boolean,
    private val keepGoing: () -> Boolean,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
) {
    /**
     * Writes everything left in [buffer]. Returns false if the pipe stayed
     * full for the stall timeout or [keepGoing] turned false. Throws when the
     * reading end is gone.
     */
    fun writeAll(buffer: ByteBuffer): Boolean {
        var fullSince = 0L
        while (buffer.hasRemaining()) {
            if (!keepGoing())
                return false

            // Write first, wait only when the pipe has no room
            if (nonBlocking && pipe.write(buffer) > 0) {
                fullSince = 0L
                continue
            }

            if (!pipe.awaitWritable(POLL_INTERVAL_MS)) {
                val now = clockMs()
                if (fullSince == 0L) fullSince = now
                if (now - fullSince >= stallTimeoutMs) return false
                continue
            }
            if (nonBlocking) continue

            // Once the wait says the pipe is writable, a write of at most
            // PIPE_BUF bytes goes through in one piece without blocking.
            val end = buffer.limit()
            buffer.limit(minOf(end, buffer.position() + PIPE_BUF))
            try {
                pipe.write(buffer)
            } finally {
                buffer.limit(end)
            }
            fullSince = 0L
        }
        return true
    }

    private companion object {
        const val PIPE_BUF = 4096
        const val POLL_INTERVAL_MS = 50
    }
}
