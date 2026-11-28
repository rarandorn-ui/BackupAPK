package com.bosmuda.backupapk

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
        btnDukung.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(LINK_DUKUNG)))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, "Tidak ada browser untuk membuka link", Toast.LENGTH_SHORT).show()
            }
        }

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

        sedangJalan = true
        btnCadangkan.isEnabled = false
        btnPilihFolder.isEnabled = false
        rbInternal.isEnabled = false
        rbSd.isEnabled = false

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

    private fun selesai(pesan: String) {
        sedangJalan = false
        btnCadangkan.isEnabled = true
        btnPilihFolder.isEnabled = true
        rbInternal.isEnabled = true
        rbSd.isEnabled = true
        tvStatus.text = pesan
    }

    /** Membuang karakter yang tidak boleh ada di nama file atau folder. */
    private fun namaAman(nama: String): String =
        nama.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120)

    companion object {
        private const val PREF = "pengaturan"
        private const val KUNCI_INTERNAL = "folder_internal"
        private const val KUNCI_SD = "folder_sd"
        private const val LINK_DUKUNG = "https://saweria.co/RizkyAhmad9"
    }
}
