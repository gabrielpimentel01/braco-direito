package com.meuassistente.assistente

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.widget.Toast

class AssistActivity : Activity() {
    companion object {
        private const val REQ_VOZ = 4101
    }

    private var aguardandoVoz = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (AssistenteForegroundService.estaAtivamenteExecutando()) {
            Toast.makeText(
                this,
                "Braço Direito já está executando. Use 'Parar' na notificação.",
                Toast.LENGTH_SHORT
            ).show()
            fecharSilencioso()
            return
        }

        if (!aguardandoVoz) {
            iniciarReconhecimentoVoz()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!aguardandoVoz && !AssistenteForegroundService.estaAtivamenteExecutando()) {
            iniciarReconhecimentoVoz()
        }
    }

    private fun iniciarReconhecimentoVoz() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Fale o comando para o Braço Direito")
        }
        try {
            aguardandoVoz = true
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_VOZ)
        } catch (_: ActivityNotFoundException) {
            aguardandoVoz = false
            Toast.makeText(
                this,
                "Reconhecimento de voz não disponível neste aparelho.",
                Toast.LENGTH_SHORT
            ).show()
            fecharSilencioso()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_VOZ) return

        aguardandoVoz = false
        val texto = if (resultCode == RESULT_OK && data != null) {
            data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
        } else {
            ""
        }

        if (texto.isEmpty()) {
            fecharSilencioso()
            return
        }

        // Inicia o Foreground Service ainda em primeiro plano (exigência do Android 14+)
        val servicoIntent = Intent(this, AssistenteForegroundService::class.java).apply {
            action = AssistenteForegroundService.ACTION_START
            putExtra(AssistenteForegroundService.EXTRA_TEXTO, "Iniciando: $texto")
            putExtra(AssistenteForegroundService.EXTRA_CONFIRMADO_DART, false)
        }
        try {
            startForegroundService(servicoIntent)
        } catch (_: Exception) {
        }

        // Grava na fila segura antes de tentar despachar
        MainActivity.registrarComandoRapido(texto, minimizar = true)

        val despachado = MainActivity.despacharComandoRapidoSePronto()
        if (!despachado) {
            val mainIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(MainActivity.EXTRA_COMANDO_RAPIDO, texto)
                putExtra(MainActivity.EXTRA_MINIMIZAR_APOS_INICIO, true)
            }
            startActivity(mainIntent)
        }

        fecharSilencioso()
    }

    private fun fecharSilencioso() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}