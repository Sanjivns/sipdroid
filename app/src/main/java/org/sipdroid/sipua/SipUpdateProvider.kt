package org.sipdroid.sipua

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** Read-only ContentProvider serving downloaded update APKs to the Android package installer. */
class SipUpdateProvider : ContentProvider() {

    companion object {
        fun uriFor(context: Context, file: File): Uri =
            Uri.parse("content://${context.packageName}.updates/${Uri.encode(file.name)}")
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "application/vnd.android.package-archive"

    private fun resolveApkFile(uri: Uri): File? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment
            ?.takeIf { it.isNotBlank() && it.endsWith(".apk") && !it.contains('/') && !it.contains("..") }
            ?: return null
        val dir = File(ctx.cacheDir, "updates").canonicalFile
        val file = File(dir, name).canonicalFile
        if (file.parentFile != dir || !file.exists()) return null
        return file
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val file = resolveApkFile(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val resultCols = ArrayList<String>(cols.size)
        val values = ArrayList<Any>(cols.size)
        for (col in cols) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> {
                    resultCols.add(OpenableColumns.DISPLAY_NAME)
                    values.add(file.name)
                }
                OpenableColumns.SIZE -> {
                    resultCols.add(OpenableColumns.SIZE)
                    values.add(file.length())
                }
            }
        }
        if (resultCols.isEmpty()) {
            resultCols.add(OpenableColumns.DISPLAY_NAME)
            values.add(file.name)
            resultCols.add(OpenableColumns.SIZE)
            values.add(file.length())
        }
        return MatrixCursor(resultCols.toTypedArray(), 1).apply {
            addRow(values.toTypedArray())
        }
    }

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
        val file = resolveApkFile(uri) ?: throw FileNotFoundException("Update APK not found")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }
}
