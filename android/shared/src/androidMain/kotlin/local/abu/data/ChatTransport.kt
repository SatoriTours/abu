package local.abu.data

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException

// OkHttp wraps header EOF in IOException. Coroutine stack recovery can
// add another plain IOException. Never unwrap TLS or protocol failures.
internal actual fun transientHistoryTransport(failure: Exception): Boolean =
    generateSequence<Throwable>(failure) { if (it.javaClass == IOException::class.java) it.cause else null }
        .take(4)
        .any { it is EOFException || it is SocketException || it is SocketTimeoutException }
