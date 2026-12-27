package com.ditchoom.http

/** A [ContentOutlet] was used outside the [MessageContent.writeTo] call that lent it, on HTTP/1.1 and on HTTP/2. */
@ExperimentalHttpApi
public class NoExchangeOutlet : IllegalStateException() {
    override fun toString(): String = "NoExchangeOutlet"
}
