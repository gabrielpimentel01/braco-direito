package com.meuassistente.assistente

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

class AssistenteAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AssistenteAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    fun lerTelaJson(): String {
        val root = rootInActiveWindow ?: return """{"pacote":"","elementos":[]}"""
        val elementos = JSONArray()
        percorrerNo(root, elementos, 120)

        val resultado = JSONObject()
        resultado.put("pacote", root.packageName?.toString() ?: "")
        resultado.put("elementos", elementos)
        return resultado.toString()
    }

    private fun percorrerNo(node: AccessibilityNodeInfo?, lista: JSONArray, limite: Int) {
        if (node == null || lista.length() >= limite) return

        val texto = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val clicavel = node.isClickable
        val editavel = node.isEditable

        if (texto.isNotEmpty() || desc.isNotEmpty() || clicavel || editavel) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                val obj = JSONObject()
                if (texto.isNotEmpty()) obj.put("texto", texto.take(80))
                if (desc.isNotEmpty()) obj.put("desc", desc.take(80))
                if (clicavel) obj.put("clicavel", true)
                if (editavel) obj.put("editavel", true)
                obj.put("x", rect.centerX())
                obj.put("y", rect.centerY())
                lista.put(obj)
            }
        }

        for (i in 0 until node.childCount) {
            if (lista.length() >= limite) break
            percorrerNo(node.getChild(i), lista, limite)
        }
    }

    fun clicar(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun deslizar(x1: Float, y1: Float, x2: Float, y2: Float, duracaoMs: Long = 300L): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, duracaoMs.coerceIn(100L, 2000L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun digitar(texto: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val alvo = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: encontrarEditavel(root) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, texto)
        }
        return alvo.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun encontrarEditavel(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val achado = encontrarEditavel(node.getChild(i))
            if (achado != null) return achado
        }
        return null
    }

    fun acaoGlobal(acao: String): Boolean {
        return when (acao.uppercase()) {
            "VOLTAR", "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "INICIO", "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "RECENTES", "RECENTS" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "NOTIFICACOES", "NOTIFICATIONS" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            else -> false
        }
    }
}