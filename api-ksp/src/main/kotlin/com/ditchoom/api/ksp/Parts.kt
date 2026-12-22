package com.ditchoom.api.ksp

import com.ditchoom.buffer.codec.processor.ProcessorSupportApi
import com.ditchoom.buffer.codec.processor.isPacked
import com.ditchoom.outcome.Value
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.MemberName
import com.squareup.kotlinpoet.ParameterSpec
import com.squareup.kotlinpoet.asClassName
import com.squareup.kotlinpoet.joinToCode
import com.squareup.kotlinpoet.ksp.toClassName

/**
 * Where a value becomes text and back: a part of a path, a level of a topic. One rule for each type, the same everywhere:
 *
 * - a whole number (`Long`, `Int`, `Short`, `Byte`): its canonical decimal text, no sign but `-`, no leading zero, no `-0`; text that is
 *   not exactly that, or does not fit the type, is not a value of it;
 * - text (`String`): as it is, but not empty and, for a topic level, without `/`, `+` or `#` (a path part is escaped by the
 *   protocol, so it may hold them: [PartPolicy.separatorsInText]);
 * - an enum: its entry's `name`;
 * - a value class around any of these: the rule of what it holds, with no object made.
 *
 * Anything else is no part. Text that does not read back as a value is reported by the front end as its own typed failure; the
 * generated functions that check it are written into the file once ([PartCode.helpers]).
 */
public sealed interface PartRule {
    /** The parameter's type as written. */
    public val type: KSType

    /** The value classes around the part, outermost first. Reading builds them innermost first. */
    public val wrappers: List<ValueClass>

    /** A rule that reads back: what a topic level is, and what a path part is when the value comes back from the path. */
    public sealed interface Readable : PartRule

    /** A whole number of [bits] (8, 16, 32 or 64). */
    @Value
    public class Decimal(
        override val type: KSType,
        override val wrappers: List<ValueClass>,
        public val bits: Int,
    ) : Readable

    /** Text. */
    @Value
    public class Text(
        override val type: KSType,
        override val wrappers: List<ValueClass>,
    ) : Readable

    /** An enum, by the `name` of its [entries]. */
    @Value
    public class EnumName(
        override val type: KSType,
        override val wrappers: List<ValueClass>,
        public val declaration: KSClassDeclaration,
        public val entries: List<String>,
    ) : Readable

    /**
     * Several levels from one small `data class` whose every property is a part of its own (a whole number, text, an enum, or a value class
     * around one): `Floor(building, level)` is two levels, in the order the properties are declared. Only where [PartPolicy.composite]
     * allows. The front end hands each level to the reader as its own text, so nothing is split here and no level holds a separator.
     */
    @Value
    public class Levels(
        override val type: KSType,
        public val declaration: KSClassDeclaration,
        public val fields: List<Level>,
    ) : PartRule {
        override val wrappers: List<ValueClass> get() = emptyList()
    }

    /** A `Boolean`, `Double`, `Float` or `Char`, written as `toString()` writes it, where [PartPolicy.displayScalars] allows; never read back. */
    @Value
    public class Display(
        override val type: KSType,
        override val wrappers: List<ValueClass>,
    ) : PartRule
}

/** One level of a [PartRule.Levels]: the property's [name] and the single-part [rule] that writes and reads it. */
public class Level(
    public val name: String,
    public val rule: PartRule.Readable,
)

/** What one protocol allows beyond the common rule. */
public class PartPolicy(
    /** True where the protocol escapes the text (an HTTP path part): `/`, `+` and `#` may be in it. */
    public val separatorsInText: Boolean,
    /** True where a `Boolean`, `Double`, `Float` or `Char` may be written with `toString()` (an HTTP query value). */
    public val displayScalars: Boolean,
    /** True where one small data class may stand for several levels (a topic filter): [PartRule.Levels]. */
    public val composite: Boolean = false,
) {
    public companion object {
        /** The rule for a topic level: no separators, nothing but the three kinds. */
        public val Strict: PartPolicy = PartPolicy(separatorsInText = false, displayScalars = false)

        /** [Strict], and a small data class of such parts may stand for several levels. */
        public val Topic: PartPolicy = PartPolicy(separatorsInText = false, displayScalars = false, composite = true)
    }
}

