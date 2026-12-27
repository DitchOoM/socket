package com.ditchoom.testkit.app

import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi

/** What [recordApp] made of a real session. */
@ExperimentalSansIoApi
sealed interface AppRecorded {
    /** The scrubbed file is written to [path]. [report] says what the session was and what was replaced; a person still looks before it is shared. */
    @Value
    class Saved(
        val path: FilePath,
        val report: String,
    ) : AppRecorded

    /**
     * The session was recorded and the project got nothing: [why] says what stopped the scrub, and [raw] where the file of real bytes is
     * kept for you to look at (outside the project, never to be committed).
     */
    @Value
    class Held(
        val why: HeldBack,
        val raw: RawFile,
    ) : AppRecorded

    /** This is a CI machine, and a recording of real bytes is not made there: the app did not run. */
    data object RefusedOnCi : AppRecorded
}

/** Why [recordApp] wrote nothing to the project. */
@ExperimentalSansIoApi
sealed interface HeldBack {
    /** The app made no call any peer kept. */
    data object NothingRecorded : HeldBack

    /** [sessions] were recorded and no peer claims them: add the peer of their protocol. */
    @Value
    class Unclaimed(
        val sessions: List<String>,
    ) : HeldBack

    /** More than one peer kept connections: a file is scrubbed by one peer, so a file of several protocols is not scrubbed yet. */
    @Value
    class SeveralPeers(
        val peers: List<String>,
    ) : HeldBack

    /** The peer cannot scrub [protocols], or cannot read what it kept ([failure]). */
    @Value
    class CannotScrub(
        val reason: String,
    ) : HeldBack

    /** Some content cannot be searched for secrets: [places] say where. The file is not called scrubbed. */
    @Value
    class CouldNotCheck(
        val places: List<String>,
    ) : HeldBack

    /** The scrubbed file could not be written to [path]. */
    @Value
    class Unwritable(
        val path: FilePath,
    ) : HeldBack
}

/** Where the file of real bytes of a held recording is. */
@ExperimentalSansIoApi
sealed interface RawFile {
    /** Kept at [path]. */
    @Value
    class At(
        val path: FilePath,
    ) : RawFile

    /** Nowhere: the platform has no files or the write failed. */
    data object NotKept : RawFile
}
