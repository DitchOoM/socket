package com.ditchoom.ownership

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactoryToRendererMap
import org.jetbrains.kotlin.diagnostics.KtDiagnosticsContainer
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory
import org.jetbrains.kotlin.diagnostics.rendering.CommonRenderers.STRING
import org.jetbrains.kotlin.diagnostics.warning0
import org.jetbrains.kotlin.diagnostics.warning1
import org.jetbrains.kotlin.diagnostics.warning2

/** Warnings to the compiler, so that one run lists them all; check.init.gradle raises them to errors. `@Suppress` takes their names. */
internal object OwnershipErrors : KtDiagnosticsContainer() {
    val LAUNCH_WITHOUT_END by warning1<PsiElement, String>()
    val LOST_ON_CANCEL by warning2<PsiElement, String, String>()
    val SHIELD_RAISES by warning0<PsiElement>()
    val NOT_GIVEN_BACK by warning2<PsiElement, String, String>()
    val ATOMIC_START by warning0<PsiElement>()
    val UNDELIVERED_ELEMENT by warning1<PsiElement, String>()
    val FLOW_OF_TAKEN by warning1<PsiElement, String>()
    val UNDRAINED by warning1<PsiElement, String>()
    val TOLD_TOO_EARLY by warning1<PsiElement, String>()

    override fun getRendererFactory(): BaseDiagnosticRendererFactory = OwnershipMessages
}

internal object OwnershipMessages : BaseDiagnosticRendererFactory() {
    override val MAP by KtDiagnosticFactoryToRendererMap("Ownership") { map ->
        map.put(
            OwnershipErrors.LAUNCH_WITHOUT_END,
            "[LAUNCH_WITHOUT_END] This work owes an end ({0}) and never runs when its scope is over first. " +
                "Start it with startOwed, or in a coroutineScope of this function.",
            STRING,
        )
        map.put(
            OwnershipErrors.LOST_ON_CANCEL,
            "[LOST_ON_CANCEL] A caller cancelled during {1} never sees the {0} it made, and nobody ends it.",
            STRING,
            STRING,
        )
        map.put(
            OwnershipErrors.SHIELD_RAISES,
            "[SHIELD_RAISES] NonCancellable added to another context shields the block and not the way back: a cancelled caller gets " +
                "its cancellation here, and what follows is skipped. Write withContext(NonCancellable) '{' withContext(other) '{' ... '}' '}'.",
        )
        map.put(
            OwnershipErrors.NOT_GIVEN_BACK,
            "[NOT_GIVEN_BACK] ''{0}'' is neither ended nor handed on when this function {1}.",
            STRING,
            STRING,
        )
        map.put(
            OwnershipErrors.ATOMIC_START,
            "[ATOMIC_START] Work started with ATOMIC by hand says no end when its dispatcher refuses it. Use startOwed.",
        )
        map.put(
            OwnershipErrors.UNDELIVERED_ELEMENT,
            "[UNDELIVERED_ELEMENT] Nobody ends a {0} left in this channel, or handed to a receiver that was cancelled. " +
                "Give the channel an onUndeliveredElement that ends it, or keep what arrives in an Unclaimed.",
            STRING,
        )
        map.put(
            OwnershipErrors.FLOW_OF_TAKEN,
            "[FLOW_OF_TAKEN] A collector that is cancelled as this flow emits a {0} never sees it, and it is out of the channel already. " +
                "Give each one to a block, or let receiveAsFlow or consumeAsFlow emit them.",
            STRING,
        )
        map.put(
            OwnershipErrors.UNDRAINED,
            "[UNDRAINED] Nobody ends a {0} that still waits in this Unclaimed when its last taker is gone. " +
                "Close it at the end, poll what is left, and end each one.",
            STRING,
        )
        map.put(
            OwnershipErrors.TOLD_TOO_EARLY,
            "[TOLD_TOO_EARLY] A waiter was let go before ''{0}'' is written: on another thread it goes on at once and reads what stood there " +
                "before. Write first, then tell.",
            STRING,
        )
    }
}
