package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.UserAction

/** What this refusal is to a caller who is told of it as a failure. */
@InternalIoApi
val DatagramRefusal.kind: FailureKind
    get() =
        when (this) {
            is DatagramRefusal.PeerRefusal.TooLarge -> FailureKind.wrongCall
            is DatagramRefusal.PeerRefusal.Unreachable -> FailureKind.noConnection
            DatagramRefusal.PeerRefusal.NotPermitted -> FailureKind.needsUser(UserAction.ChangeSystemPolicy)
            is DatagramRefusal.PeerRefusal.SendFailed -> why.kind
            DatagramRefusal.PeerRefusal.NoSuchEnd -> FailureKind.unexpected
            DatagramRefusal.LinkRefusal.Closed -> FailureKind.stopped
            DatagramRefusal.LinkRefusal.NetworkGone, DatagramRefusal.Pin.NetworkGone -> FailureKind.offline
            is DatagramRefusal.LinkRefusal.Layer -> why.kind
            is DatagramRefusal.LinkRefusal.NotWatched -> why.kind
            is DatagramRefusal.LinkRefusal.Broken.Taken -> FailureKind.noConnection
            is DatagramRefusal.LinkRefusal.Broken.NotOffered -> FailureKind.wrongCall
            DatagramRefusal.LinkRefusal.Broken.OutOfMemory -> FailureKind.busy
            is DatagramRefusal.LinkRefusal.Broken.Failed -> FailureKind.unexpected
            is DatagramRefusal.NotNow.ReadFailed -> why.kind
            is DatagramRefusal.NotNow -> FailureKind.busy
            DatagramRefusal.Address.InUse -> FailureKind.busy
            DatagramRefusal.Address.NotPermitted -> FailureKind.declined
            // No way to an address of that family from here, as the same number at a connect.
            DatagramRefusal.Address.FamilyUnsupported -> FailureKind.noConnection
            is DatagramRefusal.Address -> FailureKind.wrongCall
            DatagramRefusal.Group.TooMany -> FailureKind.busy
            DatagramRefusal.Group.NotPermitted -> FailureKind.needsUser(UserAction.AllowLocalNetwork)
            is DatagramRefusal.Group.Os, DatagramRefusal.Group.Unnamed -> FailureKind.unexpected
            is DatagramRefusal.Group -> FailureKind.wrongCall
            DatagramRefusal.Pin.NotPermitted -> FailureKind.needsUser(UserAction.ChangeSystemPolicy)
            is DatagramRefusal.Pin.Refused -> cause.kind
            is DatagramRefusal.Pin -> FailureKind.wrongCall
            is DatagramRefusal.Descriptors -> FailureKind.busy
            is DatagramRefusal.NativeAccessClosed, DatagramRefusal.IoUringUnavailable -> FailureKind.wrongCall
            is DatagramRefusal.OpenRefusal -> FailureKind.unexpected
        }
