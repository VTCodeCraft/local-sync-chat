package com.example.local_sync_chat

import android.os.Handler
import io.flutter.plugin.common.MethodChannel

// Each platform call has exactly one result, including on timeout or navigation.
internal class ProbeRequest(
    private val result: MethodChannel.Result,
    private val handler: Handler,
    onTimeout: () -> Unit,
) {
    var pending = true
        private set

    private val timeout = Runnable {
        fail("The connection test timed out. Try again with both apps open.")
        onTimeout()
    }

    init {
        handler.postDelayed(timeout, 15_000)
    }

    fun succeed(value: Any? = null) = finish { result.success(value) }

    fun fail(message: String) = finish { result.error("connection_test", message, null) }

    private inline fun finish(complete: () -> Unit) {
        if (!pending) return
        pending = false
        handler.removeCallbacks(timeout)
        complete()
    }
}
