package com.meuassistente.assistente

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object AgenteEstado {
    private val lock = Any()
    private val logsInternos = ArrayList<String>()
    private val formatoHora = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    @Volatile
    var executando: Boolean = false
        private set

    @Volatile
    var ultimaResposta: String = ""
        private set

    @Volatile
    var aoAtualizar: (() -> Unit)? = null

    fun adicionarLog(texto: String) {
        synchronized(lock) {
            val hora = formatoHora.format(Date())
            logsInternos.add(0, "[$hora] $texto")
            while (logsInternos.size > 120) {
                logsInternos.removeAt(logsInternos.size - 1)
            }
        }
        notificar()
    }

    fun limparLogs() {
        synchronized(lock) {
            logsInternos.clear()
        }
        notificar()
    }

    fun definirUltimaResposta(texto: String) {
        ultimaResposta = texto
        notificar()
    }

    fun definirExecutando(ativo: Boolean) {
        executando = ativo
        notificar()
    }

    fun snapshot(): Map<String, Any> {
        val copiaLogs = synchronized(lock) { ArrayList(logsInternos) }
        return mapOf(
            "executando" to executando,
            "ultimaResposta" to ultimaResposta,
            "logs" to copiaLogs
        )
    }

    private fun notificar() {
        try {
            aoAtualizar?.invoke()
        } catch (_: Exception) {
        }
    }
}

object SistemaBridge {
    private const val PREFS_NATIVO = "braco_direito_config"
    private const val PREFS_FLUTTER = "FlutterSharedPreferences"
    const val MODELO_PADRAO = "gemini-3.5-flash-lite"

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

    fun salvarConfig(
        context: Context,
        apiKey: String,
        modelo: String,
        falarResposta: Boolean
    ) {
        val modeloFinal = if (modelo.isBlank() || modelo == "gemini-2.5-flash") {
            MODELO_PADRAO
        } else {
            modelo.trim()
        }
        context.getSharedPreferences(PREFS_NATIVO, Context.MODE_PRIVATE)
            .edit()
            .putString("gemini_api_key", apiKey.trim())
            .putString("gemini_modelo", modeloFinal)
            .putBoolean("falar_resposta", falarResposta)
            .apply()
    }

    fun lerConfig(context: Context): Triple<String, String, Boolean> {
        val nativo = context.getSharedPreferences(PREFS_NATIVO, Context.MODE_PRIVATE)
        val flutter = context.getSharedPreferences(PREFS_FLUTTER, Context.MODE_PRIVATE)

        var apiKey = nativo.getString("gemini_api_key", null)?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            apiKey = try {
                flutter.getString("flutter.gemini_api_key", null)?.trim().orEmpty()
            } catch (_: Exception) {
                ""
            }
        }

        var modelo = nativo.getString("gemini_modelo", null)?.trim().orEmpty()
        if (modelo.isEmpty()) {
            modelo = try {
                flutter.getString("flutter.gemini_modelo", null)?.trim().orEmpty()
            } catch (_: Exception) {
                ""
            }
        }
        if (modelo.isEmpty() || modelo == "gemini-2.5-flash") {
            modelo = MODELO_PADRAO
        }

        val falarResposta = if (nativo.contains("falar_resposta")) {
            nativo.getBoolean("falar_resposta", true)
        } else {
            try {
                flutter.getBoolean("flutter.falar_resposta", true)
            } catch (_: Exception) {
                true
            }
        }

