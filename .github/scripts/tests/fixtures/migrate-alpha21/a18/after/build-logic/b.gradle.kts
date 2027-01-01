kotlin.sourceSets.matching { it.name.endsWith("Test") }.configureEach {
    languageSettings.optIn("com.ditchoom.transport.tls.InsecureTlsApi")
}
