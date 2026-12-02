package org.sipdroid.sipua

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/** Read-only ContentProvider for sharing recorded WAV call files. */
class SipRecordingProvider : ContentProvider() {

    companion object {
        fun uriFor(context: Context, file: File): Uri =
            Uri.parse("content://${context.packageName}.recordings/${Uri.encode(file.name)}")
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String = "audio/wav"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    @Throws(FileNotFoundException::class)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw FileNotFoundException("Read-only provider")
        }
        val ctx = context ?: throw FileNotFoundException("Missing context")
        val name = uri.lastPathSegment
            ?.takeIf { it.isNotBlank() && it.endsWith(".wav") && !it.contains('/') && !it.contains("..") }
            ?: throw FileNotFoundException("Invalid recording URI")
        val dir = File(ctx.filesDir, "recordings").canonicalFile
        val file = File(dir, name).canonicalFile
        if (file.parentFile != dir || !file.exists()) {
            throw FileNotFoundException("Recording not found")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }
}
