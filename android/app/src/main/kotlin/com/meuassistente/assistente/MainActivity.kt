package com.meuassistente.assistente

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.util.Base64
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.util.Locale

class MainActivity : FlutterActivity() {
    companion object {
        const val EXTRA_OUVIR_VOZ = "extra_ouvir_voz"
        const val EXTRA_CHECAGEM_SAUDE = "extra_checagem_saude"
        const val EXTRA_COMANDO_RAPIDO = "extra_comando_rapido"
        const val EXTRA_MINIMIZAR_APOS_INICIO = "extra_minimizar_apos_inicio"

        private val filaLock = Any()
        private var comandoFila: String? = null
        private var minimizarFila: Boolean = false

        @Volatile
        private var instanciaAtiva: MainActivity? = null

        @Volatile
        private var flutterPronto: Boolean = false

        fun registrarComandoRapido(comando: String, minimizar: Boolean) {
            synchronized(filaLock) {
                comandoFila = comando.trim()
                minimizarFila = minimizar
            }
        }

        fun registrarComandoRapidoSeVazio(comando: String, minimizar: Boolean) {
            synchronized(filaLock) {
                if (comandoFila.isNullOrEmpty()) {
                    comandoFila = comando.trim()
                    minimizarFila = minimizar
                }
            }
        }

        fun consumirFilaComando(): Pair<String, Boolean> {
            return synchronized(filaLock) {
                val cmd = comandoFila.orEmpty()
                val min = minimizarFila
                comandoFila = null
                minimizarFila = false
                Pair(cmd, min)
            }
        }

        fun despacharComandoRapidoSePronto(): Boolean {
            val act = instanciaAtiva ?: return false
            if (!flutterPronto || act.isFinishing || act.isDestroyed) return false
            val canal = act.methodChannel ?: return false
            val (cmd, _) = consumirFilaComando()
            if (cmd.isEmpty()) return false
            act.runOnUiThread {
                canal.invokeMethod("executarComandoRapido", cmd)
            }
            return true
        }
    }

    private val CHANNEL = "com.meuassistente/core"
    private val REQ_VOZ = 3001
    private val REQ_NOTIF = 3002

    private var methodChannel: MethodChannel? = null
    private var voiceResult: MethodChannel.Result? = null
    private var tts: TextToSpeech? = null
    private var ttsPronto = false
    private var falaPendente: String? = null
    private var pendenteOuvirVoz = false
    private var modoChecagemSaude = false

