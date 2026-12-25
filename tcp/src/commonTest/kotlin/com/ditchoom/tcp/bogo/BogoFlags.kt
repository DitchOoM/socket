package com.ditchoom.tcp.bogo

/**
 * The flags of BoringSSL's shim contract (`ssl/test/test_config.cc`) our connection types can honour, with whether each takes a
 * value. Any other flag makes the shim answer [SHIM_UNIMPLEMENTED] (89), the contract's "not implemented" (PORTING.md), and the
 * test is then NOT APPLICABLE with that flag as its typed reason. A flag joins this table only when the shim does what it says.
 */
internal object BogoFlags {
    /** exit code of "I cannot do what this test asks": the runner counts the test as skipped. */
    const val SHIM_UNIMPLEMENTED = 89

    val takesValue: Map<String, Boolean> =
        mapOf(
            "-bogo-test-name" to true,
            "-port" to true,
            "-shim-id" to true,
            "-server" to false,
            "-key-file" to true,
            "-cert-file" to true,
            "-resume-count" to true,
            "-async" to false,
            "-advertise-alpn" to true,
            "-select-alpn" to true,
            "-expect-alpn" to true,
            "-shim-writes-first" to false,
            "-on-resume-shim-writes-first" to false,
            "-shim-shuts-down" to false,
            "-check-close-notify" to false,
            "-expect-session-miss" to false,
            "-expect-version" to true,
            "-min-version" to true,
            "-no-ticket" to false,
            "-expect-no-session" to false,
        )

    /** The parsed command line, or the flag that has no option in our API. */
    sealed interface Parsed {
        class Ok(
            val values: Map<String, String>,
        ) : Parsed {
            fun has(flag: String): Boolean = flag in values

            fun text(flag: String): String? = values[flag]

            fun int(flag: String): Int? = values[flag]?.toIntOrNull()
        }

        class Unsupported(
            val flag: String,
        ) : Parsed
    }

    fun parse(args: List<String>): Parsed {
        val values = LinkedHashMap<String, String>()
        var i = 0
        while (i < args.size) {
            val flag = args[i]
            val takes = takesValue[flag] ?: return Parsed.Unsupported(flag)
            if (takes) {
                if (i + 1 >= args.size) return Parsed.Unsupported(flag)
                values[flag] = args[i + 1]
                i += 2
            } else {
                values[flag] = ""
                i += 1
            }
        }
        return Parsed.Ok(values)
    }

    /** ALPN protocols as the runner's `-advertise-alpn` writes them: each one length-prefixed, the whole as one string of octets. */
    fun alpnList(wire: String): List<String>? {
        val out = ArrayList<String>()
        var i = 0
        while (i < wire.length) {
            val n = wire[i].code
            if (i + 1 + n > wire.length) return null
            out += wire.substring(i + 1, i + 1 + n)
            i += 1 + n
        }
        return out
    }
}
