package com.adcoin.client

import android.util.Log

/**
 * Executes privileged Android shell commands through the Magisk su prompt.
 * The user grants root access to this app once in Magisk; no Shizuku service is used.
 */
internal object RootShell {
    private const val TAG = "AdReverseRoot"

    data class Result(val exitCode: Int, val output: String) {
        val success: Boolean get() = exitCode == 0
    }

    fun run(command: String): Result {
        require(command.isNotBlank()) { "Root command must not be blank" }
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        if (exitCode != 0) Log.w(TAG, "Root command failed exit=$exitCode output=$output")
        return Result(exitCode, output)
    }

    fun start(command: String): Process {
        require(command.isNotBlank()) { "Root command must not be blank" }
        return ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
    }

    fun isAvailable(): Boolean = run("id").let {
        it.success && it.output.contains("uid=0")
    }
}
