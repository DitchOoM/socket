package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.transport.network.Spread

/** Every pause as long as it is meant: for a test that counts them. */
internal val AS_MEANT = Spread { pause, _ -> pause }
