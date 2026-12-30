package com.ditchoom.http.h3

import com.ditchoom.http.h3.client.Http3GoAway

/** What a client's `goAway` is after a GOAWAY that names stream [id]. */
internal fun goAwayOf(id: Long): Http3GoAway = Http3GoAway.Received(GoAwayId(id))
