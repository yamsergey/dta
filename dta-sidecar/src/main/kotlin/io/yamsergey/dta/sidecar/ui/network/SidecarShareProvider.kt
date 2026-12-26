package io.yamsergey.dta.sidecar.ui.network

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

/**
 * Serves the files Share made (a HAR, or text too large for the share intent) from the sidecar's own cache to the app the person picks, read only and one
 * file at a time through a granted URI. Not exported; the sidecar adds nothing of this to the app's process.
 */
class SidecarShareProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = uri.lastPathSegment.orEmpty().let {
        if (it.endsWith(".har")) "application/json" else if (it.endsWith(".txt")) "text/plain" else "application/octet-stream"
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read only")
        val file = fileOf(context ?: throw FileNotFoundException("no context"), uri) ?: throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val file = fileOf(context ?: return null, uri) ?: return null
        val columns = (projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        return MatrixCursor(columns).apply {
            addRow(columns.map { if (it == OpenableColumns.SIZE) file.length() else file.name })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        /** Where Share puts its files. */
        fun directory(context: Context): File = File(context.cacheDir, "dta-share")

        fun authority(context: Context): String = context.packageName + ".dta-sidecar-share"

        fun uriOf(context: Context, file: File): Uri = Uri.Builder().scheme("content").authority(authority(context)).appendPath(file.name).build()

        /** The file a URI names inside [directory], or null: a name with a path in it never leaves the folder. */
        fun fileOf(context: Context, uri: Uri): File? {
            val name = uri.lastPathSegment ?: return null
            if (name.contains('/') || name.contains("..")) return null
            return File(directory(context), name).takeIf { it.isFile }
        }
    }
}
