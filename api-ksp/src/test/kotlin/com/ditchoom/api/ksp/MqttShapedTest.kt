package com.ditchoom.api.ksp

import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.LambdaTypeName
import com.squareup.kotlinpoet.ParameterSpec
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.asClassName
import com.squareup.kotlinpoet.joinToCode
import com.squareup.kotlinpoet.ksp.toClassName
import com.squareup.kotlinpoet.ksp.toTypeName
import com.tschuchort.compiletesting.KotlinCompilation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * THROWAWAY: what an MQTT front end would ask of :api-ksp, written against it with stub runtime types, to see what is missing. One
 * `@Publish`, one `@Subscribe` with a topic level, one `@Request`; the topic is the function's route parameters written as levels (a
 * composite type is several), the payload is the last parameter (or the return type for a request) found with the shared codec lookup.
 */
private val MQTT_ANNOTATIONS =
    "Mqtt.kt" to
        """
        package mqtt
        @Target(AnnotationTarget.FUNCTION) annotation class Publish(val topic: String)
        @Target(AnnotationTarget.FUNCTION) annotation class Subscribe(val topic: String)
        @Target(AnnotationTarget.FUNCTION) annotation class Request(val topic: String)
        """.trimIndent()

private val MQTT_RUNTIME =
    "MqttRuntime.kt" to
        """
        package mqttrt
        object NoRoute
        /** The runtime's receive end: the topic's levels (reused text, nothing made) and the next payload. */
        class Incoming<R, M>(private val levels: Array<CharSequence>, private var left: Int, private val message: M) {
            fun level(i: Int): CharSequence = levels[i]
            fun next(): M? = if (left-- > 0) message else null
        }
        """.trimIndent()

private class MqttFront : FrontEnd<MqttFront.Model> {
    class Call(
        val fn: KSFunctionDeclaration,
        val kind: String,
        val shape: CallShape,
        val routes: List<Pair<String, PartRule>>,
        val payload: CodecRef,
        val sent: CodecRef?,
        val loop: LoopRef?,
        val key: LoopKey?,
    )

    class Model(
        val api: KSClassDeclaration,
        val calls: List<Call>,
    )

    override val tool = "mqtt-test"
    override val callAnnotations = listOf("mqtt.Publish", "mqtt.Subscribe", "mqtt.Request")
    override val strayMessage = "a topic annotation belongs on a function of an interface"
    override val builtIns = BuiltInCodecs.None
    override val loopTemplate: LoopTemplate =
        object : LoopTemplate {
            override val functionName = "receiveEach"
            override val tool = "mqtt-test"

            private fun code(
                key: LoopKey,
                name: String,
                modifiers: List<KModifier>,
            ) = PartCode(scope = name + key.scope, published = KModifier.PRIVATE !in modifiers)

            override fun helpers(
                key: LoopKey,
                name: String,
                modifiers: List<KModifier>,
            ): List<FunSpec> = if (key.route == null) emptyList() else code(key, name, modifiers).helpers()

            override fun function(
                key: LoopKey,
                codec: CodecRef,
                name: String,
                modifiers: List<KModifier>,
            ): FunSpec {
                val message = key.message.toClassName()
                val routeType = key.route?.toTypeName() ?: ClassName("mqttrt", "NoRoute")
                val block =
                    LambdaTypeName.get(
                        null,
                        listOf(ParameterSpec.unnamed(routeType), ParameterSpec.unnamed(message)),
                        Unit::class.asClassName(),
                    )
                val body = CodeBlock.builder().beginControlFlow("while (true)").addStatement("val m = next() ?: break")
                val route = key.route
                if (route == null) {
                    body.addStatement("block(%T, m)", ClassName("mqttrt", "NoRoute"))
                } else {
                    val rule = (partRuleOf(route, PartPolicy.Topic) as PartLookup.Found).rule
                    val pc = code(key, name, modifiers)
                    val onValue = CodeBlock.of("block(r, m)\n")
                    val onInvalid = CodeBlock.of("continue\n")
                    when (rule) {
                        is PartRule.Levels -> {
                            val texts = rule.fields.indices.map { "level($it)" }
                            body.add(pc.readLevels(rule, texts, "r", PartPolicy.Topic, onValue, onInvalid))
                        }
                        is PartRule.Readable -> body.add(pc.read(rule, "level(0)", "r", PartPolicy.Topic, onValue, onInvalid))
                        is PartRule.Display -> error("not a topic level")
                    }
                }
                body.endControlFlow()
                return FunSpec
                    .builder(name)
                    .addModifiers(modifiers + KModifier.INLINE)
                    .receiver(ClassName("mqttrt", "Incoming").parameterizedBy(routeType, message))
                    .addParameter("block", block)
                    .addCode(body.build())
                    .build()
            }
        }

