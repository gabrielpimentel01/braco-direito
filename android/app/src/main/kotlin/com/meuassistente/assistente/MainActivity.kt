package com.meuassistente.assistente

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import rikka.shizuku.Shizuku
import java.util.Locale

class MainActivity : FlutterActivity() {
    companion object {
        const val EXTRA_OUVIR_VOZ = "extra_ouvir_voz"
        const val EXTRA_CHECAGEM_SAUDE = "extra_checagem_saude"
    }

    private val CHANNEL = "com.meuassistente/core"
    private val REQ_VOZ = 3001
    private val REQ_NOTIF = 3002

    private var methodChannel: MethodChannel? = null
    private var voiceResult: MethodChannel.Result? = null
    private var tts: TextToSpeech? = null
    private var ttsPronto = false
    private var pendenteOuvirVoz = false
    private var modoChecagemSaude = false

    override fun onCreate(savedInstanceState: Bundle?) {
        if (intent?.getBooleanExtra(EXTRA_OUVIR_VOZ, false) == true) {
            pendenteOuvirVoz = true
        }
        if (intent?.getBooleanExtra(EXTRA_CHECAGEM_SAUDE, false) == true) {
            modoChecagemSaude = true
        }

        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale.forLanguageTag("pt-BR"))
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.setLanguage(Locale.getDefault())
                }
                ttsPronto = true
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_CHECAGEM_SAUDE, false)) {
            modoChecagemSaude = true
            Thread {
                GuardiaoUpdater.confirmarSaudeAtual(applicationContext)
                runOnUiThread {
                    modoChecagemSaude = false
                    moveTaskToBack(true)
                }
            }.start()
            return
        }

        if (intent.getBooleanExtra(EXTRA_OUVIR_VOZ, false)) {
            if (methodChannel != null) {
                runOnUiThread {
                    methodChannel?.invokeMethod("dispararVoz", null)
                }
            } else {
                pendenteOuvirVoz = true
            }
        }
    }

    override fun onDestroy() {
        AgenteEstado.aoAtualizar = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        super.onDestroy()
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        methodChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)

        AgenteEstado.aoAtualizar = {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    methodChannel?.invokeMethod(
                        "estadoAgenteAtualizado",
                        AgenteEstado.snapshot()
                    )
                }
            }
        }

        methodChannel?.setMethodCallHandler { call, result ->
            when (call.method) {
                "salvarConfigNativa" -> {
                    val apiKey = call.argument<String>("apiKey").orEmpty()
                    val modelo = call.argument<String>("modelo").orEmpty()
                    val falarResposta = call.argument<Boolean>("falarResposta") ?: true
                    SistemaBridge.salvarConfig(applicationContext, apiKey, modelo, falarResposta)
                    result.success(true)
                }
                "obterEstadoAgente" -> {
                    result.success(AgenteEstado.snapshot())
                }
                "adicionarLogAgente" -> {
                    val texto = call.argument<String>("texto").orEmpty()
                    if (texto.isNotEmpty()) AgenteEstado.adicionarLog(texto)
                    result.success(true)
                }
                "limparLogsAgente" -> {
                    AgenteEstado.limparLogs()
                    result.success(true)
                }
                "limparUltimaResposta" -> {
                    AgenteEstado.definirUltimaResposta("")
                    result.success(true)
                }
                "executarObjetivoNativo" -> {
                    val objetivo = call.argument<String>("objetivo")?.trim().orEmpty()
                    if (objetivo.isEmpty()) {
                        result.success(false)
                    } else {
                        try {
                            val intent = Intent(this, AssistenteForegroundService::class.java).apply {
                                action = AssistenteForegroundService.ACTION_EXECUTAR_COMANDO
                                putExtra(AssistenteForegroundService.EXTRA_COMANDO, objetivo)
                            }
                            startForegroundService(intent)
                            result.success(true)
                        } catch (_: Exception) {
                            result.success(false)
                        }
                    }
                }
                "pararExecucaoNativa" -> {
                    try {
                        val intent = Intent(this, AssistenteForegroundService::class.java).apply {
                            action = AssistenteForegroundService.ACTION_STOP_USER
                        }
                        startService(intent)
                    } catch (_: Exception) {
                    }
                    result.success(true)
                }
                "abrirConfigAssistente" -> {
                    try {
                        val intent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(intent)
                        result.success(true)
                    } catch (_: Exception) {
                        try {
                            val fallback = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(fallback)
                            result.success(true)
                        } catch (_: Exception) {
                            result.success(false)
                        }
                    }
                }
                "ehChecagemSaude" -> {
                    result.success(modoChecagemSaude)
                }
                "confirmarSaudeVersao" -> {
                    val minimizarDepois = modoChecagemSaude
                    Thread {
                        val ok = GuardiaoUpdater.confirmarSaudeAtual(applicationContext)
                        runOnUiThread {
                            if (minimizarDepois) {
                                modoChecagemSaude = false
                                moveTaskToBack(true)
                            }
                            result.success(ok)
                        }
                    }.start()
                }
                "statusGuardiao" -> {
                    Thread {
                        val info = GuardiaoUpdater.obterStatusGuardiao(applicationContext)
                        runOnUiThread { result.success(info) }
                    }.start()
                }
                "configurarAutoUpdate" -> {
                    val ativo = call.argument<Boolean>("ativo") ?: true
                    GuardiaoUpdater.configurarAutoUpdate(applicationContext, ativo)
                    result.success(ativo)
                }
                "verificarAtualizacao" -> {
                    Thread {
                        val res = GuardiaoUpdater.verificarAtualizacao(applicationContext)
                        runOnUiThread { result.success(res) }
                    }.start()
                }
                "aplicarAtualizacao" -> {
                    Thread {
                        val res = GuardiaoUpdater.baixarEInstalar(
                            context = applicationContext,
                            somenteTelaDesligada = false
                        )
                        runOnUiThread { result.success(res) }
                    }.start()
                }
                "statusServicos" -> {
                    val acessibilidade = AssistenteAccessibilityService.instance != null
                    val shizukuStatus = when {
                        !Shizuku.pingBinder() -> "PARADO"
                        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> "PERMITIDO"
                        else -> "SEM_PERMISSAO"
                    }
                    result.success(
                        mapOf(
                            "acessibilidade" to acessibilidade,
                            "shizuku" to shizukuStatus
                        )
                    )
                }
                "religarAcessibilidade" -> {
                    Thread {
                        val religou = SistemaBridge.religarAcessibilidadeViaShizuku(applicationContext)
                        runOnUiThread { result.success(religou) }
                    }.start()
                }
                "consumirGatilhoVoz" -> {
                    val valor = pendenteOuvirVoz
                    pendenteOuvirVoz = false
                    result.success(valor)
                }
                "falar" -> {
                    val texto = call.argument<String>("texto")?.trim().orEmpty()
                    if (ttsPronto && texto.isNotEmpty()) {
                        tts?.speak(texto, TextToSpeech.QUEUE_FLUSH, null, "braco_direito_tts")
                        result.success(true)
                    } else {
                        result.success(false)
                    }
                }
                "pararFala" -> {
                    tts?.stop()
                    result.success(true)
                }
                "pedirNotificacao" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                    }
                    result.success(true)
                }
                "abrirConfigAcessibilidade" -> {
                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    result.success(true)
                }
                "pedirShizuku" -> {
                    if (!Shizuku.pingBinder()) {
                        result.success("PARADO")
                    } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                        result.success("PERMITIDO")
                    } else {
                        Shizuku.requestPermission(2001)
                        result.success("PEDINDO")
                    }
                }
                "ouvirVoz" -> {
                    if (voiceResult != null) {
                        result.error("OCUPADO", "Reconhecimento de voz já está aberto.", null)
                        return@setMethodCallHandler
                    }
                    tts?.stop()
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(
                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                        )
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "Fale o comando para o Braço Direito")
                    }
                    try {
                        voiceResult = result
                        @Suppress("DEPRECATION")
                        startActivityForResult(intent, REQ_VOZ)
                    } catch (_: ActivityNotFoundException) {
                        voiceResult = null
                        result.error(
                            "SEM_VOZ",
                            "Reconhecimento de voz não disponível neste aparelho.",
                            null
                        )
                    }
                }
                else -> result.notImplemented()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VOZ) {
            val pending = voiceResult
            voiceResult = null
            if (resultCode == Activity.RESULT_OK && data != null) {
                val lista = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                pending?.success(lista?.firstOrNull() ?: "")
            } else {
                pending?.success("")
            }
        }
    }
}