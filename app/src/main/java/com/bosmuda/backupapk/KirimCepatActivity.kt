package com.bosmuda.backupapk

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.documentfile.provider.DocumentFile
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Collections
import java.util.UUID

/**
 * Kirim Cepat: dua HP saling terhubung dengan dua cara.
 * 1. Jaringan sekitar (Nearby): HP penerima terlihat di daftar pengirim.
 * 2. QR code: pengirim menampilkan alamat Wi-Fi atau hotspot, penerima scan lalu mengunduh.
 */
class KirimCepatActivity : ComponentActivity() {

    private val main = Handler(Looper.getMainLooper())
    private val kirimMode: Boolean by lazy { intent.getStringExtra(EXTRA_MODE) == MODE_KIRIM }

    private lateinit var tvJudul: TextView
    private lateinit var tvPetunjuk: TextView
    private lateinit var tvStatus: TextView
    private lateinit var listPerangkat: ListView
    private lateinit var adapterPerangkat: ArrayAdapter<String>
    private lateinit var ivQr: ImageView
    private lateinit var tvAlamat: TextView
    private lateinit var btnScan: Button
    private lateinit var btnTutup: Button

    private var connections: ConnectionsClient? = null

    // Perangkat yang ditemukan: ID endpoint dan nama yang tampil
    private val perangkat = mutableListOf<Pair<String, String>>()

    // Nama berkas dari pesan terpisah, dicocokkan dengan ID payload file
    private val namaBerkasMasuk = mutableMapOf<Long, String>()

    private var jalurKirim: List<File> = emptyList()
    private var folderTujuan: Uri? = null
    private var berhasilTerima = 0

    // Untuk jalur QR (server HTTP kecil di jaringan lokal)
    private var serverHttp: ServerSocket? = null
    private var tokenAktif = ""

    // Aksi yang dijalankan setelah izin diberikan
    private var lanjutSetelahIzin: (() -> Unit)? = null

    private val mintaIzin = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { hasil ->
        val aksi = lanjutSetelahIzin
        lanjutSetelahIzin = null
        if (hasil.values.all { it }) {
            aksi?.invoke()
        } else {
            tampilStatus("Izin belum lengkap. Fitur ini tidak bisa jalan tanpa izin itu.")
        }
    }

    private val mintaKamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { diberikan ->
        if (diberikan) bukaScanner() else tampilStatus("Izin kamera ditolak. Scan QR tidak bisa dipakai.")
    }

    private val scanner = registerForActivityResult(ScanContract()) { hasil ->
        val isi = hasil.contents?.trim()
        if (isi.isNullOrEmpty()) {
            tampilStatus("Scan dibatalkan.")
        } else {
            ambilDariQr(isi)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_kirim_cepat)

        tvJudul = findViewById(R.id.tvJudulKirimCepat)
        tvPetunjuk = findViewById(R.id.tvPetunjukKirimCepat)
        tvStatus = findViewById(R.id.tvStatusKirimCepat)
        listPerangkat = findViewById(R.id.listPerangkat)
        ivQr = findViewById(R.id.ivQr)
        tvAlamat = findViewById(R.id.tvAlamat)
        btnScan = findViewById(R.id.btnScan)
        btnTutup = findViewById(R.id.btnTutup)

        connections = Nearby.getConnectionsClient(this)
        adapterPerangkat = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        listPerangkat.adapter = adapterPerangkat
        listPerangkat.setOnItemClickListener { _, _, posisi, _ ->
            val (endpointId, nama) = perangkat.getOrNull(posisi) ?: return@setOnItemClickListener
            tampilStatus("Meminta sambungan ke $nama...")
            connections?.requestConnection(namaSaya(), endpointId, lifecycle)
                ?.addOnFailureListener { e -> tampilStatus("Gagal meminta sambungan: ${e.message}") }
        }

        btnScan.setOnClickListener { mintaKamera.launch(Manifest.permission.CAMERA) }
        btnTutup.setOnClickListener { finish() }

        folderTujuan = intent.getStringExtra(EXTRA_FOLDER)?.let { Uri.parse(it) }
        jalurKirim = intent.getStringArrayListExtra(EXTRA_JALUR).orEmpty().map { File(it) }

        if (kirimMode) {
            tvJudul.text = "Kirim Cepat"
            tvPetunjuk.text = "Pilih HP penerima dari daftar di bawah, atau minta penerima scan QR code ini."
            btnScan.visibility = View.GONE
            tvStatus.text = "${jalurKirim.size} berkas siap dikirim. Mencari HP penerima..."
            mintaIzinLalu {
                mulaiServerQr()
                mulaiDiscovery()
            }
        } else {
            tvJudul.text = "Terima Cepat"
            tvPetunjuk.text = "Biarkan layar ini terbuka. Pengirim akan menemukan HP ini di sekitar, atau kamu bisa scan QR code dari pengirim."
            listPerangkat.visibility = View.GONE
            ivQr.visibility = View.GONE
            tvAlamat.visibility = View.GONE
            tvStatus.text = "Menyiapkan penerimaan..."
            mintaIzinLalu { mulaiAdvertising() }
        }
    }

