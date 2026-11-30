package com.bosmuda.backupapk

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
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
 * Kirim Cepat: dua HP atau TV saling terhubung dengan beberapa cara.
 * 1. Jaringan sekitar (Nearby): HP lain terlihat di daftar. Dienkripsi oleh Google Play Services.
 * 2. Wi-Fi yang sama: pengirim tampil di daftar penerima lewat penemuan jaringan (NSD), tanpa Play Services.
 *    Penerima memasukkan kode pasangan yang tampil di pengirim. Bisa juga scan QR code.
 *    Berkas dienkripsi AES-256-GCM dengan kunci dari kode pasangan.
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

    // Perangkat yang ditemukan lewat Nearby: ID endpoint dan nama yang tampil
    private val perangkat = mutableListOf<Pair<String, String>>()

    // Nama berkas dari pesan terpisah, dicocokkan dengan ID payload file
    private val namaBerkasMasuk = mutableMapOf<Long, String>()

    // Berkas yang dikirim, dalam bentuk alamat (file:// atau content://)
    private var jalurKirim: List<Uri> = emptyList()
    private var folderTujuan: Uri? = null
    private var berhasilTerima = 0

    // Salinan sementara untuk Nearby (hanya untuk berkas content://). Dihapus setelah transfer selesai.
    private val sementaraNearby = mutableMapOf<Long, File>()

    // Pasangan lewat kode (sesi pengirim). Kunci dan token diturunkan dari kode.
    private val kodeSesi: String by lazy { EnkripsiBerkas.kodeBaru() }
    private val saltSesi: ByteArray by lazy { EnkripsiBerkas.saltBaru() }
    private val kunciSesi: ByteArray by lazy { EnkripsiBerkas.kunciDariKode(kodeSesi, saltSesi) }
    private val tokenSesi: String by lazy { EnkripsiBerkas.tokenDariKode(kodeSesi) }

    // Server HTTP kecil di jaringan lokal (pengirim)
    private var serverHttp: ServerSocket? = null

    // Penemuan di Wi-Fi (NSD). Tidak perlu Google Play Services.
    private var nsdManager: NsdManager? = null
    private var pendaftaranNsd: NsdManager.RegistrationListener? = null
    private var pencarianNsd: NsdManager.DiscoveryListener? = null
    private val serverNsd = mutableListOf<NsdServiceInfo>()

    // Kunci agar Wi-Fi tidak hemat daya dan penemuan lewat multicast tetap diterima
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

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

        // Layar tetap menyala selama halaman ini terbuka, supaya transfer besar tidak terhenti
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        tvJudul = findViewById(R.id.tvJudulKirimCepat)
        tvPetunjuk = findViewById(R.id.tvPetunjukKirimCepat)
        tvStatus = findViewById(R.id.tvStatusKirimCepat)
        listPerangkat = findViewById(R.id.listPerangkat)
        ivQr = findViewById(R.id.ivQr)
        tvAlamat = findViewById(R.id.tvAlamat)
        btnScan = findViewById(R.id.btnScan)
        btnTutup = findViewById(R.id.btnTutup)

        nsdManager = getSystemService(Context.NSD_SERVICE) as? NsdManager
        connections = Nearby.getConnectionsClient(this)
        adapterPerangkat = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        listPerangkat.adapter = adapterPerangkat
        listPerangkat.setOnItemClickListener { _, _, posisi, _ ->
            if (kirimMode) {
                val (endpointId, nama) = perangkat.getOrNull(posisi) ?: return@setOnItemClickListener
                tampilStatus("Meminta sambungan ke $nama...")
                connections?.requestConnection(namaSaya(), endpointId, penerimaKoneksi)
                    ?.addOnFailureListener { e -> tampilStatus("Gagal meminta sambungan: ${e.message}") }
            } else {
                val info = serverNsd.getOrNull(posisi) ?: return@setOnItemClickListener
                resolveServer(info)
            }
        }

        btnScan.setOnClickListener { mintaKamera.launch(Manifest.permission.CAMERA) }
        btnTutup.setOnClickListener { finish() }

        folderTujuan = intent.getStringExtra(EXTRA_FOLDER)?.let { Uri.parse(it) }
        jalurKirim = intent.getStringArrayListExtra(EXTRA_JALUR).orEmpty().map { Uri.parse(it) }

        if (kirimMode) {
            tvJudul.text = "Kirim Cepat"
            tvPetunjuk.text = "Penerima bisa memilih HP ini dari daftar di Wi-Fi yang sama, lalu memasukkan kode pasangan di bawah. Bisa juga scan QR code. Berkas dienkripsi."
            btnScan.visibility = View.GONE
            tvStatus.text = "${jalurKirim.size} berkas siap dikirim. Mencari HP penerima..."
            mintaIzinLalu {
                mulaiServerQr()
                mulaiDiscovery()
            }
        } else {
            tvJudul.text = "Terima Cepat"
            tvPetunjuk.text = "Pilih pengirim dari daftar di Wi-Fi yang sama, lalu masukkan kode pasangan yang tampil di HP pengirim. Bisa juga scan QR code. Biarkan layar ini terbuka."
            ivQr.visibility = View.GONE
            tvAlamat.visibility = View.GONE
            tvStatus.text = "Mencari pengirim di Wi-Fi..."
            mintaIzinLalu {
                mulaiAdvertising()
                mulaiPencarianServer()
            }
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
        hentikanNsd()
        lepasKunciWifi()
        File(cacheDir, KIRIM_NEARBY_DIR).deleteRecursively()
        super.onDestroy()
    }

    private fun tampilStatus(teks: String) {
        tvStatus.text = teks
    }

    private fun namaSaya(): String = Build.MODEL.orEmpty().ifBlank { "HP Android" }

    /** Nama layanan yang didaftarkan di Wi-Fi. Dipakai juga untuk mengenali diri sendiri saat mencari. */
    private fun namaServiceSaya(): String = "RFile ${namaSaya()}".take(40)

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

    // ---------- Kunci Wi-Fi ----------

    /** Wi-Fi dibuat tetap cepat selama transfer, supaya tidak masuk mode hemat daya. */
    private fun ambilKunciWifi() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        try {
            if (wifiLock == null) {
                wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "backupapk-transfer")
                    .apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (e: Exception) {
            // Tanpa kunci ini transfer tetap jalan, hanya bisa lebih lambat
        }
    }

    /** Multicast dipakai untuk penemuan Wi-Fi. Beberapa HP memblokirnya kalau kunci ini tidak dipegang. */
    private fun ambilKunciMulticast() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        try {
            if (multicastLock == null) {
                multicastLock = wifi.createMulticastLock("backupapk-nsd").apply { setReferenceCounted(false) }
            }
            if (multicastLock?.isHeld == false) multicastLock?.acquire()
        } catch (e: Exception) {
            // Penemuan bisa gagal di sebagian HP. QR code dan kode pasangan tetap bisa dipakai
        }
    }

    private fun lepasKunciWifi() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (e: Exception) {
            // Sudah dilepas
        }
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (e: Exception) {
            // Sudah dilepas
        }
    }

    // ---------- Penemuan di Wi-Fi (NSD) ----------

    /** Pengirim memberi tahu HP lain di Wi-Fi yang sama bahwa ia bisa diajak kirim berkas. */
    private fun daftarkanNsd(port: Int) {
        val klien = nsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = namaServiceSaya()
            serviceType = SERVICE_NSD
            setPort(port)
        }
        val pendaftar = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                main.post {
                    tampilStatus("Pengirim tidak bisa terlihat di Wi-Fi (kode $errorCode). Pakai kode pasangan atau QR code.")
                }
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        pendaftaranNsd = pendaftar
        try {
            klien.registerService(info, NsdManager.PROTOCOL_DNS_SD, pendaftar)
        } catch (e: Exception) {
            tampilStatus("Pengirim tidak bisa terlihat di Wi-Fi: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Penerima mencari pengirim di Wi-Fi yang sama, lalu menampilkannya di daftar. */
    private fun mulaiPencarianServer() {
        val klien = nsdManager ?: return
        serverNsd.clear()
        segarkanDaftarPerangkat()
        ambilKunciMulticast()

        val pencari = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                main.post { tampilStatus("Gagal mencari pengirim di Wi-Fi (kode $errorCode). Pakai QR code.") }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceName == namaServiceSaya()) return
                main.post {
                    if (serverNsd.none { it.serviceName == serviceInfo.serviceName }) {
                        serverNsd.add(serviceInfo)
                        segarkanDaftarPerangkat()
                        tampilStatus("Pengirim terlihat di Wi-Fi. Pilih dari daftar.")
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                main.post {
                    serverNsd.removeAll { it.serviceName == serviceInfo.serviceName }
                    segarkanDaftarPerangkat()
                }
            }
        }
        pencarianNsd = pencari
        try {
            klien.discoverServices(SERVICE_NSD, NsdManager.PROTOCOL_DNS_SD, pencari)
        } catch (e: Exception) {
            tampilStatus("Gagal mencari pengirim di Wi-Fi: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Mencari alamat pengirim yang dipilih, lalu meminta kode pasangan. */
    private fun resolveServer(info: NsdServiceInfo) {
        val klien = nsdManager ?: return
        tampilStatus("Mencari alamat ${info.serviceName}...")
        klien.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                main.post { tampilStatus("Alamat ${serviceInfo.serviceName} tidak ketemu (kode $errorCode). Coba pilih lagi.") }
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.host?.hostAddress
                val port = serviceInfo.port
                val nama = serviceInfo.serviceName
                main.post { tanyaKodePasangan(host, port, nama) }
            }
        })
    }

    private fun tanyaKodePasangan(host: String?, port: Int, nama: String) {
        if (host == null) {
            tampilStatus("Alamat $nama tidak ketemu. Coba pilih lagi.")
            return
        }
        val isian = EditText(this).apply {
            hint = "Contoh: ABCD-EFGH"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Kode pasangan dari $nama")
            .setMessage("Masukkan kode yang tampil di HP pengirim.")
            .setView(isian)
            .setPositiveButton("Sambung") { _, _ -> ambilBerkas("http://$host:$port", isian.text.toString()) }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun hentikanNsd() {
        val klien = nsdManager ?: return
        try {
            pendaftaranNsd?.let { klien.unregisterService(it) }
        } catch (e: Exception) {
            // Sudah tidak terdaftar
        }
        try {
            pencarianNsd?.let { klien.stopServiceDiscovery(it) }
        } catch (e: Exception) {
            // Pencarian sudah berhenti
        }
        pendaftaranNsd = null
        pencarianNsd = null
    }

    private fun segarkanDaftarPerangkat() {
        adapterPerangkat.clear()
        if (kirimMode) {
            adapterPerangkat.addAll(perangkat.map { it.second })
        } else {
            adapterPerangkat.addAll(serverNsd.map { it.serviceName })
        }
        adapterPerangkat.notifyDataSetChanged()
    }

    // ---------- Jalur jaringan sekitar (Nearby) ----------

    // Diberi nama penerimaKoneksi, bukan lifecycle, karena lifecycle sudah dipakai ComponentActivity
    private val penerimaKoneksi = object : ConnectionLifecycleCallback() {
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
            if (update.status != PayloadTransferUpdate.Status.IN_PROGRESS) {
                // Salinan sementara di sisi pengirim dihapus setelah selesai atau gagal
                sementaraNearby.remove(update.payloadId)?.delete()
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
            penerimaKoneksi,
            AdvertisingOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build()
        ).addOnFailureListener { e ->
            // Nearby tidak jalan di HP tanpa Google Play Services. Jalur Wi-Fi tetap bisa dipakai.
            tampilStatus("Penerimaan lewat jaringan sekitar tidak jalan: ${e.message}")
        }
    }

    /**
     * Mengirim semua berkas ke HP yang terhubung. Berkas content:// disalin dulu ke folder sementara
     * (Nearby hanya menerima berkas dari penyimpanan aplikasi), lalu dihapus setelah selesai dikirim.
     */
    private fun kirimSemua(endpointId: String) {
        val klien = connections ?: return
        Thread {
            for (uri in jalurKirim) {
                val nama = namaBerkasUri(uri)
                try {
                    val berkas = fileUntukNearby(uri)
                    val salinan = uri.scheme != "file"
                    val payloadFile = Payload.fromFile(berkas)
                    // Nama dikirim lebih dulu, memakai ID yang sama dengan payload berkasnya
                    val info = JSONObject().put("id", payloadFile.id).put("nama", nama).toString()
                    main.post {
                        if (salinan) sementaraNearby[payloadFile.id] = berkas
                        klien.sendPayload(endpointId, Payload.fromBytes(info.toByteArray()))
                            .addOnFailureListener { e -> tampilStatus("Gagal mengirim $nama: ${e.message}") }
                        klien.sendPayload(endpointId, payloadFile)
                            .addOnFailureListener { e -> tampilStatus("Gagal mengirim $nama: ${e.message}") }
                    }
                } catch (e: Exception) {
                    main.post { tampilStatus("Gagal menyiapkan $nama: ${e.message ?: e.javaClass.simpleName}") }
                }
            }
        }.start()
    }

    /** Mengembalikan berkas dalam bentuk File. Berkas content:// disalin ke folder sementara dulu. */
    private fun fileUntukNearby(uri: Uri): File {
        if (uri.scheme == "file") return File(uri.path.orEmpty())
        val dir = File(cacheDir, KIRIM_NEARBY_DIR).apply { mkdirs() }
        val nama = BerkasUtil.namaAman(namaBerkasUri(uri).ifBlank { "berkas" })
        val tujuan = File(dir, "${UUID.randomUUID().toString().take(8)}_$nama")
        bukaAliran(uri).use { masuk -> tujuan.outputStream().use { keluar -> masuk.copyTo(keluar) } }
        return tujuan
    }

    // ---------- Jalur Wi-Fi (server HTTP di jaringan lokal) ----------

    /** Pengirim membuka server kecil di jaringan lokal, lalu menampilkan kode pasangan dan QR code. */
    private fun mulaiServerQr() {
        val ip = alamatIp()
        if (ip == null) {
            tvAlamat.text = "Tidak terhubung ke Wi-Fi atau hotspot, jadi jalur Wi-Fi tidak bisa dipakai. Jalur jaringan sekitar tetap berjalan."
            return
        }
        try {
            val ss = ServerSocket(0)
            serverHttp = ss
            val port = ss.localPort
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

            ambilKunciWifi()
            ambilKunciMulticast()
            daftarkanNsd(port)

            val alamat = "http://$ip:$port/$tokenSesi"
            tvAlamat.text = "Kode pasangan: ${EnkripsiBerkas.tampilKode(kodeSesi)}\nAlamat: $alamat"
            ivQr.setImageBitmap(buatQr("$alamat?c=$kodeSesi", 640))
        } catch (e: Exception) {
            tvAlamat.text = "Jalur Wi-Fi gagal dibuka: ${e.message}"
        }
    }

    /**
     * Melayani satu permintaan:
     * - /<token>/info: salt untuk menurunkan kunci dari kode pasangan.
     * - /<token>/list: daftar berkas, berisi nomor, nama, dan ukuran asli per baris.
     * - /<token>/<nomor>: isi berkas terenkripsi. Mendukung Range supaya transfer bisa dilanjutkan.
     * Token yang salah langsung dijawab 404.
     */
    private fun layani(klien: Socket) {
        klien.use { s ->
            try {
                val baca = BufferedReader(InputStreamReader(s.getInputStream()))
                val baris = baca.readLine() ?: return@use
                var rentang: String? = null
                while (true) {
                    val kepala = baca.readLine()
                    if (kepala.isNullOrEmpty()) break
                    if (kepala.startsWith("range:", ignoreCase = true)) rentang = kepala.substringAfter(':').trim()
                }

                val path = baris.split(" ").getOrNull(1) ?: return@use
                val bagian = path.substringBefore('?').trim('/').split('/')
                val keluar = s.getOutputStream()

                if (bagian.size < 2 || bagian[0] != tokenSesi) {
                    kirimTeks(keluar, "404 Not Found", "Tidak ditemukan")
                    return@use
                }
                if (bagian[1] == "info") {
                    kirimTeks(keluar, "200 OK", EnkripsiBerkas.saltKeTeks(saltSesi))
                    return@use
                }
                if (bagian[1] == "list") {
                    val teks = jalurKirim.mapIndexed { i, uri ->
                        "$i\t${namaUntukDaftar(namaBerkasUri(uri))}\t${ukuranBerkas(uri)}"
                    }.joinToString("\n")
                    kirimTeks(keluar, "200 OK", teks)
                    return@use
                }

                val nomor = bagian[1].toIntOrNull()
                val uri = nomor?.let { jalurKirim.getOrNull(it) }
                if (nomor == null || uri == null) {
                    kirimTeks(keluar, "404 Not Found", "Tidak ditemukan")
                    return@use
                }

                val nama = namaBerkasUri(uri)
                val ukuranAsli = ukuranBerkas(uri)
                val totalTerenkripsi = if (ukuranAsli >= 0) EnkripsiBerkas.ukuranTerenkripsi(ukuranAsli) else -1L

                // Lanjutan: "bytes=N-", N harus kelipatan potongan terenkripsi. Kalau tidak cocok, kirim dari awal.
                val dari = rentang?.removePrefix("bytes=")?.removeSuffix("-")?.toLongOrNull() ?: 0L
                val mulaiPotongan = if (
                    dari > 0 &&
                    dari % EnkripsiBerkas.ENC_POTONGAN == 0L &&
                    (totalTerenkripsi < 0 || dari < totalTerenkripsi)
                ) {
                    dari / EnkripsiBerkas.ENC_POTONGAN
                } else {
                    0L
                }
                val awalEnkripsi = mulaiPotongan * EnkripsiBerkas.ENC_POTONGAN

                val kepala = StringBuilder()
                if (mulaiPotongan > 0) {
                    kepala.append("HTTP/1.1 206 Partial Content\r\n")
                    if (totalTerenkripsi >= 0) {
                        kepala.append("Content-Range: bytes $awalEnkripsi-${totalTerenkripsi - 1}/$totalTerenkripsi\r\n")
                    }
                } else {
                    kepala.append("HTTP/1.1 200 OK\r\n")
                }
                kepala.append("Content-Type: application/octet-stream\r\n")
                if (totalTerenkripsi >= 0) kepala.append("Content-Length: ${totalTerenkripsi - awalEnkripsi}\r\n")
                kepala.append("Connection: close\r\n\r\n")
                keluar.write(kepala.toString().toByteArray())

                main.post { tampilStatus("Mengirim $nama...") }
                var persenTerakhir = -1
                bukaAliran(uri).use { masuk ->
                    if (mulaiPotongan > 0) {
                        EnkripsiBerkas.lewati(masuk, mulaiPotongan * EnkripsiBerkas.UKURAN_POTONGAN)
                    }
                    EnkripsiBerkas.enkripsiAliran(masuk, keluar, kunciSesi, nomor, mulaiPotongan) { dibaca ->
                        if (ukuranAsli > 0) {
                            val persen = (dibaca * 100 / ukuranAsli).toInt()
                            if (persen != persenTerakhir) {
                                persenTerakhir = persen
                                main.post { tampilStatus("Mengirim $nama: $persen%") }
                            }
                        }
                    }
                }
                keluar.flush()
            } catch (e: Exception) {
                // Penerima terputus di tengah jalan. Penerima bisa melanjutkan dari potongan terakhir.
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

    /** QR code berisi alamat dan kode pasangan. Kode itu langsung dipakai untuk menyambung. */
    private fun ambilDariQr(isi: String) {
        if (!isi.startsWith("http://")) {
            tampilStatus("QR code ini bukan dari RFile.")
            return
        }
        val kode = isi.substringAfter("?c=", "")
        if (kode.isBlank()) {
            tampilStatus("QR code ini tidak lengkap. Minta pengirim menampilkan QR code lagi.")
            return
        }
        val base = isi.substringBefore('?').trimEnd('/').substringBeforeLast('/')
        ambilBerkas(base, kode)
    }

    /**
     * Menyambung ke pengirim dengan kode pasangan: ambil salt, turunkan kunci, lalu unduh semua berkas.
     * Kode yang salah akan ditolak pengirim (404), dan tidak ada berkas yang bisa dibuka.
     */
    private fun ambilBerkas(base: String, kodeMentah: String) {
        val folder = folderTujuan
        if (folder == null) {
            tampilStatus("Folder tujuan belum dipilih. Kembali dan pilih folder dulu.")
            return
        }
        val kode = EnkripsiBerkas.kodeBersih(kodeMentah)
        if (kode.length != EnkripsiBerkas.PANJANG_KODE) {
            tampilStatus("Kode pasangan harus ${EnkripsiBerkas.PANJANG_KODE} karakter. Coba lagi.")
            return
        }

        val alamat = "$base/${EnkripsiBerkas.tokenDariKode(kode)}"
        ambilKunciWifi()
        tampilStatus("Menghubungkan ke pengirim...")
        Thread {
            try {
                val salt = EnkripsiBerkas.teksKeSalt(bacaTeksHttp("$alamat/info"))
                    ?: throw IllegalStateException("jawaban pengirim tidak dikenali")
                val kunci = EnkripsiBerkas.kunciDariKode(kode, salt)

                val baris = bacaTeksHttp("$alamat/list").lines().filter { it.isNotBlank() }
                if (baris.isEmpty()) throw IllegalStateException("pengirim tidak punya berkas")

                var sukses = 0
                val gagal = mutableListOf<String>()
                baris.forEachIndexed { i, b ->
                    val bagian = b.split("\t")
                    val nomor = bagian[0].toIntOrNull() ?: return@forEachIndexed
                    val nama = bagian.getOrElse(1) { "berkas_${i + 1}" }
                    val ukuran = bagian.getOrNull(2)?.toLongOrNull() ?: -1L
                    try {
                        unduhKeFolder(alamat, nomor, nama, ukuran, folder, kunci, "${i + 1}/${baris.size}")
                        sukses++
                    } catch (e: Exception) {
                        gagal.add("$nama: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
                main.post {
                    berhasilTerima += sukses
                    val ringkasan = "Selesai. Berhasil: $sukses dari ${baris.size} berkas."
                    tampilStatus(if (gagal.isEmpty()) ringkasan else ringkasan + "\nGagal:\n" + gagal.joinToString("\n"))
                }
            } catch (e: Exception) {
                val pesan = if (e.message?.contains("404") == true) {
                    "Kode pasangan salah, atau pengirim tidak cocok. Coba lagi."
                } else {
                    "Gagal menyambung: ${e.message ?: e.javaClass.simpleName}"
                }
                main.post { tampilStatus(pesan) }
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

    /**
     * Mengunduh satu berkas dan langsung menuliskannya ke folder tujuan dalam keadaan sudah didekripsi.
     * Kalau koneksi putus, unduhan dilanjutkan dari potongan terakhir yang sudah tersimpan.
     */
    private fun unduhKeFolder(
        alamat: String,
        nomor: Int,
        nama: String,
        ukuran: Long,
        folder: Uri,
        kunci: ByteArray,
        posisi: String,
    ) {
        val root = DocumentFile.fromTreeUri(this, folder)
            ?: throw IllegalStateException("folder tujuan tidak bisa dibuka")
        val bersih = BerkasUtil.namaAman(nama)
        val tujuan = root.createFile(BerkasUtil.mimeDari(bersih), bersih)
            ?: throw IllegalStateException("tidak bisa membuat file")

        var tersimpan = 0L          // byte asli yang sudah tertulis dengan benar
        var persenTerakhir = -1
        var percobaan = 0
        while (true) {
            percobaan++
            try {
                // Kalau ukuran file di folder tidak sama dengan yang tercatat, bagian terakhir tertulis setengah.
                // Dalam kasus itu, mulai dari awal.
                if (tujuan.length() != tersimpan) tersimpan = 0L

                val koneksi = URL("$alamat/$nomor").openConnection() as HttpURLConnection
                koneksi.connectTimeout = 10_000
                koneksi.readTimeout = 30_000
                try {
                    val potonganMulai = tersimpan / EnkripsiBerkas.UKURAN_POTONGAN
                    if (potonganMulai > 0) {
                        koneksi.setRequestProperty("Range", "bytes=${potonganMulai * EnkripsiBerkas.ENC_POTONGAN}-")
                    }
                    val kode = koneksi.responseCode
                    if (kode != HttpURLConnection.HTTP_OK && kode != HttpURLConnection.HTTP_PARTIAL) {
                        throw IllegalStateException("pengirim menjawab $kode")
                    }
                    // Kalau pengirim tidak melanjutkan (200), tulis ulang dari awal
                    val lanjut = kode == HttpURLConnection.HTTP_PARTIAL && potonganMulai > 0
                    if (!lanjut) tersimpan = 0L
                    val mulai = tersimpan / EnkripsiBerkas.UKURAN_POTONGAN

                    val keluar = contentResolver.openOutputStream(tujuan.uri, if (lanjut) "wa" else "wt")
                        ?: throw IllegalStateException("tidak bisa menulis file")
                    keluar.use { tulis ->
                        koneksi.inputStream.use { masuk ->
                            EnkripsiBerkas.dekripsiAliran(masuk, tulis, kunci, nomor, mulai) { total ->
                                tersimpan = total
                                if (ukuran > 0) {
                                    val persen = (total * 100 / ukuran).toInt()
                                    if (persen != persenTerakhir) {
                                        persenTerakhir = persen
                                        main.post { tampilStatus("Mengambil $nama ($posisi): $persen%") }
                                    }
                                }
                            }
                        }
                    }
                    return
                } finally {
                    koneksi.disconnect()
                }
            } catch (e: Exception) {
                if (percobaan >= MAKS_PERCOBAAN) {
                    tujuan.delete()
                    throw IllegalStateException("${e.message ?: e.javaClass.simpleName} (sudah dicoba $percobaan kali)")
                }
                main.post { tampilStatus("Koneksi putus. Mencoba lanjut ($percobaan dari $MAKS_PERCOBAAN) untuk $nama...") }
                Thread.sleep(2_000)
            }
        }
    }

    // ---------- Membaca berkas dari alamat (file:// atau content://) ----------

    private fun bukaAliran(uri: Uri): InputStream =
        if (uri.scheme == "file") {
            File(uri.path.orEmpty()).inputStream()
        } else {
            contentResolver.openInputStream(uri) ?: throw IllegalStateException("berkas tidak bisa dibuka")
        }

    /** Ukuran berkas dalam byte. Mengembalikan -1 kalau tidak diketahui. */
    private fun ukuranBerkas(uri: Uri): Long {
        if (uri.scheme == "file") return File(uri.path.orEmpty()).length()
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
            } ?: -1L
        } catch (e: Exception) {
            -1L
        }
    }

    /** Nama berkas asli. Kalau tidak ada, dicoba dari alamatnya. */
    private fun namaBerkasUri(uri: Uri): String {
        if (uri.scheme == "file") return File(uri.path.orEmpty()).name
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0).orEmpty()
            }
        } catch (e: Exception) {
            // Lanjut ke cara cadangan di bawah
        }
        return uri.lastPathSegment?.substringAfterLast('/').orEmpty()
    }

    /** Tab dan baris baru dibuang dari nama, karena daftar dipisah dengan tab dan baris baru. */
    private fun namaUntukDaftar(nama: String): String = nama.replace(Regex("[\\t\\r\\n]"), " ")

    // ---------- Menyimpan berkas yang diterima lewat Nearby ----------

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
        val bersih = BerkasUtil.namaAman(nama)
        val tujuan = root.createFile(BerkasUtil.mimeDari(bersih), bersih)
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
        private const val SERVICE_NSD = "_bakp._tcp."
        private const val KIRIM_NEARBY_DIR = "kirim-nearby"
        private const val MAKS_PERCOBAAN = 5
    }
}
