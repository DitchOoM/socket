package com.ditchoom.http.h2

import com.ditchoom.buffer.MiB
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.Method
import com.ditchoom.http.testkit.rules.BadMessageRows
import com.ditchoom.http.testkit.rules.RfcSections
import com.ditchoom.http.testkit.rules.Wire
import com.ditchoom.outcome.End
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every rule of HTTP/2 has a code and a place that exists in the RFC it names, a path that is written out, and the rules that are a
 * shared [com.ditchoom.http.BadMessage] kind give the kind the table says.
 */
class BadMessageTest {
    /** The path of every rule, written out: not the class name, which a shrinker shortens. A new rule is a compile error until it is here. */
    private fun pathOf(rule: H2Violation): String =
        when (rule) {
            H2Violation.Frame.FrameTooLarge -> "Http2/Frame/FrameTooLarge"
            H2Violation.Frame.FrameSizeForType -> "Http2/Frame/FrameSizeForType"
            H2Violation.Frame.WrongStreamZero -> "Http2/Frame/WrongStreamZero"
            H2Violation.Frame.PadLengthMissing -> "Http2/Frame/PadLengthMissing"
            H2Violation.Frame.PaddingTooLong -> "Http2/Frame/PaddingTooLong"
            H2Violation.Frame.ExpectedContinuation -> "Http2/Frame/ExpectedContinuation"
            H2Violation.Frame.IdleStream -> "Http2/Frame/IdleStream"
            H2Violation.Frame.StreamClosed -> "Http2/Frame/StreamClosed"
            H2Violation.Frame.StreamIdOrder -> "Http2/Frame/StreamIdOrder"
            H2Violation.Frame.PushDisabled -> "Http2/Frame/PushDisabled"
            H2Violation.Frame.HeaderBlockTooLarge -> "Http2/Frame/HeaderBlockTooLarge"
            H2Violation.Settings.PrefaceNotSettings -> "Http2/Settings/PrefaceNotSettings"
            H2Violation.Settings.SettingValue -> "Http2/Settings/SettingValue"
            H2Violation.Settings.SettingsAckWithPayload -> "Http2/Settings/SettingsAckWithPayload"
            H2Violation.Flow.WindowOverflow -> "Http2/Flow/WindowOverflow"
            H2Violation.Flow.WindowExceeded -> "Http2/Flow/WindowExceeded"
            H2Violation.Flow.ZeroWindowIncrement -> "Http2/Flow/ZeroWindowIncrement"
            H2Violation.Hpack.Index -> "Http2/Hpack/Index"
            H2Violation.Hpack.Truncated -> "Http2/Hpack/Truncated"
            H2Violation.Hpack.Huffman -> "Http2/Hpack/Huffman"
            H2Violation.Hpack.TableSize -> "Http2/Hpack/TableSize"
            H2Violation.Abuse.RapidReset -> "Http2/Abuse/RapidReset"
            H2Violation.Abuse.MadeYouReset -> "Http2/Abuse/MadeYouReset"
            H2Violation.Abuse.ContinuationFlood -> "Http2/Abuse/ContinuationFlood"
            H2Violation.Abuse.ContinuationBytes -> "Http2/Abuse/ContinuationBytes"
            H2Violation.Abuse.HeadTimeout -> "Http2/Abuse/HeadTimeout"
            H2Violation.Abuse.EmptyFrames -> "Http2/Abuse/EmptyFrames"
            H2Violation.Abuse.PriorityFlood -> "Http2/Abuse/PriorityFlood"
            H2Violation.Abuse.WindowStall -> "Http2/Abuse/WindowStall"
            H2Violation.Abuse.SendStall -> "Http2/Abuse/SendStall"
            H2Violation.Abuse.ResetsOwed -> "Http2/Abuse/ResetsOwed"
            H2Violation.Message.MalformedFields -> "Http2/Message/MalformedFields"
            H2Violation.Message.MalformedHost -> "Http2/Message/MalformedHost"
            H2Violation.Message.MalformedStatus -> "Http2/Message/MalformedStatus"
            H2Violation.Message.ContentLength -> "Http2/Message/ContentLength"
            H2Violation.Message.UnexpectedHeaders -> "Http2/Message/UnexpectedHeaders"
            H2Violation.Message.TooManyRefused -> "Http2/Message/TooManyRefused"
            H2Violation.Message.UnexpectedData -> "Http2/Message/UnexpectedData"
        }

