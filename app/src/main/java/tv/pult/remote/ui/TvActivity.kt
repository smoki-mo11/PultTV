package tv.pult.remote.ui

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import tv.pult.remote.R
import tv.pult.remote.databinding.ActivityTvBinding
import tv.pult.remote.tv.AgentState
import tv.pult.remote.tv.TvAccessibilityService
import tv.pult.remote.tv.TvAgent

/**
 * Экран агента на телевизоре: показывает адрес сервера и состояние службы ввода.
 */
class TvActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTvBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        PultTheme.apply(this)
        super.onCreate(savedInstanceState)
        binding = ActivityTvBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()
        binding.tvSubtitle.text = if (versionName.isNullOrBlank()) {
            "Агент ввода текста с телефона"
        } else {
            "Агент ввода текста с телефона · v$versionName"
        }

        binding.btnEnableService.setOnClickListener {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { startActivity(intent) }
        }

        binding.swServer.isChecked = TvAgent.isRunning()
        binding.swServer.setOnCheckedChangeListener { _, checked ->
            if (checked) TvAgent.start() else TvAgent.stop()
            render(TvAgent.state.value)
        }

        TvAgent.start()

        lifecycleScope.launch {
            TvAgent.state.collect { state -> render(state) }
        }
    }

    override fun onResume() {
        super.onResume()
        TvAgent.setServiceEnabled(TvAccessibilityService.isEnabled())
        render(TvAgent.state.value)
    }

    private fun render(state: AgentState) {
        binding.statusDot.setBackgroundResource(
            if (state.running) R.drawable.bg_dot_on else R.drawable.bg_dot_off
        )
        binding.tvServerState.text = if (state.running) "Сервер включён" else "Сервер выключен"
        binding.tvIp.text = if (state.running) {
            "Порт ${state.port} · только через ADB"
        } else {
            "—"
        }
        binding.tvConnections.text = "Подключений: ${state.connections}"
        binding.tvLastText.text = if (state.lastText.isBlank()) {
            ""
        } else {
            "Последний текст: ${state.lastText}"
        }

        val service = state.serviceEnabled || TvAccessibilityService.isEnabled()
        binding.tvServiceState.text = if (service) {
            "Служба ввода включена — можно печатать с телефона."
        } else {
            "Служба ввода выключена — русский текст не дойдёт."
        }
        binding.tvServiceState.setTextColor(
            pultColor(this, if (service) R.attr.pultGood else R.attr.pultWarn)
        )
        binding.btnEnableService.isVisible = !service

        binding.swServer.isChecked = state.running
    }
}
