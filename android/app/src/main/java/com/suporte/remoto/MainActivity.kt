package com.suporte.remoto

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONObject

/**
 * Tela única do app.
 * - Aberta pelo link: já recebe servidor + código e pede a permissão de compartilhar a tela.
 * - Aberta pelo ícone: o colaborador digita o código de 6 dígitos.
 */
class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var codeInput: EditText
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var fileButton: Button
    @Volatile private var uploading = false

    private var pendingServer: String? = null
    private var pendingCode: String? = null

    companion object {
        private const val REQ_CAPTURE = 1001
        private const val REQ_NOTIF = 1002
        private const val REQ_FILE = 1003
        private const val PREFS = "suporte"
        private const val MAX_FILE_BYTES = 50L * 1024 * 1024
        const val ACTION_PICK_FILE = "com.suporte.remoto.PICK_FILE"

        /** Preenchido enquanto esta tela está aberta: o serviço chama para abrir o seletor na hora. */
        @Volatile var fileRequestHandler: (() -> Unit)? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        CaptureService.statusListener = { msg, running -> runOnUiThread { showStatus(msg, running) } }
        fileRequestHandler = { runOnUiThread { openFilePicker() } }
        showStatus(CaptureService.lastStatus, CaptureService.isRunning)
    }

    override fun onPause() {
        super.onPause()
        CaptureService.statusListener = null
        fileRequestHandler = null
    }

    // ---------- Link recebido ----------
    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == ACTION_PICK_FILE) {
            intent.action = null
            openFilePicker()
            return
        }
        val data: Uri = intent.data ?: return
        if (data.scheme != "suporteremoto") return
        val server = data.getQueryParameter("server")?.trim().orEmpty()
        val code = data.getQueryParameter("code")?.trim().orEmpty()
        if (!server.startsWith("ws://") && !server.startsWith("wss://")) return
        if (!code.matches(Regex("\\d{6}"))) return

        prefs().edit().putString("server", server).apply()
        codeInput.setText(code)
        // Evita reprocessar o mesmo link se a tela for recriada
        intent.data = null

        if (CaptureService.isRunning && CaptureService.currentCode == code) {
            showStatus("Sua tela já está sendo compartilhada.", true)
            return
        }
        begin(server, code)
    }

    // ---------- Fluxo de início ----------
    private fun onStartClicked() {
        val code = codeInput.text.toString().trim()
        if (!code.matches(Regex("\\d{6}"))) {
            toast("Digite o código de 6 números que o suporte enviou.")
            return
        }
        val server = prefs().getString("server", null)?.takeIf { it.isNotBlank() }
            ?: BuildConfig.DEFAULT_SERVER.takeIf { it.isNotBlank() }
        if (server == null) {
            toast("Abra o link que o suporte enviou para conectar pela primeira vez.")
            return
        }
        begin(server, code)
    }

    private fun begin(server: String, code: String) {
        if (CaptureService.isRunning) stopService(Intent(this, CaptureService::class.java))
        pendingServer = server
        pendingCode = code

        // Android 13+: notificações. Android 9 ou anterior: salvar arquivos recebidos.
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) needed += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT <= 28 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_NOTIF)
            return
        }
        askCapturePermission()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Mesmo se negar a notificação, seguimos: o compartilhamento funciona do mesmo jeito.
        if (requestCode == REQ_NOTIF) askCapturePermission()
    }

    private fun askCapturePermission() {
        showStatus("Na próxima janela, escolha \"Tela inteira\" (se aparecer) e toque em \"Iniciar agora\" ou \"Compartilhar tela\".", false)
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) uploadFile(uri)
            return
        }
        if (requestCode != REQ_CAPTURE) return
        val server = pendingServer
        val code = pendingCode
        if (resultCode != RESULT_OK || data == null || server == null || code == null) {
            showStatus("Compartilhamento não autorizado. Toque em \"Iniciar suporte\" para tentar de novo.", false)
            return
        }
        val svc = Intent(this, CaptureService::class.java).apply {
            putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(CaptureService.EXTRA_RESULT_DATA, data)
            putExtra(CaptureService.EXTRA_SERVER, server)
            putExtra(CaptureService.EXTRA_CODE, code)
        }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
        showStatus("Conectando ao suporte…", true)
        toast("Pronto! O suporte já pode ver sua tela. Pode sair deste app.")
        // Volta para a tela inicial para o colaborador mostrar o problema
        startButton.postDelayed({ moveTaskToBack(true) }, 1200)
    }

    // ---------- Arquivos ----------
    private fun openFilePicker() {
        if (!CaptureService.isRunning || CaptureService.currentHttpBase == null) {
            toast("Inicie o suporte primeiro para poder enviar arquivos.")
            return
        }
        if (uploading) {
            toast("Aguarde: ainda estou enviando o arquivo anterior.")
            return
        }
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(pick, REQ_FILE)
        } catch (e: Exception) {
            startActivityForResult(Intent.createChooser(
                Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                "Escolha o arquivo"), REQ_FILE)
        }
    }

    private fun uploadFile(uri: Uri) {
        val base = CaptureService.currentHttpBase
        val code = CaptureService.currentCode
        if (base == null || code == null) {
            toast("O atendimento foi encerrado.")
            return
        }
        var name = "arquivo"
        var size = -1L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) c.getString(ni)?.let { name = it }
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (e: Exception) { }
        if (size > MAX_FILE_BYTES) {
            toast("Arquivo muito grande. O limite é 50 MB.")
            return
        }
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        val body = object : RequestBody() {
            override fun contentType() = mime.toMediaTypeOrNull()
            override fun contentLength() = size
            override fun writeTo(sink: BufferedSink) {
                val input = contentResolver.openInputStream(uri) ?: throw java.io.IOException("Arquivo indisponível")
                input.use { sink.writeAll(it.source()) }
            }
        }
        val request = Request.Builder()
            .url("$base/api/device/upload/$code")
            .header("X-File-Name", Uri.encode(name))
            .post(body)
            .build()

        uploading = true
        statusText.text = "Enviando \"$name\" ao suporte…"
        Thread {
            val result = try {
                CaptureService.http.newCall(request).execute().use { resp ->
                    if (resp.isSuccessful) {
                        null
                    } else {
                        val msg = try {
                            JSONObject(resp.body?.string() ?: "").optString("error")
                        } catch (e: Exception) {
                            ""
                        }
                        if (msg.isBlank()) "Erro ${resp.code}" else msg
                    }
                }
            } catch (e: Exception) {
                "Falha de conexão. Tente de novo."
            }
            runOnUiThread {
                uploading = false
                if (result == null) {
                    statusText.text = "Arquivo \"$name\" enviado ao suporte ✓"
                    toast("Arquivo enviado ao suporte ✓")
                } else {
                    statusText.text = "Não foi possível enviar o arquivo: $result"
                    toast("Não foi possível enviar: $result")
                }
            }
        }.start()
    }

    // ---------- Interface ----------
    private fun showStatus(msg: String, running: Boolean) {
        statusText.text = msg
        stopButton.visibility = if (running) View.VISIBLE else View.GONE
        startButton.visibility = if (running) View.GONE else View.VISIBLE
        fileButton.visibility = if (running) View.VISIBLE else View.GONE
        codeInput.isEnabled = !running
    }

    private fun buildUi() {
        val pad = dp(24)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(48), pad, pad)
            setBackgroundColor(Color.parseColor("#F4F5F7"))
        }

        root.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#1D2433"))
        })
        root.addView(TextView(this).apply {
            text = "Mostre sua tela para o suporte da empresa. Você pode parar quando quiser."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.parseColor("#6B7385"))
            setPadding(0, dp(6), 0, dp(24))
        })

        root.addView(TextView(this).apply {
            text = "Código do atendimento"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#6B7385"))
        })
        codeInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            hint = "000000"
            gravity = Gravity.CENTER
            letterSpacing = 0.3f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            setTypeface(typeface, Typeface.BOLD)
            background = rounded("#FFFFFF", "#E3E6EC")
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        root.addView(codeInput, lp(top = dp(6)))

        startButton = bigButton("Iniciar suporte", "#1F6FEB", "#FFFFFF").apply {
            setOnClickListener { onStartClicked() }
        }
        root.addView(startButton, lp(top = dp(20)))

        fileButton = bigButton("Enviar arquivo ao suporte", "#FFFFFF", "#1F6FEB").apply {
            visibility = View.GONE
            setOnClickListener { openFilePicker() }
        }
        root.addView(fileButton, lp(top = dp(20)))

        stopButton = bigButton("Parar de compartilhar", "#FFFFFF", "#C62828").apply {
            visibility = View.GONE
            setOnClickListener {
                stopService(Intent(this@MainActivity, CaptureService::class.java))
                showStatus("Compartilhamento encerrado.", false)
            }
        }
        root.addView(stopButton, lp(top = dp(12)))

        statusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.parseColor("#1D2433"))
            setPadding(0, dp(24), 0, 0)
        }
        root.addView(statusText)

        root.addView(TextView(this).apply {
            text = "Enquanto o suporte estiver vendo sua tela, aparece uma notificação no topo do celular. " +
                "Evite abrir senhas, bancos ou conversas pessoais durante o atendimento."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#6B7385"))
            setPadding(0, dp(32), 0, 0)
        })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun bigButton(label: String, bg: String, fg: String) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.parseColor(fg))
        background = rounded(bg, if (bg == "#FFFFFF") fg else bg)
        setPadding(dp(12), dp(16), dp(12), dp(16))
        stateListAnimator = null
    }

    private fun rounded(fill: String, stroke: String) = GradientDrawable().apply {
        setColor(Color.parseColor(fill))
        setStroke(dp(2), Color.parseColor(stroke))
        cornerRadius = dp(12).toFloat()
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = top }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
