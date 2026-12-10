package com.adcoin.client

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.UUID

/** QA-only Freeform window. It does not initialize MAX, authenticate, or report rewards. */
class MultiWindowQaActivity : Activity() {
    private val windowId = UUID.randomUUID().toString().take(8)
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(16, 16, 16, 16)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
            setBackgroundColor(Color.rgb(32, 42, 54))
            addView(status, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            addView(Button(this@MultiWindowQaActivity).apply {
                text = "Закрыть это QA-окно"
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        setContentView(root)
        title = "AdReverse QA $windowId"
        renderStatus("onCreate")
    }

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized) renderStatus("onResume")
    }

    override fun onPause() {
        if (::status.isInitialized) renderStatus("onPause")
        super.onPause()
    }

    override fun onDestroy() {
        Log.i(TAG, "QA_WINDOW_DESTROY id=$windowId taskId=$taskId finishing=$isFinishing")
        super.onDestroy()
    }

    private fun renderStatus(event: String) {
        val bounds = android.graphics.Rect()
        window.decorView.getWindowVisibleDisplayFrame(bounds)
        status.text = """
            MULTI-WINDOW QA
            Window ID: $windowId
            Task ID: $taskId
            Process: ${android.os.Process.myPid()}
            Event: $event
            Multi-window: $isInMultiWindowMode
            Visible frame: $bounds

            Isolated test window.
            MAX SDK and AdCoin API are not started here.
            Launch more instances through ADB, then move
            and close each window independently.
        """.trimIndent()
        Log.i(TAG, "QA_WINDOW_STATE id=$windowId taskId=$taskId event=$event multiWindow=$isInMultiWindowMode bounds=$bounds")
    }

    companion object { private const val TAG = "AdReverse.MultiWindowQA" }
}
