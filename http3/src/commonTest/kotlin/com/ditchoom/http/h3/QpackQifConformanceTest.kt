package com.ditchoom.http.h3

import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Split
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest

/**
 * The QPACK decoder against files other implementations' encoders wrote (github.com/qpackers/qifs): ls-qpack, nghttp3, F5,
 * proxygen, qthingey and quinn each encoded the netbsd header lists at several table sizes, blocked-stream limits and ack
 * modes, and the decoder must give the header lists back. The RFC 9204 Appendix B examples file and the corpus's 12
 * malformed inputs run here too. This is the direction no loopback covers: their encoder, our decoder. The rest of the corpus
 * (the facebook and the larger files, every encoder) is decoded by the JVM-only [QpackQifCorpusTest], which reads it from
 * the pinned checkout.
 *
 * The octets of a file are one record stream; a row runs whole (a record is a unit its file framing gives the decoder whole,
 * the splits of an instruction stream are the RFC table's: [QpackConformanceTest]).
 */
internal class QpackQifConformanceTest : ConformanceTable<QifVerdict>("qpack-qif") {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    override val workBudget get() = WorkBudget(base = 16, perByte = 3)

    private fun idOf(v: QifVector) = CaseId.Qif(QIFS_DRAFT, v.encoder, v.file)

    private val byId: Map<CaseId, QifVector> = qifVectors.associateBy { idOf(it) }

    override val cases: List<Case<QifVerdict>> =
        qifVectors.map { v -> Case(idOf(v), script { peer(hexBuffer(v.hex)) }, expectedVerdict(v)) }

    override fun splitsOf(case: Case<QifVerdict>): List<Split> = listOf(Split.Whole)

    override fun observe(
        case: Case<QifVerdict>,
        steps: List<Step>,
    ): QifVerdict {
        val v = byId.getValue(case.id)
        val bytes =
            steps
                .filterIsInstance<Step.Peer>()
                .single()
                .bytes
                .drainBytes()
        return decodeQifFile(bytes, QifConfig.of(v.file), expectedLists(v))
    }
}

/** The header lists a vector's file must decode to; null for a malformed input. */
internal fun expectedLists(v: QifVector): List<List<String>>? =
    when {
        v.encoder == "errors" -> null
        v.encoder == "examples" -> appendixBLists
        else -> parseQif(qifSources.getValue(checkNotNull(v.source)))
    }

private fun expectedVerdict(v: QifVector): QifVerdict =
    if (v.encoder == "errors") qifErrorVerdicts.getValue(v.file) else QifVerdict.Decoded(checkNotNull(expectedLists(v)).size)

private val decompression = QifVerdict.Refused(Http3ErrorCode.QPACK_DECOMPRESSION_FAILED, "QpackDecompressionFailed")

/**
 * What RFC 9204 makes of the corpus's malformed inputs. err1 to err8 are cut or inconsistent field sections (a truncated
 * integer or string, a negative Base, a dynamic reference into an empty table): QPACK_DECOMPRESSION_FAILED. err11 duplicates
 * an entry of an empty table on the encoder stream: QPACK_ENCODER_STREAM_ERROR. err12 is an Insert With Name Reference whose
 * static index is enormous and whose value never comes: the stream ends inside the instruction, so the connection ends with
 * H3_CLOSED_CRITICAL_STREAM (RFC 9204 4.2), a fatal error either way. err9 (static index 0) and err10 (static index 62) were errors in the draft the corpus was
 * written for, whose static table was shorter; RFC 9204's table starts at 0 and has 99 entries, so both are valid there.
 */
internal val qifErrorVerdicts: Map<String, QifVerdict> =
    mapOf(
        "err1" to decompression,
        "err2" to decompression,
        "err3" to decompression,
        "err4" to decompression,
        "err5" to decompression,
        "err6" to decompression,
        "err7" to decompression,
        "err8" to decompression,
        "err9" to QifVerdict.Decoded(1),
        "err10" to QifVerdict.Decoded(1),
        "err11" to QifVerdict.Refused(Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR, "QpackEncoderRelativeIndexMissing"),
        "err12" to QifVerdict.Refused(Http3ErrorCode.CLOSED_CRITICAL_STREAM, "QpackInstructionTruncated"),
    )
