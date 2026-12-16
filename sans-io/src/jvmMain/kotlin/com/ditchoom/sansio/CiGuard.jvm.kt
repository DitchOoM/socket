package com.ditchoom.sansio

internal actual fun runsOnCi(): Boolean = ciValueMeansCi(System.getenv().getOrElse("CI") { "" })
