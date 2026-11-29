package com.adcoin.client

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private const val TIMER_TIMEOUT_MS = 2 * 60 * 1000L

private data class TimerSnapshot(
    val infiniteMode: Boolean,
    val remainingMs: Long,
    val lastRewardAt: Long
)

class TimerActivity : ComponentActivity() {
    private val timerPrefs by lazy {
        getSharedPreferences(BackgroundViewingService.PREFS_NAME, MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        )

        setContent {
            val timer by produceState(
                initialValue = readTimer(),
                key1 = timerPrefs
            ) {
                while (true) {
                    value = readTimer()
                    delay(250)
                }
            }

            val seconds = ((timer.remainingMs + 999L) / 1000L).coerceAtLeast(0L)
            val timeText = "%02d:%02d".format(seconds / 60L, seconds % 60L)

            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xEE202630),
                    contentColor = Color.White
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = "ADCOIN · ТАЙМЕР НАЧИСЛЕНИЯ",
                            fontSize = 10.sp,
                            color = Color(0xFFB8C5D8),
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (timer.infiniteMode) timeText else "— — : — —",
                            fontSize = 34.sp,
                            lineHeight = 36.sp,
                            fontWeight = FontWeight.Bold,
                            color = when {
                                !timer.infiniteMode -> Color(0xFFD5DCE7)
                                timer.remainingMs <= 30_000L -> Color(0xFFFF8A80)
                                else -> Color.White
                            }
                        )
                        Text(
                            text = when {
                                !timer.infiniteMode -> "Бесконечный просмотр остановлен"
                                timer.lastRewardAt <= 0L -> "Ожидание первого начисления"
                                timer.remainingMs <= 0L -> "Время вышло · выполняется восстановление"
                                else -> "До восстановления без начисления"
                            },
                            fontSize = 10.sp,
                            color = Color(0xFFD5DCE7)
                        )
                    }
                }
            }
        }
    }

    private fun readTimer(): TimerSnapshot {
        val active = timerPrefs.getBoolean(BackgroundViewingService.KEY_INFINITE_MODE, false)
        val lastReward = timerPrefs.getLong(BackgroundViewingService.KEY_LAST_REWARD_AT, 0L)
        val remaining = if (active && lastReward > 0L) {
            TIMER_TIMEOUT_MS - (System.currentTimeMillis() - lastReward)
        } else {
            TIMER_TIMEOUT_MS
        }
        return TimerSnapshot(
            infiniteMode = active,
            remainingMs = remaining.coerceAtLeast(0L),
            lastRewardAt = lastReward
        )
    }
}
