package com.virtualprinter.pdf

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.print.PrintAttributes
import android.print.PrintManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var btnToggleService: MaterialButton
    private lateinit var tvConnectionInfo: TextView
    private lateinit var btnCopyIp: MaterialButton
    private lateinit var switchLetterFormat: SwitchMaterial
    private lateinit var switchSaveRaw: SwitchMaterial
    private lateinit var btnTestPrint: MaterialButton
    private lateinit var btnRefresh: MaterialButton
    private lateinit var tvLastLog: TextView
    private lateinit var listTickets: ListView

    private val pdfFiles = mutableListOf<File>()
    private lateinit var adapter: TicketListAdapter

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                PrinterForegroundService.BROADCAST_STATUS -> {
                    val msg = intent.getStringExtra(PrinterForegroundService.EXTRA_MESSAGE)
                    if (!msg.isNullOrBlank()) tvLastLog.text = msg
                    updateServiceUi()
                }
                PrinterForegroundService.BROADCAST_NEW_TICKET -> {
                    val msg = intent.getStringExtra(PrinterForegroundService.EXTRA_MESSAGE)
                    if (!msg.isNullOrBlank()) tvLastLog.text = msg
                    loadTicketsList()
                    Toast.makeText(this@MainActivity, "Nuevo ticket PDF listo", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        btnToggleService = findViewById(R.id.btnToggleService)
        tvConnectionInfo = findViewById(R.id.tvConnectionInfo)
        btnCopyIp = findViewById(R.id.btnCopyIp)
        switchLetterFormat = findViewById(R.id.switchLetterFormat)
        switchSaveRaw = findViewById(R.id.switchSaveRaw)
        btnTestPrint = findViewById(R.id.btnTestPrint)
        btnRefresh = findViewById(R.id.btnRefresh)
        tvLastLog = findViewById(R.id.tvLastLog)
        listTickets = findViewById(R.id.listTickets)

        adapter = TicketListAdapter()
        listTickets.adapter = adapter

        switchLetterFormat.isChecked = Prefs.isLetterFormat(this)
        switchSaveRaw.isChecked = Prefs.isSaveRaw(this)

        switchLetterFormat.setOnCheckedChangeListener { _, isChecked ->
            Prefs.setLetterFormat(this, isChecked)
        }
        switchSaveRaw.setOnCheckedChangeListener { _, isChecked ->
            Prefs.setSaveRaw(this, isChecked)
        }

        btnToggleService.setOnClickListener {
            if (PrinterForegroundService.isRunning) {
                stopPrinterService()
            } else {
                requestPermissionsIfNeededAndStart()
            }
        }

        btnCopyIp.setOnClickListener {
            val wifiIp = getWifiIpv4Address()
            val options = if (wifiIp != null) {
                arrayOf("127.0.0.1 (Recomendada en el mismo celular)", "$wifiIp (IP Wi-Fi del celular)")
            } else {
                arrayOf("127.0.0.1 (Recomendada en el mismo celular)")
            }
            AlertDialog.Builder(this)
                .setTitle("Copiar IP para Coordinadora")
                .setItems(options) { _, which ->
                    val ipToCopy = if (which == 0) "127.0.0.1" else wifiIp ?: "127.0.0.1"
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("IP Impresora", ipToCopy))
                    Toast.makeText(this, "IP copiada: $ipToCopy (Puerto 9100)", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        btnTestPrint.setOnClickListener {
            sendTestTicket()
        }

        btnRefresh.setOnClickListener {
            updateConnectionInfo()
            loadTicketsList()
            updateServiceUi()
        }

        listTickets.setOnItemClickListener { _, _, position, _ ->
            if (position in pdfFiles.indices) {
                showTicketActionsDialog(pdfFiles[position])
            }
        }

        updateConnectionInfo()
        updateServiceUi()
        loadTicketsList()
        handleIncomingNotificationIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingNotificationIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter().apply {
            addAction(PrinterForegroundService.BROADCAST_STATUS)
            addAction(PrinterForegroundService.BROADCAST_NEW_TICKET)
        }
        ContextCompat.registerReceiver(this, serviceReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        updateConnectionInfo()
        updateServiceUi()
        loadTicketsList()
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(serviceReceiver)
        } catch (_: Exception) {
        }
    }

    private fun handleIncomingNotificationIntent(intent: Intent?) {
        val pdfPath = intent?.getStringExtra(PrinterForegroundService.EXTRA_PDF_PATH) ?: return
        val file = File(pdfPath)
        if (file.exists()) {
            showTicketActionsDialog(file)
        }
    }

    private fun requestPermissionsIfNeededAndStart() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 101)
        }
        startPrinterService()
    }

    private fun startPrinterService() {
        val intent = Intent(this, PrinterForegroundService::class.java).apply {
            action = PrinterForegroundService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        tvLastLog.text = "Iniciando servidor de impresora virtual..."
        tvStatus.postDelayed({ updateServiceUi() }, 300)
    }

    private fun stopPrinterService() {
        val intent = Intent(this, PrinterForegroundService::class.java).apply {
            action = PrinterForegroundService.ACTION_STOP
        }
        startService(intent)
        tvStatus.postDelayed({ updateServiceUi() }, 300)
    }

    private fun updateServiceUi() {
        val active = PrinterForegroundService.isRunning
        if (active) {
            tvStatus.text = "ACTIVA (Escuchando :9100)"
            tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_active))
            btnToggleService.text = "Detener"
        } else {
            tvStatus.text = "DETENIDA"
            tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_stopped))
            btnToggleService.text = "Iniciar"
        }
    }

    private fun updateConnectionInfo() {
        val wifiIp = getWifiIpv4Address() ?: "No conectado a Wi-Fi"
        val port = Prefs.getPort(this)
        tvConnectionInfo.text = "IP Local: 127.0.0.1  |  Puerto: $port\nIP Wi-Fi: $wifiIp"
    }

    private fun getWifiIpv4Address(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addresses = nif.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun loadTicketsList() {
        val dir = TicketPdfConverter.getTicketsDir(this)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".pdf", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        pdfFiles.clear()
        pdfFiles.addAll(files)
        adapter.notifyDataSetChanged()
    }

    private fun showTicketActionsDialog(pdfFile: File) {
        val actions = arrayOf(
            "Abrir PDF",
            "Imprimir (Impresora laser/tinta)",
            "Compartir PDF (WhatsApp / PC / Correo)",
            "Eliminar de esta lista"
        )
        AlertDialog.Builder(this)
            .setTitle(pdfFile.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> openPdf(pdfFile)
                    1 -> printPdf(pdfFile)
                    2 -> sharePdf(pdfFile)
                    3 -> {
                        pdfFile.delete()
                        loadTicketsList()
                    }
                }
            }
            .show()
    }

    private fun getFileUri(file: File): Uri {
        return FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
    }

    private fun openPdf(file: File) {
        try {
            val uri = getFileUri(file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/pdf")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Abrir ticket PDF con"))
        } catch (e: Exception) {
            Toast.makeText(this, "No se encontro visor PDF: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun sharePdf(file: File) {
        try {
            val uri = getFileUri(file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Compartir ticket PDF"))
        } catch (e: Exception) {
            Toast.makeText(this, "Error al compartir: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun printPdf(file: File) {
        try {
            val printManager = getSystemService(Context.PRINT_SERVICE) as PrintManager
            val attrs = PrintAttributes.Builder()
                .setMediaSize(PrintAttributes.MediaSize.NA_LETTER)
                .build()
            printManager.print(file.nameWithoutExtension, PdfPrintAdapter(file), attrs)
        } catch (e: Exception) {
            Toast.makeText(this, "Error al abrir impresion: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendTestTicket() {
        if (!PrinterForegroundService.isRunning) {
            Toast.makeText(this, "Primero pulsa 'Iniciar' para encender la impresora virtual", Toast.LENGTH_SHORT).show()
            return
        }
        val port = Prefs.getPort(this)
        Thread {
            try {
                val now = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault()).format(Date())
                val sample = "\u001B@" +
                    "========================================\n" +
                    "       TICKET DE PRUEBA VIRTUAL         \n" +
                    "========================================\n" +
                    "Fecha: $now\n" +
                    "IP: 127.0.0.1  Puerto: $port\n" +
                    "----------------------------------------\n" +
                    "Guia: 000012345678\n" +
                    "Estado: Conexion exitosa!\n" +
                    "Listo para convertir tickets a PDF.\n" +
                    "========================================\n\n\n"
                Socket("127.0.0.1", port).use { sock ->
                    sock.getOutputStream().write(sample.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Error en prueba: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private inner class TicketListAdapter : BaseAdapter() {
        private val timeFmt = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault())

        override fun getCount(): Int = pdfFiles.size
        override fun getItem(position: Int): Any = pdfFiles[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.item_ticket, parent, false)
            val file = pdfFiles[position]
            val tvName = view.findViewById<TextView>(R.id.tvTicketName)
            val tvMeta = view.findViewById<TextView>(R.id.tvTicketMeta)

            val kb = (file.length() / 1024.0)
            val sizeStr = String.format(Locale.US, "%.1f KB", if (kb < 0.1) 0.1 else kb)
            tvName.text = file.name
            tvMeta.text = "${timeFmt.format(Date(file.lastModified()))}  |  $sizeStr  |  Descargas/TicketsPDF"
            return view
        }
    }
}
