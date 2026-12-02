package com.adcoin.client

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Executes shell commands via Magisk / su root.
 * Replaces Shizuku for privileged operations on Android 12+.
 */
object RootShell {
    private const val TAG = "RootShell"

    data class Result(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    ) {
        val success: Boolean get() = exitCode == 0
        val output: String get() = (stdout + "\n" + stderr).trim()
    }

    /**
     * Check whether su is available and grants root.
     */
    fun isRootAvailable(): Boolean {
        return runCatching {
            val result = exec("id")
            result.success && result.stdout.contains("uid=0")
        }.getOrDefault(false)
    }

    /**
     * Run a shell command as root. The command is passed to `su -c`.
     * For multi-line scripts use a single string with newlines.
     */
    fun exec(command: String, timeoutMs: Long = 15_000L): Result {
        return runCatching {
            // Prefer Magisk su; fall back to plain su.
            val process = try {
                Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            } catch (e: Exception) {
                Log.w(TAG, "su -c failed, trying plain su", e)
                Runtime.getRuntime().exec(arrayOf("su"))
            }

            // If we got a plain su process we still need to write the command.
            // For simplicity we always use su -c when possible.
            val stdout = StringBuilder()
            val stderr = StringBuilder()

            val stdoutThread = Thread {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    reader.lineSequence().forEach { stdout.appendLine(it) }
                }
            }
            val stderrThread = Thread {
                BufferedReader(InputStreamReader(process.errorStream)).use { reader ->
                    reader.lineSequence().forEach { stderr.appendLine(it) }
                }
            }
            stdoutThread.start()
            stderrThread.start()

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                Log.w(TAG, "Command timed out after ${timeoutMs}ms: $command")
                return@runCatching Result(-1, stdout.toString(), "TIMEOUT")
            }

            stdoutThread.join(2_000)
            stderrThread.join(2_000)

            val exit = process.exitValue()
            Log.d(TAG, "exit=$exit cmd=${command.take(120)}…")
            Result(exit, stdout.toString().trim(), stderr.toString().trim())
        }.getOrElse { error ->
            Log.e(TAG, "Root exec failed: $command", error)
            Result(-2, "", error.message ?: "unknown error")
        }
    }

    /**
     * Convenience: run and return only whether it succeeded.
     */
    fun execSuccess(command: String, timeoutMs: Long = 15_000L): Boolean =
        exec(command, timeoutMs).success
}
