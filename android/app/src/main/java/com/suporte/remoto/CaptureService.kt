package com.suporte.remoto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.DownloadManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Environment
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Serviço que captura a tela (MediaProjection), comprime em JPEG e envia ao servidor
 * por WebSocket. Só envia imagens enquanto o técnico estiver com o painel aberto.
 */
class CaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_SERVER = "server"
        const val EXTRA_CODE = "code"
        const val ACTION_STOP = "com.suporte.remoto.STOP"

        @Volatile var isRunning = false
        @Volatile var currentCode: String? = null
        /** Endereço HTTP do servidor (ex.: https://suporte.onrender.com) para enviar arquivos. */
        @Volatile var currentHttpBase: String? = null
        @Volatile var lastStatus = "Abra o link enviado pelo suporte ou digite o código."
        @Volatile var statusListener: ((String, Boolean) -> Unit)? = null
        @Volatile private var instance: CaptureService? = null

        private const val TAG = "SuporteRemoto"
        private const val CH_ONGOING = "compartilhando"
        private const val CH_MSG = "mensagens"
        private const val NOTIF_ID = 1
        private const val MSG_NOTIF_ID = 2
        private const val REQ_NOTIF_ID = 3

        // Ajustes de qualidade x consumo de dados
        private const val FRAME_INTERVAL_MS = 200L   // até 5 imagens por segundo
        private const val MAX_SHORT_SIDE = 720        // resolução máxima (lado menor)
        private const val JPEG_QUALITY = 60
        private const val MAX_QUEUE_BYTES = 400_000L  // rede lenta: pula quadros
        private const val KEEPALIVE_MS = 2000L        // reenvia a última imagem se a tela estiver parada

        val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .pingInterval(20, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .connectTimeout(15, TimeUnit.SECONDS)
                .build()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var capW = 0
    private var capH = 0

    private var ws: WebSocket? = null
    @Volatile private var wsOpen = false
    @Volatile private var viewerConnected = false
    @Volatile private var stopping = false
    @Volatile private var fatal = false
    @Volatile private var dirty = true

    private var server = ""
    private var code = ""
    private var rawBitmap: Bitmap? = null
    private var contentW = 0
    private var contentH = 0
    private var lastSent = 0L
    private var tickCount = 0
    private val out = ByteArrayOutputStream(256 * 1024)

    // Downloads em andamento: id do DownloadManager -> nome do arquivo
    private val downloads = ConcurrentHashMap<Long, String>()
    private var receiverRegistered = false
    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
            val name = downloads.remove(id) ?: return
            var ok = false
            try {
                val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                    if (c.moveToFirst()) {
                        ok = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) ==
                            DownloadManager.STATUS_SUCCESSFUL
                    }
                }
            } catch (e: Exception) { }
            ws?.send(JSONObject().put("type", "file_saved").put("name", name).put("ok", ok).toString())
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        createChannels()
        try {
            val n = ongoingNotification("Conectando ao suporte…")
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground falhou", e)
            stopSelf()
            return START_NOT_STICKY
        }

        if (projection != null) return START_NOT_STICKY // já em andamento

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        server = intent?.getStringExtra(EXTRA_SERVER).orEmpty()
        code = intent?.getStringExtra(EXTRA_CODE).orEmpty()
        if (data == null || server.isEmpty() || code.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        instance = this
        isRunning = true
        currentCode = code
        currentHttpBase = server.replaceFirst("wss://", "https://").replaceFirst("ws://", "http://")
            .substringBefore("?").removeSuffix("/").removeSuffix("/ws")

        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(downloadReceiver, filter, Context.RECEIVER_EXPORTED)
        else registerReceiver(downloadReceiver, filter)
        receiverRegistered = true

        val t = HandlerThread("captura").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = try { mpm.getMediaProjection(resultCode, data) } catch (e: Exception) { null }
        if (mp == null) {
            setStatus("Não foi possível iniciar o compartilhamento.", false)
            stopSelf()
            return START_NOT_STICKY
        }
        projection = mp
        // Obrigatório no Android 14+ antes de criar a tela virtual
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopSelf() }
            }
        }, h)

        try {
            setupDisplay()
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao criar a captura", e)
            setStatus("Não foi possível capturar a tela neste aparelho.", false)
            stopSelf()
            return START_NOT_STICKY
        }

        connect()
        h.post(captureLoop)
        return START_NOT_STICKY
    }

    // ---------- Captura ----------
    private fun computeSize(): Triple<Int, Int, Int> {
        val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        val w = m.widthPixels
        val h = m.heightPixels
        val scale = min(1f, MAX_SHORT_SIDE.toFloat() / min(w, h))
        return Triple(((w * scale).toInt() / 2) * 2, ((h * scale).toInt() / 2) * 2, m.densityDpi)
    }

    private fun setupDisplay() {
        val (w, h, dpi) = computeSize()
        capW = w; capH = h
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        virtualDisplay = projection!!.createVirtualDisplay(
            "suporte-remoto", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface, null, handler
        )
    }

    /** Celular girou: ajusta a captura para a nova orientação. */
    private fun checkRotation() {
        val (w, h, dpi) = computeSize()
        if (w == capW && h == capH) return
        val old = reader
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        virtualDisplay?.resize(w, h, dpi)
        virtualDisplay?.surface = r.surface
        reader = r
        capW = w; capH = h
        old?.close()
        rawBitmap = null
        sendInfo()
    }

    private val captureLoop = object : Runnable {
        override fun run() {
            if (stopping) return
            try {
                tick()
            } catch (e: Exception) {
                Log.w(TAG, "Erro no quadro", e)
            }
            handler?.postDelayed(this, FRAME_INTERVAL_MS)
        }
    }

    private fun tick() {
        if (++tickCount % 5 == 0) checkRotation()

        // Copia a imagem mais recente (se a tela mudou)
        reader?.acquireLatestImage()?.let { image ->
            try {
                val plane = image.planes[0]
                val ps = plane.pixelStride
                val rs = plane.rowStride
                val rowW = rs / ps
                var bmp = rawBitmap
                if (bmp == null || bmp.width != rowW || bmp.height != image.height) {
                    bmp = Bitmap.createBitmap(rowW, image.height, Bitmap.Config.ARGB_8888)
                    rawBitmap = bmp
                }
                val buf = plane.buffer
                buf.rewind()
                val needed = rs * image.height
                val src = if (buf.remaining() >= needed) buf else {
                    ByteBuffer.allocate(needed).also { it.put(buf); it.rewind() }
                }
                bmp!!.copyPixelsFromBuffer(src)
                contentW = image.width
                contentH = image.height
                dirty = true
            } finally {
                image.close()
            }
        }

        // Envia só se o técnico estiver assistindo e a rede der conta
        val socket = ws ?: return
        val bmp = rawBitmap ?: return
        if (!wsOpen || !viewerConnected) return
        if (socket.queueSize() > MAX_QUEUE_BYTES) return
        val now = System.currentTimeMillis()
        if (!dirty && now - lastSent < KEEPALIVE_MS) return

        val frame = if (bmp.width != contentW) Bitmap.createBitmap(bmp, 0, 0, contentW, contentH) else bmp
        out.reset()
        frame.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        if (frame !== bmp) frame.recycle()
        socket.send(out.toByteArray().toByteString())
        dirty = false
        lastSent = now
    }

    // ---------- Conexão ----------
    private fun connect() {
        if (stopping) return
        val url = server + (if (server.contains('?')) "&" else "?") + "role=device&code=" + code
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            setStatus("Endereço do servidor inválido.", false)
            mainHandler.post { stopSelf() }
            return
        }
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws) return
                wsOpen = true
                sendInfo()
                setStatus("Conectado. Aguardando o suporte abrir sua tela…", true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                val msg = try { JSONObject(text) } catch (e: Exception) { return }
                when (msg.optString("type")) {
                    "welcome", "viewer" -> {
                        viewerConnected = if (msg.has("connected")) msg.optBoolean("connected") else msg.optBoolean("viewerConnected")
                        dirty = true
                        setStatus(
                            if (viewerConnected) "O suporte está vendo sua tela." else "Conectado. Aguardando o suporte abrir sua tela…",
                            true
                        )
                    }
                    "message" -> showMessage(msg.optString("text"))
                    "file" -> msg.optJSONObject("file")?.let { receiveFile(it) }
                    "request_file" -> onFileRequested()
                    "stop" -> {
                        fatal = true
                        setStatus("Atendimento encerrado pelo suporte.", false)
                        mainHandler.post { stopSelf() }
                    }
                    "error" -> {
                        fatal = true
                        setStatus(msg.optString("message", "Erro de conexão."), false)
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket === ws) onDisconnected(code)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === ws) onDisconnected(-1)
            }
        })
    }

    private fun onDisconnected(closeCode: Int) {
        wsOpen = false
        viewerConnected = false
        if (stopping) return
        if (fatal || closeCode == 4004 || closeCode == 4009 || closeCode == 1000) {
            if (closeCode == 4009) setStatus("Este atendimento foi aberto em outro aparelho.", false)
            else if (closeCode == 4004 && !fatal) setStatus("Código inválido ou expirado. Peça um novo link ao suporte.", false)
            mainHandler.post { stopSelf() }
            return
        }
        setStatus("Sem conexão. Tentando reconectar…", true)
        handler?.postDelayed({ connect() }, 3000)
    }

    private fun sendInfo() {
        val socket = ws ?: return
        if (!wsOpen) return
        val (w, h) = try {
            val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            dm.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
            m.widthPixels to m.heightPixels
        } catch (e: Exception) { 0 to 0 }
        val battery = try {
            (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (e: Exception) { -1 }
        val info = JSONObject()
            .put("type", "info")
            .put("model", (Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL).trim())
            .put("android", Build.VERSION.RELEASE)
            .put("width", w)
            .put("height", h)
        if (battery in 0..100) info.put("battery", battery)
        socket.send(info.toString())
    }

    // ---------- Status e notificações ----------
    private fun setStatus(msg: String, running: Boolean) {
        if (instance !== this) return
        lastStatus = msg
        if (running && !stopping) {
            try {
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, ongoingNotification(msg))
            } catch (e: Exception) { /* sem permissão de notificação */ }
        }
        statusListener?.invoke(msg, running && !stopping)
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CH_ONGOING, "Compartilhamento de tela", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_MSG, "Mensagens do suporte", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    private fun builder(channel: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channel)
        else @Suppress("DEPRECATION") Notification.Builder(this)

    private fun ongoingNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return builder(CH_ONGOING)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Compartilhando sua tela com o suporte")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Parar", stop).build())
            .build()
    }

    private fun showMessage(text: String) {
        if (text.isBlank()) return
        val b = builder(CH_MSG)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Mensagem do suporte")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
        if (Build.VERSION.SDK_INT < 26) {
            @Suppress("DEPRECATION")
            b.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL)
        }
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(MSG_NOTIF_ID, b.build())
        } catch (e: Exception) { }
        mainHandler.post { Toast.makeText(this, "Suporte: $text", Toast.LENGTH_LONG).show() }
    }

    // ---------- Arquivos ----------
    /** Baixa o arquivo enviado pelo técnico para Downloads/Suporte. */
    private fun receiveFile(f: JSONObject) {
        val url = f.optString("url")
        val name = f.optString("name", "arquivo").replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "arquivo" }
        if (!url.startsWith("http")) return
        try {
            val req = DownloadManager.Request(Uri.parse(url))
                .setTitle(name)
                .setDescription("Arquivo enviado pelo suporte")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Suporte/$name")
            val mime = f.optString("mime")
            if (mime.isNotBlank() && mime != "application/octet-stream") req.setMimeType(mime)
            val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            downloads[dm.enqueue(req)] = f.optString("name", name)
            mainHandler.post { Toast.makeText(this, "Recebendo arquivo do suporte: $name", Toast.LENGTH_LONG).show() }
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao baixar arquivo", e)
            ws?.send(JSONObject().put("type", "file_saved").put("name", f.optString("name")).put("ok", false).toString())
            mainHandler.post {
                Toast.makeText(this, "Não foi possível salvar o arquivo. Verifique a permissão de armazenamento.", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** O técnico pediu um arquivo: abre o seletor (se o app estiver aberto) ou avisa por notificação. */
    private fun onFileRequested() {
        val open = MainActivity.fileRequestHandler
        if (open != null) {
            mainHandler.post { open() }
            return
        }
        val pi = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java)
                .setAction(MainActivity.ACTION_PICK_FILE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = builder(CH_MSG)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("O suporte pediu um arquivo")
            .setContentText("Toque aqui para escolher o arquivo e enviar.")
            .setContentIntent(pi)
            .setAutoCancel(true)
        if (Build.VERSION.SDK_INT < 26) {
            @Suppress("DEPRECATION")
            b.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL)
        }
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(REQ_NOTIF_ID, b.build())
        } catch (e: Exception) { }
        mainHandler.post { Toast.makeText(this, "O suporte pediu um arquivo. Toque na notificação.", Toast.LENGTH_LONG).show() }
    }

    // ---------- Encerramento ----------
    override fun onDestroy() {
        stopping = true
        handler?.removeCallbacksAndMessages(null)
        if (receiverRegistered) {
            try { unregisterReceiver(downloadReceiver) } catch (e: Exception) { }
            receiverRegistered = false
        }
        try {
            ws?.send("{\"type\":\"bye\"}")
            ws?.close(1000, "bye")
        } catch (e: Exception) { }
        ws = null
        try { virtualDisplay?.release() } catch (e: Exception) { }
        try { reader?.close() } catch (e: Exception) { }
        try { projection?.stop() } catch (e: Exception) { }
        projection = null
        thread?.quitSafely()
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
        if (instance === this) {
            instance = null
            isRunning = false
            currentCode = null
            currentHttpBase = null
            if (!fatal) lastStatus = "Compartilhamento encerrado."
            statusListener?.invoke(lastStatus, false)
        }
        super.onDestroy()
    }
}