/** What [partRuleOf] found. */
public sealed interface PartLookup {
    @Value
    public class Found(
        public val rule: PartRule,
    ) : PartLookup

    /** [why] names the type and what to write instead. */
    @Value
    public class Refused(
        public val why: String,
    ) : PartLookup
}

/** The rule for a value of [type] under [policy], or why there is none. */
public fun partRuleOf(
    type: KSType,
    policy: PartPolicy,
): PartLookup = partRuleOf(type, type, policy, emptyList())

private fun partRuleOf(
    written: KSType,
    type: KSType,
    policy: PartPolicy,
    wrappers: List<ValueClass>,
): PartLookup {
    val q = type.declaration.qualifiedName?.asString()
    val decimal =
        when (q) {
            "kotlin.Long" -> 64
            "kotlin.Int" -> 32
            "kotlin.Short" -> 16
            "kotlin.Byte" -> 8
            else -> 0
        }
    return when {
        type.isMarkedNullable -> PartLookup.Refused("a path part or topic level cannot be null")
        decimal != 0 -> PartLookup.Found(PartRule.Decimal(written, wrappers, decimal))
        q == "kotlin.String" || q == "kotlin.CharSequence" -> PartLookup.Found(PartRule.Text(written, wrappers))
        (type.declaration as? KSClassDeclaration)?.classKind == ClassKind.ENUM_CLASS -> {
            val enum = type.declaration as KSClassDeclaration
            val entries = enum.declarations.filterIsInstance<KSClassDeclaration>().filter { it.classKind == ClassKind.ENUM_ENTRY }
            PartLookup.Found(PartRule.EnumName(written, wrappers, enum, entries.map { it.simpleName.asString() }.toList()))
        }
        policy.displayScalars && (q == "kotlin.Boolean" || q == "kotlin.Double" || q == "kotlin.Float" || q == "kotlin.Char") ->
            PartLookup.Found(PartRule.Display(written, wrappers))
        else -> {
            val around = type.valueClass()
            if (around != null) {
                val refusal = around.declaration.notAPart()
                if (refusal != null) PartLookup.Refused(refusal) else partRuleOf(written, around.underlying, policy, wrappers + around)
            } else if (policy.composite && wrappers.isEmpty() && (type.declaration as? KSClassDeclaration)?.isPlainData() == true) {
                levelsOf(written, type.declaration as KSClassDeclaration, policy)
            } else {
                PartLookup.Refused(
                    "$q cannot be a path part or topic level: use a whole number (Long, Int, Short, Byte), a String, an enum, " +
                        "or a value class around one of them",
                )
            }
        }
    }
}

/**
 * Why a value class cannot be built from a part's text, or null: a `@Packed` type is a payload whose constructor is internal to its
 * module (its generated factory is the way in), and any value class whose constructor is not public cannot be called from the
 * generated code.
 */
@OptIn(ProcessorSupportApi::class)
private fun KSClassDeclaration.notAPart(): String? {
    val name = qualifiedName?.asString() ?: simpleName.asString()
    if (isPacked()) return "$name is @Packed: it is a payload with its own codec, not a path part or topic level"
    val notPublic = setOf(Modifier.PRIVATE, Modifier.INTERNAL, Modifier.PROTECTED)
    val hidden = primaryConstructor?.modifiers.orEmpty().any { it in notPublic }
    return if (hidden) "$name has a constructor that is not public, so the generated code cannot build it from text" else null
}

private fun KSClassDeclaration.isPlainData(): Boolean = Modifier.DATA in modifiers && primaryConstructor?.parameters?.isNotEmpty() == true

