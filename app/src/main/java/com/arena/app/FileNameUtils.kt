package com.arena.app

import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import java.io.File
import java.util.Locale

private val EXTENSION_MIME_MAP = mapOf(
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "png" to "image/png",
    "gif" to "image/gif",
    "webp" to "image/webp",
    "bmp" to "image/bmp",
    "heic" to "image/heic",
    "heif" to "image/heif",
    "svg" to "image/svg+xml",
    "avif" to "image/avif",
    "mp4" to "video/mp4",
    "m4v" to "video/mp4",
    "mov" to "video/quicktime",
    "webm" to "video/webm",
    "mkv" to "video/x-matroska",
    "3gp" to "video/3gpp",
    "mp3" to "audio/mpeg",
    "m4a" to "audio/mp4",
    "wav" to "audio/wav",
    "ogg" to "audio/ogg",
    "flac" to "audio/flac",
    "aac" to "audio/aac",
    "opus" to "audio/opus",
    "pdf" to "application/pdf",
    "txt" to "text/plain",
    "md" to "text/markdown",
    "csv" to "text/csv",
    "json" to "application/json",
    "xml" to "application/xml",
    "html" to "text/html",
    "htm" to "text/html",
    "css" to "text/css",
    "js" to "text/javascript",
    "ts" to "text/plain",
    "py" to "text/x-python",
    "java" to "text/x-java-source",
    "kt" to "text/plain",
    "zip" to "application/zip",
    "gz" to "application/gzip",
    "tar" to "application/x-tar",
    "rar" to "application/vnd.rar",
    "7z" to "application/x-7z-compressed",
    "doc" to "application/msword",
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xls" to "application/vnd.ms-excel",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "ppt" to "application/vnd.ms-powerpoint",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation"
)

fun mimeFromExtension(extension: String): String? {
    val ext = extension.lowercase(Locale.US).removePrefix(".")
    if (ext.isEmpty()) return null
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: EXTENSION_MIME_MAP[ext]
}

fun extensionForMime(mimeType: String?): String {
    val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
    if (mime.isEmpty()) return "bin"
    val preferred = when (mime) {
        "image/jpeg" -> "jpg"
        "image/svg+xml" -> "svg"
        "text/plain" -> "txt"
        "text/markdown" -> "md"
        "text/javascript", "application/javascript" -> "js"
        "application/json" -> "json"
        "application/pdf" -> "pdf"
        "video/mp4" -> "mp4"
        "video/quicktime" -> "mov"
        "audio/mpeg" -> "mp3"
        "audio/mp4", "audio/x-m4a" -> "m4a"
        "application/zip" -> "zip"
        "application/octet-stream" -> "bin"
        else -> null
    }
    if (preferred != null) return preferred
    val fromMap = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
    if (!fromMap.isNullOrBlank()) return fromMap
    return if (mime.startsWith("text/")) "txt" else "bin"
}

fun safeFileName(raw: String?): String {
    var name = (raw ?: "").substringAfterLast('/').substringAfterLast('\\')
    name = name.replace(Regex("[\\x00-\\x1F\\x7F]"), "")
        .replace(Regex("[\\\\/:*?\"<>|]"), "_")
        .trim()
        .trim('.')
    if (name.isEmpty()) name = "download"
    if (name.length > 140) {
        val dot = name.lastIndexOf('.')
        name = if (dot > 0 && name.length - dot <= 12) {
            name.substring(0, 140 - (name.length - dot)) + name.substring(dot)
        } else {
            name.substring(0, 140)
        }
    }
    return name.ifEmpty { "download" }
}

fun resolveFileName(fileName: String?, mimeType: String?): String {
    var name = safeFileName(fileName)
    if (!name.contains('.')) {
        name = "$name.${extensionForMime(mimeType)}"
    }
    return safeFileName(name)
}

fun suggestedDownloadName(url: String, contentDisposition: String?, mimeType: String?): String {
    val fromDisposition = if (!contentDisposition.isNullOrBlank()) {
        URLUtil.guessFileName("https://arena.ai/", contentDisposition, mimeType)
    } else {
        null
    }
    val guessed = if (url.startsWith("data:") || url.startsWith("blob:")) {
        null
    } else {
        URLUtil.guessFileName(url, contentDisposition, mimeType)
    }
    val candidate = listOf(fromDisposition, guessed)
        .firstOrNull { !it.isNullOrBlank() && it != "download" && it != "download.bin" }
    val base = if (candidate.isNullOrBlank()) "arena-download-${System.currentTimeMillis()}" else candidate
    return safeFileName(base)
}

fun uniqueFile(dir: File, fileName: String): File {
    var candidate = File(dir, fileName)
    if (!candidate.exists()) return candidate
    val dot = fileName.lastIndexOf('.')
    val stem = if (dot > 0) fileName.substring(0, dot) else fileName
    val ext = if (dot > 0) fileName.substring(dot) else ""
    var index = 1
    while (candidate.exists() && index < 10000) {
        candidate = File(dir, "$stem ($index)$ext")
        index++
    }
    return candidate
}