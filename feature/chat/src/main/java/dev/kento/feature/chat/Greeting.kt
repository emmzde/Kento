package dev.kento.feature.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.kento.core.text.tr
import dev.kento.core.ui.Muted
import dev.kento.core.ui.Paper
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDateTime

internal fun greetingAt(clock: Clock = Clock.systemDefaultZone()): String {
    val local = LocalDateTime.now(clock)
    return when {
        local.dayOfWeek == DayOfWeek.SATURDAY || local.dayOfWeek == DayOfWeek.SUNDAY -> tr("Отличных выходных!")
        local.hour in 5..11 -> tr("Доброе утро")
        local.hour in 12..17 -> tr("Добрый день")
        local.hour in 18..22 -> tr("Добрый вечер")
        else -> tr("Доброй ночи")
    }
}

@Composable
internal fun Greeting() {
    val context = LocalContext.current
    var greeting by remember { mutableStateOf(greetingAt()) }
    // Listen only while the empty chat is in the foreground. Identical text does not recompose.
    LifecycleResumeEffect(context) {
        greeting = greetingAt()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { greeting = greetingAt() }
        }
        context.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        })
        onPauseOrDispose { context.unregisterReceiver(receiver) }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(greeting, color = Paper, fontSize = 20.5.sp, lineHeight = 29.sp, letterSpacing = (-.45).sp)
        Text(tr("Чем занимаетесь?"), color = Muted, fontSize = 20.5.sp, lineHeight = 29.sp)
    }
}
