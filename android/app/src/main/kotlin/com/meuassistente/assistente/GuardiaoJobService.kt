package com.meuassistente.assistente

import android.app.job.JobParameters
import android.app.job.JobService

class GuardiaoJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            try {
                if (GuardiaoUpdater.isAutoUpdateAtivo(applicationContext)) {
                    GuardiaoUpdater.baixarEInstalar(
                        context = applicationContext,
                        somenteTelaDesligada = true
                    )
                }
            } catch (_: Exception) {
            } finally {
                jobFinished(params, false)
            }
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}