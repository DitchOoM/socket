package com.ditchoom.ownership

import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.cfa.FirControlFlowChecker
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.DeclarationCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.ExpressionCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirPropertyAccessExpressionChecker
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter
import java.io.File

internal const val PLUGIN_ID = "com.ditchoom.ownership"
private val RULES = CompilerConfigurationKey<String>("the file that names the owned types and the allowed launches")
private val NOTE = CompilerConfigurationKey<String>("a file to write when the checkers are loaded")

class OwnershipOptions : CommandLineProcessor {
    override val pluginId = PLUGIN_ID
    override val pluginOptions =
        listOf(
            CliOption("rules", "<path>", "ownership.txt", required = true),
            CliOption("note", "<path>", "a file to write when the checkers are loaded", required = false),
        )

    override fun processOption(
        option: AbstractCliOption,
        value: String,
        configuration: CompilerConfiguration,
    ) = configuration.put(if (option.optionName == "note") NOTE else RULES, value)
}

class OwnershipRegistrar : CompilerPluginRegistrar() {
    override val pluginId = PLUGIN_ID
    override val supportsK2 = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val rules = Rules.read(File(configuration.get(RULES) ?: return))
        FirExtensionRegistrarAdapter.registerExtension(Checkers(rules))
        configuration.get(NOTE)?.let { File(it).writeText("checked\n") }
    }
}

private class Checkers(
    private val rules: Rules,
) : FirExtensionRegistrar() {
    override fun ExtensionRegistrarContext.configurePlugin() {
        +{ session: FirSession -> OwnershipCheckers(session, rules) }
        registerDiagnosticContainers(OwnershipErrors)
    }
}

private class OwnershipCheckers(
    session: FirSession,
    rules: Rules,
) : FirAdditionalCheckersExtension(session) {
    private val known = Known(session, rules)

    override val expressionCheckers =
        object : ExpressionCheckers() {
            override val functionCallCheckers: Set<FirFunctionCallChecker> = 
                setOf(LaunchChecker(known), LostOnCancelChecker(known), ChannelChecker(known), FlowChecker(known), UnclaimedChecker(known))
            override val propertyAccessExpressionCheckers: Set<FirPropertyAccessExpressionChecker> = setOf(AtomicStartChecker(known))
        }
    override val declarationCheckers =
        object : DeclarationCheckers() {
            override val controlFlowAnalyserCheckers: Set<FirControlFlowChecker> = setOf(GiveBackChecker(known), ToldTooEarlyChecker(known, session))
        }
}
