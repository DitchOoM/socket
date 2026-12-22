package com.ditchoom.tcp.internal.seat.tape

/** The committed tapes: one folder for each operating system they were recorded on, one file for each scenario. */
internal object SeatTapes {
    val platforms = listOf("macos", "linux")

    /** The name of this machine's operating system as the tape folders say it; a system with no tapes is refused by name. */
    fun platform(): String {
        val os = System.getProperty("os.name").lowercase()
        return when {
            os.contains("mac") -> "macos"
            os.contains("linux") -> "linux"
            else -> throw TapeRefused("no seat tapes are recorded on $os")
        }
    }

    fun load(
        platform: String,
        scenario: SeatScenario,
    ): SeatTape {
        val name = "/seat-tapes/$platform/${scenario.name}.rec"
        val bytes =
            SeatTapes::class.java.getResourceAsStream(name)?.use { it.readBytes() }
                ?: throw TapeRefused("the tape $name is not in the test resources")
        return SeatTapeFile.read(bytes)
    }
}
