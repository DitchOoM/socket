package com.ditchoom.http.ksp

import com.ditchoom.api.ksp.PartCode
import com.ditchoom.api.ksp.PartRule
import com.google.devtools.ksp.isInternal
import com.google.devtools.ksp.symbol.KSType
import com.squareup.kotlinpoet.AnnotationSpec
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.LambdaTypeName
import com.squareup.kotlinpoet.MemberName
import com.squareup.kotlinpoet.ParameterSpec
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.TypeVariableName
import com.squareup.kotlinpoet.ksp.toClassName
import com.squareup.kotlinpoet.ksp.toTypeName

private val Http = ClassName("com.ditchoom.http.client", "Http")
private val Route = ClassName("com.ditchoom.http.client", "Route")
private val Bodies = ClassName("com.ditchoom.http.client", "Bodies")
private val BodyDecoder = ClassName("com.ditchoom.http.client", "BodyDecoder")
private val BodyEncoder = ClassName("com.ditchoom.http.client", "BodyEncoder")
private val HttpResponse = ClassName("com.ditchoom.http.client", "HttpResponse")
private val ExperimentalIoApi = ClassName("com.ditchoom.io", "ExperimentalIoApi")
private val HttpBindingApi = ClassName("com.ditchoom.http.client", "HttpBindingApi")
private val ExperimentalHttpApi = ClassName("com.ditchoom.http", "ExperimentalHttpApi")
private val ExperimentalSansIoApi = ClassName("com.ditchoom.sansio", "ExperimentalSansIoApi")
private val Method = ClassName("com.ditchoom.http", "Method")
private val FieldName = ClassName("com.ditchoom.sansio", "FieldName")
private val ReplaySafety = ClassName("com.ditchoom.sansio.call", "ReplaySafety")
private val Json = ClassName("kotlinx.serialization.json", "Json")
private val Unreadable = ClassName("com.ditchoom.http.api", "HttpResult", "Unreadable")
private val KMap = ClassName("kotlin.collections", "Map")
private val DeclaredStatus = ClassName("com.ditchoom.http.client", "DeclaredStatus")
private val KInt = ClassName("kotlin", "Int")
private val JsonBody = ClassName("com.ditchoom.http.json", "JsonBody")
private val serializer = MemberName("kotlinx.serialization", "serializer")

private val registered = setOf("GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH")

/**
 * Writes the client of one API: `fun XApi(http, [json]): XApi`, a private `XApiImpl`, one [Route] per method built once,
 * and one codec per body type built when the proxy is. Plain common Kotlin: no reflection, no `expect`.
 */
internal object Generator {
    private val parts = PartCode()

