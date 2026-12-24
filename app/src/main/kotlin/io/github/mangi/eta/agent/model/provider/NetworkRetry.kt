package io.github.mangi.eta.agent.model.provider

import java.io.IOException
import java.io.InterruptedIOException
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Bounded retry with exponential backoff for a request that has not started delivering a body yet:
 * a connection failure, an HTTP 5xx or 429 is retried after [BACKOFF_MS] (300 ms, 800 ms, 2 s),
 * so a tiny network drop does not end a voice conversation. A response that is handed to the caller
 * is never replayed.
 */
internal object NetworkRetry {
    val BACKOFF_MS = longArrayOf(300L, 800L, 2_000L)

    fun isRetryableStatus(code: Int): Boolean = code == 429 || code in 500..599

    /**
     * Executes [request] on [client], retrying up to [BACKOFF_MS].size times. [register] lets the
     * caller cancel the in-flight call; [isCancelled] stops waiting between attempts; [sleep] waits.
     */
    fun execute(
        client: OkHttpClient,
        request: Request,
        register: (Call) -> AutoCloseable = { AutoCloseable { } },
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        backoffMs: LongArray = BACKOFF_MS,
        onRetry: (attempt: Int, reason: String) -> Unit = { _, _ -> },
    ): Response {
        var attempt = 0
        while (true) {
            val call = client.newCall(request)
            val binding = register(call)
            val response = try {
                call.execute()
            } catch (failure: IOException) {
                binding.close()
                if (failure is InterruptedIOException && isCancelled()) throw failure
                if (call.isCanceled() || isCancelled() || attempt >= backoffMs.size) throw failure
                onRetry(attempt + 1, failure.javaClass.simpleName)
                sleep(backoffMs[attempt++])
                continue
            }
            binding.close()
            if (isRetryableStatus(response.code) && attempt < backoffMs.size && !isCancelled()) {
                val delay = retryAfterMs(response)?.coerceAtMost(MAX_RETRY_AFTER_MS) ?: backoffMs[attempt]
                response.close()
                onRetry(attempt + 1, "HTTP ${response.code}")
                attempt++
                sleep(delay)
                continue
            }
            return response
        }
    }

    private fun retryAfterMs(response: Response): Long? =
        response.header("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.times(1_000L)

    private const val MAX_RETRY_AFTER_MS = 2_000L
}