        return Triple(apiKey, modelo, falarResposta)
    }

    fun shizukuDisponivel(): Boolean {
        return try {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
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

    fun executarShizukuBruto(comando: String): Triple<Int, String, String> {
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

    fun religarAcessibilidadeViaShizuku(context: Context): Boolean {
        if (AssistenteAccessibilityService.instance != null) return true
        if (!shizukuDisponivel()) return false

        return try {
            val pkg = context.packageName
            val servicoCompleto = "$pkg/$pkg.AssistenteAccessibilityService"
            val servicoCurto = "$pkg/.AssistenteAccessibilityService"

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

    fun capturarTelaBase64(): Map<String, Any> {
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

    fun rodarComandoShizuku(comando: String): String {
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
                "ERRO ($code): $out$err".trim()
            }
            resultado.take(1500)
        } catch (e: Exception) {
            "EXCECAO: ${e.message}"
        }
    }

    fun listarAppsCompacto(context: Context): String {
        return try {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = pm.queryIntentActivities(intent, 0)
            val itens = ArrayList<String>(apps.size)
            for (info in apps) {
                val nome = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                val pacote = info.activityInfo?.packageName?.trim().orEmpty()
                if (nome.isNotEmpty() && pacote.isNotEmpty()) {
                    itens.add("$nome=$pacote")
                }
            }
            itens.sort()
            itens.take(400).joinToString(", ")
        } catch (_: Exception) {
            ""
        }
    }

    fun abrirApp(context: Context, pacoteRaw: String): Boolean {
        val pacote = pacoteRaw.trim()
        if (pacote.isEmpty()) return false

        val pm = context.packageManager
        val launchIntent = pm.getLaunchIntentForPackage(pacote)
        val pacoteSeguro = pacote.all {
            it.isLetterOrDigit() || it == '.' || it == '_' || it == '-'
        }

        if (launchIntent != null && shizukuDisponivel()) {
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
            if (componenteSeguro) {
                try {
                    val (code, out, err) = executarShizukuBruto(
                        "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n '$componente'"
                    )
                    if (code == 0 &&
                        !out.contains("Error:", ignoreCase = true) &&
                        !err.contains("Error", ignoreCase = true)
                    ) {
                        return true
                    }
                } catch (_: Exception) {
                }
            }
        }

        if (shizukuDisponivel() && pacoteSeguro) {
            try {
                val (code, out, _) = executarShizukuBruto(
                    "monkey -p '$pacote' -c android.intent.category.LAUNCHER 1"
                )
                if (code == 0 && !out.contains("No activities found", ignoreCase = true)) {
                    return true
                }
            } catch (_: Exception) {
            }
        }

        if (launchIntent != null) {
            return try {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                true
            } catch (_: Exception) {
                false
            }
        }

        return false
    }
}

object AgenteExecutor {
    private const val MAX_PASSOS = 15
    private const val MAX_TENTATIVAS_API = 4

    fun executar(
        context: Context,
        objetivoRaw: String,
        deveParar: () -> Boolean,
        aoAtualizarNotificacao: (String) -> Unit
    ) {
        val objetivo = objetivoRaw.trim()
        AgenteEstado.definirExecutando(true)
        try {
            val (apiKey, modelo, falarResposta) = SistemaBridge.lerConfig(context)
            if (apiKey.isEmpty()) {
                val msg = "Configure sua chave gratuita da API do Gemini no Braço Direito."
                AgenteEstado.adicionarLog(msg)
                AgenteEstado.definirUltimaResposta(msg)
                if (falarResposta) falarSincrono(context, msg, deveParar)
                return
            }
            if (objetivo.isEmpty()) {
                AgenteEstado.adicionarLog("Comando vazio.")
                return
            }

            // Aguarda o diálogo de voz fechar totalmente antes de ler a tela real
            if (esperarComCancelamento(350L, deveParar)) {
                AgenteEstado.adicionarLog("Execução interrompida pelo usuário.")
                return
            }

            if (AssistenteAccessibilityService.instance == null) {
                AgenteEstado.adicionarLog("Acessibilidade desligada. Religando via Shizuku...")
                val religou = SistemaBridge.religarAcessibilidadeViaShizuku(context)
                if (!religou || AssistenteAccessibilityService.instance == null) {
                    val msg = "A acessibilidade está desligada. Ative no Braço Direito para continuar."
                    AgenteEstado.adicionarLog(msg)
                    AgenteEstado.definirUltimaResposta(msg)
                    if (falarResposta) falarSincrono(context, msg, deveParar)
                    return
                }
                AgenteEstado.adicionarLog("Acessibilidade religada automaticamente.")
            }

            AgenteEstado.adicionarLog("Iniciando objetivo: \"$objetivo\"")
            val shizukuAtivo = SistemaBridge.shizukuDisponivel()
            val listaApps = SistemaBridge.listarAppsCompacto(context)
            val historico = ArrayList<String>()
            var precisaPrint = false

            for (passo in 1..MAX_PASSOS) {
                if (deveParar()) {
                    AgenteEstado.adicionarLog("Execução interrompida pelo usuário.")
                    break
                }

                aoAtualizarNotificacao("Passo $passo/$MAX_PASSOS: analisando tela...")
                val telaJson = lerTelaComAutoReparo(context)
                AgenteEstado.adicionarLog("Passo $passo: analisando tela...")

                var imagemBase64: String? = null
                var larguraTela: Int? = null
                var alturaTela: Int? = null

                if (shizukuAtivo && (precisaPrint || telaJson.length < 300)) {
                    AgenteEstado.adicionarLog("Enviando print da tela para visão da IA...")
                    val printRes = SistemaBridge.capturarTelaBase64()
                    if (printRes["ok"] == true) {
                        imagemBase64 = printRes["base64"] as? String
                        larguraTela = (printRes["largura"] as? Number)?.toInt()
                        alturaTela = (printRes["altura"] as? Number)?.toInt()
                    } else {
                        AgenteEstado.adicionarLog("Print indisponível: ${printRes["erro"]}")
                    }
                    precisaPrint = false
                }

                val decisao = perguntarGemini(
                    apiKey = apiKey,
                    modelo = modelo,
                    objetivo = objetivo,
                    telaJson = telaJson,
                    listaApps = listaApps,
                    historico = historico,
                    passo = passo,
                    shizukuAtivo = shizukuAtivo,
                    imagemBase64 = imagemBase64,
                    larguraTela = larguraTela,
                    alturaTela = alturaTela,
                    deveParar = deveParar,
                    aoAtualizarNotificacao = aoAtualizarNotificacao
                )

                if (deveParar()) {
                    AgenteEstado.adicionarLog("Execução interrompida pelo usuário.")
                    break
                }

                val pensamento = decisao.optString("pensamento", "").trim()
                val acao = decisao.optString("acao", "").trim().lowercase(Locale.ROOT)
                if (pensamento.isNotEmpty()) {
                    AgenteEstado.adicionarLog("IA: $pensamento")
                }

                if (acao == "concluir") {
                    val msg = decisao.optString("mensagem", "Tarefa finalizada.").ifBlank {
                        "Tarefa finalizada."
                    }
                    AgenteEstado.adicionarLog("Concluído: $msg")
                    AgenteEstado.definirUltimaResposta(msg)
                    if (falarResposta) falarSincrono(context, msg, deveParar)
                    break
                }

                if (acao == "erro") {
                    val msg = decisao.optString("mensagem", "Não foi possível seguir.").ifBlank {
                        "Não foi possível seguir."
                    }
                    AgenteEstado.adicionarLog("IA parou: $msg")
                    AgenteEstado.definirUltimaResposta(msg)
                    if (falarResposta) falarSincrono(context, msg, deveParar)
                    break
                }

                aoAtualizarNotificacao("Passo $passo/$MAX_PASSOS:$acao")

                when (acao) {
                    "ver_tela" -> {
                        precisaPrint = true
                        historico.add("Passo $passo: ver_tela (print será enviado agora)")
                        AgenteEstado.adicionarLog("Ação: capturando print da tela...")
                    }

                    "shell" -> {
                        val comando = decisao.optString("comando", "").trim()
                        if (comando.isEmpty()) {
                            historico.add("Passo $passo: shell vazio")
                        } else {
                            val saida = SistemaBridge.rodarComandoShizuku(comando)
                            val resumo = if (saida.length > 240) {
                                "${saida.substring(0, 240)}..."
                            } else {
                                saida
                            }
                            historico.add("Passo $passo: shell(\"$comando\") -> $resumo")
                            AgenteEstado.adicionarLog("Shell: $comando ->$resumo")
                            esperarComCancelamento(900L, deveParar)
                        }
                    }

                    "abrir_app" -> {
                        val pacote = decisao.optString("pacote", "").trim()
                        val ok = SistemaBridge.abrirApp(context, pacote)
                        historico.add("Passo $passo: abrir_app($pacote) -> ok=$ok")
                        AgenteEstado.adicionarLog("Ação: abrir $pacote ($ok)")
                        esperarComCancelamento(2000L, deveParar)
                    }

                    "clicar" -> {
                        val x = decisao.optDouble("x", 0.0).toFloat()
                        val y = decisao.optDouble("y", 0.0).toFloat()
                        val ok = AssistenteAccessibilityService.instance?.clicar(x, y) ?: false
                        historico.add("Passo $passo: clicar(${x.toInt()}, ${y.toInt()}) -> ok=$ok")
                        AgenteEstado.adicionarLog("Ação: clicar (${x.toInt()},${y.toInt()})")
                        esperarComCancelamento(1500L, deveParar)
                    }

                    "digitar" -> {
                        val texto = decisao.optString("texto", "")
                        val ok = AssistenteAccessibilityService.instance?.digitar(texto) ?: false
                        historico.add("Passo $passo: digitar(\"$texto\") -> ok=$ok")
                        AgenteEstado.adicionarLog("Ação: digitar \"$texto\" ($ok)")
                        esperarComCancelamento(1200L, deveParar)
                    }

                    "deslizar" -> {
                        val x1 = decisao.optDouble("x1", 540.0).toFloat()
                        val y1 = decisao.optDouble("y1", 1600.0).toFloat()
                        val x2 = decisao.optDouble("x2", 540.0).toFloat()
                        val y2 = decisao.optDouble("y2", 600.0).toFloat()
                        val ok = AssistenteAccessibilityService.instance?.deslizar(x1, y1, x2, y2)
                            ?: false
                        historico.add("Passo $passo: deslizar -> ok=$ok")
                        AgenteEstado.adicionarLog("Ação: deslizar tela ($ok)")
                        esperarComCancelamento(1500L, deveParar)
                    }

                    "acao_global" -> {
                        val global = decisao.optString("global", "VOLTAR")
                        val ok = AssistenteAccessibilityService.instance?.acaoGlobal(global) ?: false
                        historico.add("Passo $passo: acao_global($global) -> ok=$ok")
                        AgenteEstado.adicionarLog("Ação: $global ($ok)")
                        esperarComCancelamento(1400L, deveParar)
                    }

                    "esperar" -> {
                        historico.add("Passo $passo: esperar")
                        AgenteEstado.adicionarLog("Aguardando tela carregar...")
                        esperarComCancelamento(2000L, deveParar)
                    }

                    else -> {
                        AgenteEstado.adicionarLog("Ação desconhecida retornada pela IA: $acao")
                        historico.add("Passo $passo: acao invalida ($acao)")
                    }
                }

                if (passo == MAX_PASSOS) {
                    AgenteEstado.adicionarLog("Limite de $MAX_PASSOS passos atingido.")
                }
            }
        } catch (e: InterruptedException) {
            AgenteEstado.adicionarLog("Execução interrompida pelo usuário.")
        } catch (e: Exception) {
            if (!deveParar()) {
                val erroMsg = e.message ?: "erro desconhecido"
                AgenteEstado.adicionarLog("Erro durante execução: $erroMsg")
                AgenteEstado.definirUltimaResposta("Erro: $erroMsg")
                val (_, _, falarResposta) = SistemaBridge.lerConfig(context)
                if (falarResposta) {
                    falarSincrono(context, "Erro ao executar o comando. Veja os logs no app.", deveParar)
                }
            } else {
                AgenteEstado.adicionarLog("Execução interrompida pelo usuário.")
            }
        } finally {
            AgenteEstado.definirExecutando(false)
        }
    }

    private fun lerTelaComAutoReparo(context: Context): String {
        val srv = AssistenteAccessibilityService.instance
        if (srv != null) return srv.lerTelaJson()
        val religou = SistemaBridge.religarAcessibilidadeViaShizuku(context)
        if (religou) {
            return AssistenteAccessibilityService.instance?.lerTelaJson()
                ?: """{"pacote":"","elementos":[]}"""
        }
        throw IllegalStateException("Serviço de acessibilidade desativado.")
    }

    private fun esperarComCancelamento(ms: Long, deveParar: () -> Boolean): Boolean {
        var restante = ms
        while (restante > 0L) {
            if (deveParar()) return true
            val fatia = minOf(restante, 200L)
            try {
                Thread.sleep(fatia)
            } catch (_: InterruptedException) {
                return true
            }
            restante -= fatia
        }
        return deveParar()
    }

    private fun perguntarGemini(
        apiKey: String,
        modelo: String,
        objetivo: String,
        telaJson: String,
        listaApps: String,
        historico: List<String>,
        passo: Int,
        shizukuAtivo: Boolean,
        imagemBase64: String?,
        larguraTela: Int?,
        alturaTela: Int?,
        deveParar: () -> Boolean,
        aoAtualizarNotificacao: (String) -> Unit
    ): JSONObject {
        val modeloLimpo = URLEncoder.encode(modelo.trim(), "UTF-8")
        val chaveCodificada = URLEncoder.encode(apiKey.trim(), "UTF-8")
        val urlStr =
            "https://generativelanguage.googleapis.com/v1beta/models/$modeloLimpo:generateContent?key=$chaveCodificada"

        val blocoShell = if (shizukuAtivo) {
            """
9. "shell" -> exige "comando" (executa comando shell Android via Shizuku e devolve a saída no próximo passo).
   Prefira "shell" quando for mais rápido e confiável que clicar na interface. Exemplos úteis:
- Wi-Fi: "svc wifi enable" / "svc wifi disable"
- Dados móveis: "svc data enable" / "svc data disable"
- Bluetooth: "cmd bluetooth_manager enable" / "cmd bluetooth_manager disable"
- Brilho (0 a 255): "settings put system screen_brightness_mode 0 && settings put system screen_brightness 128"
- Volume mídia (0 a 15): "cmd media_session volume --stream 3 --set 8"
- Abrir tela de configuração/URL: "am start -a android.settings.WIFI_SETTINGS" ou "am start -a android.intent.action.VIEW -d 'https://...'"
- Consultar bateria: "dumpsys battery | grep level"
10. "ver_tela" -> captura um print da tela atual e envia a imagem no próximo passo (use quando o JSON da tela estiver vazio, confuso ou com ícones sem texto).
""".trimIndent()
        } else {
            "(Shizuku indisponível agora; não use \"shell\" nem \"ver_tela\".)"
        }

        val promptSistema = """
Você é um agente autônomo controlando o celular Android (HyperOS) do próprio usuário.
A cada passo, você recebe o objetivo do usuário, o histórico recente (incluindo saídas de comandos shell), o JSON dos elementos visíveis na tela atual (com coordenadas x, y), eventualmente um print da tela e a lista de apps instalados.
Responda APENAS com um objeto JSON válido, sem markdown e sem texto fora do JSON.

Ações permitidas (campo "acao"):
1. "abrir_app" -> exige "pacote" (ex: "com.whatsapp")
2. "clicar" -> exige "x" e "y" (inteiros da tela real)
3. "digitar" -> exige "texto" (digita no campo focado/editável; se nenhum campo estiver focado, clique nele primeiro)
4. "deslizar" -> exige "x1", "y1", "x2", "y2" (ex: rolar para baixo = deslizar de y1 maior para y2 menor)
5. "acao_global" -> exige "global": "VOLTAR", "INICIO", "RECENTES" ou "NOTIFICACOES"
6. "esperar" -> aguarda a tela carregar
7. "concluir" -> exige "mensagem" curta e natural em português para ser falada em voz alta ao usuário
8. "erro" -> exige "mensagem" explicando brevemente por que não foi possível concluir
$blocoShell

Formato obrigatório:
{
  "pensamento": "raciocínio curto",
  "acao": "clicar",
  "x": 540,
  "y": 1200,
  "mensagem": ""
}

Regras:
- Quando receber um print da tela, as coordenadas "x" e "y" do clique devem usar a resolução real da tela informada.
- Nunca execute comandos destrutivos, desinstale apps, apague arquivos nem confirme transferências bancárias/compras sozinho (se chegar na tela de confirmação final, use "concluir" avisando o usuário).
- Se o objetivo for apenas abrir um app e o histórico mostrar que "abrir_app" já retornou ok=true, retorne "concluir" imediatamente.
- Se o objetivo já estiver completo (inclusive após um comando shell bem-sucedido), retorne "concluir" com o resultado.
""".trimIndent()

        val infoImagem = if (imagemBase64 != null && larguraTela != null && alturaTela != null) {
            "\nImagem anexa: print real da tela (resolução real: ${larguraTela}x$alturaTela pixels).\n"
        } else {
            ""
        }

        val historicoTexto = if (historico.isEmpty()) {
            "Nenhuma ação ainda."
        } else {
            historico.joinToString("\n")
        }

        val blocoApps = if (passo == 1) {
            "Apps instalados (Nome=pacote):\n$listaApps"
        } else {
            ""
        }

        val promptUsuario = """
Passo atual: $passo de$MAX_PASSOS
Shizuku ativo: $shizukuAtivo
Objetivo do usuário: $objetivo$infoImagem
Histórico de ações já feitas:
$historicoTexto

Tela atual (JSON):
$telaJson

$blocoApps
""".trimIndent()

        val partesUsuario = JSONArray().apply {
            put(JSONObject().put("text", promptUsuario))
            if (!imagemBase64.isNullOrEmpty()) {
                put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", "image/jpeg")
                            .put("data", imagemBase64)
                    )
                )
            }
        }

        val payload = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", promptSistema))
                )
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", partesUsuario)
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.1)
                    .put("responseMimeType", "application/json")
            )
            .toString()

        val codigosTemporarios = setOf(429, 500, 502, 503, 504)

        for (tentativa in 1..MAX_TENTATIVAS_API) {
            if (deveParar()) throw InterruptedException("Cancelado")

            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }

                conn.outputStream.use { os ->
                    os.write(payload.toByteArray(Charsets.UTF_8))
                }

                val status = conn.responseCode
                val stream = if (status in 200..299) {
                    conn.inputStream
                } else {
                    conn.errorStream ?: conn.inputStream
                }
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

                if (status == 200) {
                    val dados = JSONObject(body)
                    val candidatos = dados.optJSONArray("candidates")
                        ?: throw IllegalStateException("Gemini não retornou resposta.")
                    if (candidatos.length() == 0) {
                        throw IllegalStateException("Gemini não retornou resposta.")
                    }
                    val content = candidatos.getJSONObject(0).optJSONObject("content")
                    val parts = content?.optJSONArray("parts")
                    var texto = if (parts != null && parts.length() > 0) {
                        parts.getJSONObject(0).optString("text", "").trim()
                    } else {
                        ""
                    }

                    val crases = "```"
                    if (texto.startsWith(crases)) {
                        texto = texto.substring(3).trim()
                        if (texto.lowercase(Locale.ROOT).startsWith("json")) {
                            texto = texto.substring(4).trim()
                        }
                        if (texto.endsWith(crases)) {
                            texto = texto.substring(0, texto.length - 3).trim()
                        }
                    }

                    return JSONObject(texto)
                }

                if (status in codigosTemporarios && tentativa < MAX_TENTATIVAS_API) {
                    val esperaSeg = tentativa * 2
                    AgenteEstado.adicionarLog(
                        "API ocupada ($status). Nova tentativa em ${esperaSeg}s ($tentativa/$MAX_TENTATIVAS_API)..."
                    )
                    aoAtualizarNotificacao("API ocupada ($status), tentando em ${esperaSeg}s...")
                    if (esperarComCancelamento(esperaSeg * 1000L, deveParar)) {
                        throw InterruptedException("Cancelado")
                    }
                    continue
                }

                throw IllegalStateException("Gemini HTTP $status: ${body.take(300)}")
            } catch (e: SocketTimeoutException) {
                if (tentativa < MAX_TENTATIVAS_API) {
                    val esperaSeg = tentativa * 2
                    AgenteEstado.adicionarLog("Tempo esgotado. Tentando novamente em ${esperaSeg}s...")
                    if (esperarComCancelamento(esperaSeg * 1000L, deveParar)) {
                        throw InterruptedException("Cancelado")
                    }
                    continue
                }
                throw IllegalStateException("Tempo limite excedido ao falar com a API do Gemini.")
            } catch (e: IOException) {
                if (tentativa < MAX_TENTATIVAS_API) {
                    val esperaSeg = tentativa * 2
                    AgenteEstado.adicionarLog("Sem conexão momentânea. Tentando em ${esperaSeg}s...")
                    if (esperarComCancelamento(esperaSeg * 1000L, deveParar)) {
                        throw InterruptedException("Cancelado")
                    }
                    continue
                }
                throw IllegalStateException("Sem conexão com a internet.")
            } finally {
                conn?.disconnect()
            }
        }

        throw IllegalStateException("Não foi possível obter resposta do Gemini.")
    }

    private fun falarSincrono(
        context: Context,
        texto: String,
        deveParar: () -> Boolean
    ) {
        val limpo = texto.trim()
        if (limpo.isEmpty() || deveParar()) return

        val initLatch = CountDownLatch(1)
        val falaLatch = CountDownLatch(1)
        var pronto = false
        var tts: TextToSpeech? = null

        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                pronto = (status == TextToSpeech.SUCCESS)
                initLatch.countDown()
            }

            if (!initLatch.await(3, TimeUnit.SECONDS) || !pronto || deveParar()) {
                return
            }

            val res = tts.setLanguage(Locale.forLanguageTag("pt-BR"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(Locale.getDefault())
            }

            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    falaLatch.countDown()
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    falaLatch.countDown()
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    falaLatch.countDown()
                }
            })

            tts.speak(limpo, TextToSpeech.QUEUE_FLUSH, null, "braco_direito_srv_tts")

            var esperado = 0L
            while (esperado < 12_000L) {
                if (deveParar()) {
                    tts.stop()
                    break
                }
                if (falaLatch.await(200, TimeUnit.MILLISECONDS)) {
                    break
                }
                esperado += 200L
            }
        } catch (_: Exception) {
        } finally {
            try {
                tts?.stop()
                tts?.shutdown()
            } catch (_: Exception) {
            }
        }
    }
}