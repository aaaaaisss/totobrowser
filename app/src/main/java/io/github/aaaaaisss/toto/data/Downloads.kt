package io.github.aaaaaisss.toto.data

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment

/**
 * ダウンロード要求。旧ねこぶらうざの BrowserDownloadRequest を最小化して再利用。
 * 高速分割ダウンロード（WorkManager依存）は持ち込まず、OS DownloadManager へ委譲する。
 */
data class DownloadRequest(
    val url: String,
    val fileName: String,
    val mimeType: String,
    val userAgent: String,
    val cookie: String?,
    val referer: String?,
)

object Downloads {

    /**
     * https のみ受け付ける（旧実装の SecureDownloadListener と同じ方針）。
     * @return DownloadManager の id。受け付けなければ null。
     */
    fun enqueue(context: Context, request: DownloadRequest): Long? {
        if (!request.url.startsWith("https://")) return null
        val downloadRequest = DownloadManager.Request(Uri.parse(request.url)).apply {
            request.mimeType.takeIf { it.isNotBlank() }?.let(::setMimeType)
            setTitle(request.fileName)
            setDescription("ととぶらうざからのダウンロード")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, request.fileName)
            addRequestHeader("User-Agent", request.userAgent)
            request.cookie?.takeIf { it.isNotBlank() }?.let { addRequestHeader("Cookie", it) }
            request.referer?.takeIf { it.startsWith("https://") }?.let { addRequestHeader("Referer", it) }
        }
        val manager = context.applicationContext
            .getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return manager.enqueue(downloadRequest)
    }
}
