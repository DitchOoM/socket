package org.example.app

import com.ditchoom.transport.ShutdownReport

fun nothingOpen(): ShutdownReport = ShutdownReport.Clean

fun given(): ShutdownReport {
    return ShutdownReport.Clean
}

fun lost(report: ShutdownReport): Boolean = report !is ShutdownReport.Clean || report is ShutdownReport.Clean

fun narrow(report: ShutdownReport.Clean): List<ShutdownReport.Clean> = listOf(report)
