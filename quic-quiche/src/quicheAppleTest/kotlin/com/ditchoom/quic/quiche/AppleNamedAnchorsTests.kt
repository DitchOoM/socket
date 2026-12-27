package com.ditchoom.quic.quiche

import com.ditchoom.quic.trust.AppleTrustSource
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [NamedAnchorsTestSuite] on macOS as on iOS. The default is no list of roots here but the system's own trust ([AppleAsksTheSystemsTrustTests]);
 * where BoringSSL checks the chain against the bundled roots, those are all it has.
 */
class AppleNamedAnchorsTests : NativeNamedAnchorsTestSuite() {
    @Test
    fun theBundledRootsAreAllThatCountsWhereTheyAreAskedFor() =
        whileTheDefaultFileVouchesForTheOther {
            val bundled = options.withAppleTrustSource(AppleTrustSource.BundledMozillaRoots)
            assertEquals(Seen.Refused(UNKNOWN_CA), handshake(client = bundled, server = options, serverIs = other).client)
        }
}
