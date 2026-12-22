package com.ditchoom.http

import com.ditchoom.outcome.Feature

/** The features an HTTP exchange negotiates, named in `NotNegotiated`. Ids carry HTTP's prefix (0x4854, "HT"). */
@InternalHttpApi
@ExperimentalHttpApi
public object HttpFeatures {
    /** Server push (RFC 9113 §8.4): used while the peer never agreed to it. */
    public val ServerPush: Feature = Feature(0x4854_0001)
}