    override fun onDestroy() {
        connections?.stopAdvertising()
        connections?.stopDiscovery()
        connections?.stopAllEndpoints()
        try {
            serverHttp?.close()
        } catch (e: Exception) {
            // Sudah tertutup, tidak perlu ditangani
        }
        super.onDestroy()
    }

    private fun tampilStatus(teks: String) {
        tvStatus.text = teks
    }

    private fun namaSaya(): String = Build.MODEL.orEmpty().ifBlank { "HP Android" }

    // ---------- Izin ----------

    private fun mintaIzinLalu(aksi: () -> Unit) {
        val kurang = izinNearby().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (kurang.isEmpty()) {
            aksi()
        } else {
            lanjutSetelahIzin = aksi
            mintaIzin.launch(kurang.toTypedArray())
        }
    }

    private fun izinNearby(): List<String> {
        val izin = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            izin.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            izin.add(Manifest.permission.BLUETOOTH_CONNECT)
            izin.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            izin.add("android.permission.NEARBY_WIFI_DEVICES")
        } else {
            izin.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return izin
    }

    // ---------- Jalur jaringan sekitar (Nearby) ----------

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            val judul = if (kirimMode) "Kirim ke ${info.endpointName}?" else "Terima berkas dari ${info.endpointName}?"
            AlertDialog.Builder(this@KirimCepatActivity)
                .setTitle(judul)
                .setMessage("Pastikan kode ini sama di kedua HP:\n\n${info.authenticationDigits}")
                .setPositiveButton("Setuju") { _, _ -> connections?.acceptConnection(endpointId, payloadCallback) }
                .setNegativeButton("Tolak") { _, _ -> connections?.rejectConnection(endpointId) }
                .setCancelable(false)
                .show()
        }

        override fun onConnectionResult(endpointId: String, hasil: ConnectionResolution) {
            if (hasil.status.isSuccess) {
                if (kirimMode) {
                    tampilStatus("Terhubung. Mengirim ${jalurKirim.size} berkas...")
                    kirimSemua(endpointId)
                } else {
                    tampilStatus("Terhubung. Menunggu berkas dari pengirim...")
                }
            } else {
                tampilStatus("Sambungan gagal (kode ${hasil.status.statusCode}). Coba lagi.")
            }
        }

        override fun onDisconnected(endpointId: String) {
            tampilStatus("Sambungan terputus.")
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            when (payload.type) {
                Payload.Type.BYTES -> {
                    // Pesan berisi nama berkas, dikirim sebelum berkasnya
                    val teks = payload.asBytes()?.let { String(it) } ?: return
                    val info = JSONObject(teks)
                    namaBerkasMasuk[info.getLong("id")] = info.getString("nama")
                }
                Payload.Type.FILE -> {
                    val file = payload.asFile()?.asJavaFile() ?: return
                    val nama = namaBerkasMasuk.remove(payload.id) ?: file.name
                    simpanKeFolder(file, nama)
                }
                else -> Unit
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            if (update.totalBytes > 0 && update.status == PayloadTransferUpdate.Status.IN_PROGRESS) {
                val persen = update.bytesTransferred * 100 / update.totalBytes
                tampilStatus("Berkas sedang dipindahkan: $persen%")
            }
        }
    }

    private fun mulaiDiscovery() {
        val klien = connections ?: return
        klien.startDiscovery(
            SERVICE_ID,
            object : EndpointDiscoveryCallback() {
                override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
                    if (perangkat.none { it.first == endpointId }) {
                        perangkat.add(endpointId to info.endpointName)
                        segarkanDaftarPerangkat()
                    }
                }

                override fun onEndpointLost(endpointId: String) {
                    perangkat.removeAll { it.first == endpointId }
                    segarkanDaftarPerangkat()
                }
            },
            DiscoveryOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build()
        ).addOnFailureListener { e ->
            tampilStatus("Gagal mencari HP di sekitar: ${e.message}")
        }
    }

    private fun mulaiAdvertising() {
        val klien = connections ?: return
        klien.startAdvertising(
            namaSaya(),
            SERVICE_ID,
            lifecycle,
            AdvertisingOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build()
        ).addOnSuccessListener {
            tampilStatus("Menunggu pengirim. HP ini terlihat di sekitar sebagai ${namaSaya()}.")
        }.addOnFailureListener { e ->
            tampilStatus("Gagal membuka penerimaan: ${e.message}")
        }
    }

    private fun segarkanDaftarPerangkat() {
        adapterPerangkat.clear()
        adapterPerangkat.addAll(perangkat.map { it.second })
        adapterPerangkat.notifyDataSetChanged()
    }

    private fun kirimSemua(endpointId: String) {
        val klien = connections ?: return
        for (berkas in jalurKirim) {
            try {
                val payloadFile = Payload.fromFile(berkas)
                // Nama dikirim lebih dulu, memakai ID yang sama dengan payload berkasnya
                val info = JSONObject().put("id", payloadFile.id).put("nama", berkas.name).toString()
                klien.sendPayload(endpointId, Payload.fromBytes(info.toByteArray()))
                    .addOnFailureListener { e -> tampilStatus("Gagal mengirim ${berkas.name}: ${e.message}") }
                klien.sendPayload(endpointId, payloadFile)
                    .addOnFailureListener { e -> tampilStatus("Gagal mengirim ${berkas.name}: ${e.message}") }
            } catch (e: Exception) {
                tampilStatus("Gagal menyiapkan ${berkas.name}: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    // ---------- Jalur QR code (Wi-Fi atau hotspot yang sama) ----------

    /** Pengirim membuka server kecil di jaringan lokal, lalu menampilkan alamatnya sebagai QR code. */
    private fun mulaiServerQr() {
        tokenAktif = UUID.randomUUID().toString().take(8)
        val ip = alamatIp()
        if (ip == null) {
            tvAlamat.text = "Tidak terhubung ke Wi-Fi atau hotspot, jadi jalur QR tidak bisa dipakai. Jalur jaringan sekitar tetap berjalan."
            return
        }
        try {
            val ss = ServerSocket(PORT_HTTP)
            serverHttp = ss
            Thread {
                while (!ss.isClosed) {
                    val klien = try {
                        ss.accept()
                    } catch (e: Exception) {
                        null
                    } ?: break
                    Thread { layani(klien) }.start()
                }
            }.start()

            val alamat = "http://$ip:$PORT_HTTP/$tokenAktif"
            tvAlamat.text = alamat
            ivQr.setImageBitmap(buatQr(alamat, 640))
        } catch (e: Exception) {
            tvAlamat.text = "Jalur QR gagal dibuka: ${e.message}"
        }
    }

    private fun layani(klien: Socket) {
        klien.use { s ->
            try {
                val baca = BufferedReader(InputStreamReader(s.getInputStream()))
                val baris = baca.readLine() ?: return@use
                // Baca sisa header sampai baris kosong, supaya koneksi tidak terputus di tengah
                while (true) {
                    val header = baca.readLine()
                    if (header.isNullOrEmpty()) break
                }

                val path = baris.split(" ").getOrNull(1) ?: return@use
                val bagian = path.trim('/').split('/')
                val keluar = s.getOutputStream()

                if (bagian.size < 2 || bagian[0] != tokenAktif) {
                    kirimTeks(keluar, "404 Not Found", "Tidak ditemukan")
                    return@use
                }
                if (bagian[1] == "list") {
                    val teks = jalurKirim.mapIndexed { i, f -> "$i\t${f.name}\t${f.length()}" }.joinToString("\n")
                    kirimTeks(keluar, "200 OK", teks)
                    return@use
                }

                val berkas = bagian[1].toIntOrNull()?.let { jalurKirim.getOrNull(it) }
                if (berkas == null) {
                    kirimTeks(keluar, "404 Not Found", "Tidak ditemukan")
                    return@use
                }

                main.post { tampilStatus("Mengirim ${berkas.name} ke penerima lewat QR...") }
                val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/octet-stream\r\n" +
                    "Content-Length: ${berkas.length()}\r\n" +
                    "Connection: close\r\n\r\n"
                keluar.write(header.toByteArray())
                berkas.inputStream().use { it.copyTo(keluar) }
                keluar.flush()
            } catch (e: Exception) {
                // Penerima terputus di tengah jalan. Tidak perlu ditampilkan.
            }
        }
    }

    private fun kirimTeks(keluar: OutputStream, status: String, isi: String) {
        val bytes = isi.toByteArray()
        keluar.write(
            ("HTTP/1.1 $status\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        keluar.write(bytes)
        keluar.flush()
    }

    /** Mencari alamat IPv4 lokal. Antarmuka Wi-Fi atau hotspot diutamakan dibanding data seluler. */
    private fun alamatIp(): String? {
        return try {
            val kandidat = mutableListOf<Pair<String, String>>()
            for (antarmuka in Collections.list(NetworkInterface.getNetworkInterfaces() ?: return null)) {
                if (!antarmuka.isUp || antarmuka.isLoopback) continue
                for (alamat in Collections.list(antarmuka.inetAddresses)) {
                    if (alamat is Inet4Address && !alamat.isLoopbackAddress && alamat.isSiteLocalAddress) {
                        kandidat.add(antarmuka.name to alamat.hostAddress.orEmpty())
                    }
                }
            }
            kandidat.firstOrNull { it.first.startsWith("wlan") || it.first.startsWith("ap") || it.first.startsWith("swlan") }?.second
                ?: kandidat.firstOrNull()?.second
        } catch (e: Exception) {
            null
        }
    }

    private fun buatQr(isi: String, ukuran: Int): Bitmap {
        val matriks = QRCodeWriter().encode(isi, BarcodeFormat.QR_CODE, ukuran, ukuran)
        val piksel = IntArray(ukuran * ukuran) { i ->
            if (matriks.get(i % ukuran, i / ukuran)) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(piksel, ukuran, ukuran, Bitmap.Config.ARGB_8888)
    }

    /** Penerima menekan tombol scan. Izin kamera diminta dulu. */
    private fun bukaScanner() {
        val opsi = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("Arahkan kamera ke QR code pengirim")
            .setBeepEnabled(false)
            .setOrientationLocked(true)
        scanner.launch(opsi)
    }

    /** Alamat dari QR code dipakai untuk mengambil daftar berkas, lalu mengunduh satu per satu. */
    private fun ambilDariQr(isi: String) {
        val folder = folderTujuan
        if (folder == null) {
            tampilStatus("Folder tujuan belum dipilih. Kembali dan pilih folder dulu.")
            return
        }
        if (!isi.startsWith("http://")) {
            tampilStatus("QR code ini bukan dari BackupAPK.")
            return
        }

        val alamat = isi.trimEnd('/')
        tampilStatus("Mengambil daftar berkas dari pengirim...")
        Thread {
            try {
                val baris = bacaTeksHttp("$alamat/list").lines().filter { it.isNotBlank() }
                if (baris.isEmpty()) throw IllegalStateException("pengirim tidak punya berkas")

                var sukses = 0
                baris.forEachIndexed { i, b ->
                    val bagian = b.split("\t")
                    val nama = bagian.getOrElse(1) { "berkas_${i + 1}.apk" }
                    main.post { tampilStatus("Mengambil $nama (${i + 1}/${baris.size})...") }
                    unduhKeFolder("$alamat/${bagian[0]}", nama, folder)
                    sukses++
                }
                main.post {
                    berhasilTerima += sukses
                    tampilStatus("Selesai. Berhasil: $sukses dari ${baris.size} berkas.")
                }
            } catch (e: Exception) {
                main.post { tampilStatus("Gagal mengambil berkas: ${e.message ?: e.javaClass.simpleName}") }
            }
        }.start()
    }

    private fun bacaTeksHttp(url: String): String {
        val koneksi = URL(url).openConnection() as HttpURLConnection
        koneksi.connectTimeout = 10_000
        koneksi.readTimeout = 15_000
        try {
            if (koneksi.responseCode != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("pengirim menjawab ${koneksi.responseCode}")
            }
            return koneksi.inputStream.bufferedReader().use { it.readText() }
        } finally {
            koneksi.disconnect()
        }
    }

    private fun unduhKeFolder(url: String, nama: String, folder: Uri) {
        val koneksi = URL(url).openConnection() as HttpURLConnection
        koneksi.connectTimeout = 10_000
        koneksi.readTimeout = 30_000
        try {
            if (koneksi.responseCode != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("pengirim menjawab ${koneksi.responseCode}")
            }
            tulisKeFolder(folder, nama, koneksi.inputStream)
        } finally {
            koneksi.disconnect()
        }
    }

    // ---------- Menyimpan berkas yang diterima ----------

    /** Berkas dari jalur Nearby disimpan ke folder tujuan di latar belakang, lalu file sementaranya dihapus. */
    private fun simpanKeFolder(file: File, nama: String) {
        val folder = folderTujuan
        if (folder == null) {
            tampilStatus("Folder tujuan tidak ada. Berkas $nama tersimpan sementara di HP.")
            return
        }
        Thread {
            try {
                file.inputStream().use { masuk -> tulisKeFolder(folder, nama, masuk) }
                file.delete()
                main.post {
                    berhasilTerima++
                    tampilStatus("Diterima: $nama. Total: $berhasilTerima berkas.")
                }
            } catch (e: Exception) {
                main.post { tampilStatus("Gagal menyimpan $nama: ${e.message ?: e.javaClass.simpleName}") }
            }
        }.start()
    }

    private fun tulisKeFolder(folder: Uri, nama: String, masuk: InputStream) {
        val root = DocumentFile.fromTreeUri(this, folder)
            ?: throw IllegalStateException("folder tujuan tidak bisa dibuka")
        val bersih = nama.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val mime = if (bersih.lowercase().endsWith(".apks")) {
            "application/octet-stream"
        } else {
            "application/vnd.android.package-archive"
        }
        val tujuan = root.createFile(mime, bersih)
            ?: throw IllegalStateException("tidak bisa membuat file")
        val keluar = contentResolver.openOutputStream(tujuan.uri)
            ?: throw IllegalStateException("tidak bisa menulis file")
        masuk.use { a -> keluar.use { b -> a.copyTo(b) } }
    }

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_JALUR = "jalur"
        const val EXTRA_FOLDER = "folder"
        const val MODE_KIRIM = "kirim"
        const val MODE_TERIMA = "terima"

        private const val SERVICE_ID = "com.bosmuda.backupapk.kirimcepat"
        private const val PORT_HTTP = 8765
    }
}
