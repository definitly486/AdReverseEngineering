package com.adcoin.client

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.weight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import rikka.shizuku.Shizuku

class LogcatActivity : ComponentActivity() {
    private val logLines = mutableStateListOf<String>()
    @Volatile private var logcatProcess: Process? = null
    @Volatile private var readerThread: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            val listState = rememberLazyListState()

            LaunchedEffect(logLines.size) {
                if (logLines.isNotEmpty()) {
                    listState.animateScrollToItem(logLines.lastIndex)
                }
            }

            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Журнал AdReverse",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "Logcat · AdCoin.Reward, AdCoin, AndroidRuntime",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(onClick = { logLines.clear() }) {
                                Text("Очистить")
                            }
                            Button(onClick = { finish() }) {
                                Text("Закрыть")
                            }
                        }
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            state = listState,
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            if (logLines.isEmpty()) {
                                item {
                                    Text(
                                        "Ожидание сообщений Logcat…",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            items(logLines) { line ->
                                Text(
                                    text = line,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    lineHeight = 13.sp
                                )
                            }
                        }
                    }
                }
            }
        }

        startLogcatReader()
    }

    private fun startLogcatReader() {
        readerThread = Thread({
            try {
                if (!Shizuku.pingBinder() ||
                    Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    appendLine("ОШИБКА: Shizuku отключён или разрешение не предоставлено.")
                    return@Thread
                }

                val process = Shizuku.newProcess(
                    arrayOf(
                        "logcat", "-v", "time", "-s",
                        "AdCoin.Reward:V", "AdCoin:V", "AndroidRuntime:E"
                    ),
                    null,
                    null
                )
                logcatProcess = process
                appendLine("Подключено к Logcat через Shizuku.")
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (Thread.currentThread().isInterrupted) return@forEach
                        appendLine(line)
                    }
                }
                if (!isFinishing) appendLine("Поток Logcat завершился.")
            } catch (e: Exception) {
                Log.e("AdCoin.Logcat", "Не удалось читать Logcat через Shizuku", e)
                appendLine("ОШИБКА: ${e.message ?: e.javaClass.simpleName}")
            }
        }, "AdCoin-Logcat-Reader").apply {
            isDaemon = true
            start()
        }
    }

    private fun appendLine(line: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            logLines.add(line)
            // Bound memory use during long-running log sessions.
            if (logLines.size > 600) {
                repeat(logLines.size - 600) { logLines.removeAt(0) }
            }
        }
    }

    override fun onDestroy() {
        readerThread?.interrupt()
        logcatProcess?.destroy()
        logcatProcess = null
        readerThread = null
        super.onDestroy()
    }
}
