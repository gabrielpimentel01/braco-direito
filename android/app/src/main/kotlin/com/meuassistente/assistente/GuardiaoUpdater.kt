package com.meuassistente.assistente

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

object GuardiaoUpdater {
    private const val PREFS_NAME = "braco_direito_guardiao"
    private const val KEY_AUTO_UPDATE = "auto_update_ativo"
    private const val JOB_ID = 7071
    private const val INTERVALO_JOB_MS = 6L * 60L * 60L * 1000L // 6 horas

    private const val URL_VERSION_JSON =
        "https://github.com/gabrielpimentel01/braco-direito/releases/latest/download/version.json"
    private const val URL_APK =
        "https://github.com/gabrielpimentel01/braco-direito/releases/latest/download/braco-direito.apk"

    private const val DIR_TMP = "/data/local/tmp/braco_direito"
    private const val CAMINHO_UPDATE = "$DIR_TMP/update.apk"
    private const val CAMINHO_BACKUP = "$DIR_TMP/backup.apk"
    private const val CAMINHO_SAUDE = "$DIR_TMP/saude_ok.txt"
    private const val CAMINHO_STATUS = "$DIR_TMP/status.txt"
    private const val CAMINHO_BLOQUEADA = "$DIR_TMP/versao_bloqueada.txt"
    private const val CAMINHO_SCRIPT = "$DIR_TMP/aplicar.sh"
    private const val CAMINHO_LOG = "$DIR_TMP/ultimo_update.log"

    private val atualizandoAgora = AtomicBoolean(false)

