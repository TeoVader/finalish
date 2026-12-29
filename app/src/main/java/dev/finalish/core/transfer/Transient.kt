package dev.finalish.core.transfer

import java.io.FileNotFoundException
import java.io.IOException

/** Worth retrying later: the network dropped, the server failed (5xx) or asked us to slow down (429). */
internal fun Throwable.isTransient(): Boolean {
    if (this is retrofit2.HttpException) return code() >= 500 || code() == 429
    if (this !is IOException) return false
    val chain = generateSequence<Throwable>(this) { it.cause }.take(8)
    if (chain.any { it is FileNotFoundException || it.isStorageFull() }) return false
    return true
}

private fun Throwable.isStorageFull(): Boolean =
    message?.let { it.contains("ENOSPC", ignoreCase = true) || it.contains("No space left", ignoreCase = true) } == true
