@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.UserAction
import kotlin.test.Test
import kotlin.test.assertEquals

/** The table every backend answers a send refused for permission by: a broadcast is the caller's wrong call, anything else needs the system's policy changed. */
class PermissionRefusalTests {
    @Test
    fun aBroadcastWithoutTheOptionIsAWrongCall() {
        val failed = DatagramSend.Failed(permissionRefusalOf(accessDenied = true, errno = 13))
        assertEquals(DatagramSendError.BroadcastRefused, failed.error)
        assertEquals(FailureKind.wrongCall, failed.kind)
    }

    @Test
    fun anyOtherRefusalNeedsTheSystemPolicyChanged() {
        val failed = DatagramSend.Failed(permissionRefusalOf(accessDenied = false, errno = 1))
        assertEquals(DatagramSendError.NotPermitted(1), failed.error)
        assertEquals(FailureKind.needsUser(UserAction.ChangeSystemPolicy), failed.kind)
    }
}
