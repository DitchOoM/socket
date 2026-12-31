package com.ditchoom.file

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OsCode
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.testkit.FileCall
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.testshared.pathOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)
class DurabilityPolicyTests {
    private val log = FilePath.of("/log").fold({ it }, { error("$it") })

    private val notWaiting = DurabilityPolicy { if (it == Power.BatteryNotLow) Durability.InSystem else Durability.OnDisk }

    @Test
    fun byPowerWaitsUnlessABatteryIsNotLow() {
        val asked = Power.entries.associateWith { DurabilityPolicy.ByPower.durability(it) }
        assertEquals(
            mapOf(
                Power.BatteryNotLow to onABatteryThatIsNotLow,
                Power.BatteryLow to Durability.OnDisk,
                Power.NoBattery to Durability.OnDisk,
                Power.Unknown to Durability.OnDisk,
            ),
            asked,
        )
        for (power in Power.entries) assertEquals(Durability.Ordered, DurabilityPolicy.Fixed(Durability.Ordered).durability(power))
    }

    @Test
    fun aBatteryIsLowFromTwentyPercentDownAndNonsenseIsNotKnown() {
        assertEquals(
            listOf(Power.Unknown, Power.BatteryLow, Power.BatteryLow, Power.BatteryNotLow, Power.BatteryNotLow, Power.Unknown),
            listOf(-100, 0, 20, 21, 100, 101).map(Power::ofBattery),
        )
        assertEquals(listOf(Power.NoBattery, Power.Unknown), listOf(-1, -2).map(::powerOf))
    }

    private val clock = VirtualClock()

    private fun TestScope.pass(seconds: Int) {
        clock.advance(seconds.seconds.inWholeNanoseconds)
        runCurrent()
    }

    private fun TestScope.following(
        saves: DurabilityFollower,
        meanwhile: suspend () -> Unit,
    ) = launch(start = CoroutineStart.UNDISPATCHED) {
        val following = launch { saves.follow() }
        runCurrent()
        try {
            meanwhile()
        } finally {
            // A sleep of the virtual clock ends when its time comes, cancelled or not.
            following.cancel()
            pass(10)
        }
    }

    @Test
    fun theStateFollowsThePowerAndEachChangeIsToldOnce() =
        runTest {
            var power = Power.BatteryNotLow
            var readings = 0
            val told = ArrayList<String>()
            val source =
                PowerSource {
                    readings++
                    power
                }
            val saves = DurabilityFollower(notWaiting, source, 10.seconds, clock) { before, now -> told += "$before -> $now" }
            assertEquals(DurabilityState(Power.Unknown, Durability.OnDisk), saves.state, "safe until the first reading")
            following(saves) {
                assertEquals(DurabilityState(Power.BatteryNotLow, Durability.InSystem), saves.state)
                pass(10)
                pass(10)
                assertEquals(3, readings)
                power = Power.BatteryLow
                assertEquals(Durability.InSystem, saves.state.durability)
                pass(10)
                assertEquals(DurabilityState(Power.BatteryLow, Durability.OnDisk), saves.state)
            }.join()
            val names =
                listOf(
                    Power.Unknown to Durability.OnDisk,
                    Power.BatteryNotLow to Durability.InSystem,
                    Power.BatteryLow to Durability.OnDisk,
                )
            val states = names.map { (at, level) -> "DurabilityState(power=$at, durability=$level)" }
            assertEquals(listOf("${states[0]} -> ${states[1]}", "${states[1]} -> ${states[2]}"), told)
        }

    @Test
    fun whenTheDurabilityRisesWhatWasSavedBeforeIsSyncedAtOnceAndThenToldOf() =
        runTest {
            val fake = FakeFileSystem()
            var power = Power.BatteryNotLow
            val syncsWhenTold = ArrayList<Int>()
            val saves = DurabilityFollower(notWaiting, { power }, 10.seconds, clock) { _, _ -> syncsWhenTold += fake.syncs.size }
            following(saves) {
                fake.system
                    .append(log) {
                        saves.covering(this) {
                            val first = append("a".toReadBuffer(), saves).fold({ it }, { error("$it") })
                            assertEquals(Saved(FilePosition.Start, Durability.InSystem), first)
                            assertEquals(0, fake.syncs.size)
                            power = Power.BatteryLow
                            pass(10)
                            assertEquals(listOf("/log OnDisk"), fake.syncs.map { "${it.path} ${it.durability}" })
                            val second = append(listOf("b".toReadBuffer()), saves).fold({ it }, { error("$it") })
                            assertEquals(Durability.OnDisk, second.durability)
                            assertEquals(2, fake.syncs.size)
                            // Falling again asks for no sync.
                            power = Power.BatteryNotLow
                            pass(10)
                        }
                        // No longer covered.
                        power = Power.BatteryLow
                        pass(10)
                        Outcome.Ok
                    }.fold({ }, { error("$it") })
            }.join()
            assertEquals(2, fake.syncs.size)
            assertEquals(listOf(0, 1, 2, 2), syncsWhenTold)
        }

