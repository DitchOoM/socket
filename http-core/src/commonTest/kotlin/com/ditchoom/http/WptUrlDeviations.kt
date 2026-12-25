// Third-party notice: THIRD_PARTY_NOTICES/wpt-url.md
package com.ditchoom.http

/** The faults of urltestdata.json, by case number. */
internal val wptUrlDeviations: Map<Int, Pinned> =
    mapOf(
        300 to Pinned(Fault.DisallowedUnicodeHost, "xn--zn7c", "/"),
        314 to Pinned(Fault.DisallowedUnicodeHost, "example.xn--comfoo-rn68a", "/"),
        315 to Pinned(Fault.DisallowedUnicodeHost, "www.lookout.xn--net80-qi33a", "/"),
        880 to Pinned(Fault.DisallowedUnicodeHost, "xn--y-t10i", "/"),
        895 to Pinned(Fault.DisallowedUnicodeHost, "xn--kba", "/"),
    )

/** The faults of toascii.json, by case number. */
internal val wptHostDeviations: Map<Int, Pinned> =
    mapOf(
        14 to Pinned(Fault.DisallowedUnicodeHost, "xn--a.xn--zca", ""),
        16 to Pinned(Fault.DisallowedUnicodeHost, "xn--xn--tela-bxb", ""),
        21 to Pinned(Fault.DisallowedUnicodeHost, "xn--1ug.example", ""),
        23 to Pinned(Fault.DisallowedUnicodeHost, "xn--a-yoc", ""),
        27 to Pinned(Fault.DisallowedUnicodeHost, "xn--zn7c.com", ""),
        36 to Pinned(Fault.UnmappedUnicodeHost, "xn--ab-5da", ""),
        53 to Pinned(Fault.DisallowedUnicodeHost, "xn--wwwlookout-e06e.net", ""),
        55 to Pinned(Fault.DisallowedUnicodeHost, "www.lookout.xn--net80-iv6c", ""),
        56 to Pinned(Fault.DisallowedUnicodeHost, "xn--www-0da.lookout.net", ""),
        57 to Pinned(Fault.DisallowedUnicodeHost, "xn--lookout-l10b.net", ""),
        59 to Pinned(Fault.DisallowedUnicodeHost, "xn--lookout-qwk.net", ""),
        60 to Pinned(Fault.UnmappedUnicodeHost, "xn--lookout-on3b.net", ""),
        61 to Pinned(Fault.UnmappedUnicodeHost, "xn--lookout-jk7c.net", ""),
        62 to Pinned(Fault.UnmappedUnicodeHost, "xn--lookout-1q93b.net", ""),
        63 to Pinned(Fault.DisallowedUnicodeHost, "xn--lookout-ze96f.net", ""),
        64 to Pinned(Fault.DisallowedUnicodeHost, "xn--lookout-fe14b.net", ""),
        65 to Pinned(Fault.DisallowedUnicodeHost, "xn--lookout-5k3f.net", ""),
        66 to Pinned(Fault.UnmappedUnicodeHost, "xn--lookout-jve.net", ""),
        67 to Pinned(Fault.DisallowedUnicodeHost, "xn--lookout-376c.net", ""),
        68 to Pinned(Fault.UnmappedUnicodeHost, "xn--lookout-1m7c.net", ""),
        69 to Pinned(Fault.DisallowedUnicodeHost, "xn--lookout-kb501d.net", ""),
        70 to Pinned(Fault.DisallowedUnicodeHost, "xn--lookout-ni501d.net", ""),
        71 to Pinned(Fault.DisallowedUnicodeHost, "xn--lookout-40i.net", ""),
        74 to Pinned(Fault.DisallowedUnicodeHost, "xn--zva.net", ""),
        76 to Pinned(Fault.UnmappedUnicodeHost, "xn--g22n.com", ""),
        78 to Pinned(Fault.UnmappedUnicodeHost, "xn--lookout-qye.net", ""),
        80 to Pinned(Fault.UnmappedUnicodeHost, "xn--q7b.com", ""),
        87 to Pinned(Fault.UnmappedUnicodeHost, "xn--foo-idc.bar.com", ""),
    )
