package com.omnicam.pro.data

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File

/**
 * Guarda las capturas en la galería del sistema (MediaStore) para que
 * aparezcan en Google Photos / Galería, sin permisos de almacenamiento en
 * API 29+ (scoped storage).
 */
object MediaRepository {

    /** Copia [source] a Pictures/OmniCam y devuelve true si tuvo éxito. */
    fun saveImage(context: Context, source: File, mime: String = "image/jpeg"): Boolean {
        if (!source.exists()) return false
        val name = source.name
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveScoped(context, source, name, mime)
            } else {
                saveLegacy(context, source, name)
            }
        } catch (e: Exception) {
            android.util.Log.e("OmniCam/Media", "saveImage", e)
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveScoped(context: Context, source: File, name: String, mime: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/OmniCam")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = context.contentResolver.insert(collection, values) ?: return false
        context.contentResolver.openOutputStream(uri)?.use { out ->
            source.inputStream().use { input -> input.copyTo(out) }
        } ?: return false
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
        return true
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(context: Context, source: File, name: String): Boolean {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "OmniCam"
        ).apply { mkdirs() }
        val dest = File(dir, name)
        source.copyTo(dest, overwrite = true)
        return dest.exists()
    }

    /** Guarda un video MP4 en Movies/OmniCam. */
    fun saveVideo(context: Context, source: File): Boolean {
        if (!source.exists()) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, source.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/OmniCam")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val collection =
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val uri = context.contentResolver.insert(collection, values) ?: return false
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { it.copyTo(out) }
                } ?: return false
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
                true
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "OmniCam"
                ).apply { mkdirs() }
                source.copyTo(File(dir, source.name), overwrite = true)
                true
            }
        } catch (e: Exception) {
            android.util.Log.e("OmniCam/Media", "saveVideo", e)
            false
        }
    }
}