    fun file(api: ApiModel): FileSpec {
        val decl = api.declaration
        val apiType = decl.toClassName()
        val implName = "${apiType.simpleName}Impl"
        val needsCap = api.methods.any { it.returns.shape !is ReturnShape.Plain }
        val needsJson =
            api.methods.any { m ->
                m.returns.codec is Codec.Json ||
                    m.body?.codec is Codec.Json ||
                    (m.returns.shape as? ReturnShape.ResultOr)?.cases?.any { it.codec is Codec.Json } == true
            }
        val visibility = if (decl.isInternal()) KModifier.INTERNAL else KModifier.PUBLIC

        val codecs = LinkedHashMap<String, Triple<String, CodeBlock, KSType>>()

        fun codecRef(
            codec: Codec,
            encoding: Boolean,
        ): CodeBlock =
            when (codec) {
                Codec.Bytes -> CodeBlock.of("%T.%L", Bodies, if (encoding) "OctetStream" else "Bytes")
                Codec.Text -> CodeBlock.of("%T.%L", Bodies, if (encoding) "PlainText" else "Text")
                Codec.Discard -> CodeBlock.of("%T.Discard", Bodies)
                is Codec.Json -> {
                    val type = codec.type.toTypeName()
                    val key = (if (encoding) "e:" else "d:") + type.toString()
                    val name =
                        codecs
                            .getOrPut(key) {
                                val n = (if (encoding) "encoder" else "decoder") + codecs.size
                                Triple(
                                    n,
                                    CodeBlock.of(
                                        "%T.%L(json, %M<%T>())",
                                        JsonBody,
                                        if (encoding) "encoder" else "decoder",
                                        serializer,
                                        type,
                                    ),
                                    codec.type,
                                )
                            }.first
                    CodeBlock.of("%N", name)
                }
            }

        val impl =
            TypeSpec
                .classBuilder(implName)
                .addModifiers(KModifier.PRIVATE)
                .addSuperinterface(apiType)
                .primaryConstructor(
                    FunSpec
                        .constructorBuilder()
                        .addParameter("http", Http)
                        .apply { if (needsJson) addParameter("json", Json) }
                        .apply { if (needsCap) addParameter("unreadableCapBytes", KInt) }
                        .build(),
                ).addProperty(PropertySpec.builder("http", Http, KModifier.PRIVATE).initializer("http").build())
                .apply {
                    if (needsCap) {
                        addProperty(
                            PropertySpec.builder("unreadableCapBytes", KInt, KModifier.PRIVATE).initializer("unreadableCapBytes").build(),
                        )
                    }
                }

        // One map of declared statuses per error type, built once per client: an object case is Fixed, a case read from the content
        // is Decoded by a decoder the same way a return type's is.
        val declared = LinkedHashMap<String, Triple<String, ReturnShape.ResultOr, CodeBlock>>()

        fun declaredMap(shape: ReturnShape.ResultOr): String {
            val key = shape.error.toTypeName().toString()
            return declared
                .getOrPut(key) {
                    val init = CodeBlock.builder().add("mapOf(")
                    shape.cases.forEachIndexed { i, case ->
                        if (i > 0) init.add(", ")
                        val read = case.codec
                        if (read == null) {
                            init.add("%L to %T.Fixed(%T)", case.code, DeclaredStatus, case.declaration.toClassName())
                        } else {
                            init.add("%L to %T.Decoded(%L)", case.code, DeclaredStatus, codecRef(read, false))
                        }
                    }
                    Triple("declared${declared.size}", shape, init.add(")").build())
                }.first
        }

        val routes = TypeSpec.companionObjectBuilder().addModifiers(KModifier.PRIVATE)
        for ((index, m) in api.methods.withIndex()) {
            val routeName = "route${index}_${m.declaration.simpleName.asString()}"
            routes.addProperty(PropertySpec.builder(routeName, Route).initializer(route(m)).build())
            impl.addFunction(function(m, routeName, ::declaredMap) { codec, encoding -> codecRef(codec, encoding) })
        }
        // The codecs are emitted after every method and declared map registered theirs.
        for ((key, value) in codecs) {
            val (name, init, type) = value
            val encoding = key.startsWith("e:")
            impl.addProperty(
                PropertySpec
                    .builder(name, (if (encoding) BodyEncoder else BodyDecoder).parameterizedBy(type.toTypeName()), KModifier.PRIVATE)
                    .initializer(init)
                    .build(),
            )
        }
        for ((name, shape, init) in declared.values) {
            impl.addProperty(
                PropertySpec
                    .builder(name, KMap.parameterizedBy(KInt, DeclaredStatus.parameterizedBy(shape.error.toTypeName())), KModifier.PRIVATE)
                    .initializer(init)
                    .build(),
            )
        }
        impl.addType(routes.build())

        val entry =
            FunSpec
                .builder(apiType.simpleName)
                .addKdoc("The generated client of [%T] on [http]: no reflection; codecs chosen when the API was processed.", apiType)
                .addModifiers(visibility)
                .addParameter("http", Http)
                .apply { if (needsJson) addParameter("json", Json) }
                .apply {
                    if (needsCap) {
                        addParameter(
                            ParameterSpec.builder("unreadableCapBytes", KInt).defaultValue("%T.DEFAULT_CAP_BYTES", Unreadable).build(),
                        )
                    }
                }.returns(apiType)
                .addStatement(
                    "return %N(http%L%L)",
                    implName,
                    if (needsJson) ", json" else "",
                    if (needsCap) ", unreadableCapBytes" else "",
                ).build()

        return FileSpec
            .builder(apiType.packageName, "${apiType.simpleName}Client")
            .addFileComment("Generated by http-ksp from %L. Do not edit.", apiType.canonicalName)
            .addAnnotation(
                AnnotationSpec
                    .builder(ClassName("kotlin", "OptIn"))
                    .useSiteTarget(AnnotationSpec.UseSiteTarget.FILE)
                    .apply {
                        if (api.methods.any { it.stream != null }) {
                            addMember(
                                "%T::class, %T::class, %T::class, %T::class",
                                ExperimentalHttpApi,
                                HttpBindingApi,
                                ExperimentalSansIoApi,
                                ExperimentalIoApi,
                            )
                        } else {
                            addMember("%T::class, %T::class, %T::class", ExperimentalHttpApi, HttpBindingApi, ExperimentalSansIoApi)
                        }
                    }.build(),
            ).addAnnotation(
                AnnotationSpec
                    .builder(Suppress::class)
                    .useSiteTarget(AnnotationSpec.UseSiteTarget.FILE)
                    .addMember("%S, %S", "RedundantVisibilityModifier", "ktlint")
                    .build(),
            ).addFunction(entry)
            .addType(impl.build())
            .build()
    }

