@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche.trace

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.QOS_CLASS_UTILITY
import platform.posix.pthread_set_qos_class_self_np
import platform.posix.qos_class_self

/** The utility class while [work] runs, below the loops' threads, and the thread's own after it: the thread is lent by a pool. */
internal actual inline fun givingWay(work: () -> Unit) {
    val own = qos_class_self()
    pthread_set_qos_class_self_np(QOS_CLASS_UTILITY, 0)
    try {
        work()
    } finally {
        pthread_set_qos_class_self_np(own, 0)
    }
}
