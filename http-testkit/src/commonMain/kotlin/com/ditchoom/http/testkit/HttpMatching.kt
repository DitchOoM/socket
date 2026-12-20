package com.ditchoom.http.testkit

import com.ditchoom.http.ExperimentalHttpApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * What decides that a call the app made is a recorded one (section 3 of the design): the method, the host, the path, the query (names and
 * values, in any order) and the body. A JSON body is the same when its values are, in any field order; any other body when its bytes
 * are. The headers are not compared: they only choose between two calls that are equal otherwise. A query parameter or a JSON field
 * named in the peer's options is left out of the comparison on both sides.
 */
@OptIn(ExperimentalHttpApi::class)
internal class HttpMatching(
    private val ignoredQuery: Set<String>,
    private val ignoredJson: Set<String>,
) {
    /** How [asked] differs from [recorded], one line each; empty when they are the same call. */
    fun differences(
        asked: RecordedHttpRequest,
        recorded: RecordedHttpRequest,
    ): List<String> {
        val found = ArrayList<String>()
        if (asked.method != recorded.method) found += "method: recorded \"${recorded.method}\", asked \"${asked.method}\""
        if (asked.path != recorded.path) found += "path: recorded \"${recorded.path}\", asked \"${asked.path}\""
        val a = pairs(asked)
        val r = pairs(recorded)
        for (name in (a.map { it.first } + r.map { it.first }).distinct()) {
            val asks = a.filter { it.first == name }.map { it.second }.sorted()
            val had = r.filter { it.first == name }.map { it.second }.sorted()
            if (asks != had) found += "query $name: recorded ${shown(had)}, asked ${shown(asks)}"
        }
        if (!sameBody(asked, recorded)) {
            found +=
                "body: recorded ${sizeOf(recorded.body)}, asked ${sizeOf(asked.body)}, they are not the same"
        }
        return found
    }

    /** How alike [asked] and [recorded] are, for choosing between equal calls: how many of the headers [recorded] has the call asked with the same value. */
    fun likeness(
        asked: RecordedHttpRequest,
        recorded: RecordedHttpRequest,
    ): Int = recorded.fields.count { f -> asked.fields.any { it.name.equals(f.name, ignoreCase = true) && it.value == f.value } }

    private fun pairs(request: RecordedHttpRequest): List<Pair<String, String>> =
        request.query.map { it.substringBefore('=') to it.substringAfter('=', "") }.filter { it.first !in ignoredQuery }

    private fun sameBody(
        asked: RecordedHttpRequest,
        recorded: RecordedHttpRequest,
    ): Boolean {
        val a = asked.body
        val r = recorded.body
        if (a == HttpBody.Empty || r == HttpBody.Empty) return a == r
        if (isJson(asked) || isJson(recorded)) {
            when (compared(a, r)) {
                JsonVerdict.Same -> return true
                JsonVerdict.Different -> return false
                JsonVerdict.NotJson -> Unit
            }
        }
        return a == r
    }

    private fun isJson(request: RecordedHttpRequest): Boolean =
        request.fields.any { it.name.equals("content-type", ignoreCase = true) && "json" in it.value.lowercase() }

    private enum class JsonVerdict { Same, Different, NotJson }

    private fun compared(
        a: HttpBody,
        r: HttpBody,
    ): JsonVerdict =
        try {
            if (strip(Json.parseToJsonElement((a as HttpBody.Held).text())) ==
                strip(Json.parseToJsonElement((r as HttpBody.Held).text()))
            ) {
                JsonVerdict.Same
            } else {
                JsonVerdict.Different
            }
        } catch (e: SerializationException) {
            JsonVerdict.NotJson
        }

    /** [element] without the fields the options ignore, at any depth. */
    private fun strip(element: JsonElement): JsonElement =
        when (element) {
            is JsonObject -> JsonObject(element.filterKeys { it !in ignoredJson }.mapValues { strip(it.value) })
            is kotlinx.serialization.json.JsonArray -> kotlinx.serialization.json.JsonArray(element.map { strip(it) })
            else -> element
        }

    private fun shown(values: List<String>): String =
        if (values.isEmpty()) "none" else values.joinToString(prefix = "\"", separator = "\", \"", postfix = "\"")

    private fun sizeOf(body: HttpBody): String = if (body is HttpBody.Held) "${body.size} B" else "no body"
}