private fun levelsOf(
    written: KSType,
    declaration: KSClassDeclaration,
    policy: PartPolicy,
): PartLookup {
    val levels = ArrayList<Level>()
    for (p in declaration.primaryConstructor!!.parameters) {
        val name = p.name?.asString() ?: return PartLookup.Refused("${declaration.simpleName.asString()} has a parameter without a name")
        when (val field = partRuleOf(p.type.resolve(), p.type.resolve(), policy, emptyList())) {
            is PartLookup.Found ->
                when (val rule = field.rule) {
                    is PartRule.Readable -> levels += Level(name, rule)
                    else -> {
                        val owner = declaration.simpleName.asString()
                        val use = "use a whole number, a String, an enum or a value class around one"
                        return PartLookup.Refused("$owner.$name is not one level: $use")
                    }
                }
            is PartLookup.Refused -> return PartLookup.Refused("${declaration.simpleName.asString()}.$name: ${field.why}")
        }
    }
    return PartLookup.Found(PartRule.Levels(written, declaration, levels))
}

/**
 * Where a protocol's runtime library keeps the three text helpers a part's code calls, so that they are not written into every generated
 * file: [isDecimal] `(CharSequence, Long, Long): Boolean`, [parseDecimal] `(CharSequence): Long` and [isPartText] `(CharSequence): Boolean`,
 * with the behaviour of [PartCode.helpers].
 */
public class PartRuntime(
    public val isDecimal: MemberName,
    public val parseDecimal: MemberName,
    public val isPartText: MemberName,
)

