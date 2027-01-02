package com.ditchoom.http.h3.webtransport

import com.ditchoom.outcome.getOrElse
import com.ditchoom.webtransport.WebTransportCloseText

/** A close text a test sends: the tests' texts are short and well-formed, so a refusal is a test bug. */
internal fun said(text: String): WebTransportCloseText = WebTransportCloseText.of(text).getOrElse { error("a test text was refused: $it") }
