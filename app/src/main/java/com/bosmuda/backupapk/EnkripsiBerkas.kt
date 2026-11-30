package com.bosmuda.backupapk

import android.util.Base64
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Enkripsi untuk jalur Wi-Fi (HTTP di jaringan lokal).
 *
 * - Pengirim membuat kode pasangan acak (8 karakter) dan salt acak.
 * - Kunci AES-256 diturunkan dari kode + salt memakai PBKDF2-HMAC-SHA256 (200.000 putaran).
 *   Kode tidak pernah dikirim sebagai kunci. Kode hanya dibawa lewat layar atau QR code.
 * - Token alamat diturunkan dari kode, jadi penerima yang tidak punya kode tidak bisa mengambil daftar berkas.
 * - File dipecah per 64 KB dan tiap potongan dienkripsi AES-256-GCM. Nonce = nomor berkas (4 byte)
 *   + nomor potongan (8 byte). Penanda potongan terakhir ikut diautentikasi, jadi file terpotong ketahuan.
 *
 * Potongan yang lebih pendek dari 64 KB (bisa kosong) selalu jadi potongan terakhir.
 */
object EnkripsiBerkas {

    const val UKURAN_POTONGAN = 64 * 1024
    const val TAG_BYTES = 16
    const val ENC_POTONGAN = UKURAN_POTONGAN + TAG_BYTES
    const val PANJANG_KODE = 8

    private const val ALGORITMA = "AES/GCM/NoPadding"
    private const val PBKDF2_PUTARAN = 200_000
    // Tanpa karakter yang mudah tertukar (0, O, 1, I, L) supaya enak dibaca dan diketik
    private const val ALFABET_KODE = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    private val pengaturBase64 = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    private val acak = SecureRandom()

    fun kodeBaru(): String = buildString {
        repeat(PANJANG_KODE) { append(ALFABET_KODE[acak.nextInt(ALFABET_KODE.length)]) }
    }

    /** Membuang spasi dan tanda hubung, lalu mengubah huruf jadi besar. */
    fun kodeBersih(teks: String): String = teks.uppercase().filter { it.isLetterOrDigit() }

    /** Kode yang ditampilkan dibagi dua potong supaya mudah dibaca, misalnya ABCD-EFGH. */
    fun tampilKode(kode: String): String = kode.chunked(4).joinToString("-")

    /** Token untuk alamat. Penerima menghitungnya sendiri dari kode yang diketik. */
    fun tokenDariKode(kode: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("token:$kode".toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(12)

    fun saltBaru(): ByteArray = ByteArray(16).also { acak.nextBytes(it) }

    fun saltKeTeks(salt: ByteArray): String = Base64.encodeToString(salt, pengaturBase64)

    /** Mengubah teks dari pengirim kembali jadi salt. Mengembalikan null kalau teksnya rusak. */
    fun teksKeSalt(teks: String): ByteArray? = try {
        Base64.decode(teks.trim(), pengaturBase64).takeIf { it.size == 16 }
    } catch (e: IllegalArgumentException) {
        null
    }

    /** Kunci AES-256 dari kode dan salt. Proses ini lambat dengan sengaja, supaya tebakan kode sulit. */
    fun kunciDariKode(kode: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(kode.toCharArray(), salt, PBKDF2_PUTARAN, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    /** Ukuran hasil enkripsi dari berkas asli. Setiap potongan menambah tag 16 byte. */
    fun ukuranTerenkripsi(ukuranAsli: Long): Long =
        ukuranAsli + (ukuranAsli / UKURAN_POTONGAN + 1) * TAG_BYTES

    private fun nonce(nomorBerkas: Int, nomorPotongan: Long): ByteArray {
        val n = ByteArray(12)
        for (i in 0 until 4) n[i] = (nomorBerkas ushr (24 - 8 * i)).toByte()
        for (i in 0 until 8) n[4 + i] = (nomorPotongan ushr (56 - 8 * i)).toByte()
        return n
    }

    private fun cipher(mode: Int, kunci: ByteArray, nomorBerkas: Int, nomorPotongan: Long, terakhir: Boolean): Cipher {
        val c = Cipher.getInstance(ALGORITMA)
        c.init(mode, SecretKeySpec(kunci, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce(nomorBerkas, nomorPotongan)))
        c.updateAAD(byteArrayOf(if (terakhir) 1.toByte() else 0.toByte()))
        return c
    }

    /** Membaca sampai buffer penuh, atau sampai aliran habis. Mengembalikan jumlah byte yang terbaca. */
    fun bacaPenuh(masuk: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = masuk.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    /** Melewati [jumlah] byte di awal aliran. Dipakai saat transfer dilanjutkan. */
    fun lewati(masuk: InputStream, jumlah: Long) {
        var sisa = jumlah
        while (sisa > 0) {
            val s = masuk.skip(sisa)
            if (s > 0) {
                sisa -= s
            } else {
                if (masuk.read() < 0) throw IllegalStateException("berkas lebih pendek dari posisi lanjut")
                sisa--
            }
        }
    }

    /**
     * Mengenkripsi [masuk] ke [keluar], mulai dari potongan ke-[mulaiPotongan].
     * [saatBaca] dipanggil setelah tiap potongan, dengan jumlah byte asli yang sudah dibaca
     * dihitung dari awal berkas.
     */
    fun enkripsiAliran(
        masuk: InputStream,
        keluar: OutputStream,
        kunci: ByteArray,
        nomorBerkas: Int,
        mulaiPotongan: Long,
        saatBaca: (Long) -> Unit,
    ) {
        val buf = ByteArray(UKURAN_POTONGAN)
        var nomor = mulaiPotongan
        var total = mulaiPotongan * UKURAN_POTONGAN
        while (true) {
            val n = bacaPenuh(masuk, buf)
            val terakhir = n < UKURAN_POTONGAN
            keluar.write(cipher(Cipher.ENCRYPT_MODE, kunci, nomorBerkas, nomor, terakhir).doFinal(buf, 0, n))
            total += n
            saatBaca(total)
            nomor++
            if (terakhir) return
        }
    }

    /**
     * Mendekripsi [masuk] ke [keluar], mulai dari potongan ke-[mulaiPotongan].
     * Dilempar error kalau ada potongan yang rusak atau aliran terpotong.
     * [saatTulis] dipanggil setelah tiap potongan tersimpan, dengan jumlah byte asli yang sudah tersimpan
     * dihitung dari awal berkas.
     */
    fun dekripsiAliran(
        masuk: InputStream,
        keluar: OutputStream,
        kunci: ByteArray,
        nomorBerkas: Int,
        mulaiPotongan: Long,
        saatTulis: (Long) -> Unit,
    ) {
        val buf = ByteArray(ENC_POTONGAN)
        var nomor = mulaiPotongan
        var total = mulaiPotongan * UKURAN_POTONGAN
        while (true) {
            val n = bacaPenuh(masuk, buf)
            if (n == 0) throw IllegalStateException("berkas terpotong di tengah jalan")
            val terakhir = n < ENC_POTONGAN
            val asli = cipher(Cipher.DECRYPT_MODE, kunci, nomorBerkas, nomor, terakhir).doFinal(buf, 0, n)
            keluar.write(asli)
            total += asli.size
            saatTulis(total)
            nomor++
            if (terakhir) return
        }
    }
}
