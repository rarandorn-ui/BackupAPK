package com.bosmuda.backupapk

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.widget.doAfterTextChanged
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : ComponentActivity() {

    /** Satu aplikasi yang bisa dicadangkan. [sumber] berisi jalur semua file APK-nya. */
    private data class AplikasiItem(
        val nama: String,
        val paket: String,
        val sumber: List<String>,
    )

    private val main = Handler(Looper.getMainLooper())

    private lateinit var rgTujuan: RadioGroup
    private lateinit var rbInternal: RadioButton
    private lateinit var rbSd: RadioButton
    private lateinit var tvFolder: TextView
    private lateinit var etCari: EditText
    private lateinit var tvStatus: TextView
    private lateinit var listApp: ListView
    private lateinit var btnPilihFolder: Button
    private lateinit var btnCadangkan: Button
    private lateinit var btnKirimCepat: Button
    private lateinit var btnTerimaCepat: Button
    private lateinit var btnBagikan: Button
    private lateinit var btnPilihBerkas: Button
    private lateinit var btnDukung: Button
    private lateinit var adapterList: ArrayAdapter<String>

    // Semua aplikasi, dan hasil pencarian yang sedang ditampilkan
    private var daftar: List<AplikasiItem> = emptyList()
    private var tampil: List<AplikasiItem> = emptyList()

    // Nama paket yang dicentang. Tetap tersimpan walaupun daftarnya sedang disaring.
    private val dicentang = mutableSetOf<String>()

    // Folder tujuan dipilih terpisah untuk memori internal dan kartu SD
    private var folderInternal: Uri? = null
    private var folderSd: Uri? = null

    // Dicatat saat tombol pilih folder ditekan, supaya hasil pemilihan masuk ke tujuan yang benar
    private var sedangPilihSd = false
    private var sedangJalan = false

    // Pemilih folder sistem. Bisa dipakai untuk memori internal maupun kartu SD.
    private val pilihFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            // Izin tidak bisa disimpan permanen, tetap lanjut untuk sesi ini
        }

        val kunci = if (sedangPilihSd) KUNCI_SD else KUNCI_INTERNAL
        getSharedPreferences(PREF, MODE_PRIVATE)
            .edit()
            .putString(kunci, uri.toString())
            .apply()

        if (sedangPilihSd) folderSd = uri else folderInternal = uri
        tampilkanFolder()
    }

    // Pemilih berkas untuk "Pilih file APK": satu atau lebih file dari penyimpanan HP
    private val pilihBerkas = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) tanyaSimpanTerima(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rgTujuan = findViewById(R.id.rgTujuan)
        rbInternal = findViewById(R.id.rbInternal)
        rbSd = findViewById(R.id.rbSd)
        tvFolder = findViewById(R.id.tvFolder)
        etCari = findViewById(R.id.etCari)
        tvStatus = findViewById(R.id.tvStatus)
        listApp = findViewById(R.id.listApp)
        btnPilihFolder = findViewById(R.id.btnPilihFolder)
        btnCadangkan = findViewById(R.id.btnCadangkan)
        btnKirimCepat = findViewById(R.id.btnKirimCepat)
        btnTerimaCepat = findViewById(R.id.btnTerimaCepat)
        btnBagikan = findViewById(R.id.btnBagikan)
        btnPilihBerkas = findViewById(R.id.btnPilihBerkas)
        btnDukung = findViewById(R.id.btnDukung)

        listApp.choiceMode = ListView.CHOICE_MODE_MULTIPLE
        adapterList = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, mutableListOf<String>())
        listApp.adapter = adapterList

        // Mencatat centang ke daftar paket, supaya tidak hilang saat daftar disaring
        listApp.setOnItemClickListener { _, _, posisi, _ ->
            val paket = tampil.getOrNull(posisi)?.paket ?: return@setOnItemClickListener
            if (listApp.isItemChecked(posisi)) dicentang.add(paket) else dicentang.remove(paket)
            perbaruiStatus()
        }

        etCari.doAfterTextChanged { terapkanPencarian() }

        val prefs = getSharedPreferences(PREF, MODE_PRIVATE)
        folderInternal = prefs.getString(KUNCI_INTERNAL, null)?.let { Uri.parse(it) }
        folderSd = prefs.getString(KUNCI_SD, null)?.let { Uri.parse(it) }
        tampilkanFolder()

        rgTujuan.setOnCheckedChangeListener { _, _ -> tampilkanFolder() }
        btnPilihFolder.setOnClickListener {
            sedangPilihSd = rbSd.isChecked
            pilihFolder.launch(folderAktif())
        }
        btnCadangkan.setOnClickListener { cadangkan() }
        btnKirimCepat.setOnClickListener { kirimCepat() }
        btnTerimaCepat.setOnClickListener { terimaCepat() }
        btnBagikan.setOnClickListener { kirimLewatAplikasiLain() }
        btnPilihBerkas.setOnClickListener { pilihBerkas.launch(arrayOf("*/*")) }
        btnDukung.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(LINK_DUKUNG)))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, "Tidak ada browser untuk membuka link", Toast.LENGTH_SHORT).show()
            }
        }

        // Kalau aplikasi ini dibuka lewat menu Bagikan dari aplikasi lain, langsung tawarkan simpan
        val masuk = ambilBerkasDariIntent()
        if (masuk.isNotEmpty()) main.post { tanyaSimpanTerima(masuk) }

        muatDaftarAplikasi()
    }

    /** Folder tujuan yang sedang dipilih di pilihan "Simpan ke". */
    private fun folderAktif(): Uri? = if (rbSd.isChecked) folderSd else folderInternal

    private fun namaTujuan(): String = if (rbSd.isChecked) "kartu SD" else "memori internal"

    private fun tampilkanFolder() {
        val uri = folderAktif()
        tvFolder.text = if (uri == null) {
            if (rbSd.isChecked) {
                "Folder di kartu SD belum dipilih. Di pemilih folder, pilih kartu SD dari menu samping."
            } else {
                "Folder di memori internal belum dipilih"
            }
        } else {
            val nama = try {
                DocumentFile.fromTreeUri(this, uri)?.name
            } catch (e: Exception) {
                null
            }
            "Folder di ${namaTujuan()}: ${nama ?: "(tidak diketahui)"}"
        }
    }

    /** Mengambil daftar aplikasi pengguna (bukan aplikasi bawaan HP) di latar belakang. */
    private fun muatDaftarAplikasi() {
        tvStatus.text = "Memuat daftar aplikasi..."
        Thread {
            val pm = packageManager
            val hasil = pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 && it.packageName != packageName }
                .map { info ->
                    val sumber = mutableListOf(info.sourceDir)
                    info.splitSourceDirs?.forEach { sumber.add(it) }
                    AplikasiItem(
                        nama = pm.getApplicationLabel(info).toString(),
                        paket = info.packageName,
                        sumber = sumber,
                    )
                }
                .sortedBy { it.nama.lowercase() }

            main.post {
                daftar = hasil
                terapkanPencarian()
            }
        }.start()
    }

    /** Menyaring daftar sesuai isi kolom cari, lalu memasang kembali centang yang sudah ada. */
    private fun terapkanPencarian() {
        val kata = etCari.text?.toString()?.trim()?.lowercase().orEmpty()
        tampil = if (kata.isEmpty()) {
            daftar
        } else {
            daftar.filter { it.nama.lowercase().contains(kata) || it.paket.lowercase().contains(kata) }
        }

        adapterList.clear()
        adapterList.addAll(tampil.map { it.nama })
        adapterList.notifyDataSetChanged()

        listApp.clearChoices()
        tampil.forEachIndexed { i, app -> listApp.setItemChecked(i, app.paket in dicentang) }

        perbaruiStatus()
    }

    private fun perbaruiStatus() {
        tvStatus.text = "Menampilkan ${tampil.size} dari ${daftar.size} aplikasi. Dipilih: ${dicentang.size}"
    }

    private fun cadangkan() {
        if (sedangJalan) return

        val uri = folderAktif()
        if (uri == null) {
            Toast.makeText(this, "Pilih folder tujuan dulu", Toast.LENGTH_SHORT).show()
            return
        }

        val terpilih = daftar.filter { it.paket in dicentang }
        if (terpilih.isEmpty()) {
            Toast.makeText(this, "Centang aplikasi yang mau dicadangkan", Toast.LENGTH_SHORT).show()
            return
        }

        val lokasi = namaTujuan()

        kunciTombol(true)

        Thread {
            val root = try {
                DocumentFile.fromTreeUri(this@MainActivity, uri)
            } catch (e: Exception) {
                null
            }
            if (root == null || !root.canWrite()) {
                main.post { selesai("Folder tujuan tidak bisa ditulis. Pilih ulang folder tujuan.") }
                return@Thread
            }

            var berhasil = 0
            val gagal = mutableListOf<String>()

            terpilih.forEachIndexed { i, app ->
                main.post { tvStatus.text = "Menyalin ${app.nama} (${i + 1}/${terpilih.size}) ke $lokasi..." }
                try {
                    val dasarNama = namaAman("${app.nama} (${app.paket})")
                    if (app.sumber.size == 1) {
                        // Aplikasi biasa: satu file .apk, langsung bisa dipasang
                        val tujuanFile = root.createFile(
                            "application/vnd.android.package-archive",
                            "$dasarNama.apk"
                        ) ?: throw IllegalStateException("tidak bisa membuat file")
                        val out = contentResolver.openOutputStream(tujuanFile.uri)
                            ?: throw IllegalStateException("tidak bisa menulis file")
                        File(app.sumber[0]).inputStream().use { masuk ->
                            out.use { keluar -> masuk.copyTo(keluar) }
                        }
                    } else {
                        // Aplikasi terpisah (split): semua file APK digabung jadi satu file .apks
                        val tujuanFile = root.createFile(
                            "application/octet-stream",
                            "$dasarNama.apks"
                        ) ?: throw IllegalStateException("tidak bisa membuat file")
                        val out = contentResolver.openOutputStream(tujuanFile.uri)
                            ?: throw IllegalStateException("tidak bisa menulis file")
                        ZipOutputStream(out).use { zip ->
                            for (jalur in app.sumber) {
                                val berkas = File(jalur)
                                zip.putNextEntry(ZipEntry(berkas.name))
                                berkas.inputStream().use { masuk -> masuk.copyTo(zip) }
                                zip.closeEntry()
                            }
                        }
                    }
                    berhasil++
                } catch (e: Exception) {
                    gagal.add("${app.nama}: ${e.message ?: e.javaClass.simpleName}")
                }
            }

            val ringkasan = "Selesai di $lokasi. Berhasil: $berhasil dari ${terpilih.size}."
            val pesan = if (gagal.isEmpty()) {
                ringkasan
            } else {
                ringkasan + "\nGagal:\n" + gagal.joinToString("\n")
            }
            main.post { selesai(pesan) }
        }.start()
    }

    /** Menyiapkan file APK yang dicentang di folder cache. Aplikasi terpisah digabung jadi .apks. */
    private fun siapkanBerkas(terpilih: List<AplikasiItem>, lanjut: (List<File>, List<String>) -> Unit) {
        kunciTombol(true)

        Thread {
            // Folder sementara dikosongkan dulu supaya file lama tidak ikut terkirim
            val dir = File(cacheDir, KIRIM_DIR)
            dir.deleteRecursively()
            dir.mkdirs()

            val siap = mutableListOf<File>()
            val gagal = mutableListOf<String>()

            terpilih.forEachIndexed { i, app ->
                main.post { tvStatus.text = "Menyiapkan ${app.nama} (${i + 1}/${terpilih.size})..." }
                try {
                    val dasarNama = namaAman("${app.nama} (${app.paket})")
                    val berkas = if (app.sumber.size == 1) {
                        File(dir, "$dasarNama.apk").also { File(app.sumber[0]).copyTo(it, overwrite = true) }
                    } else {
                        File(dir, "$dasarNama.apks").also { f ->
                            ZipOutputStream(f.outputStream()).use { zip ->
                                for (jalur in app.sumber) {
                                    val isi = File(jalur)
                                    zip.putNextEntry(ZipEntry(isi.name))
                                    isi.inputStream().use { masuk -> masuk.copyTo(zip) }
                                    zip.closeEntry()
                                }
                            }
                        }
                    }
                    siap.add(berkas)
                } catch (e: Exception) {
                    gagal.add("${app.nama}: ${e.message ?: e.javaClass.simpleName}")
                }
            }

            main.post { lanjut(siap, gagal) }
        }.start()
    }

    /** Kirim Cepat: buka layar pengirim, lalu HP penerima terlihat di sekitar atau lewat QR code. */
    private fun kirimCepat() {
        if (sedangJalan) return

        val terpilih = daftar.filter { it.paket in dicentang }
        if (terpilih.isEmpty()) {
            Toast.makeText(this, "Centang aplikasi yang mau dikirim", Toast.LENGTH_SHORT).show()
            return
        }

        siapkanBerkas(terpilih) { siap, gagal ->
            if (siap.isEmpty()) {
                selesai("Tidak ada berkas yang bisa disiapkan.\n" + gagal.joinToString("\n"))
                return@siapkanBerkas
            }
            val ringkasan = "Siap dikirim: ${siap.size} berkas."
            selesai(if (gagal.isEmpty()) ringkasan else ringkasan + "\nGagal:\n" + gagal.joinToString("\n"))

            startActivity(Intent(this, KirimCepatActivity::class.java).apply {
                putExtra(KirimCepatActivity.EXTRA_MODE, KirimCepatActivity.MODE_KIRIM)
                putStringArrayListExtra(KirimCepatActivity.EXTRA_JALUR, ArrayList(siap.map { it.absolutePath }))
            })
        }
    }

    /** Terima Cepat: buka layar penerima. Berkas yang masuk disimpan ke folder tujuan. */
    private fun terimaCepat() {
        if (sedangJalan) return

        val folder = folderAktif()
        if (folder == null) {
            Toast.makeText(this, "Pilih folder tujuan dulu", Toast.LENGTH_SHORT).show()
            return
        }

        startActivity(Intent(this, KirimCepatActivity::class.java).apply {
            putExtra(KirimCepatActivity.EXTRA_MODE, KirimCepatActivity.MODE_TERIMA)
            putExtra(KirimCepatActivity.EXTRA_FOLDER, folder.toString())
        })
    }

    /** Cadangan: lewat menu Bagikan Android (Bluetooth, WhatsApp, dan lainnya). */
    private fun kirimLewatAplikasiLain() {
        if (sedangJalan) return

        val terpilih = daftar.filter { it.paket in dicentang }
        if (terpilih.isEmpty()) {
            Toast.makeText(this, "Centang aplikasi yang mau dikirim", Toast.LENGTH_SHORT).show()
            return
        }

        siapkanBerkas(terpilih) { siap, gagal ->
            if (siap.isEmpty()) {
                selesai("Tidak ada berkas yang bisa disiapkan.\n" + gagal.joinToString("\n"))
                return@siapkanBerkas
            }
            val uris = siap.map { FileProvider.getUriForFile(this, "$packageName.fileprovider", it) }
            selesai("Siap dikirim: ${uris.size} berkas. Pilih aplikasi tujuan di menu yang muncul.")
            bukaMenuKirim(uris)
        }
    }

    /** Membuka menu Bagikan Android. */
    private fun bukaMenuKirim(berkas: List<Uri>) {
        val kirim = Intent(if (berkas.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            if (berkas.size == 1) {
                putExtra(Intent.EXTRA_STREAM, berkas[0])
            } else {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(berkas))
            }
            // ClipData membuat izin baca ikut diteruskan ke aplikasi tujuan
            clipData = ClipData.newRawUri("Berkas APK", berkas[0]).also { klip ->
                berkas.drop(1).forEach { klip.addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(kirim, "Kirim lewat"))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "Tidak ada aplikasi untuk mengirim berkas", Toast.LENGTH_SHORT).show()
        }
    }

    /** Berkas yang masuk dari menu Bagikan aplikasi lain. */
    @Suppress("DEPRECATION")
    private fun ambilBerkasDariIntent(): List<Uri> {
        val masuk = intent ?: return emptyList()
        return when (masuk.action) {
            Intent.ACTION_SEND -> listOfNotNull(masuk.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> masuk.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> emptyList()
        }
    }

    /** Nama berkas asli dari penyedia file. Kalau tidak ada, dicoba dari alamat Uri-nya. */
    private fun namaBerkas(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0).orEmpty()
            }
        } catch (e: Exception) {
            // Lanjut ke cara cadangan di bawah
        }
        return uri.lastPathSegment?.substringAfterLast('/').orEmpty()
    }

    /** Memeriksa berkas yang diterima, lalu minta konfirmasi sebelum disimpan. */
    private fun tanyaSimpanTerima(uris: List<Uri>) {
        if (sedangJalan) {
            Toast.makeText(this, "Tunggu proses sebelumnya selesai", Toast.LENGTH_SHORT).show()
            return
        }
        if (folderAktif() == null) {
            Toast.makeText(this, "Pilih folder tujuan dulu", Toast.LENGTH_SHORT).show()
            return
        }

        val diterima = mutableListOf<Pair<Uri, String>>()
        var dilewati = 0
        for (uri in uris) {
            val nama = namaBerkas(uri)
            val huruf = nama.lowercase()
            if (huruf.endsWith(".apk") || huruf.endsWith(".apks")) {
                diterima.add(uri to nama)
            } else {
                dilewati++
            }
        }
        if (diterima.isEmpty()) {
            Toast.makeText(this, "Berkas itu bukan APK atau APKS", Toast.LENGTH_LONG).show()
            return
        }

        val lokasi = namaTujuan()
        val daftarNama = diterima.joinToString("\n") { "• ${it.second}" }
        val catatan = if (dilewati > 0) "\n\n$dilewati berkas dilewati karena bukan APK atau APKS." else ""

        AlertDialog.Builder(this)
            .setTitle("Simpan ${diterima.size} berkas?")
            .setMessage("Berkas akan disalin ke $lokasi:\n$daftarNama$catatan")
            .setPositiveButton("Simpan") { _, _ -> simpanTerima(diterima, lokasi) }
            .setNegativeButton("Batal", null)
            .show()
    }

    /** Menyalin berkas yang diterima ke folder tujuan yang sedang dipilih. */
    private fun simpanTerima(berkas: List<Pair<Uri, String>>, lokasi: String) {
        val uri = folderAktif() ?: return
        kunciTombol(true)
        tvStatus.text = "Menyalin ${berkas.size} berkas ke $lokasi..."

        Thread {
            val root = try {
                DocumentFile.fromTreeUri(this@MainActivity, uri)
            } catch (e: Exception) {
                null
            }
            if (root == null || !root.canWrite()) {
                main.post { selesai("Folder tujuan tidak bisa ditulis. Pilih ulang folder tujuan.") }
                return@Thread
            }

            var berhasil = 0
            val gagal = mutableListOf<String>()

            berkas.forEachIndexed { i, (sumberBerkas, nama) ->
                main.post { tvStatus.text = "Menyalin $nama (${i + 1}/${berkas.size}) ke $lokasi..." }
                try {
                    val bersih = nama.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    val mime = if (bersih.lowercase().endsWith(".apks")) {
                        "application/octet-stream"
                    } else {
                        "application/vnd.android.package-archive"
                    }
                    val tujuanFile = root.createFile(mime, bersih)
                        ?: throw IllegalStateException("tidak bisa membuat file")
                    val masuk = contentResolver.openInputStream(sumberBerkas)
                        ?: throw IllegalStateException("tidak bisa membaca berkas")
                    val keluar = contentResolver.openOutputStream(tujuanFile.uri)
                        ?: throw IllegalStateException("tidak bisa menulis file")
                    masuk.use { a -> keluar.use { b -> a.copyTo(b) } }
                    berhasil++
                } catch (e: Exception) {
                    gagal.add("$nama: ${e.message ?: e.javaClass.simpleName}")
                }
            }

            val ringkasan = "Selesai di $lokasi. Berhasil: $berhasil dari ${berkas.size}."
            val pesan = if (gagal.isEmpty()) {
                ringkasan
            } else {
                ringkasan + "\nGagal:\n" + gagal.joinToString("\n")
            }
            main.post { selesai(pesan) }
        }.start()
    }

    /** Mengatur tombol-tombol saat ada proses yang sedang berjalan. */
    private fun kunciTombol(kunci: Boolean) {
        sedangJalan = kunci
        btnCadangkan.isEnabled = !kunci
        btnKirimCepat.isEnabled = !kunci
        btnTerimaCepat.isEnabled = !kunci
        btnBagikan.isEnabled = !kunci
        btnPilihBerkas.isEnabled = !kunci
        btnPilihFolder.isEnabled = !kunci
        rbInternal.isEnabled = !kunci
        rbSd.isEnabled = !kunci
    }

    private fun selesai(pesan: String) {
        kunciTombol(false)
        tvStatus.text = pesan
    }

    /** Membuang karakter yang tidak boleh ada di nama file atau folder. */
    private fun namaAman(nama: String): String =
        nama.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120)

    companion object {
        private const val PREF = "pengaturan"
        private const val KUNCI_INTERNAL = "folder_internal"
        private const val KUNCI_SD = "folder_sd"
        private const val KIRIM_DIR = "kirim"
        private const val LINK_DUKUNG = "https://saweria.co/RizkyAhmad9"
    }
}
