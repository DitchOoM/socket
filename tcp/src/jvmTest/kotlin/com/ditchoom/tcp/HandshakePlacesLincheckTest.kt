package com.ditchoom.tcp

import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * A connection is accepted at a full server while the silent ones speak, finish and leave, over the real [HandshakePlaces]. In every order
 * each place is somebody's or free: with everybody gone, exactly as many get one as there are. And who finished was not turned away.
 */
class HandshakePlacesModel {
    private val told = AtomicInteger()
    private val places = HandshakePlaces<HandshakingClient>(PLACES) { told.addAndGet(it) }
    private val first = silent()
    private val second = silent()
    private val newcomers = List(2) { HandshakingClient(ClientKey.v4(2)) }
    private val turnedAway = AtomicInteger()

    private fun silent() =
        HandshakingClient(ClientKey.v4(1)).also {
            places.admit(it).let { }
            it.waits()
        }

    private fun accept(newcomer: HandshakingClient) {
        when (val admitted = places.admit(newcomer)) {
            Admission.Placed -> places.leave(newcomer)
            Admission.NoRoom -> turnedAway.incrementAndGet().let { }
            is Admission.InPlaceOf -> {
                turnedAway.incrementAndGet().let { }
                check(admitted.turnedAway === first || admitted.turnedAway === second)
                places.leave(newcomer)
            }
        }
    }

    @Operation(runOnce = true)
    fun twoAreAccepted() = newcomers.forEach(::accept)

    @Operation(runOnce = true)
    fun theFirstFinishesAndLeaves() {
        val stays = first.finished()
        check(stays != first.wasTurnedAway())
        places.leave(first)
    }

    @Operation(runOnce = true)
    fun theSecondSpeaksAndLeaves() {
        second.heard()
        places.leave(second)
    }

    @Validate
    fun everyPlaceIsFreeOnceAndEveryoneTurnedAwayWasTold() {
        repeat(PLACES) { check(places.admit(HandshakingClient(ClientKey.v4(3))) == Admission.Placed) { "place $it is lost" } }
        check(places.admit(HandshakingClient(ClientKey.v4(3))) == Admission.NoRoom) { "a place too many" }
        places.ended()
        check(told.get() == turnedAway.get() + 1) { "${told.get()} told of ${turnedAway.get() + 1}" }
    }

    private companion object {
        const val PLACES = 2
    }
}

class HandshakePlacesLincheckTest {
    @Test
    fun everyPlaceIsSomebodysOrFree() =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5_000)
            .addCustomScenario {
                parallel {
                    thread { actor(HandshakePlacesModel::twoAreAccepted) }
                    thread { actor(HandshakePlacesModel::theFirstFinishesAndLeaves) }
                    thread { actor(HandshakePlacesModel::theSecondSpeaksAndLeaves) }
                }
            }.check(HandshakePlacesModel::class.java)
}
