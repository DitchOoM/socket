@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.get
import kotlinx.cinterop.pointed

/**
 * What the loop holds, for a failure report: one line per operation the kernel has not completed. Runs on the loop's thread, which
 * alone may read [pendingOps].
 *
 * The kind and descriptor are read from the operation's submission slot instead of being kept per operation: a slot keeps what was
 * prepared in it until the ring's cycle reuses it, and an operation is matched to its slot by its `user_data`, which is unique, so
 * a slot that was reused is told as such and never read as another operation's. Nothing is stored on the normal path.
 */
internal fun IoUringEngine.describeHolding(
    ring: CPointer<io_uring>,
    pendingOps: RingOperations,
    waitingForAPlace: Int,
): String =
    buildString {
        append("  holds: ${pendingOps.size} operation(s) on the ring")
        if (waitingForAPlace > 0) append(", $waitingForAPlace waiting for a place on it")
        // The loop's last steps, where the loop answers: a report that reaches it shows what it did just before it answered.
        append("\n").append(recorder.describe(STEPS_OF_A_HOLDING_REPORT))
        if (pendingOps.isEmpty()) return@buildString
        val slots = HashMap<Long, Int>()
        val sq = ring.pointed.sq
        val entries = sq.sqes
        if (entries != null) {
            for (index in 0 until sq.ring_entries.toInt()) {
                val userData = entries[index].user_data.toLong()
                if (userData in pendingOps) slots[userData] = index
            }
        }
        val issued = submissionsIssued
        val oldestFirst = ArrayList<SubmissionRequest>(pendingOps.size)
        pendingOps.forEach { oldestFirst += it }
        oldestFirst.sortBy { it.userData }
        for (op in oldestFirst) {
            append("\n    user_data=${op.userData} ")
            val slotIndex = slots[op.userData]
            if (entries == null || slotIndex == null) {
                append("op=? (its submission slot was reused)")
            } else {
                val slot = entries[slotIndex]
                append("op=${operationName(slot.opcode.toInt())} fd=${slot.fd} addr=0x${slot.addr.toString(16)}")
            }
            append(" deadline=${deadlineOf(op.expiry)}")
            if (op.cancel is CancelState.Requested) append(" cancel=requested")
            append(" submissionsSince=${issued - op.userData}")
        }
    }

private const val STEPS_OF_A_HOLDING_REPORT = 8

private fun deadlineOf(expiry: Expiry): String =
    when (expiry) {
        is Expiry.Never -> "none"
        is Expiry.At -> {
            val left = -expiry.mark.elapsedNow()
            if (left.isNegative()) "overdue ${-left}" else "in $left"
        }
    }

/** An `io_uring_op` by its number (linux/io_uring.h), for the kinds this process submits. */
private fun operationName(opcode: Int): String =
    when (opcode) {
        0 -> "NOP"
        6 -> "POLL_ADD"
        9 -> "SENDMSG"
        10 -> "RECVMSG"
        11 -> "TIMEOUT"
        13 -> "ACCEPT"
        14 -> "ASYNC_CANCEL"
        16 -> "CONNECT"
        22 -> "READ"
        23 -> "WRITE"
        26 -> "SEND"
        27 -> "RECV"
        else -> "opcode $opcode"
    }
