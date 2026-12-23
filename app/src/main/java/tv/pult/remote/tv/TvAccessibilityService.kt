package tv.pult.remote.tv

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Служба доступности вставляет присланный с телефона текст в активное поле
 * на телевизоре. Работает в приложениях, которые показывают обычное поле ввода.
 *
 * Возвращает null при успехе или код ошибки: "no_field" — поле не найдено,
 * "failed" — поле есть, но вставка не удалась.
 */
class TvAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        TvAgent.setInjector { text -> injectText(text) }
        TvAgent.setServiceEnabled(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        TvAgent.setInjector(null)
        TvAgent.setServiceEnabled(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        TvAgent.setInjector(null)
        TvAgent.setServiceEnabled(false)
        TvAgent.stop()
        super.onDestroy()
    }

    private fun injectText(text: String): String? {
        val root = rootInActiveWindow ?: return "no_field"
        lastRootPackage = root.packageName?.toString()

        val target = focusedEditable(root) ?: firstEditable(root) ?: return "no_field"

        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
            return null
        }
        return if (pasteInto(target, text)) null else "failed"
    }

    private fun focusedEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val focused = node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: node.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        return if (focused != null && focused.isEditable) focused else null
    }

    private fun firstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            firstEditable(child)?.let { return it }
        }
        return null
    }

    private fun pasteInto(node: AccessibilityNodeInfo, text: String): Boolean {
        return try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("pult", text))
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) &&
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        @Volatile
        var instance: TvAccessibilityService? = null
            private set

        /** Пакет приложения, которое было на экране при последней попытке вставки. */
        @Volatile
        var lastRootPackage: String? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }
}
