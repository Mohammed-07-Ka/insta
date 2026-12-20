package com.arena.app

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID

/**
 * Receives blob:/data: download bytes from injected JavaScript in chunks and saves them through
 * MediaStore on Android 10+ (or directly to Downloads on older versions).
 */
class DownloadBridge(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Any()

    // Only tokens created here are accepted, so page JavaScript cannot start arbitrary downloads.
    private val issuedTokens = HashSet<String>()
    private var active: Download? = null

    private class Download(val token: String) {
        var stream: OutputStream? = null
        var mediaUri: Uri? = null
        var legacyFile: File? = null
        var displayName: String? = null
        var mimeType: String = "application/octet-stream"
        var savedToPublicDownloads: Boolean = false
        var hasError: Boolean = false
    }

    fun newToken(): String {
        val token = UUID.randomUUID().toString()
        synchronized(lock) { issuedTokens.add(token) }
        return token
    }

    @JavascriptInterface
    fun beginDownload(token: String, fileName: String?, mimeType: String?): Boolean {
        synchronized(lock) {
            if (token !in issuedTokens || active != null) return false
            val download = Download(token)
            val opened = try {
                val mime = normalizeMime(mimeType)
                val name = resolveFileName(fileName, mime)
                val opened = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    beginMediaStore(download, name, mime)
                } else {
                    beginLegacy(download, name)
                }
                if (opened) {
                    download.displayName = name
                    download.mimeType = mime
                    download.hasError = false
                    issuedTokens.remove(token)
                    active = download
                }
                opened
            } catch (e: Exception) {
                discard(download)
                false
            }
            return opened
        }
    }

    @JavascriptInterface
    fun appendChunk(token: String, base64Chunk: String?): Boolean {
        synchronized(lock) {
            val download = active?.takeIf { it.token == token } ?: return false
            val output = download.stream ?: return false
            return try {
                val bytes = Base64.decode(base64Chunk ?: "", Base64.DEFAULT)
                output.write(bytes)
                true
            } catch (e: Exception) {
                download.hasError = true
                false
            }
        }
    }

    @JavascriptInterface
    fun finishDownload(token: String) {
        val message: String
        synchronized(lock) {
            val download = active?.takeIf { it.token == token } ?: return
            val name = download.displayName ?: "download"
            var ok = !download.hasError && download.stream != null
            if (ok) {
                try {
                    download.stream?.flush()
                } catch (e: Exception) {
                    download.hasError = true
                    ok = false
                }
            }
            val success = ok && !download.hasError
            val wasPublic = download.savedToPublicDownloads
            if (success) finalize(download) else discard(download)
            active = null
            message = if (success) {
                if (wasPublic) "Saved to Downloads: $name" else "Saved to app downloads: $name"
            } else {
                "Download failed: $name"
            }
        }
        toast(message)
    }

    @JavascriptInterface
    fun cancelDownload(token: String) {
        synchronized(lock) {
            val download = active
            if (download != null && download.token == token) {
                discard(download)
                active = null
            } else {
                issuedTokens.remove(token)
            }
        }
    }

    @JavascriptInterface
    fun reportFailure(token: String, message: String?) {
        val wasTracked: Boolean
        synchronized(lock) {
            val download = active
            if (download != null && download.token == token) {
                discard(download)
                active = null
                wasTracked = true
            } else {
                wasTracked = issuedTokens.remove(token)
            }
        }
        if (!wasTracked) return
        val detail = message?.take(120)?.trim()
        toast(if (detail.isNullOrEmpty()) "Download failed" else "Download failed: $detail")
    }

    fun cancelAll() {
        synchronized(lock) {
            issuedTokens.clear()
            active?.let { discard(it) }
            active = null
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun beginMediaStore(download: Download, name: String, mime: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = appContext.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
        val output = try {
            resolver.openOutputStream(uri)
        } catch (e: Exception) {
            null
        }
        if (output == null) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            return false
        }
        download.mediaUri = uri
        download.stream = output
        download.savedToPublicDownloads = true
        return true
    }

    private fun beginLegacy(download: Download, name: String): Boolean {
        val canWritePublic = appContext.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        val dir = if (canWritePublic) {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        } else {
            appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return false
        }
        if (!dir.exists() && !dir.mkdirs()) return false
        val file = uniqueFile(dir, name)
        download.stream = FileOutputStream(file)
        download.legacyFile = file
        download.savedToPublicDownloads = canWritePublic
        return true
    }

    private fun finalize(download: Download) {
        val uri = download.mediaUri
        val file = download.legacyFile
        try {
            download.stream?.close()
        } catch (_: Exception) {
        }
        download.stream = null
        if (uri != null) {
            val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            try {
                appContext.contentResolver.update(uri, values, null, null)
            } catch (_: Exception) {
            }
        } else if (file != null && download.savedToPublicDownloads) {
            MediaScannerConnection.scanFile(appContext, arrayOf(file.absolutePath), arrayOf(download.mimeType), null)
        }
        download.mediaUri = null
        download.legacyFile = null
        download.displayName = null
        download.hasError = false
    }

    private fun discard(download: Download) {
        val uri = download.mediaUri
        val file = download.legacyFile
        try {
            download.stream?.close()
        } catch (_: Exception) {
        }
        download.stream = null
        if (uri != null) {
            try {
                appContext.contentResolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
        }
        if (file != null) {
            try {
                if (file.exists()) file.delete()
            } catch (_: Exception) {
            }
        }
        download.mediaUri = null
        download.legacyFile = null
        download.displayName = null
        download.savedToPublicDownloads = false
        download.hasError = false
    }

    private fun normalizeMime(raw: String?): String {
        val mime = raw?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
        return if (mime.matches(Regex("^[a-z0-9.+-]+/[a-z0-9.+-]+$"))) mime else "application/octet-stream"
    }

    private fun toast(message: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
        }
    }
}