    private val padroesBloqueadosShell = listOf(
        Regex("""\brm\b"""),
        Regex("""\brmdir\b"""),
        Regex("""\bpm\s+(uninstall|clear|disable|disable-user)\b"""),
        Regex("""\bcmd\s+package\s+uninstall\b"""),
        Regex("""\b(reboot|shutdown|poweroff)\b"""),
        Regex("""\b(mkfs|format|wipe)\b"""),
        Regex("""\bdd\s+"""),
        Regex("""\bsu\b"""),
        Regex(""">/dev/""")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        // Lê os extras ANTES de super.onCreate (o FlutterEngine inicia dentro do super)
        if (intent?.getBooleanExtra(EXTRA_OUVIR_VOZ, false) == true) {
            pendenteOuvirVoz = true
        }
        if (intent?.getBooleanExtra(EXTRA_CHECAGEM_SAUDE, false) == true) {
            modoChecagemSaude = true
        }
        val cmdInicial = intent?.getStringExtra(EXTRA_COMANDO_RAPIDO)?.trim()
        if (!cmdInicial.isNullOrEmpty()) {
            val minimizar =
                intent?.getBooleanExtra(EXTRA_MINIMIZAR_APOS_INICIO, false) == true
            registrarComandoRapidoSeVazio(cmdInicial, minimizar)
        }

        super.onCreate(savedInstanceState)
        instanciaAtiva = this

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale.forLanguageTag("pt-BR"))
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.setLanguage(Locale.getDefault())
                }
                ttsPronto = true
                val pendente = falaPendente
                falaPendente = null
                if (!pendente.isNullOrEmpty()) {
                    tts?.speak(pendente, TextToSpeech.QUEUE_FLUSH, null, "braco_direito_tts")
                }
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

        val cmd = intent.getStringExtra(EXTRA_COMANDO_RAPIDO)?.trim()
        if (!cmd.isNullOrEmpty()) {
            val minimizar = intent.getBooleanExtra(EXTRA_MINIMIZAR_APOS_INICIO, false)
            registrarComandoRapidoSeVazio(cmd, minimizar)
            if (flutterPronto && methodChannel != null) {
                val (cmdFila, minFila) = consumirFilaComando()
                if (cmdFila.isNotEmpty()) {
                    if (minFila) moveTaskToBack(true)
                    runOnUiThread {
                        methodChannel?.invokeMethod("executarComandoRapido", cmdFila)
                    }
                }
            }
            return
        }

        if (intent.getBooleanExtra(EXTRA_OUVIR_VOZ, false)) {
            if (flutterPronto && methodChannel != null) {
                runOnUiThread {
                    methodChannel?.invokeMethod("dispararVoz", null)
                }
            } else {
                pendenteOuvirVoz = true
            }
        }
    }

    override fun onDestroy() {
        if (instanciaAtiva === this) {
            instanciaAtiva = null
            flutterPronto = false
        }
        tts?.stop()
        tts?.shutdown()
        tts = null
        super.onDestroy()
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        methodChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)
        methodChannel?.setMethodCallHandler { call, result ->
            when (call.method) {
                "marcarPronto" -> {
                    flutterPronto = true
                    result.success(true)
                }
                "consumirComandoRapido" -> {
                    val (cmd, min) = consumirFilaComando()
                    result.success(
                        mapOf(
                            "comando" to cmd,
                            "minimizar" to min
                        )
                    )
                }
                "minimizarApp" -> {
                    moveTaskToBack(true)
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
                        val religou = religarAcessibilidadeViaShizuku()
                        runOnUiThread { result.success(religou) }
                    }.start()
                }
                "capturarTela" -> {
                    Thread {
                        val dados = capturarTelaBase64()
                        runOnUiThread { result.success(dados) }
                    }.start()
                }
                "consumirGatilhoVoz" -> {
                    val valor = pendenteOuvirVoz
                    pendenteOuvirVoz = false
                    result.success(valor)
                }
                "falar" -> {
                    val texto = call.argument<String>("texto")?.trim().orEmpty()
                    if (texto.isEmpty()) {
                        result.success(false)
                    } else if (ttsPronto) {
                        tts?.speak(texto, TextToSpeech.QUEUE_FLUSH, null, "braco_direito_tts")
                        result.success(true)
                    } else {
                        falaPendente = texto
                        result.success(true)
                    }
                }
                "pararFala" -> {
                    falaPendente = null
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
                "iniciarServico" -> {
                    val texto = call.argument<String>("texto") ?: "Executando tarefa..."
                    try {
                        if (AssistenteForegroundService.emExecucao) {
                            AssistenteForegroundService.canceladoPelaNotificacao = false
                            val intent = Intent(this, AssistenteForegroundService::class.java).apply {
                                action = AssistenteForegroundService.ACTION_UPDATE
                                putExtra(AssistenteForegroundService.EXTRA_TEXTO, texto)
                            }
                            startService(intent)
                        } else {
                            val intent = Intent(this, AssistenteForegroundService::class.java).apply {
                                action = AssistenteForegroundService.ACTION_START
                                putExtra(AssistenteForegroundService.EXTRA_TEXTO, texto)
                                putExtra(AssistenteForegroundService.EXTRA_CONFIRMADO_DART, true)
                            }
                            startForegroundService(intent)
                        }
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "atualizarServico" -> {
                    val texto = call.argument<String>("texto") ?: "Executando..."
                    try {
                        val intent = Intent(this, AssistenteForegroundService::class.java).apply {
                            action = AssistenteForegroundService.ACTION_UPDATE
                            putExtra(AssistenteForegroundService.EXTRA_TEXTO, texto)
                        }
                        startService(intent)
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "pararServico" -> {
                    try {
                        val intent = Intent(this, AssistenteForegroundService::class.java).apply {
                            action = AssistenteForegroundService.ACTION_STOP
                        }
                        startService(intent)
                    } catch (_: Exception) {
                    }
                    result.success(true)
                }
                "foiCanceladoExterno" -> {
                    result.success(AssistenteForegroundService.canceladoPelaNotificacao)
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
                "lerTela" -> {
                    val srv = AssistenteAccessibilityService.instance
                    if (srv == null) {
                        result.error("SEM_ACESSIBILIDADE", "Serviço de acessibilidade desativado", null)
                    } else {
                        result.success(srv.lerTelaJson())
                    }
                }
                "clicar" -> {
                    val srv = AssistenteAccessibilityService.instance
                    val x = call.argument<Number>("x")?.toFloat()
                    val y = call.argument<Number>("y")?.toFloat()
                    if (srv == null || x == null || y == null) {
                        result.success(false)
                    } else {
                        result.success(srv.clicar(x, y))
                    }
                }
                "deslizar" -> {
                    val srv = AssistenteAccessibilityService.instance
                    val x1 = call.argument<Number>("x1")?.toFloat()
                    val y1 = call.argument<Number>("y1")?.toFloat()
                    val x2 = call.argument<Number>("x2")?.toFloat()
                    val y2 = call.argument<Number>("y2")?.toFloat()
                    if (srv == null || x1 == null || y1 == null || x2 == null || y2 == null) {
                        result.success(false)
                    } else {
                        result.success(srv.deslizar(x1, y1, x2, y2))
                    }
                }
                "digitar" -> {
                    val srv = AssistenteAccessibilityService.instance
                    val texto = call.argument<String>("texto") ?: ""
                    result.success(srv?.digitar(texto) ?: false)
                }
                "acaoGlobal" -> {
                    val srv = AssistenteAccessibilityService.instance
                    val acao = call.argument<String>("acao") ?: ""
                    result.success(srv?.acaoGlobal(acao) ?: false)
                }
                "listarApps" -> {
                    val intent = Intent(Intent.ACTION_MAIN, null).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                    }
                    val apps = packageManager.queryIntentActivities(intent, 0)
                    val lista = JSONArray()
                    for (info in apps) {
                        val obj = JSONObject()
                        obj.put("nome", info.loadLabel(packageManager).toString())
                        obj.put("pacote", info.activityInfo.packageName)
                        lista.put(obj)
                    }
                    result.success(lista.toString())
                }
                "abrirApp" -> {
                    val pacote = call.argument<String>("pacote")?.trim()
                    if (pacote.isNullOrBlank()) {
                        result.success(false)
                    } else {
                        val launchIntent = packageManager.getLaunchIntentForPackage(pacote)
                        if (launchIntent == null) {
                            result.success(false)
                        } else {
                            val componente = launchIntent.component?.flattenToShortString()
                            val componenteSeguro = !componente.isNullOrEmpty() &&
                                componente.all {
                                    it.isLetterOrDigit() ||
                                        it == '.' ||
                                        it == '_' ||
                                        it == '/' ||
                                        it == '$' ||
                                        it == '-'
                                }
                            if (shizukuDisponivel() && componenteSeguro) {
                                Thread {
                                    val (code, _, _) = executarShizukuBruto(
                                        "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n '$componente'"
                                    )
                                    runOnUiThread {
                                        if (code == 0) {
                                            result.success(true)
                                        } else {
                                            try {
                                                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                startActivity(launchIntent)
                                                result.success(true)
                                            } catch (_: Exception) {
                                                result.success(false)
                                            }
                                        }
                                    }
                                }.start()
                            } else {
                                try {
                                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    startActivity(launchIntent)
                                    result.success(true)
                                } catch (_: Exception) {
                                    result.success(false)
                                }
                            }
                        }
                    }
                }
                "executarShell" -> {
                    val comando = call.argument<String>("comando")?.trim()
                    if (comando.isNullOrBlank()) {
                        result.error("ARG_INVALIDO", "Comando vazio", null)
                        return@setMethodCallHandler
                    }
                    Thread {
                        val saida = rodarComandoShizuku(comando)
                        runOnUiThread { result.success(saida) }
                    }.start()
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

    private fun shizukuDisponivel(): Boolean {
        return Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }

    private fun abrirProcessoShizuku(args: Array<String>): Process {
        val metodo = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        metodo.isAccessible = true
        return metodo.invoke(null, args, null, null) as Process
    }

    private fun executarShizukuBruto(comando: String): Triple<Int, String, String> {
        val proc = abrirProcessoShizuku(arrayOf("sh", "-c", comando))
        return try {
            val out = proc.inputStream.bufferedReader().readText().trim()
            val err = proc.errorStream.bufferedReader().readText().trim()
            val code = proc.waitFor()
            Triple(code, out, err)
        } finally {
            proc.destroy()
        }
    }

    private fun religarAcessibilidadeViaShizuku(): Boolean {
        if (AssistenteAccessibilityService.instance != null) return true
        if (!shizukuDisponivel()) return false

        return try {
            val servicoCompleto = "$packageName/$packageName.AssistenteAccessibilityService"
            val servicoCurto = "$packageName/.AssistenteAccessibilityService"

            val (_, atualBruto, _) = executarShizukuBruto(
                "settings get secure enabled_accessibility_services"
            )

            val existentes = atualBruto
                .split(":")
                .map { it.trim() }
                .filter {
                    it.isNotEmpty() &&
                        it != "null" &&
                        it != servicoCompleto &&
                        it != servicoCurto &&
                        !it.contains("'") &&
                        !it.contains(";")
                }

            val semNosso = existentes.joinToString(":")
            if (semNosso.isEmpty()) {
                executarShizukuBruto("settings delete secure enabled_accessibility_services")
            } else {
                executarShizukuBruto("settings put secure enabled_accessibility_services '$semNosso'")
            }
            Thread.sleep(350)

            val comNosso = (existentes + servicoCompleto).joinToString(":")
            executarShizukuBruto("settings put secure enabled_accessibility_services '$comNosso'")
            executarShizukuBruto("settings put secure accessibility_enabled 1")

            for (i in 0 until 10) {
                if (AssistenteAccessibilityService.instance != null) return true
                Thread.sleep(250)
            }
            AssistenteAccessibilityService.instance != null
        } catch (_: Exception) {
            false
        }
    }

    private fun capturarTelaBase64(): Map<String, Any> {
        if (!shizukuDisponivel()) {
            return mapOf("ok" to false, "erro" to "Shizuku indisponível")
        }

        val proc = try {
            abrirProcessoShizuku(arrayOf("screencap", "-p"))
        } catch (e: Exception) {
            return mapOf("ok" to false, "erro" to (e.message ?: "Falha ao abrir screencap"))
        }

        return try {
            val pngBytes = proc.inputStream.readBytes()
            val code = proc.waitFor()
            if (code != 0 || pngBytes.isEmpty()) {
                return mapOf("ok" to false, "erro" to "screencap retornou $code")
            }

            val original = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
                ?: return mapOf("ok" to false, "erro" to "Imagem inválida")

            val larguraReal = original.width
            val alturaReal = original.height
            val maxLargura = 720

            val reduzido = if (larguraReal > maxLargura) {
                val novaAltura = (alturaReal * maxLargura) / larguraReal
                Bitmap.createScaledBitmap(original, maxLargura, novaAltura, true).also {
                    original.recycle()
                }
            } else {
                original
            }

            val baos = ByteArrayOutputStream()
            reduzido.compress(Bitmap.CompressFormat.JPEG, 65, baos)
            val jpegBytes = baos.toByteArray()
            reduzido.recycle()

            mapOf(
                "ok" to true,
                "base64" to Base64.encodeToString(jpegBytes, Base64.NO_WRAP),
                "largura" to larguraReal,
                "altura" to alturaReal
            )
        } catch (e: Exception) {
            mapOf("ok" to false, "erro" to (e.message ?: "Erro ao processar print"))
        } finally {
            proc.destroy()
        }
    }

    private fun comandoSeguro(comando: String): Boolean {
        val normalizado = comando.lowercase()
        return padroesBloqueadosShell.none { it.containsMatchIn(normalizado) }
    }

    private fun rodarComandoShizuku(comando: String): String {
        if (!comandoSeguro(comando)) {
            return "BLOQUEADO: Comando não permitido por segurança."
        }
        if (!Shizuku.pingBinder()) return "ERRO: Shizuku parado"
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            return "ERRO: Sem permissão do Shizuku"
        }
        return try {
            val (code, out, err) = executarShizukuBruto(comando)
            val resultado = if (code == 0) {
                out.ifEmpty { "OK" }
            } else {
                "ERRO ($code): $out $err".trim()
            }
            resultado.take(1500)
        } catch (e: Exception) {
            "EXCECAO: ${e.message}"
        }
    }
}