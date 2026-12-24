package dev.kento.app

import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import dev.kento.core.text.tr
import dev.kento.core.ui.Muted
import dev.kento.data.settings.PrivacySettings
import dev.kento.data.settings.SettingsStore
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/** No chat or notification target is composed until the encrypted policy has been read. */
internal class AppGate(private val activity: ComponentActivity) : DefaultLifecycleObserver {
    private val device by lazy { activity.getSystemService(KeyguardManager::class.java) }
    private var policy by mutableStateOf<PrivacySettings?>(null)
    private var verified by mutableStateOf(false)
    private var visible by mutableStateOf(false)
    private var stopped: Long? = null
    private var challenge: CancellationSignal? = null
    private var requesting by mutableStateOf(false)
    private var problem by mutableStateOf("")
    private val credential = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        requesting = false
        if (it.resultCode == android.app.Activity.RESULT_OK) success()
    }

    fun start(store: SettingsStore) {
        activity.window.addFlags(FLAG_SECURE)
        activity.lifecycle.addObserver(this)
        activity.lifecycleScope.launch {
            val closed = PrivacySettings(lock = true, secure = true)
            store.profiles.catch { applyPolicy(closed) }.collect { book ->
                applyPolicy(if (store.unreadable.value) closed else book.privacy)
            }
        }
    }

    private fun applyPolicy(next: PrivacySettings) {
        policy = next
        if (!next.lock) verified = true
        if (next.secure || next.lock && !verified) activity.window.addFlags(FLAG_SECURE)
        else activity.window.clearFlags(FLAG_SECURE)
    }

    override fun onStart(owner: LifecycleOwner) {
        val time = stopped
        val p = policy
        if (time != null && p?.lock == true && SystemClock.elapsedRealtime() - time >= p.lockMinutes.coerceAtLeast(0) * 60_000L) {
            verified = false
            activity.window.addFlags(FLAG_SECURE)
        }
        stopped = null
        visible = true
        if (p != null && !p.secure && verified) activity.window.clearFlags(FLAG_SECURE)
    }

    override fun onStop(owner: LifecycleOwner) {
        if (policy?.lock == true) {
            activity.window.addFlags(FLAG_SECURE)
            stopped = SystemClock.elapsedRealtime()
            visible = false
        }
    }

    override fun onDestroy(owner: LifecycleOwner) { challenge?.cancel() }

    private fun success() {
        challenge = null
        requesting = false
        problem = ""
        stopped = null
        verified = true
        if (policy?.secure == false) activity.window.clearFlags(FLAG_SECURE)
    }

    @Suppress("DEPRECATION")
    private fun request() {
        if (requesting || !visible || verified) return
        if (!device.isDeviceSecure) {
            problem = tr("Сначала задайте пароль или PIN-код в настройках Android.")
            return
        }
        requesting = true
        problem = ""
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val prompt = BiometricPrompt.Builder(activity).setTitle(tr("Разблокировать Kento"))
                    .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
                    .build()
                val token = CancellationSignal()
                challenge = token
                prompt.authenticate(token, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (challenge === token) success()
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        if (challenge !== token) return
                        requesting = false
                        challenge = null
                        problem = errString.toString()
                    }
                })
            } else {
                // Android 8–10 cannot require the combined STRONG | DEVICE_CREDENTIAL policy.
                credential.launch(checkNotNull(device.createConfirmDeviceCredentialIntent(tr("Разблокировать Kento"), null)))
            }
        } catch (_: Exception) {
            requesting = false
            problem = tr("Не удалось запустить проверку Android")
        }
    }

    @Composable
    fun Content(content: @Composable () -> Unit) {
        val p = policy ?: return
        if (!p.lock || visible && verified) {
            content()
            return
        }
        if (!visible) return
        LaunchedEffect(Unit) { request() }
        Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Text("Kento")
            if (problem.isNotBlank()) Text(problem, color = Muted)
            TextButton(onClick = ::request, enabled = !requesting) { Text(tr("Разблокировать Kento")) }
        }
    }
}
