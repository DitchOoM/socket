package com.ditchoom.transport

internal actual fun platformTranslations(): Translations = Translations.ByDns(platformHostResolver())
