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
    val token: String = UUID.randomUUID().toString()

    private var stream: OutputStream? = null
    private var mediaUri: Uri? = null
    private var legacyFile: File? = null
    private var displayName: String? = null
    private var mimeType: String = "application/octet-stream"
    private var savedToPublicDownloads: Boolean = false
    private var hasError: Boolean = false

    @JavascriptInterface
    fun beginDownload(token: String, fileName: String?, mimeType: String?): Boolean {
        if (token != this.token) return false
        synchronized(this) {
            discardLocked()
            return try {
                val mime = normalizeMime(mimeType)
                val name = resolveFileName(fileName, mime)
                val opened = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    beginMediaStore(name, mime)
                } else {
                    beginLegacy(name)
                }
                if (opened) {
                    displayName = name
                    this.mimeType = mime
                    hasError = false
                }
                opened
            } catch (e: Exception) {
                discardLocked()
                false
            }
        }
    }

    @JavascriptInterface
    fun appendChunk(token: String, base64Chunk: String?): Boolean {
        if (token != this.token) return false
        synchronized(this) {
            val output = stream ?: return false
            return try {
                val bytes = Base64.decode(base64Chunk ?: "", Base64.DEFAULT)
                output.write(bytes)
                true
            } catch (e: Exception) {
                hasError = true
                false
            }
        }
    }

    @JavascriptInterface
    fun finishDownload(token: String) {
        if (token != this.token) return
        val message: String
        synchronized(this) {
            val name = displayName ?: "download"
            var ok = !hasError && stream != null
            if (ok) {
                try {
                    stream?.flush()
                } catch (e: Exception) {
                    hasError = true
                    ok = false
                }
            }
            val success = ok && !hasError
            val wasPublic = savedToPublicDownloads
            if (success) finalizeLocked() else discardLocked()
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
        if (token != this.token) return
        synchronized(this) { discardLocked() }
    }

    @JavascriptInterface
    fun reportFailure(token: String, message: String?) {
        if (token != this.token) return
        synchronized(this) { discardLocked() }
        val detail = message?.take(120)?.trim()
        toast(if (detail.isNullOrEmpty()) "Download failed" else "Download failed: $detail")
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun beginMediaStore(name: String, mime: String): Boolean {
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
        mediaUri = uri
        stream = output
        savedToPublicDownloads = true
        return true
    }

    private fun beginLegacy(name: String): Boolean {
        val canWritePublic = appContext.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        val dir = if (canWritePublic) {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        } else {
            appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return false
        }
        if (!dir.exists() && !dir.mkdirs()) return false
        val file = uniqueFile(dir, name)
        stream = FileOutputStream(file)
        legacyFile = file
        savedToPublicDownloads = canWritePublic
        return true
    }

    private fun finalizeLocked() {
        val uri = mediaUri
        val file = legacyFile
        try {
            stream?.close()
        } catch (_: Exception) {
        }
        stream = null
        if (uri != null) {
            val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            try {
                appContext.contentResolver.update(uri, values, null, null)
            } catch (_: Exception) {
            }
        } else if (file != null && savedToPublicDownloads) {
            MediaScannerConnection.scanFile(appContext, arrayOf(file.absolutePath), arrayOf(mimeType), null)
        }
        mediaUri = null
        legacyFile = null
        displayName = null
        hasError = false
    }

    private fun discardLocked() {
        val uri = mediaUri
        val file = legacyFile
        try {
            stream?.close()
        } catch (_: Exception) {
        }
        stream = null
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
        mediaUri = null
        legacyFile = null
        displayName = null
        savedToPublicDownloads = false
        hasError = false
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