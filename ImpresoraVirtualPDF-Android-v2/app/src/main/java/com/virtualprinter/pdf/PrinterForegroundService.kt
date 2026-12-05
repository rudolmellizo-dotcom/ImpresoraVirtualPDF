package com.virtualprinter.pdf

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class PrinterForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.virtualprinter.pdf.ACTION_START"
        const val ACTION_STOP = "com.virtualprinter.pdf.ACTION_STOP"
        const val BROADCAST_STATUS = "com.virtualprinter.pdf.BROADCAST_STATUS"
        const val BROADCAST_NEW_TICKET = "com.virtualprinter.pdf.BROADCAST_NEW_TICKET"
        const val EXTRA_MESSAGE = "extra_message"
        const val EXTRA_PDF_PATH = "extra_pdf_path"

        private const val CHANNEL_SERVICE = "virtual_printer_service"
        private const val CHANNEL_TICKETS = "virtual_printer_tickets"
        private const val NOTIF_SERVICE_ID = 1001

        private val PORTS_TO_LISTEN = listOf(6101, 9100, 9101, 9102, 6100, 6102, 4000, 8000, 8080, 9200)

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val runningFlag = AtomicBoolean(false)
    private val serverSockets = CopyOnWriteArrayList<ServerSocket>()
    private var ticketNotifCounter = 2000

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServer()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!runningFlag.get()) {
            val notification = buildServiceNotification("Iniciando puertos de impresora virtual...")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_SERVICE_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_SERVICE_ID, notification)
            }
            Thread { startServers() }.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
    }

    private fun startServers() {
        runningFlag.set(true)
        isRunning = true
        val openedPorts = mutableListOf<Int>()
        val targetPorts = (listOf(Prefs.getPort(this)) + PORTS_TO_LISTEN).distinct()

        for (port in targetPorts) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress("0.0.0.0", port))
                serverSockets.add(ss)
                openedPorts.add(port)

                Thread {
                    while (runningFlag.get()) {
                        try {
                            val client = ss.accept()
                            Thread { handleClient(client, port) }.start()
                        } catch (_: Exception) {
                            if (!runningFlag.get()) break
                        }
                    }
                }.apply {
                    name = "VirtualPrinterPort-$port"
                    start()
                }
            } catch (_: Exception) {
            }
        }

        if (openedPorts.isEmpty()) {
            isRunning = false
            runningFlag.set(false)
            updateLiveStatus("Error: no se pudo abrir ningun puerto")
        } else {
            updateLiveStatus("Escuchando puertos: ${openedPorts.joinToString(", ")}")
        }
    }

    private fun handleClient(socket: Socket, port: Int) {
        socket.use { client ->
            try {
                client.soTimeout = 4000
                val input = client.getInputStream()
                val output = client.getOutputStream()
                val buffer = ByteArray(4096)
                val allData = ByteArrayOutputStream()
                val printData = ByteArrayOutputStream()
                var handshakeHandled = false

                updateLiveStatus("Conexion recibida en puerto $port...")

                while (true) {
                    val bytesRead = try {
                        input.read(buffer)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    if (bytesRead <= 0) break

                    val chunk = buffer.copyOf(bytesRead)
                    allData.write(chunk)

                    val reply = buildHandshakeReply(chunk)
                    if (reply != null) {
                        output.write(reply)
                        output.flush()
                        handshakeHandled = true
                        val text = String(chunk, Charsets.ISO_8859_1)
                        if (containsPrintPayload(chunk, text)) {
                            printData.write(chunk)
                            client.soTimeout = 1500
                        } else {
                            client.soTimeout = if (printData.size() > 0) 1500 else 10000
                        }
                    } else {
                        printData.write(chunk)
                        client.soTimeout = 1500
                    }
                }

                if (printData.size() == 0) {
                    if (handshakeHandled) {
                        updateLiveStatus("Puerto $port: estado OK enviado (${allData.size()} B)")
                    } else if (allData.size() == 0) {
                        updateLiveStatus("Puerto $port: prueba de conexion (0 bytes)")
                    }
                    return
                }

                val payload = printData.toByteArray()
                val result = TicketPdfConverter.convertAndSave(applicationContext, payload)
                val msg = "Puerto $port -> ${result.pdfFile.name} (${result.formatDetected})"
                updateLiveStatus(msg)
                showTicketReadyNotification(result.pdfFile.name, result.pdfFile.absolutePath)

                val intent = Intent(BROADCAST_NEW_TICKET).apply {
                    setPackage(packageName)
                    putExtra(EXTRA_MESSAGE, msg)
                    putExtra(EXTRA_PDF_PATH, result.pdfFile.absolutePath)
                }
                sendBroadcast(intent)
            } catch (e: Exception) {
                updateLiveStatus("Error en puerto $port: ${e.message}")
            }
        }
    }

    private fun containsPrintPayload(chunk: ByteArray, text: String): Boolean {
        if (text.contains("^XA") || text.contains("! 0 ") || text.contains("SIZE ") || text.contains("BITMAP ")) {
            return true
        }
        return chunk.size > 64 && !text.contains("getvar", ignoreCase = true)
    }

    private fun buildHandshakeReply(chunk: ByteArray): ByteArray? {
        val text = String(chunk, Charsets.ISO_8859_1)

        // Zebra ZPL Host Status (~HS o DLE+HS 0x10 0x48 0x53 usado por Zebra SDK)
        if (text.contains("~HS", ignoreCase = true) ||
            text.contains("\u0010HS", ignoreCase = true) ||
            (chunk.size <= 8 && text.trim().equals("HS", ignoreCase = true))
        ) {
            val hs = "\u0002030,0,0,0800,000,0,0,0,000,0,0,0\u0003\r\n" +
                "\u0002001,0,0,0,0,2,6,0,00000000,1,000\u0003\r\n" +
                "\u00021234,0\u0003\r\n"
            return hs.toByteArray(Charsets.US_ASCII)
        }

        // Zebra ZPL Host Identification (~HI o DLE+HI)
        if (text.contains("~HI", ignoreCase = true) || text.contains("\u0010HI", ignoreCase = true)) {
            return "\u0002ZQ520-203dpi,V84.20.21Z,8,8192KB\u0003\r\n".toByteArray(Charsets.US_ASCII)
        }

        // Zebra SGD getvar
        if (text.contains("getvar", ignoreCase = true)) {
            val resp = when {
                text.contains("appl.name", ignoreCase = true) -> "\"V84.20.21Z\"\r\n"
                text.contains("device.languages", ignoreCase = true) -> "\"zpl\"\r\n"
                text.contains("device.friendly_name", ignoreCase = true) -> "\"Urovo N400\"\r\n"
                text.contains("device.pnp_option", ignoreCase = true) -> "\"zpl\"\r\n"
                text.contains("ezpl.media_type", ignoreCase = true) -> "\"mark\"\r\n"
                text.contains("ezpl.print_width", ignoreCase = true) -> "\"800\"\r\n"
                text.contains("zpl.label_length", ignoreCase = true) -> "\"800\"\r\n"
                text.contains("head.latch", ignoreCase = true) -> "\"closed\"\r\n"
                text.contains("media.status", ignoreCase = true) -> "\"ok\"\r\n"
                else -> "\"ok\"\r\n"
            }
            return resp.toByteArray(Charsets.US_ASCII)
        }

        // Consultas binarias cortas (ESC/POS, TSPL, CPCL)
        if (chunk.size <= 16) {
            for (i in 0 until chunk.size - 1) {
                val b0 = chunk[i].toInt() and 0xFF
                val b1 = chunk[i + 1].toInt() and 0xFF
                if ((b0 == 0x10 && b1 == 0x04) || (b0 == 0x1D && b1 == 0x72)) {
                    return byteArrayOf(0x16)
                }
                if (b0 == 0x1B && b1 == 0x68) {
                    return byteArrayOf(0x00)
                }
                if (i + 2 < chunk.size && b0 == 0x1B && b1 == 0x21 && (chunk[i + 2].toInt() and 0xFF) == 0x3F) {
                    return byteArrayOf(0x00)
                }
            }
        }
        return null
    }

    private fun stopServer() {
        runningFlag.set(false)
        isRunning = false
        for (ss in serverSockets) {
            try {
                ss.close()
            } catch (_: Exception) {
            }
        }
        serverSockets.clear()
        notifyUiStatus("Impresora Virtual detenida")
    }

    private fun updateLiveStatus(message: String) {
        notifyUiStatus(message)
        if (isRunning) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_SERVICE_ID, buildServiceNotification(message))
        }
    }

    private fun notifyUiStatus(message: String) {
        val intent = Intent(BROADCAST_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_MESSAGE, message)
        }
        sendBroadcast(intent)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE,
                "Servicio de Impresora Virtual",
                NotificationManager.IMPORTANCE_LOW
            )
            val ticketsChannel = NotificationChannel(
                CHANNEL_TICKETS,
                "Tickets PDF recibidos",
                NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(serviceChannel)
            nm.createNotificationChannel(ticketsChannel)
        }
    }

    private fun buildServiceNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(this, 0, openIntent, pendingFlags)

        val stopIntent = Intent(this, PrinterForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(this, 1, stopIntent, pendingFlags)

        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setContentTitle("Impresora Virtual PDF activa")
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Detener", stopPi)
            .build()
    }

    private fun showTicketReadyNotification(fileName: String, pdfPath: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            putExtra(EXTRA_PDF_PATH, pdfPath)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pi = PendingIntent.getActivity(this, ticketNotifCounter, openIntent, pendingFlags)

        val notification = NotificationCompat.Builder(this, CHANNEL_TICKETS)
            .setContentTitle("Nuevo ticket convertido a PDF")
            .setContentText("$fileName - Toca para abrir, imprimir o compartir")
            .setSmallIcon(android.R.drawable.ic_menu_agenda)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(ticketNotifCounter++, notification)
    }
}