    override fun analyze(
        api: KSClassDeclaration,
        kit: ApiKit,
    ): Model {
        val calls = ArrayList<Call>()
        for (fn in api.getDeclaredFunctions()) {
            val names = fn.annotations.map { it.shortName.asString() }
            val kind = names.firstOrNull { it in setOf("Publish", "Subscribe", "Request") } ?: continue
            val shape =
                when (kind) {
                    "Publish" -> CallShape.OneWay
                    "Subscribe" -> CallShape.ServerStream
                    else -> CallShape.Unary
                }
            val signature = signatureOf(fn, shape, kit.diagnostics, "suspend Incoming<Route, Payload>.() -> R") ?: continue
            val withoutBlock = fn.parameters.filter { it != signature.block?.parameter }
            val routeParams = if (kind == "Subscribe") withoutBlock else withoutBlock.dropLast(1)
            val routes =
                routeParams.mapNotNull { p ->
                    when (val found = partRuleOf(p.type.resolve(), PartPolicy.Topic)) {
                        is PartLookup.Found -> p.name!!.asString() to found.rule
                        is PartLookup.Refused -> {
                            kit.diagnostics.error(found.why, p)
                            null
                        }
                    }
                }
            val receiverType = signature.block?.receiver
            val received = receiverType?.arguments.orEmpty()
            val blockArguments = received.map { it.type!!.resolve() }
            val lastParameter = fn.parameters.last()
            val payloadType =
                when (kind) {
                    "Subscribe" -> blockArguments.last()
                    "Publish" -> lastParameter.type.resolve()
                    else -> fn.returnType!!.resolve()
                }
            var sent: CodecRef? = null
            val payload: CodecRef
            if (kind == "Request") {
                // Both sides at once: there is no way to ask for one and forget the other.
                val both = kit.codecs.findRequest(lastParameter.type.resolve(), lastParameter, payloadType, api, fn)
                if (both !is RequestCodecsLookup.Found) continue
                sent = both.codecs.request
                payload = both.codecs.response
            } else {
                val found = kit.codecs.find(payloadType, lastParameter, api, lastParameter)
                if (found !is CodecLookupResult.Found) continue
                payload = found.codec
            }
            var loop: LoopRef? = null
            var key: LoopKey? = null
            if (kind == "Subscribe") {
                val message = payloadType.declaration as KSClassDeclaration
                val routeType = blockArguments.first()
                key = LoopKey(routeType.takeIf { it.declaration.qualifiedName?.asString() != "mqttrt.NoRoute" }, message)
                loop = kit.loops!!.require(kit.generator, key, payload, api, fn)
            }
            calls += Call(fn, kind, shape, routes, payload, sent, loop, key)
        }
        return Model(api, calls)
    }

    override fun file(
        model: Model,
        kit: ApiKit,
    ): FileSpec {
        val file = FileSpec.builder(model.api.packageName.asString(), model.api.simpleName.asString() + "Mqtt")
        val code = PartCode()
        val rules = model.calls.flatMap { c -> c.routes.map { it.second } }
        if (code.needsHelpers(rules, PartPolicy.Topic)) code.helpers().forEach { file.addFunction(it) }
        val summary = ArrayList<String>()
        for (c in model.calls) {
            val name = c.fn.simpleName.asString()
            val topic = FunSpec.builder("topicOf" + name.replaceFirstChar { it.uppercase() }).returns(String::class)
            for ((n, rule) in c.routes) {
                topic.addParameter(n, rule.type.toTypeName())
                for (check in code.checks(rule, PartPolicy.Topic, n)) {
                    topic.beginControlFlow("require(%L)", check).endControlFlow()
                }
            }
            val levels = c.routes.flatMap { (n, rule) -> code.levelTexts(rule, n) }
            val texts = levels.map { CodeBlock.of("%L.toString()", it) }.joinToCode()
            topic.addStatement("return listOf<String>(%L).joinToString(%S)", texts, "/")
            file.addFunction(topic.build())
            val sentSide = c.sent?.let { "+" + it::class.simpleName }.orEmpty()
            summary += "$name:${c.kind}:${c.shape}:${c.payload::class.simpleName}$sentSide:${c.loop?.name ?: "-"}"
        }
        file.addProperty(PropertySpec.builder("mqttSummary", String::class).initializer("%S", summary.joinToString(",")).build())
        return file.build()
    }
}

private class MqttProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        ApiProcessor(MqttFront(), environment.codeGenerator, environment.logger)
}

class MqttShapedTest {
    private val model =
        withPrelude(
            """
            @ProtocolMessage data class Alert(val level: Int)
            @ProtocolMessage data class Question(val text: Int)
            @ProtocolMessage data class Answer(val text: Int)
            object AlertCodec : Stub<Alert>()
            object QuestionCodec : Stub<Question>()
            object AnswerCodec : Stub<Answer>()
            @JvmInline value class SensorId(val value: Long)
            data class Floor(val building: Int, val level: Int)
            data class Zone(val name: String, val id: SensorId)
            """,
        )

