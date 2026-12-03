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

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val runningFlag = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null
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
            val port = Prefs.getPort(this)
            val notification = buildServiceNotification(port)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_SERVICE_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_SERVICE_ID, notification)
            }
            startServer(port)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
    }

    private fun startServer(port: Int) {
        runningFlag.set(true)
        isRunning = true
        notifyUiStatus("Impresora Virtual activa en puerto $port")

        serverThread = Thread {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress("0.0.0.0", port))
                serverSocket = ss

                while (runningFlag.get()) {
                    try {
                        val client = ss.accept()
                        Thread { handleClient(client) }.start()
                    } catch (_: Exception) {
                        if (!runningFlag.get()) break
                    }
                }
            } catch (e: Exception) {
                notifyUiStatus("Error abriendo puerto $port: ${e.message}")
            } finally {
                isRunning = false
                runningFlag.set(false)
                notifyUiStatus("Servicio detenido")
            }
        }.apply {
            name = "VirtualPrinterServerThread"
            start()
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 2000
                val input = client.getInputStream()
                val buffer = ByteArray(4096)
                val out = ByteArrayOutputStream()

                while (true) {
                    val bytesRead = try {
                        input.read(buffer)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    if (bytesRead <= 0) break
                    out.write(buffer, 0, bytesRead)
                    client.soTimeout = 1000
                }

                val data = out.toByteArray()
                if (data.isEmpty()) {
                    notifyUiStatus("Prueba de conexion recibida (0 bytes)")
                    return
                }

                val result = TicketPdfConverter.convertAndSave(applicationContext, data)
                val msg = "Ticket guardado: ${result.pdfFile.name} (${result.formatDetected})"
                showTicketReadyNotification(result.pdfFile.name, result.pdfFile.absolutePath)

                val intent = Intent(BROADCAST_NEW_TICKET).apply {
                    setPackage(packageName)
                    putExtra(EXTRA_MESSAGE, msg)
                    putExtra(EXTRA_PDF_PATH, result.pdfFile.absolutePath)
                }
                sendBroadcast(intent)
            } catch (e: Exception) {
                notifyUiStatus("Error procesando ticket: ${e.message}")
            }
        }
    }

    private fun stopServer() {
        runningFlag.set(false)
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        notifyUiStatus("Impresora Virtual detenida")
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

    private fun buildServiceNotification(port: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(this, 0, openIntent, pendingFlags)

        val stopIntent = Intent(this, PrinterForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(this, 1, stopIntent, pendingFlags)

        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setContentTitle("Impresora Virtual PDF activa")
            .setContentText("Escuchando en IP 127.0.0.1 : $port")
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