    private val rules: List<H2Violation> =
        listOf(
            H2Violation.Frame.FrameTooLarge,
            H2Violation.Frame.FrameSizeForType,
            H2Violation.Frame.WrongStreamZero,
            H2Violation.Frame.PadLengthMissing,
            H2Violation.Frame.PaddingTooLong,
            H2Violation.Frame.ExpectedContinuation,
            H2Violation.Frame.IdleStream,
            H2Violation.Frame.StreamClosed,
            H2Violation.Frame.StreamIdOrder,
            H2Violation.Frame.PushDisabled,
            H2Violation.Frame.HeaderBlockTooLarge,
            H2Violation.Settings.PrefaceNotSettings,
            H2Violation.Settings.SettingValue,
            H2Violation.Settings.SettingsAckWithPayload,
            H2Violation.Flow.WindowOverflow,
            H2Violation.Flow.WindowExceeded,
            H2Violation.Flow.ZeroWindowIncrement,
            H2Violation.Hpack.Index,
            H2Violation.Hpack.Truncated,
            H2Violation.Hpack.Huffman,
            H2Violation.Hpack.TableSize,
            H2Violation.Abuse.RapidReset,
            H2Violation.Abuse.MadeYouReset,
            H2Violation.Abuse.ContinuationFlood,
            H2Violation.Abuse.ContinuationBytes,
            H2Violation.Abuse.HeadTimeout,
            H2Violation.Abuse.EmptyFrames,
            H2Violation.Abuse.PriorityFlood,
            H2Violation.Abuse.WindowStall,
            H2Violation.Abuse.SendStall,
            H2Violation.Abuse.ResetsOwed,
            H2Violation.Message.MalformedFields,
            H2Violation.Message.MalformedHost,
            H2Violation.Message.MalformedStatus,
            H2Violation.Message.ContentLength,
            H2Violation.Message.UnexpectedHeaders,
            H2Violation.Message.TooManyRefused,
            H2Violation.Message.UnexpectedData,
        )

    @Test
    fun everyRuleIsInTheListAndNamedOnce() {
        assertEquals(38, rules.size)
        assertEquals(rules.size, rules.map { pathOf(it) }.toSet().size)
    }

    @Test
    fun everyRuleHasACodeAndAPlaceThatExistsInItsRfc() {
        for (rule in rules) {
            val path = pathOf(rule)
            assertEquals(path, rule.path, "the path is the one written out")
            assertTrue(rule.code !is H2Code.Unknown, "$path: the code is one the RFC names")
            assertTrue(rule.code.name.isNotBlank() && rule.code.name != "RAW" && rule.code.name != "UNKNOWN", "$path: the code is named")
            assertEquals(emptyList(), RfcSections.problems(rule.spec.text), "$path: ${rule.spec}")
        }
    }

