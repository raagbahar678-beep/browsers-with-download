package com.example.controller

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

// Hands the pasted-text file to the browser apps. Each browser streams it from here.
class TextProvider : ContentProvider() {

    companion object {
        const val AUTH = "com.example.controller.textprovider"
        const val URI = "content://com.example.controller.textprovider/pasted.txt"

        fun file(ctx: Context): File {
            return File(ctx.filesDir, "pasted.txt")
        }
    }

    override fun onCreate(): Boolean {
        return true
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        val f = file(ctx)
        val cols: Array<String> = if (projection == null) {
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        } else {
            Array(projection.size) { projection[it] }
        }
        val c = MatrixCursor(cols)
        val row = arrayOfNulls<Any>(cols.size)
        for (k in cols.indices) {
            if (cols[k] == OpenableColumns.DISPLAY_NAME) row[k] = "pasted.txt"
            if (cols[k] == OpenableColumns.SIZE) row[k] = f.length()
        }
        c.addRow(row)
        return c
    }

    override fun getType(uri: Uri): String? {
        return "text/plain"
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: throw FileNotFoundException("no context")
        val f = file(ctx)
        if (!f.exists()) throw FileNotFoundException("no pasted text")
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        return null
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        return 0
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        return 0
    }
}
