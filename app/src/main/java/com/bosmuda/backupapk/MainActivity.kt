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
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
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

    private lateinit var halamanAplikasi: LinearLayout
    private lateinit var halamanKirim: LinearLayout
    private lateinit var halamanPengaturan: LinearLayout
    private lateinit var navAplikasi: Button
    private lateinit var navKirim: Button
    private lateinit var navPengaturan: Button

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
    private lateinit var btnKirimFile: Button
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

    // Pekerjaan yang menunggu folder tujuan. Dijalankan setelah folder dipilih.
    private var lanjutSetelahFolder: (() -> Unit)? = null

    // Pemilih folder sistem. Bisa dipakai untuk memori internal maupun kartu SD.
    private val pilihFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) {
            // Pemilihan dibatalkan, pekerjaan yang menunggu folder ikut dibatalkan
            lanjutSetelahFolder = null
            return@registerForActivityResult
        }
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

        // Kalau ada pekerjaan yang menunggu folder ini, langsung dilanjutkan
        val lanjut = lanjutSetelahFolder
        lanjutSetelahFolder = null
        lanjut?.invoke()
    }

    // Pemilih berkas untuk "Simpan file dari HP": satu atau lebih berkas apa saja
    private val pilihBerkas = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) tanyaSimpanTerima(uris)
    }

    // Pemilih berkas untuk "Kirim file lain": satu atau lebih berkas apa saja dari HP
    private val pilihUntukKirim = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) kirimFileLain(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        halamanAplikasi = findViewById(R.id.halamanAplikasi)
        halamanKirim = findViewById(R.id.halamanKirim)
        halamanPengaturan = findViewById(R.id.halamanPengaturan)
        navAplikasi = findViewById(R.id.navAplikasi)
        navKirim = findViewById(R.id.navKirim)
        navPengaturan = findViewById(R.id.navPengaturan)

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
        btnKirimFile = findViewById(R.id.btnKirimFile)
        btnBagikan = findViewById(R.id.btnBagikan)
        btnPilihBerkas = findViewById(R.id.btnPilihBerkas)
        btnDukung = findViewById(R.id.btnDukung)

        navAplikasi.setOnClickListener { tampilkanHalaman(0) }
        navKirim.setOnClickListener { tampilkanHalaman(1) }
        navPengaturan.setOnClickListener { tampilkanHalaman(2) }
        tampilkanHalaman(0)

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
        btnKirimFile.setOnClickListener { pilihUntukKirim.launch(arrayOf("*/*")) }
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
        if (masuk.isNotEmpty()) {
            main.post { tanyaSimpanTerima(masuk) }
        } else if (intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE) {
            Toast.makeText(this, "Yang dibagikan itu teks. Hanya berkas yang bisa disimpan", Toast.LENGTH_LONG).show()
        }

        // Pertama kali dibuka: folder tujuan ditanyakan sekali. Setelah itu langsung dipakai.
        if (masuk.isEmpty() && folderAktif() == null) main.post { tanyaFolderTujuan() }

        muatDaftarAplikasi()
    }

    /** Menampilkan satu halaman saja. Tombol halaman yang aktif dibuat lebih terang. */
    private fun tampilkanHalaman(nomor: Int) {
        val halaman = listOf(halamanAplikasi, halamanKirim, halamanPengaturan)
        val tombol = listOf(navAplikasi, navKirim, navPengaturan)
        halaman.forEachIndexed { i, v -> v.visibility = if (i == nomor) View.VISIBLE else View.GONE }
        tombol.forEachIndexed { i, b -> b.alpha = if (i == nomor) 1f else 0.5f }
    }

    /** Folder tujuan yang sedang dipilih di pilihan "Simpan ke". */
    private fun folderAktif(): Uri? = if (rbSd.isChecked) folderSd else folderInternal

    private fun namaTujuan(): String = if (rbSd.isChecked) "kartu SD" else "memori internal"

    /**
     * Menanyakan folder tujuan. Ditanyakan sekali saat pertama kali dibuka, dan juga saat folder belum ada
     * sementara ada pekerjaan yang perlu disimpan. Setelah dipilih, folder itu dipakai terus tanpa ditanya lagi.
     */
    private fun tanyaFolderTujuan(lanjut: (() -> Unit)? = null) {
        lanjutSetelahFolder = lanjut
        AlertDialog.Builder(this)
            .setTitle("Pilih folder tujuan")
            .setMessage(
                "Pilih folder tempat berkas disimpan di ${namaTujuan()}.\n\n" +
                    "Pilihan ini cuma ditanyakan sekali. Setelah itu berkas langsung disimpan ke folder yang sama. Bisa diganti nanti di halaman Pengaturan."
            )
            .setPositiveButton("Pilih folder") { _, _ ->
                sedangPilihSd = rbSd.isChecked
                pilihFolder.launch(folderAktif())
            }
            .setNegativeButton("Nanti") { _, _ -> lanjutSetelahFolder = null }
            .setOnCancelListener { lanjutSetelahFolder = null }
            .show()
    }

    private fun tampilkanFolder() {
        val uri = folderAktif()
        tvFolder.text = if (uri == null) {
            if (rbSd.isChecked) {
                "Folder di kartu SD belum dipilih. Di halaman Pengaturan, pilih folder tujuan."
            } else {
                "Folder di memori internal belum dipilih. Di halaman Pengaturan, pilih folder tujuan."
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
            tanyaFolderTujuan { cadangkan() }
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
            Toast.makeText(this, "Centang aplikasi yang mau dikirim di halaman Aplikasi", Toast.LENGTH_SHORT).show()
            return
        }

        siapkanBerkas(terpilih) { siap, gagal ->
            if (siap.isEmpty()) {
                selesai("Tidak ada berkas yang bisa disiapkan.\n" + gagal.joinToString("\n"))
                return@siapkanBerkas
            }
            val ringkasan = "Siap dikirim: ${siap.size} berkas."
            selesai(if (gagal.isEmpty()) ringkasan else ringkasan + "\nGagal:\n" + gagal.joinToString("\n"))
            bukaKirimCepat(siap.map { Uri.fromFile(it) })
        }
    }

    /** Kirim file lain: berkas apa saja dari HP langsung dikirim, tanpa disalin dulu. */
    private fun kirimFileLain(uris: List<Uri>) {
        if (sedangJalan) return
        bukaKirimCepat(uris)
    }

    /** Membuka layar Kirim Cepat dengan daftar alamat berkas yang akan dikirim. */
    private fun bukaKirimCepat(berkas: List<Uri>) {
        startActivity(Intent(this, KirimCepatActivity::class.java).apply {
            putExtra(KirimCepatActivity.EXTRA_MODE, KirimCepatActivity.MODE_KIRIM)
            putStringArrayListExtra(KirimCepatActivity.EXTRA_JALUR, ArrayList(berkas.map { it.toString() }))
        })
    }

    /** Terima Cepat: buka layar penerima. Berkas yang masuk disimpan ke folder tujuan. */
    private fun terimaCepat() {
        if (sedangJalan) return

        val folder = folderAktif()
        if (folder == null) {
            tanyaFolderTujuan { terimaCepat() }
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
            Toast.makeText(this, "Centang aplikasi yang mau dikirim di halaman Aplikasi", Toast.LENGTH_SHORT).show()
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
            clipData = ClipData.newRawUri("Berkas", berkas[0]).also { klip ->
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

    /** Mengambil nama tiap berkas, lalu minta konfirmasi sebelum disimpan. Berkas apa saja diterima. */
    private fun tanyaSimpanTerima(uris: List<Uri>) {
        if (sedangJalan) {
            Toast.makeText(this, "Tunggu proses sebelumnya selesai", Toast.LENGTH_SHORT).show()
            return
        }
        if (folderAktif() == null) {
            tanyaFolderTujuan { tanyaSimpanTerima(uris) }
            return
        }

        val diterima = uris.mapIndexed { i, uri ->
            uri to namaBerkas(uri).ifBlank { "berkas_${i + 1}" }
        }

        val lokasi = namaTujuan()
        val daftarNama = diterima.take(10).joinToString("\n") { "• ${it.second}" }
        val sisa = if (diterima.size > 10) "\n...dan ${diterima.size - 10} berkas lain" else ""

        AlertDialog.Builder(this)
            .setTitle("Simpan ${diterima.size} berkas?")
            .setMessage("Berkas akan disalin ke $lokasi:\n$daftarNama$sisa")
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
                    val bersih = BerkasUtil.namaAman(nama)
                    val tujuanFile = root.createFile(BerkasUtil.mimeDari(bersih), bersih)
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
        btnKirimFile.isEnabled = !kunci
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