    /**
     * Every rule, with the code it puts on the wire and the place in its document that says so, written out: a change to either shows in a
     * review of this table, which the existence check of [RfcSections] alone cannot do. The table says what the rules say today; where a
     * place or a code is in doubt the RFC text decides, and this table is changed with it.
     */
    private val pins: Map<String, String> =
        mapOf(
            "Http2/Frame/FrameTooLarge" to "FRAME_SIZE_ERROR RFC 9113 section 4.2",
            "Http2/Frame/FrameSizeForType" to "FRAME_SIZE_ERROR RFC 9113 section 6",
            "Http2/Frame/WrongStreamZero" to "PROTOCOL_ERROR RFC 9113 section 6",
            "Http2/Frame/PadLengthMissing" to "FRAME_SIZE_ERROR RFC 9113 section 6.1",
            "Http2/Frame/PaddingTooLong" to "PROTOCOL_ERROR RFC 9113 section 6.1",
            "Http2/Frame/ExpectedContinuation" to "PROTOCOL_ERROR RFC 9113 section 6.10",
            "Http2/Frame/IdleStream" to "PROTOCOL_ERROR RFC 9113 section 5.1",
            "Http2/Frame/StreamClosed" to "STREAM_CLOSED RFC 9113 section 5.1",
            "Http2/Frame/StreamIdOrder" to "PROTOCOL_ERROR RFC 9113 section 5.1.1",
            "Http2/Frame/PushDisabled" to "PROTOCOL_ERROR RFC 9113 section 6.6",
            "Http2/Frame/HeaderBlockTooLarge" to "PROTOCOL_ERROR RFC 9113 section 4.3",
            "Http2/Settings/PrefaceNotSettings" to "PROTOCOL_ERROR RFC 9113 section 3.4",
            "Http2/Settings/SettingValue" to "PROTOCOL_ERROR RFC 9113 section 6.5.2",
            "Http2/Settings/SettingsAckWithPayload" to "FRAME_SIZE_ERROR RFC 9113 section 6.5",
            "Http2/Flow/WindowOverflow" to "FLOW_CONTROL_ERROR RFC 9113 section 6.9.1",
            "Http2/Flow/WindowExceeded" to "FLOW_CONTROL_ERROR RFC 9113 section 6.9.1",
            "Http2/Flow/ZeroWindowIncrement" to "PROTOCOL_ERROR RFC 9113 section 6.9",
            "Http2/Hpack/Index" to "COMPRESSION_ERROR RFC 7541 section 2.3.3",
            "Http2/Hpack/Truncated" to "COMPRESSION_ERROR RFC 7541 section 5",
            "Http2/Hpack/Huffman" to "COMPRESSION_ERROR RFC 7541 section 5.2",
            "Http2/Hpack/TableSize" to "COMPRESSION_ERROR RFC 7541 section 4.2",
            "Http2/Abuse/RapidReset" to "ENHANCE_YOUR_CALM RFC 9113 section 10.5",
            "Http2/Abuse/MadeYouReset" to "ENHANCE_YOUR_CALM RFC 9113 section 10.5",
            "Http2/Abuse/ContinuationFlood" to "ENHANCE_YOUR_CALM RFC 9113 section 10.5",
            "Http2/Abuse/ContinuationBytes" to "ENHANCE_YOUR_CALM RFC 9113 section 10.5",
            "Http2/Abuse/HeadTimeout" to "ENHANCE_YOUR_CALM RFC 9113 section 10.5",
            "Http2/Abuse/EmptyFrames" to "ENHANCE_YOUR_CALM RFC 9113 section 10.5",
            "Http2/Abuse/PriorityFlood" to "ENHANCE_YOUR_CALM RFC 9113 section 10.5",
            "Http2/Abuse/WindowStall" to "ENHANCE_YOUR_CALM RFC 9113 section 10.5",
            "Http2/Abuse/SendStall" to "ENHANCE_YOUR_CALM RFC 9113 section 10.5",
            "Http2/Abuse/ResetsOwed" to "ENHANCE_YOUR_CALM RFC 9113 section 10.5",
            "Http2/Message/MalformedFields" to "PROTOCOL_ERROR RFC 9113 section 8.2",
            "Http2/Message/MalformedStatus" to "PROTOCOL_ERROR RFC 9113 section 8.3.2",
            "Http2/Message/ContentLength" to "PROTOCOL_ERROR RFC 9113 section 8.1.1",
            "Http2/Message/UnexpectedHeaders" to "PROTOCOL_ERROR RFC 9113 section 8.1",
            "Http2/Message/TooManyRefused" to "ENHANCE_YOUR_CALM RFC 9113 section 5.1.2",
            "Http2/Message/UnexpectedData" to "PROTOCOL_ERROR RFC 9113 section 8.1",
            "Http2/Message/MalformedHost" to "PROTOCOL_ERROR RFC 9113 section 8.3.1",
        )

    @Test
    fun everyRulePutsTheCodeAndNamesThePlaceThePinsSay() {
        assertEquals(rules.map { pathOf(it) }.toSet(), pins.keys)
        for (rule in rules) assertEquals(pins[rule.path], "${rule.code.name} ${rule.spec.text}", rule.path)
    }

    /** What the client ended its one request with, when the server answers with [bytes] after its preface. */
    private fun endOf(bytes: ByteArray): End.Violated? {
        val rig = Rig(hello = serverHello, bound = bytes.size * 2 + (64 shl 10))
        val (_, events) = rig.open(request(Method.Get, "/", "host" to "h"))
        rig.frames()
        rig.h.feed(buffer(bytes))
        return if (events.ended > 0) events.end as? End.Violated else null
    }

