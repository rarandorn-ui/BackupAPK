package com.bosmuda.backupapk

import android.webkit.MimeTypeMap

/** Fungsi kecil untuk berkas apa saja, bukan hanya APK. */
object BerkasUtil {

    /** Tipe MIME dari nama berkas. Kalau tidak dikenal, dipakai tipe umum. */
    fun mimeDari(nama: String): String {
        val ext = nama.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "apk" -> "application/vnd.android.package-archive"
            "apks", "" -> "application/octet-stream"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }

    /** Membuang karakter yang tidak boleh ada di nama file. */
    fun namaAman(nama: String): String = nama.replace(Regex("[\\\\/:*?\"<>|]"), "_")
}
