package com.example.local_sync_chat

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import io.flutter.plugin.common.MethodChannel
import java.io.File

class AttachmentProvider : FileProvider()

@Suppress("DEPRECATION") // FlutterActivity forwards the platform activity result.
internal class AttachmentPicker(private val activity: Activity) {
    private data class Pending(val result: MethodChannel.Result, val finish: (Uri?) -> Unit)
    private var pending: Pending? = null

    fun pick(result: MethodChannel.Result, chosen: (Uri) -> Unit) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
        }
        launch(intent, result) { uri -> if (uri == null) result.success(null) else chosen(uri) }
    }

    fun save(info: MediaInfo, result: MethodChannel.Result, chosen: (Uri) -> Unit) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = info.mime
            putExtra(Intent.EXTRA_TITLE, info.name)
        }
        launch(intent, result) { uri -> if (uri == null) result.success(null) else chosen(uri) }
    }

    fun open(file: File, info: MediaInfo, share: Boolean, result: MethodChannel.Result) {
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.attachments", file)
            val intent = Intent(if (share) Intent.ACTION_SEND else Intent.ACTION_VIEW).apply {
                if (share) {
                    type = info.mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                } else {
                    setDataAndType(uri, info.mime)
                }
                clipData = ClipData.newRawUri(info.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            launch(if (share) Intent.createChooser(intent, null) else intent, result) { result.success(null) }
        } catch (error: IllegalArgumentException) {
            result.error("attachment", "Could not open the saved file.", null)
        }
    }

    private fun launch(intent: Intent, result: MethodChannel.Result, finish: (Uri?) -> Unit) {
        if (pending != null) return result.error("attachment", "Another Android file window is open.", null)
        pending = Pending(result, finish)
        try {
            activity.startActivityForResult(intent, REQUEST)
        } catch (_: ActivityNotFoundException) {
            pending = null
            result.error("attachment", "Android could not find an app for this file action.", null)
        } catch (_: SecurityException) {
            pending = null
            result.error("attachment", "Android denied access to this file action.", null)
        }
    }

    fun deliver(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQUEST) return
        val callback = pending
        pending = null
        callback?.finish?.invoke(data?.data?.takeIf { resultCode == Activity.RESULT_OK && it.scheme == "content" })
    }

    fun dispose() {
        pending?.result?.success(null)
        pending = null
    }

    private companion object {
        const val REQUEST = 4101
    }
}