/** The code a front end puts in its generated functions for a [PartRule]. Pure KotlinPoet: no library at run time. */
public class PartCode(
    /** Added to the helpers' names, so two files of one package each have their own: `apiIsDecimal<scope>`. */
    scope: String = "",
    /** True when an `inline` public function calls the helpers: they are then `@PublishedApi internal`, not private. */
    private val published: Boolean = false,
    /** The protocol's runtime library has these three functions: the calls name them and no helper is written into the file. */
    private val runtime: PartRuntime? = null,
) {
    private val isDecimalName = "apiIsDecimal$scope"
    private val parseDecimalName = "apiParseDecimal$scope"
    private val isPartTextName = "apiIsPartText$scope"

    // The call of each helper: the file's own private function, or the runtime's when [runtime] has one.
    private val isDecimal: CodeBlock = runtime?.isDecimal?.let { CodeBlock.of("%M", it) } ?: CodeBlock.of("%N", isDecimalName)
    private val parseDecimal: CodeBlock = runtime?.parseDecimal?.let { CodeBlock.of("%M", it) } ?: CodeBlock.of("%N", parseDecimalName)
    private val isPartText: CodeBlock = runtime?.isPartText?.let { CodeBlock.of("%M", it) } ?: CodeBlock.of("%N", isPartTextName)

    private fun FunSpec.Builder.visibility(): FunSpec.Builder =
        if (published) addAnnotation(PublishedApi::class).addModifiers(KModifier.INTERNAL) else addModifiers(KModifier.PRIVATE)

    /** The held value of [value] (a name or an expression of the parameter's type): the value classes read through, nothing boxed. */
    public fun held(
        rule: PartRule,
        value: String,
    ): CodeBlock {
        val b = CodeBlock.builder().add("%L", value)
        for (w in rule.wrappers) b.add(".%N", w.property)
        return b.build()
    }

    /** A whole number as a `Long`, for a writer that writes decimal digits itself. Only for a [PartRule.Decimal]. */
    public fun asLong(
        rule: PartRule.Decimal,
        value: String,
    ): CodeBlock = if (rule.bits == 64) held(rule, value) else CodeBlock.of("%L.toLong()", held(rule, value))

    /** The part's text: a `String` or `CharSequence` (checked by [check] where the policy requires it). */
    public fun asText(
        rule: PartRule,
        value: String,
    ): CodeBlock =
        when (rule) {
            is PartRule.Decimal -> CodeBlock.of("%L.toString()", held(rule, value))
            is PartRule.Text -> held(rule, value)
            is PartRule.EnumName -> CodeBlock.of("%L.name", held(rule, value))
            is PartRule.Display -> CodeBlock.of("%L.toString()", held(rule, value))
            is PartRule.Levels -> throw IllegalArgumentException("a composite is several levels: use levelTexts")
        }

    /** The text of each level of [rule] for the value named [value], in order: a composite's properties, or the one part. */
    public fun levelTexts(
        rule: PartRule,
        value: String,
    ): List<CodeBlock> =
        when (rule) {
            is PartRule.Levels -> rule.fields.map { asText(it.rule, "$value.${it.name}") }
            else -> listOf(asText(rule, value))
        }

    /** The `Boolean` expressions that must all hold before [rule]'s value for [value] is written (a topic level's text is not empty, has no separator). */
    public fun checks(
        rule: PartRule,
        policy: PartPolicy,
        value: String,
    ): List<CodeBlock> =
        when (rule) {
            is PartRule.Levels ->
                rule.fields
                    .filter { needsCheck(it.rule, policy) }
                    .map { check(it.rule as PartRule.Text, "$value.${it.name}") }
            is PartRule.Text -> if (needsCheck(rule, policy)) listOf(check(rule, value)) else emptyList()
            else -> emptyList()
        }

    /**
     * Statements that read the levels of a [PartRule.Levels] from [texts] (one `CharSequence` expression for each level, in order) into
     * [bind], then run [onValue]; [onInvalid] runs, and must leave, when a level is not exactly what the rule writes.
     */
    public fun readLevels(
        rule: PartRule.Levels,
        texts: List<String>,
        bind: String,
        policy: PartPolicy,
        onValue: CodeBlock,
        onInvalid: CodeBlock,
    ): CodeBlock {
        require(texts.size == rule.fields.size) { "${rule.fields.size} levels need ${rule.fields.size} texts, not ${texts.size}" }
        val b = CodeBlock.builder()
        rule.fields.forEachIndexed { i, level -> b.add(read(level.rule, texts[i], "${bind}Level$i", policy, CodeBlock.of(""), onInvalid)) }
        val arguments = rule.fields.mapIndexed { i, level -> CodeBlock.of("%N = %N", level.name, "${bind}Level$i") }
        b.addStatement("val %N = %T(%L)", bind, rule.declaration.toClassName(), arguments.joinToCode())
        return b.add(onValue).build()
    }

    /** Whether writing [rule] under [policy] has something to check: only text for a topic level. */
    public fun needsCheck(
        rule: PartRule,
        policy: PartPolicy,
    ): Boolean = rule is PartRule.Text && !policy.separatorsInText

    /** A `Boolean` expression: true when the value is fit to be written (not empty, no `/`, `+` or `#`). */
    public fun check(
        rule: PartRule.Text,
        value: String,
    ): CodeBlock = CodeBlock.of("%L(%L)", isPartText, held(rule, value))

    /**
     * Statements that read [text] (a `CharSequence` expression) as the part's value: [onValue] runs with the value bound to [bind],
     * [onInvalid] runs when [text] is not exactly what the rule writes, and must leave (return). Nothing is boxed and nothing is
     * null; a whole number is checked before it is parsed.
     */
    public fun read(
        rule: PartRule.Readable,
        text: String,
        bind: String,
        policy: PartPolicy,
        onValue: CodeBlock,
        onInvalid: CodeBlock,
    ): CodeBlock {
        val b = CodeBlock.builder()
        when (rule) {
            is PartRule.Decimal -> {
                val (min, max) = bounds(rule.bits)
                b.beginControlFlow("if (!%L(%L, %L, %L))", isDecimal, text, min, max).add(onInvalid).endControlFlow()
                val parsed = CodeBlock.of("%L(%L)", parseDecimal, text)
                val raw = if (rule.bits == 64) parsed else CodeBlock.of("%L.%L", parsed, narrow(rule.bits))
                b.addStatement("val %N = %L", bind, wrap(rule, raw))
            }
            is PartRule.Text -> {
                if (!policy.separatorsInText) b.beginControlFlow("if (!%L(%L))", isPartText, text).add(onInvalid).endControlFlow()
                if (policy.separatorsInText) b.beginControlFlow("if (%L.length == 0)", text).add(onInvalid).endControlFlow()
                b.addStatement("val %N = %L", bind, wrap(rule, CodeBlock.of("%L.toString()", text)))
            }
            is PartRule.EnumName -> {
                val enum = rule.declaration.toClassName()
                b.beginControlFlow("val %N = when (%L.toString())", bind, text)
                for (entry in rule.entries) b.addStatement("%S -> %L", entry, wrap(rule, CodeBlock.of("%T.%N", enum, entry)))
                b
                    .beginControlFlow("else ->")
                    .add(onInvalid)
                    .endControlFlow()
                    .endControlFlow()
            }
        }
        return b.add(onValue).build()
    }

    private fun narrow(bits: Int): String =
        if (bits == 32) {
            "toInt()"
        } else if (bits == 16) {
            "toShort()"
        } else {
            "toByte()"
        }

    private fun bounds(bits: Int): Pair<String, String> =
        when (bits) {
            8 -> "-128L" to "127L"
            16 -> "-32768L" to "32767L"
            32 -> "-2147483648L" to "2147483647L"
            else -> "Long.MIN_VALUE" to "Long.MAX_VALUE"
        }

    private fun wrap(
        rule: PartRule,
        inner: CodeBlock,
    ): CodeBlock {
        var out = inner
        for (w in rule.wrappers.asReversed()) out = CodeBlock.of("%T(%L)", w.declaration.toClassName(), out)
        return out
    }

    /** True when [rules] need [helpers] in the file. */
    public fun needsHelpers(
        rules: Collection<PartRule>,
        policy: PartPolicy,
    ): Boolean =
        rules
            .flatMap { if (it is PartRule.Levels) it.fields.map { f -> f.rule } else listOf(it) }
            .any { it is PartRule.Decimal || (it is PartRule.Text && !policy.separatorsInText) }

    /** The three file-private functions the generated reading and checking call. Written into a file once. */
    public fun helpers(): List<FunSpec> {
        if (runtime != null) return emptyList()
        val text = ParameterSpec.builder("text", CharSequence::class.asClassName()).build()
        val decimal =
            FunSpec
                .builder(isDecimalName)
                .visibility()
                .addParameter(text)
                .addParameter("min", Long::class)
                .addParameter("max", Long::class)
                .returns(Boolean::class)
                .addCode(
                    """
                    val n = text.length
                    if (n == 0 || n > 20) return false
                    var i = 0
                    val negative = text[0] == '-'
                    if (negative) {
                        i = 1
                        if (n == 1) return false
                    }
                    if (text[i] == '0') return n == i + 1 && !negative
                    var acc = 0L
                    while (i < n) {
                        val digit = text[i] - '0'
                        if (digit < 0 || digit > 9) return false
                        if (acc < (Long.MIN_VALUE + digit) / 10) return false
                        acc = acc * 10 - digit
                        i++
                    }
                    if (!negative && acc == Long.MIN_VALUE) return false
                    val value = if (negative) acc else -acc
                    return value in min..max
                    """.trimIndent(),
                ).build()
        val parse =
            FunSpec
                .builder(parseDecimalName)
                .visibility()
                .addParameter(text)
                .returns(Long::class)
                .addCode(
                    """
                    val negative = text[0] == '-'
                    var i = if (negative) 1 else 0
                    var acc = 0L
                    while (i < text.length) {
                        acc = acc * 10 - (text[i] - '0')
                        i++
                    }
                    return if (negative) acc else -acc
                    """.trimIndent(),
                ).build()
        val partText =
            FunSpec
                .builder(isPartTextName)
                .visibility()
                .addParameter(text)
                .returns(Boolean::class)
                .addCode(
                    """
                    if (text.length == 0) return false
                    for (c in text) if (c == '/' || c == '+' || c == '#') return false
                    return true
                    """.trimIndent(),
                ).build()
        return listOf(decimal, parse, partText)
    }

    /** The class a [PartRule]'s outermost value class is, or null when the type is not wrapped. */
    public fun wrapper(rule: PartRule): ClassName? =
        rule.wrappers
            .firstOrNull()
            ?.declaration
            ?.toClassName()
}