    private fun route(m: MethodModel): CodeBlock {
        val b = CodeBlock.builder()
        if (m.method in registered) {
            b.add("%T(%T.%L, ", Route, Method, m.method.lowercase().replaceFirstChar { it.uppercase() })
        } else {
            b.add("%T(%T(%S), ", Route, Method, m.method)
        }
        b.add("%T.%L)", ReplaySafety, if (m.safe) "Safe" else "Unsafe")
        for ((name, value) in m.staticFields) b.add("\n.withField(%T(%S), %S)", FieldName, name.lowercase(), value)
        return b.build()
    }

    private fun function(
        m: MethodModel,
        routeName: String,
        declaredMap: (ReturnShape.ResultOr) -> String,
        codec: (Codec, Boolean) -> CodeBlock,
    ): FunSpec {
        val fn = m.declaration
        val f =
            FunSpec
                .builder(fn.simpleName.asString())
                .addModifiers(KModifier.OVERRIDE, KModifier.SUSPEND)
        if (m.stream != null) f.addTypeVariables(fn.typeParameters.map { TypeVariableName(it.name.asString()) })
        for (p in fn.parameters) {
            if (p == m.stream) {
                // KSP does not report the receiver of a function type: it is rebuilt here.
                val answer =
                    p.type
                        .resolve()
                        .arguments[1]
                        .type!!
                        .resolve()
                        .toTypeName()
                f.addParameter(p.name!!.asString(), LambdaTypeName.get(HttpResponse, emptyList(), answer).copy(suspending = true))
            } else {
                f.addParameter(p.name!!.asString(), p.type.toTypeName())
            }
        }
        f.returns(fn.returnType!!.toTypeName())
        f.addStatement("val call = http.begin(%N)", routeName)
        val byHole = m.parameters.filter { it.place == Place.Path || it.place == Place.RawPath }.associateBy { it.name }
        for (part in m.template) {
            when (part) {
                is TemplatePart.Literal -> f.addStatement("call.path(%S)", part.text)
                is TemplatePart.Hole -> {
                    val p = byHole.getValue(part.name)
                    val v = p.parameter.name!!.asString()
                    val fnName = if (p.place == Place.RawPath) "rawPath" else "segment"
                    if (p.place == Place.Path && p.scalar == Scalar.Integer) {
                        f.addStatement("call.segment(%L)", long(v, p))
                    } else {
                        f.addStatement("call.%L(%L)", fnName, text(v, p))
                    }
                }
            }
        }
        for (p in m.parameters) {
            if (p.place == Place.Path || p.place == Place.RawPath) continue
            val v = p.parameter.name!!.asString()
            val write: (String) -> CodeBlock = { value ->
                when (p.place) {
                    Place.Query ->
                        if (p.scalar == Scalar.Integer) {
                            CodeBlock.of("call.query(%S, %L)", p.name, long(value, p))
                        } else {
                            CodeBlock.of("call.query(%S, %L)", p.name, text(value, p))
                        }
                    else ->
                        if (p.scalar == Scalar.Integer) {
                            CodeBlock.of("call.header(%T(%S), %L)", FieldName, p.name.lowercase(), long(value, p))
                        } else {
                            CodeBlock.of("call.header(%T(%S), %L)", FieldName, p.name.lowercase(), text(value, p))
                        }
                }
            }
            when {
                p.repeated && p.nullable -> {
                    f.beginControlFlow("if (%N != null)", v)
                    f.addStatement("for (element in %N) %L", v, write("element"))
                    f.endControlFlow()
                }
                p.repeated -> f.addStatement("for (element in %N) %L", v, write("element"))
                p.nullable -> f.addStatement("if (%N != null) %L", v, write(v))
                else -> f.addStatement("%L", write(v))
            }
        }
        m.body?.let { body -> f.addStatement("call.body(%L, %N)", codec(body.codec, true), body.parameter.name!!.asString()) }
        val stream = m.stream
        if (stream != null) {
            // The block runs inside the inline call, on a 2xx only; however it is left, the connection goes back.
            f.addStatement("return call.readLent { %N() }", stream.name!!.asString())
        } else {
            val decoder = codec(m.returns.codec, false)
            val suffix = if (m.returns.withHead) "WithHead" else ""
            when (val shape = m.returns.shape) {
                ReturnShape.Plain -> f.addStatement("return call.read(%L)", decoder)
                ReturnShape.Result -> f.addStatement("return call.readResult%L(%L, unreadableCapBytes)", suffix, decoder)
                is ReturnShape.ResultOr ->
                    f.addStatement("return call.readResultOr%L(%L, %N, unreadableCapBytes)", suffix, decoder, declaredMap(shape))
            }
        }
        return f.build()
    }

    /** A whole number as the Long the exchange writes in decimal; a Long is passed as is, a value class is read through. */
    private fun long(
        v: String,
        p: ParameterModel,
    ): CodeBlock = parts.asLong(p.rule as PartRule.Decimal, v)

    private fun text(
        v: String,
        p: ParameterModel,
    ): CodeBlock = parts.asText(p.rule, v)
}
