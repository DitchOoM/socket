package com.ditchoom.io.loop

/** How a test's loop ended: the one end the moved inbox and port tests shut with. */
internal enum class TestEnd { Released, }

/** A [Poller] that only counts the wakes it is asked for. */
internal class FakePoller : Poller {
    var wakes = 0
        private set

    override fun add(
        socket: SocketRef,
        token: Int,
    ): PollerAnswer = PollerAnswer.Taken

    override fun remove(token: Int) = Unit

    override fun interest(
        token: Int,
        write: WriteInterest,
    ): PollerAnswer = PollerAnswer.Taken

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause = WakeCause.Woken

    override fun wake() {
        wakes++
    }

    override fun close() = Unit
}

/** Work a test port runs: nothing, once. */
internal class TestWork : InboxItem<TestWork>() {
    override fun self(): TestWork = this
}

/** A port over [poller] whose work does nothing. */
internal fun testPort(poller: Poller): LoopPort<TestWork, TestEnd> =
    LoopPort(
        poller,
        {},
        object : PortWork<TestWork, TestEnd> {
            override fun run(
                work: TestWork,
                port: LoopPort<TestWork, TestEnd>,
            ) = Unit

            override fun gone(
                work: TestWork,
                end: TestEnd,
            ) = Unit
        },
    )
