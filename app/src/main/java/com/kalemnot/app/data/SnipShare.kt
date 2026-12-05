package com.kalemnot.app.data

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File

/** Alan seçerek alınan ekran görüntüsünü paylaşma, panoya kopyalama ve galeriye kaydetme. */
object SnipShare {
    private fun uriOf(ctx: Context, f: File): Uri =
        FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)

    fun share(ctx: Context, f: File) {
        val uri = uriOf(ctx, f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "Görüntüyü paylaş")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(chooser)
    }

    fun copy(ctx: Context, f: File): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newUri(ctx.contentResolver, "KalemNot görüntü", uriOf(ctx, f))
            cm.setPrimaryClip(clip)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Android 10 ve üstünde izin gerektirmeden Resimler/KalemNot klasörüne kaydeder. */
    fun canSaveToGallery(): Boolean = Build.VERSION.SDK_INT >= 29

    fun saveToGallery(ctx: Context, f: File): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, f.name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/KalemNot")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val r = ctx.contentResolver
            val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            r.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            r.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            false
        }
    }
}
