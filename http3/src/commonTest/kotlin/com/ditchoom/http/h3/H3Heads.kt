package com.ditchoom.http.h3

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.sansio.Fields

/** The head a test handler answers with: [status] and [fields] on HTTP/3. */
internal fun h3Head(
    status: Status,
    fields: Fields = Fields.Empty,
): ResponseHead = ResponseHead(status, HttpVersion.Http3, fields)