    fun shizukuDisponivel(aguardarMs: Long = 0L): Boolean {
        val inicio = System.currentTimeMillis()
        do {
            val ok = try {
                Shizuku.pingBinder() &&
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
            if (ok) return true
            if (aguardarMs > 0L) Thread.sleep(250)
        } while (System.currentTimeMillis() - inicio < aguardarMs)
        return false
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

    private fun executarShizuku(comando: String): Triple<Int, String, String> {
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

    fun obterVersaoAtual(context: Context): Pair<String, Long> {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        val name = info.versionName ?: "1.0.0"
        return Pair(name, code)
    }

    fun isAutoUpdateAtivo(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AUTO_UPDATE, true)
    }

    fun configurarAutoUpdate(context: Context, ativo: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_AUTO_UPDATE, ativo).apply()
        if (ativo) {
            agendarJob(context)
        } else {
            cancelarJob(context)
        }
    }

    fun agendarJob(context: Context) {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        val componente = ComponentName(context, GuardiaoJobService::class.java)
        val jobInfo = JobInfo.Builder(JOB_ID, componente)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setRequiresBatteryNotLow(true)
            .setPeriodic(INTERVALO_JOB_MS)
            .setPersisted(true)
            .build()
        scheduler.schedule(jobInfo)
    }

    fun cancelarJob(context: Context) {
        val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        scheduler.cancel(JOB_ID)
    }

    fun confirmarSaudeAtual(context: Context): Boolean {
        if (!shizukuDisponivel(aguardarMs = 2000L)) return false
        val (_, codeAtual) = obterVersaoAtual(context)
        return try {
            val (code, _, _) = executarShizuku(
                "mkdir -p '$DIR_TMP' && printf '%s' '$codeAtual' > '$CAMINHO_SAUDE'"
            )
            code == 0
        } catch (_: Exception) {
            false
        }
    }

    private fun lerArquivoTmp(caminho: String): String {
        if (!shizukuDisponivel()) return ""
        return try {
            val (code, out, _) = executarShizuku(
                "if [ -f '$caminho' ]; then cat '$caminho'; fi"
            )
            if (code == 0) out.trim() else ""
        } catch (_: Exception) {
            ""
        }
    }

    fun obterStatusGuardiao(context: Context): Map<String, Any> {
        val (versao, code) = obterVersaoAtual(context)
        val status = lerArquivoTmp(CAMINHO_STATUS)
        val bloqueada = lerArquivoTmp(CAMINHO_BLOQUEADA)
        return mapOf(
            "versaoAtual" to versao,
            "codigoAtual" to code,
            "autoUpdateAtivo" to isAutoUpdateAtivo(context),
            "ultimoStatus" to status,
            "versaoBloqueada" to bloqueada
        )
    }

    private fun abrirConexaoComRedirect(urlStr: String, timeoutLeituraMs: Int): HttpURLConnection {
        var atual = urlStr
        repeat(6) {
            val conn = (URL(atual).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = timeoutLeituraMs
                setRequestProperty("User-Agent", "BracoDireito-Guardiao")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val destino = conn.getHeaderField("Location")
                    ?: throw IllegalStateException("Redirect sem cabeçalho Location")
                conn.disconnect()
                atual = URL(URL(atual), destino).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Redirecionamentos demais ao acessar GitHub")
    }

    private fun buscarVersaoRemota(): JSONObject {
        val conn = abrirConexaoComRedirect(URL_VERSION_JSON, 15_000)
        return try {
            if (conn.responseCode != 200) {
                throw IllegalStateException("GitHub retornou HTTP ${conn.responseCode}")
            }
            val texto = conn.inputStream.bufferedReader().readText()
            JSONObject(texto)
        } finally {
            conn.disconnect()
        }
    }

    fun verificarAtualizacao(context: Context): Map<String, Any> {
        val (versaoAtual, codigoAtual) = obterVersaoAtual(context)
        return try {
            val json = buscarVersaoRemota()
            val codigoRemoto = json.getLong("versionCode")
            val versaoRemota = json.optString("versionName", "desconhecida")
            val bloqueadaStr = lerArquivoTmp(CAMINHO_BLOQUEADA)
            val bloqueada = bloqueadaStr == codigoRemoto.toString()
            val temNova = codigoRemoto > codigoAtual && !bloqueada

            mapOf(
                "ok" to true,
                "temAtualizacao" to temNova,
                "bloqueada" to bloqueada,
                "versaoAtual" to versaoAtual,
                "codigoAtual" to codigoAtual,
                "versaoRemota" to versaoRemota,
                "codigoRemoto" to codigoRemoto
            )
        } catch (e: Exception) {
            mapOf(
                "ok" to false,
                "temAtualizacao" to false,
                "versaoAtual" to versaoAtual,
                "codigoAtual" to codigoAtual,
                "erro" to (e.message ?: "Falha ao consultar GitHub")
            )
        }
    }

    private fun baixarApkParaCache(context: Context): File {
        val destino = File(context.cacheDir, "braco_direito_novo.apk")
        if (destino.exists()) destino.delete()

        val conn = abrirConexaoComRedirect(URL_APK, 90_000)
        try {
            if (conn.responseCode != 200) {
                throw IllegalStateException("Download do APK falhou (HTTP ${conn.responseCode})")
            }
            conn.inputStream.use { entrada ->
                FileOutputStream(destino).use { saida ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val lidos = entrada.read(buffer)
                        if (lidos <= 0) break
                        saida.write(buffer, 0, lidos)
                    }
                    saida.flush()
                }
            }
        } finally {
            conn.disconnect()
        }

        if (!destino.exists() || destino.length() < 5L * 1024L * 1024L) {
            destino.delete()
            throw IllegalStateException("APK baixado inválido ou incompleto (< 5 MB)")
        }

        val cabecalho = ByteArray(4)
        destino.inputStream().use { it.read(cabecalho) }
        val ehZip = cabecalho[0] == 0x50.toByte() &&
            cabecalho[1] == 0x4B.toByte() &&
            cabecalho[2] == 0x03.toByte() &&
            cabecalho[3] == 0x04.toByte()
        if (!ehZip) {
            destino.delete()
            throw IllegalStateException("Arquivo baixado não é um APK válido")
        }

        return destino
    }

    private fun enviarArquivoParaTmp(arquivoLocal: File, destinoTmp: String): Boolean {
        val proc = abrirProcessoShizuku(
            arrayOf("sh", "-c", "mkdir -p '$DIR_TMP' && cat > '$destinoTmp'")
        )
        return try {
            arquivoLocal.inputStream().use { entrada ->
                proc.outputStream.use { saida ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val lidos = entrada.read(buffer)
                        if (lidos <= 0) break
                        saida.write(buffer, 0, lidos)
                    }
                    saida.flush()
                }
            }
            val code = proc.waitFor()
            if (code != 0) return false

            val (statCode, tamStr, _) = executarShizuku(
                "wc -c < '$destinoTmp' | tr -d ' \\r\\n'"
            )
            statCode == 0 && tamStr.toLongOrNull() == arquivoLocal.length()
        } finally {
            proc.destroy()
        }
    }

    private fun montarScriptInstalacao(pacote: String): String {
        val bruto = """
#!/system/bin/sh
DIR="$DIR_TMP"
UPDATE_APK="$CAMINHO_UPDATE"
BACKUP_APK="$CAMINHO_BACKUP"
SAUDE_FILE="$CAMINHO_SAUDE"
STATUS_FILE="$CAMINHO_STATUS"
BLOQUEADA_FILE="$CAMINHO_BLOQUEADA"
PKG="$pacote"
SVC="$pacote/$pacote.AssistenteAccessibilityService"
NOVO_CODE="@@1"
ATUAL_CODE="@@2"

religar_acessibilidade() {
  ATUAL_ACC=@@(settings get secure enabled_accessibility_services 2>/dev/null)
  case "@@ATUAL_ACC" in
    *"@@SVC"*) ;;
    ""|"null")
      settings put secure enabled_accessibility_services "@@SVC"
      ;;
    *)
      settings put secure enabled_accessibility_services "@@ATUAL_ACC:@@SVC"
      ;;
  esac
  settings put secure accessibility_enabled 1
}

echo "INSTALANDO:@@NOVO_CODE" > "@@STATUS_FILE"
rm -f "@@SAUDE_FILE"
sleep 2

OUT=@@(pm install -r "@@UPDATE_APK" 2>&1)
RET=@@?
echo "pm install retorno=@@RET saida=@@OUT"

if [ "@@RET" -ne 0 ]; then
  echo "ERRO_INSTALACAO:@@NOVO_CODE:@@OUT" > "@@STATUS_FILE"
  rm -f "@@UPDATE_APK"
  exit 1
fi

sleep 2
religar_acessibilidade

am start -n "@@PKG/.MainActivity" --ez extra_checagem_saude true >/dev/null 2>&1

TENT=0
OK=0
while [ "@@TENT" -lt 45 ]; do
  if [ -f "@@SAUDE_FILE" ]; then
    CONFIRMADO=@@(cat "@@SAUDE_FILE" 2>/dev/null | tr -d ' \r\n')
    if [ "@@CONFIRMADO" = "@@NOVO_CODE" ]; then
      OK=1
      break
    fi
  fi
  sleep 1
  TENT=@@((TENT + 1))
done

if [ "@@OK" -eq 1 ]; then
  echo "SUCESSO:@@NOVO_CODE" > "@@STATUS_FILE"
  rm -f "@@UPDATE_APK"
  religar_acessibilidade
  exit 0
fi

echo "@@NOVO_CODE" > "@@BLOQUEADA_FILE"
echo "ROLLBACK_INICIADO:@@NOVO_CODE" > "@@STATUS_FILE"

if [ -f "@@BACKUP_APK" ]; then
  RB_OUT=@@(pm install -r -d "@@BACKUP_APK" 2>&1)
  RB_RET=@@?
  echo "rollback -r -d retorno=@@RB_RET saida=@@RB_OUT"
  if [ "@@RB_RET" -ne 0 ]; then
    pm uninstall "@@PKG" >/dev/null 2>&1
    sleep 1
    RB_OUT=@@(pm install "@@BACKUP_APK" 2>&1)
    RB_RET=@@?
    echo "rollback limpo retorno=@@RB_RET saida=@@RB_OUT"
    if [ "@@RB_RET" -eq 0 ]; then
      echo "ROLLBACK_LIMPO:@@NOVO_CODE->@@ATUAL_CODE" > "@@STATUS_FILE"
      religar_acessibilidade
      am start -n "@@PKG/.MainActivity" >/dev/null 2>&1
    else
      echo "ROLLBACK_FALHOU:@@NOVO_CODE:@@RB_OUT" > "@@STATUS_FILE"
    fi
  else
    echo "ROLLBACK_OK:@@NOVO_CODE->@@ATUAL_CODE" > "@@STATUS_FILE"
    religar_acessibilidade
    am start -n "@@PKG/.MainActivity" --ez extra_checagem_saude true >/dev/null 2>&1
  fi
else
  echo "ROLLBACK_SEM_BACKUP:@@NOVO_CODE" > "@@STATUS_FILE"
fi
rm -f "@@UPDATE_APK"
""".trimIndent()
        return bruto.replace("@@", "$") + "\n"
    }

    fun baixarEInstalar(
        context: Context,
        somenteTelaDesligada: Boolean = false
    ): Map<String, Any> {
        if (!atualizandoAgora.compareAndSet(false, true)) {
            return mapOf("ok" to false, "mensagem" to "Atualização já está em andamento.")
        }

        var apkLocal: File? = null
        return try {
            if (AssistenteForegroundService.emExecucao) {
                return mapOf("ok" to false, "mensagem" to "Assistente ocupado em uma tarefa.")
            }

            if (somenteTelaDesligada) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                if (pm.isInteractive) {
                    return mapOf("ok" to false, "mensagem" to "Tela ligada; adiando instalação silenciosa.")
                }
            }

            if (!shizukuDisponivel(aguardarMs = 3000L)) {
                return mapOf("ok" to false, "mensagem" to "Shizuku indisponível para instalar.")
            }

            val checagem = verificarAtualizacao(context)
            if (checagem["ok"] != true) {
                return mapOf(
                    "ok" to false,
                    "mensagem" to (checagem["erro"]?.toString() ?: "Erro ao consultar versão.")
                )
            }
            if (checagem["bloqueada"] == true) {
                return mapOf(
                    "ok" to false,
                    "mensagem" to "Versão remota bloqueada por falha anterior (rollback)."
                )
            }
            if (checagem["temAtualizacao"] != true) {
                return mapOf(
                    "ok" to true,
                    "atualizado" to false,
                    "mensagem" to "Você já está na versão mais recente (${checagem["versaoAtual"]})."
                )
            }

            val codigoAtual = (checagem["codigoAtual"] as Long)
            val codigoRemoto = (checagem["codigoRemoto"] as Long)
            val versaoRemota = checagem["versaoRemota"].toString()

            // 1. Backup do APK atual funcionando
            val sourceApk = context.applicationInfo.sourceDir
            val (bkpCode, _, bkpErr) = executarShizuku(
                "mkdir -p '$DIR_TMP' && cp '$sourceApk' '$CAMINHO_BACKUP'"
            )
            if (bkpCode != 0) {
                return mapOf("ok" to false, "mensagem" to "Falha no backup local: $bkpErr")
            }

            // 2. Download + validação do APK novo
            apkLocal = baixarApkParaCache(context)

            // 3. Envio do APK novo para /data/local/tmp/braco_direito/
            if (!enviarArquivoParaTmp(apkLocal, CAMINHO_UPDATE)) {
                return mapOf("ok" to false, "mensagem" to "Falha ao preparar APK no Shizuku.")
            }

            // 4. Grava o script de instalação + checagem de saúde + rollback
            val scriptFile = File(context.cacheDir, "aplicar_guardiao.sh")
            scriptFile.writeText(montarScriptInstalacao(context.packageName))
            val scriptEnviado = enviarArquivoParaTmp(scriptFile, CAMINHO_SCRIPT)
            scriptFile.delete()
            if (!scriptEnviado) {
                return mapOf("ok" to false, "mensagem" to "Falha ao gravar script do Guardião.")
            }

            executarShizuku("chmod 700 '$CAMINHO_SCRIPT'")

            // 5. Dispara desacoplado (setsid) para sobreviver à reinicialização do app
            val cmdDisparo =
                "if command -v setsid >/dev/null 2>&1; then " +
                    "setsid sh '$CAMINHO_SCRIPT' '$codigoRemoto' '$codigoAtual' </dev/null >'$CAMINHO_LOG' 2>&1 & " +
                    "else " +
                    "nohup sh '$CAMINHO_SCRIPT' '$codigoRemoto' '$codigoAtual' </dev/null >'$CAMINHO_LOG' 2>&1 & " +
                    "fi"
            val (dispCode, _, dispErr) = executarShizuku(cmdDisparo)
            if (dispCode != 0) {
                return mapOf("ok" to false, "mensagem" to "Falha ao disparar instalador: $dispErr")
            }

            mapOf(
                "ok" to true,
                "atualizado" to true,
                "mensagem" to "Instalando v$versaoRemota (build $codigoRemoto) via Shizuku. O app vai reiniciar em instantes."
            )
        } catch (e: Exception) {
            mapOf("ok" to false, "mensagem" to (e.message ?: "Erro ao atualizar."))
        } finally {
            apkLocal?.delete()
            atualizandoAgora.set(false)
        }
    }
}