    /** What the server reset the one request with, as it tells its observer, when the request head is [block] (the stream the client opened is 1). */
    private fun refusalOf(vararg block: ByteArray): End.Violated? {
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val clock =
            object : Clock {
                var reads = 0L

                override fun now(): Nanos = Nanos(++reads)

                override suspend fun sleepUntil(time: Nanos) = Unit
            }
        val watch =
            HttpWatch.of(
                Watch.of(listOf(Observation.Kept(AllLayers.Debug, recorder)), DrainStart { error("nothing is delivered live") }, clock),
                Where.Link("h2#1"),
            )
        val rig = ServerRig(watch = watch, respond = Respond.With("ok"))
        rig.feed(headers(1, END_HEADERS or END_STREAM, *block))
        val reset =
            recorder
                .recording()
                .of(Http2)
                .map { it.fact }
                .filterIsInstance<H2StreamReset>()
                .singleOrNull() ?: return null
        assertEquals(H2Side.Us, reset.by)
        return reset.end as? End.Violated
    }

    // :method GET, :scheme https, :path / (HPACK static indexes 2, 7, 4); the request without its :authority.
    private val noAuthority = bytes(0x82, 0x87, 0x84)

    @Test
    fun theSameMistakeIsTheSameKindAsInTheOtherVersions() {
        val failures =
            BadMessageRows.failures(Wire.Http2) { row ->
                when (row.id) {
                    "contentLengthNotANumber" -> endOf(headers(1, END_STREAM, status200, literal("content-length", "abc")))
                    "contentLengthNegative" -> endOf(headers(1, END_STREAM, status200, literal("content-length", "-1")))
                    "contentLengthTwiceDiffering" ->
                        endOf(headers(1, END_STREAM, status200, literal("content-length", "5"), literal("content-length", "6")))
                    "contentLengthDisagrees" ->
                        endOf(headers(1, 0, status200, literal("content-length", "5")) + data(1, "ab") + data(1, "cd", END_STREAM))
                    "statusMissing" -> endOf(headers(1, END_STREAM, literal("x", "1")))
                    "statusNotANumber" -> endOf(headers(1, END_STREAM, status("2OO")))
                    "statusOutOfRange" -> endOf(headers(1, END_STREAM, status("600")))
                    "hostInvalid" -> refusalOf(noAuthority, literal("host", "user@h"))
                    "hostTwice" -> refusalOf(noAuthority, literal("host", "h"), literal("host", "h"))
                    "hostEmpty" -> refusalOf(noAuthority, literal("host", ""))
                    "hostPortOnly" -> refusalOf(noAuthority, literal("host", ":8080"))
                    "authorityEmpty" -> refusalOf(noAuthority, literal(":authority", ""))
                    "authorityPortOnly" -> refusalOf(noAuthority, literal(":authority", ":8080"))
                    "authorityInvalid" -> refusalOf(noAuthority, literal(":authority", "user@h"))
                    "hostDiffersFromAuthority" -> refusalOf(noAuthority, literal(":authority", "h"), literal("host", "g"))
                    "fieldNameWithASpace" -> endOf(headers(1, END_STREAM, status200, literal("x y", "1")))
                    "fieldValueWithNul" -> endOf(headers(1, END_STREAM, status200, literal("x", "a\u0000b")))
                    "upperCaseFieldName" -> endOf(headers(1, END_STREAM, status200, literal("X-Up", "1")))
                    "connectionSpecificField" -> endOf(headers(1, END_STREAM, status200, literal("keep-alive", "1")))
                    "pseudoFieldMissing" -> refusalOf(bytes(0x87, 0x84), literal(":authority", "h"))
                    "pseudoFieldTwice" -> refusalOf(bytes(0x82, 0x87, 0x84, 0x84), literal(":authority", "h"))
                    "pseudoFieldAfterRegularField" ->
                        refusalOf(
                            bytes(0x82, 0x87),
                            literal("x", "1"),
                            bytes(0x84),
                            literal(":authority", "h"),
                        )
                    "pseudoFieldUnknown" -> refusalOf(noAuthority, literal(":authority", "h"), literal(":nope", "1"))
                    else -> error("row ${row.id} runs in HTTP/2 but this test does not send it")
                }
            }
        assertEquals(emptyList(), failures)
    }
}
