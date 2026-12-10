package com.adcoin.client

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import rikka.shizuku.Shizuku

/**
 * Creates a temporary Freeform task, reparents the existing MainActivity task
 * into its stack, then finishes. This avoids launching a second MainActivity
 * and therefore avoids initializing AppLovin twice.
 */
class FreeformBridgeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val sourceTaskId = intent.getIntExtra(EXTRA_SOURCE_TASK_ID, -1)
        val bridgeTaskId = taskId

        if (sourceTaskId < 0 || sourceTaskId == bridgeTaskId) {
            Log.e(TAG, "Invalid Freeform task IDs: source=$sourceTaskId bridge=$bridgeTaskId")
            finish()
            return
        }

        if (!Shizuku.pingBinder() ||
            Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "Shizuku is unavailable; cannot move task $sourceTaskId")
            Toast.makeText(this, "Shizuku недоступен: окно осталось в обычном режиме", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        Thread {
            var output = ""
            var exitCode = -1
            try {
                val command = """
                    BRIDGE_TASK_ID=$bridgeTaskId
                    SOURCE_TASK_ID=$sourceTaskId
                    STACK_ID=$(am stack list | awk -v task="${'BRIDGE_TASK_ID" }BRIDGE_TASK_ID" '
                        /^Stack id=/ { stack=substr($2, 4) }
                        index($0, "taskId=" task ":") { print stack; exit }
                    ')
                    if [ -z "${'STACK_ID" ] }STACK_ID" ]; then
                        echo "Could not find Freeform stack for bridge task ${'BRIDGE_TASK_ID }BRIDGE_TASK_ID" >&2
                        exit 20
                    fi
                    am stack move-task "${'SOURCE_TASK_ID" "${' true
                """.trimIndent()

                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                output = process.inputStream.bufferedReader().use { it.readText() }
                exitCode = process.waitFor()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to move existing task into Freeform", e)
                output = e.message ?: e.javaClass.simpleName
            }

            Log.i(TAG, "Freeform task move source=$sourceTaskId bridge=$bridgeTaskId exit=$exitCode output=$output")
            runOnUiThread {
                if (exitCode != 0) {
                    Toast.makeText(
                        this,
                        "Не удалось перенести окно в Freeform: $output",
                        Toast.LENGTH_LONG
                    ).show()
                }
                finish()
            }
        }.start()
    }

    companion object {
        private const val TAG = "AdCoin.FreeformBridge"
        const val EXTRA_SOURCE_TASK_ID = "source_task_id"
    }
}
 }STACK_ID" }SOURCE_TASK_ID" "${'STACK_ID" }STACK_ID" true
                """.trimIndent()

                val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
                output = process.inputStream.bufferedReader().use { it.readText() }
                exitCode = process.waitFor()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to move existing task into Freeform", e)
                output = e.message ?: e.javaClass.simpleName
            }

            Log.i(TAG, "Freeform task move source=$sourceTaskId bridge=$bridgeTaskId exit=$exitCode output=$output")
            runOnUiThread {
                if (exitCode != 0) {
                    Toast.makeText(
                        this,
                        "Не удалось перенести окно в Freeform: $output",
                        Toast.LENGTH_LONG
                    ).show()
                }
                finish()
            }
        }.start()
    }

    companion object {
        private const val TAG = "AdCoin.FreeformBridge"
        const val EXTRA_SOURCE_TASK_ID = "source_task_id"
    }
}
