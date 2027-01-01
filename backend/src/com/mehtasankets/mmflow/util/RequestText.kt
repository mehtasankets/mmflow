package com.mehtasankets.mmflow.util

import io.ktor.application.ApplicationCall
import io.ktor.request.receive

// JSON is UTF-8 by default (RFC 8259), even when the Content-Type header has no
// charset parameter. Ktor's receiveText() falls back to ISO-8859-1 in that case,
// which turns a rupee sign into mojibake and breaks amount parsing.
suspend fun ApplicationCall.receiveUtf8Text(): String =
    receive<ByteArray>().toString(Charsets.UTF_8)
