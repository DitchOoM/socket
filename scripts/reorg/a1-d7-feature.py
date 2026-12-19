#!/usr/bin/env python3
"""A1 / D7 (owner 12-19), name 1 of 4: the protocol `Feature` constants leave `outcome`.

  Feature.QuicDatagrams      -> com.ditchoom.quic.QuicFeatures.Datagrams   (id carries the protocol prefix 0x5155)
  Feature.ServerPush         -> com.ditchoom.http.HttpFeatures.ServerPush  (id carries the protocol prefix 0x4854)
  Feature.WebSocketExtension -> deleted here; the websocket repo owns its own (WebSocketFeatures.Extension)

`Feature` (the value class) stays in outcome; ids up to 0xFFFF are outcome's, a protocol's carry its prefix above.
Mechanical part: the deletion in outcome, the two new files, the qualified renames. Re-run from a clean checkout.
"""
import os, re, subprocess

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
os.chdir(ROOT)


def read(p):
    return open(p, encoding="utf-8").read()


def write(p, s):
    open(p, "w", encoding="utf-8").write(s)


K = "outcome/src/commonMain/kotlin/com/ditchoom/outcome/Kinds.kt"
s = read(K)
s = s.replace(
    '''    override fun toString(): String =
        when (this) {
            QuicDatagrams -> "QuicDatagrams"
            WebSocketExtension -> "WebSocketExtension"
            ServerPush -> "ServerPush"
            else -> "Feature($id)"
        }

    public companion object {
        public val QuicDatagrams: Feature = Feature(1)
        public val WebSocketExtension: Feature = Feature(2)
        public val ServerPush: Feature = Feature(3)
    }
}''',
    '''    override fun toString(): String = "Feature($id)"
}''',
)
s = s.replace("/** A feature the peer and this side must both have agreed to, named in [NotNegotiated]. */",
              "/**\n * A feature the peer and this side must both have agreed to, named in [NotNegotiated]. Outcome names none: a protocol declares\n * its own, with its prefix above 0xFFFF (`QuicFeatures`, `HttpFeatures`).\n */")
write(K, s)

write(
    "quic/src/commonMain/kotlin/com/ditchoom/quic/QuicFeatures.kt",
    '''package com.ditchoom.quic

import com.ditchoom.outcome.Feature

/** The features QUIC and its extensions negotiate, named in `NotNegotiated`. Ids carry QUIC's prefix (0x5155, "QU"). */
object QuicFeatures {
    /** RFC 9221 unreliable datagrams: this side or the peer did not advertise them. */
    val Datagrams: Feature = Feature(0x5155_0001)
}
''',
)
write(
    "http-core/src/commonMain/kotlin/com/ditchoom/http/HttpFeatures.kt",
    '''package com.ditchoom.http

import com.ditchoom.outcome.Feature

/** The features an HTTP exchange negotiates, named in `NotNegotiated`. Ids carry HTTP's prefix (0x4854, "HT"). */
@ExperimentalHttpApi
public object HttpFeatures {
    /** Server push (RFC 9113 §8.4): used while the peer never agreed to it. */
    public val ServerPush: Feature = Feature(0x4854_0001)
}
''',
)
