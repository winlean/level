package sample

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

suspend fun fetchWithSafeCatch(shouldFail: Boolean): String? {
    return try {
        delay(1)
        if (shouldFail) throw IllegalStateException("boom")
        "ok"
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

suspend fun fetchWithEnsureActive(): String? {
    return try {
        delay(1)
        "ok"
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }
}

fun safeSplit(total: Int, parts: Int): Int {
    require(total >= 0 && parts > 0)
    val share = total / parts
    check(parts > 0)
    return share
}
