package com.example.local_sync_chat

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

// The database is the durable queue. This object coordinates attempts on one
// authenticated session and leaves unacknowledged rows available after exit.
internal class ChatOutbox(
    private val executor: ScheduledThreadPoolExecutor,
    private val nextPending: () -> ChatMessage?,
    private val send: (ChatMessage) -> Unit,
    private val onProgress: (String?, String?) -> Unit,
    private val onConnectionError: () -> Unit,
) {
    @Volatile private var stopped = false
    private var currentId: String? = null
    private var attempts = 0
    private var timer: ScheduledFuture<*>? = null

    fun wake() = post {
        if (currentId == null) sendNext()
    }

    fun acknowledge(id: String) = post {
        if (currentId == id) {
            clearAttempt()
            sendNext()
        }
    }

    fun retry(id: String) = post {
        if (currentId == id && timer == null) {
            clearAttempt()
            sendNext()
        }
    }

    fun stop() {
        stopped = true
        try {
            executor.execute { timer?.cancel(false) }
        } catch (_: RejectedExecutionException) {
            // Activity shutdown already canceled the scheduler's delayed work.
        }
    }

    private fun clearAttempt() {
        timer?.cancel(false)
        timer = null
        currentId = null
        attempts = 0
    }

    private fun sendNext() {
        if (stopped) return
        try {
            val message = nextPending()
            if (message == null) {
                clearAttempt()
                onProgress(null, null)
                return
            }
            if (currentId != message.id) {
                clearAttempt()
                currentId = message.id
            }
            if (attempts == RETRY_SECONDS.size) {
                onProgress(message.id, "failed")
                return
            }

            onProgress(message.id, "sending")
            send(message)
            if (stopped) return
            timer = executor.schedule({
                timer = null
                sendNext()
            }, RETRY_SECONDS[attempts++], TimeUnit.SECONDS)
        } catch (_: Exception) {
            if (!stopped) onConnectionError()
        }
    }

    private fun post(action: () -> Unit) {
        if (stopped) return
        try {
            executor.execute { if (!stopped) action() }
        } catch (_: RejectedExecutionException) {
            // The message remains queued after activity shutdown.
        }
    }

    private companion object {
        val RETRY_SECONDS = longArrayOf(1, 2, 4, 8, 16)
    }
}
