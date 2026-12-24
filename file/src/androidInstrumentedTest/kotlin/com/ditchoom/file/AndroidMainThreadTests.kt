package com.ditchoom.file

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals

/**
 * A read on an app's main thread is no disk access there, which StrictMode with `penaltyDeath` ends an app for. Each case runs in a process of
 * its own ([StrictCaseService]): a first read, a descriptor table and what StrictMode has already reported are per process, and a case that ran
 * after another in one process would see only what the other left.
 */
@RunWith(AndroidJUnit4::class)
class AndroidMainThreadTests {
    @Test
    fun aMissOnASparseFileIsNoDiskAccessOnTheMainThread() = assertEquals("OK", inANewProcess(StrictCases.MISS))

    @Test
    fun theEndOfAFileOfWholePagesIsNoDiskAccessOnTheMainThread() = assertEquals("OK", inANewProcess(StrictCases.END))

    @Test
    fun theFirstReadOfAProcessIsNoDiskAccessOnTheMainThread() = assertEquals("OK", inANewProcess(StrictCases.FIRST))

    @Test
    fun aCloseRacingReadsOnTheMainThreadIsNoDiskAccessThere() = assertEquals("OK", inANewProcess(StrictCases.CLOSE))

    @Test
    fun aNewFileThatCouldNotBeFinishedOpeningIsNotLeftBehind() = assertEquals("OK", inANewProcess(StrictCases.NEW_WITHOUT_DESCRIPTORS))
}
