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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import rikka.shizuku.Shizuku

class LogcatActivity : ComponentActivity() {
    private val logLines = mutableStateListOf<String>()
    private val paused = mutableStateOf(false)
    private val searchQuery = mutableStateOf("")
    @Volatile private var logcatProcess: Process? = null
    @Volatile private var readerThread: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            val listState = rememberLazyListState()
            val query = searchQuery.value
            val visibleLines = logLines.filter {
                query.isBlank() || it.contains(query, ignoreCase = true)
            }

            LaunchedEffect(logLines.size, query) {
                if (visibleLines.isNotEmpty()) {
                    listState.animateScrollToItem(visibleLines.lastIndex)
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
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "ADB Logcat",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "Полный системный журнал устройства · последние 500 строк + новые сообщения",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = query,
                            onValueChange = { searchQuery.value = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("Поиск по журналу") },
                            placeholder = { Text("Например: AdCoin, AndroidRuntime, error") }
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OutlinedButton(onClick = { logLines.clear() }) {
                                Text("Очистить")
                            }
                            OutlinedButton(onClick = { paused.value = !paused.value }) {
                                Text(if (paused.value) "Продолжить" else "Пауза")
                            }
                            Button(onClick = { finish() }) {
                                Text("Закрыть")
                            }
                        }
                        Text(
                            "Строк: ${visibleLines.size} / ${logLines.size}" +
                                if (paused.value) " · пауза отображения" else " · поток активен",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            state = listState,
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            if (visibleLines.isEmpty()) {
                                item {
                                    Text(
                                        if (logLines.isEmpty()) "Ожидание сообщений ADB Logcat…" else "Совпадений нет",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            items(visibleLines) { line ->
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
                    arrayOf("logcat", "-v", "time", "-T", "500"),
                    null,
                    null
                )
                logcatProcess = process
                appendLine("Подключено к полному системному ADB Logcat через Shizuku.")
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (Thread.currentThread().isInterrupted) return@forEach
                        appendLine(line)
                    }
                }
                if (!isFinishing) appendLine("Поток Logcat завершился.")
            } catch (e: Exception) {
                Log.e("AdCoin.Logcat", "Не удалось читать ADB Logcat через Shizuku", e)
                appendLine("ОШИБКА: ${e.message ?: e.javaClass.simpleName}")
            }
        }, "AdCoin-Logcat-Reader").apply {
            isDaemon = true
            start()
        }
    }

    private fun appendLine(line: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed || paused.value) return@runOnUiThread
            logLines.add(line)
            if (logLines.size > 1200) {
                repeat(logLines.size - 1200) { logLines.removeAt(0) }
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
