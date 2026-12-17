package com.meuassistente.assistente

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder

class AssistenteForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "braco_direito_execucao"
        const val NOTIFICATION_ID = 4041
        const val ACTION_EXECUTAR_COMANDO = "com.meuassistente.assistente.EXECUTAR_COMANDO"
        const val ACTION_START = "com.meuassistente.assistente.START"
        const val ACTION_UPDATE = "com.meuassistente.assistente.UPDATE"
        const val ACTION_STOP = "com.meuassistente.assistente.STOP"
        const val ACTION_STOP_USER = "com.meuassistente.assistente.STOP_USER"
        const val EXTRA_TEXTO = "texto"
        const val EXTRA_COMANDO = "comando"

        @Volatile
        var canceladoPelaNotificacao: Boolean = false

        @Volatile
        var emExecucao: Boolean = false
    }

    private var threadExecucao: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val acao = intent?.action ?: ACTION_START

        when (acao) {
            ACTION_EXECUTAR_COMANDO -> {
                val comando = intent?.getStringExtra(EXTRA_COMANDO)?.trim().orEmpty()
                garantirCanal()

                if (emExecucao) {
                    iniciarForeground("Executando tarefa atual...")
                    return START_NOT_STICKY
                }

                if (comando.isEmpty()) {
                    iniciarForeground("Comando vazio")
                    encerrarServico()
                    return START_NOT_STICKY
                }

                canceladoPelaNotificacao = false
                emExecucao = true
                iniciarForeground("Iniciando: $comando")

                val worker = Thread {
                    try {
                        AgenteExecutor.executar(
                            context = applicationContext,
                            objetivoRaw = comando,
                            deveParar = { canceladoPelaNotificacao || !emExecucao },
                            aoAtualizarNotificacao = { textoStatus ->
                                if (emExecucao && !canceladoPelaNotificacao) {
                                    atualizarNotificacao(textoStatus)
                                }
                            }
                        )
                    } finally {
                        emExecucao = false
                        threadExecucao = null
                        encerrarServico()
                    }
                }
                threadExecucao = worker
                worker.start()
            }

            ACTION_START -> {
                val texto = intent?.getStringExtra(EXTRA_TEXTO) ?: "Executando tarefa..."
                canceladoPelaNotificacao = false
                emExecucao = true
                garantirCanal()
                iniciarForeground(texto)
            }

            ACTION_UPDATE -> {
                val texto = intent?.getStringExtra(EXTRA_TEXTO) ?: "Executando..."
                atualizarNotificacao(texto)
            }

            ACTION_STOP_USER -> {
                canceladoPelaNotificacao = true
                emExecucao = false
                threadExecucao?.interrupt()
                encerrarServico()
            }

            ACTION_STOP -> {
                emExecucao = false
                threadExecucao?.interrupt()
                encerrarServico()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        emExecucao = false
        threadExecucao?.interrupt()
        threadExecucao = null
        super.onDestroy()
    }

    private fun iniciarForeground(texto: String) {
        val notificacao = criarNotificacao(texto)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notificacao,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notificacao)
        }
    }

    private fun atualizarNotificacao(texto: String) {
        try {
            garantirCanal()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, criarNotificacao(texto))
        } catch (_: Exception) {
        }
    }

    private fun encerrarServico() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun garantirCanal() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val canal = NotificationChannel(
                CHANNEL_ID,
                "Braço Direito em execução",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantém o agente ativo enquanto interage com outros apps"
            }
            nm.createNotificationChannel(canal)
        }
    }

    private fun criarNotificacao(texto: String): Notification {
        val abrirIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val abrirPending = PendingIntent.getActivity(
            this,
            0,
            abrirIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pararIntent = Intent(this, AssistenteForegroundService::class.java).apply {
            action = ACTION_STOP_USER
        }
        val pararPending = PendingIntent.getService(
            this,
            1,
            pararIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val acaoParar = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Parar",
            pararPending
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Braço Direito ativo")
            .setContentText(texto)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(abrirPending)
            .addAction(acaoParar)
            .build()
    }
}