    private fun compileMqtt(vararg sources: Pair<String, String>) =
        compile(MqttProvider(), MQTT_ANNOTATIONS, MQTT_RUNTIME, "Model.kt" to model, *sources)

    @Test
    fun aPublishASubscribeAndARequestAreFoundWithTheirTopicsAndLoops() {
        val (result, _) =
            compileMqtt(
                "Api.kt" to
                    """
                    package sample
                    import mqtt.*
                    import mqttrt.Incoming
                    interface Sensors {
                        @Publish("alerts") fun send(floor: Floor, id: SensorId, alert: Alert)
                        @Subscribe("alerts") suspend fun alerts(floor: Floor, block: suspend Incoming<Floor, Alert>.() -> Unit)
                        @Subscribe("zones") suspend fun zones(zone: Zone, block: suspend Incoming<Zone, Alert>.() -> Unit)
                        @Request("ask") suspend fun ask(id: SensorId, question: Question): Answer
                    }
                    fun run(): List<String> {
                        val out = ArrayList<String>()
                        out += topicOfSend(Floor(3, -2), SensorId(42))
                        out += topicOfAlerts(Floor(3, 4))
                        out += topicOfZones(Zone("north", SensorId(9)))
                        out += topicOfAsk(SensorId(7))
                        mqttrt.Incoming<Floor, Alert>(arrayOf("3", "4"), 2, Alert(1)).receiveEach { f, a -> out += "${'$'}{f.building}/${'$'}{f.level}:${'$'}{a.level}" }
                        mqttrt.Incoming<Floor, Alert>(arrayOf("3", "x"), 1, Alert(1)).receiveEach { f, a -> out += "never${'$'}f${'$'}a" }
                        mqttrt.Incoming<Floor, Alert>(arrayOf("3"), 0, Alert(1)).receiveEach { f, a -> out += "never${'$'}f${'$'}a" }
                        mqttrt.Incoming<Zone, Alert>(arrayOf("north", "9"), 1, Alert(2)).receiveEach { z, a -> out += "${'$'}{z.name}-${'$'}{z.id.value}:${'$'}{a.level}" }
                        mqttrt.Incoming<Zone, Alert>(arrayOf("no/rth", "9"), 1, Alert(2)).receiveEach { z, a -> out += "never${'$'}z${'$'}a" }
                        return out
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        assertEquals(
            listOf("3/-2/42", "3/4", "north/9", "7", "3/4:1", "3/4:1", "north-9:2"),
            result.call("sample.ApiKt", "run"),
        )
        assertEquals(
            "send:Publish:OneWay:Generated:-,alerts:Subscribe:ServerStream:Generated:receiveEach," +
                "zones:Subscribe:ServerStream:Generated:receiveEach,ask:Request:Unary:Generated+Generated:-",
            result.call("sample.SensorsMqttKt", "getMqttSummary"),
        )
    }

    @Test
    fun aTopicLevelThatIsTextWithASeparatorIsRefusedWhenWrittenAndNeverReadBack() {
        val (result, _) =
            compileMqtt(
                "Api.kt" to
                    """
                    package sample
                    import mqtt.*
                    interface Sensors { @Publish("x") fun send(zone: Zone, alert: Alert) }
                    fun run(): String = try { topicOfSend(Zone("a/b", SensorId(1))) } catch (e: IllegalArgumentException) { "refused" }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        assertEquals("refused", result.call("sample.ApiKt", "run"))
    }

    @Test
    fun aRouteThatIsNotAPartAndASubscribeWithoutABlockAreErrorsAtTheirLines() {
        val (result, _) =
            compileMqtt(
                "Api.kt" to
                    """
                    package sample
                    import mqtt.*
                    class Plain(val x: Int)
                    data class Nested(val floor: Floor, val n: Int)
                    interface Sensors {
                        @Publish("a") fun one(p: Plain, alert: Alert)
                        @Publish("b") fun two(n: Nested, alert: Alert)
                        @Subscribe("c") suspend fun three(id: SensorId)
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertTrue(result.messages.contains("sample.Plain cannot be a path part or topic level"), result.messages)
        assertTrue(result.messages.contains("Nested.floor"), result.messages)
        assertTrue(result.messages.contains("three must take a block as its last parameter"), result.messages)
    }

    @Test
    fun aRequestWhoseMessageHasNoCodecIsAnErrorEvenWhenTheAnswerHasOne() {
        val (result, _) =
            compileMqtt(
                "Api.kt" to
                    """
                    package sample
                    import mqtt.*
                    class Untyped(val x: Int)
                    class Unread(val x: Int)
                    interface Sensors {
                        @Request("a") suspend fun one(id: SensorId, question: Untyped): Answer
                        @Request("b") suspend fun two(id: SensorId, question: Question): Unread
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertTrue(result.messages.contains("Untyped has no codec"), result.messages)
        assertTrue(result.messages.contains("Unread has no codec"), result.messages)
    }
}