    /** An append whose bytes reach the file only once the rise has synced it: nobody else would bring them to the drive. */
    private class Late(
        private val file: AppendScope,
        private val asked: CompletableDeferred<Unit>,
        private val go: CompletableDeferred<Unit>,
    ) : AppendScope by file {
        override suspend fun append(
            from: ReadBuffer,
            durability: Durability,
        ): Outcome<FilePosition, Failure> {
            asked.complete(Unit)
            go.await()
            return file.append(from, durability)
        }
    }

    @Test
    fun anAppendThatWasUnderWayAsTheDurabilityRoseIsAsDurableAsItAsksForNow() =
        runTest {
            val fake = FakeFileSystem()
            var power = Power.BatteryNotLow
            val saves = DurabilityFollower(notWaiting, { power }, 10.seconds, clock)
            following(saves) {
                fake.system
                    .append(log) {
                        val asked = CompletableDeferred<Unit>()
                        val go = CompletableDeferred<Unit>()
                        saves.covering(this) {
                            val late = Late(this, asked, go)
                            val saving =
                                this@runTest.launch(start = CoroutineStart.UNDISPATCHED) {
                                    val saved = late.append("a".toReadBuffer(), saves).fold({ it }, { error("$it") })
                                    assertEquals(Durability.OnDisk, saved.durability)
                                }
                            asked.await()
                            power = Power.BatteryLow
                            pass(10)
                            assertEquals(1, fake.syncs.size)
                            assertEquals("", fake.text(pathOf("/log")))
                            go.complete(Unit)
                            saving.join()
                        }
                        Outcome.Ok
                    }.fold({ }, { error("$it") })
            }.join()
            assertEquals(2, fake.syncs.size, "the bytes came after the sync of the rise")
        }

    @Test
    fun aSyncThatFailsAsTheDurabilityRisesIsTheNextSavesAnswer() =
        runTest {
            val fake = FakeFileSystem()
            var power = Power.BatteryNotLow
            val saves = DurabilityFollower(notWaiting, { power }, 10.seconds, clock)
            following(saves) {
                fake.system
                    .append(log) {
                        saves.covering(this) {
                            append("a".toReadBuffer(), saves).fold({ }, { error("$it") })
                            fake.failNext(FileCall.Sync, FileFailure.Os(OsCode(5)))
                            power = Power.NoBattery
                            pass(10)
                            assertIs<FileFailure.SyncFailed>(append("b".toReadBuffer(), saves).fold({ error("saved") }, { it }))
                        }
                        Outcome.Ok
                    }.fold({ }, { error("$it") })
            }.join()
        }

    private suspend fun powerOfLinux(vararg files: Pair<String, String>): Power {
        val fake = FakeFileSystem()
        fake.createDirectories(FilePath.of("/sys/class/power_supply").fold({ it }, { error("$it") })).fold({ }, { error("$it") })
        for ((name, text) in files) fake.put(pathOf("/sys/class/power_supply/$name"), "$text\n")
        return SysPower(fake.system).read()
    }

    @Test
    fun linuxTellsItsPowerInSys() =
        runTest {
            assertEquals(Power.Unknown, SysPower(FakeFileSystem().system).read(), "no /sys, as in some containers")
            assertEquals(Power.NoBattery, powerOfLinux())
            val mains = arrayOf("AC/type" to "Mains", "AC/online" to "1")
            assertEquals(Power.NoBattery, powerOfLinux(*mains))
            val mouse = arrayOf("hid-1/type" to "Battery", "hid-1/scope" to "Device", "hid-1/capacity" to "90")
            assertEquals(Power.NoBattery, powerOfLinux(*mains, *mouse), "a mouse's battery does not run the machine")
            assertEquals(Power.BatteryNotLow, powerOfLinux(*mains, *mouse, "BAT0/type" to "Battery", "BAT0/capacity" to "21"))
            assertEquals(Power.BatteryLow, powerOfLinux(*mouse, "BAT0/type" to "Battery", "BAT0/capacity" to "20"))
            val empty = arrayOf("BAT0/type" to "Battery", "BAT0/capacity" to "3")
            assertEquals(Power.BatteryNotLow, powerOfLinux(*empty, "BAT1/type" to "Battery", "BAT1/capacity" to "80"))
            assertEquals(Power.NoBattery, powerOfLinux(*empty, "BAT0/present" to "0"), "a bay without its battery")
            for ((word, power) in listOf("Critical" to Power.BatteryLow, "Normal" to Power.BatteryNotLow, "Unknown" to Power.Unknown)) {
                assertEquals(power, powerOfLinux("BAT0/type" to "Battery", "BAT0/capacity_level" to word))
            }
            assertEquals(Power.Unknown, powerOfLinux(*empty, "BAT1/type" to "Battery"), "one battery cannot be read")
        }
}
