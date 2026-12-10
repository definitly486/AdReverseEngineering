package com.adcoin.client

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.widget.ImageView
import android.widget.TextView
import android.util.Log

/**
 * Mirrors the already-rendered MAX fullscreen Activity into a secondary QA window.
 * This uses Android's local Window PixelCopy API: it does not request another ad,
 * access the ad network, or receive any reward callbacks.
 */
internal class MaxWindowMirror(
    private val host: Activity,
    private val imageView: ImageView,
    private val statusView: TextView
) {
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var requestInFlight = false
    private var buffers = arrayOfNulls<Bitmap>(2)
    private var nextBuffer = 0

    private val captureRunnable = Runnable { captureFrame() }

    fun start() {
        if (running) return
        running = true
        handler.removeCallbacks(captureRunnable)
        handler.post(captureRunnable)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(captureRunnable)
    }

    fun release() {
        stop()
        buffers.forEach { bitmap ->
            if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
        }
        buffers = arrayOfNulls(2)
        imageView.setImageDrawable(null)
    }

    private fun captureFrame() {
        if (!running || requestInFlight || host.isFinishing || host.isDestroyed) return

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            statusView.text = "Для зеркалирования окна требуется Android 8.0 или новее."
            scheduleRetry(1_000L)
            return
        }

        val source = (host.application as? AdCoinApplication)?.currentMaxAdActivity
        if (source == null || source.isFinishing || source.isDestroyed) {
            statusView.text = "Ожидаю активное полноэкранное окно MAX…"
            scheduleRetry(250L)
            return
        }

        val decor = source.window.decorView
        val width = decor.width
        val height = decor.height
        if (!decor.isAttachedToWindow || width <= 0 || height <= 0) {
            statusView.text = "Окно MAX найдено; ожидаю готовности видеокадра…"
            scheduleRetry(150L)
            return
        }

        ensureBuffers(width, height)
        val target = buffers[nextBuffer]
        if (target == null) {
            statusView.text = "Не удалось выделить буфер для кадра MAX."
            scheduleRetry(500L)
            return
        }

        requestInFlight = true
        try {
            PixelCopy.request(source.window, target, { result ->
                requestInFlight = false
                if (!running || host.isFinishing || host.isDestroyed) return@request
                if (result == PixelCopy.SUCCESS) {
                    imageView.setImageBitmap(target)
                    statusView.text = "Зеркало активное · кадры MAX копируются локально · награда отключена"
                    nextBuffer = 1 - nextBuffer
                    scheduleRetry(50L)
                } else {
                    statusView.text = "MAX найден, но Android не разрешил скопировать кадр (PixelCopy=$result)."
                    Log.w(TAG, "PixelCopy failed result=$result source=${source.javaClass.name}")
                    scheduleRetry(250L)
                }
            }, handler)
        } catch (error: RuntimeException) {
            requestInFlight = false
            statusView.text = "Ошибка зеркалирования MAX: ${error.message}"
            Log.e(TAG, "PixelCopy request failed", error)
            scheduleRetry(500L)
        }
    }

    private fun ensureBuffers(width: Int, height: Int) {
        val current = buffers[0]
        if (current != null && !current.isRecycled &&
            current.width == width && current.height == height
        ) return

        buffers.forEach { bitmap ->
            if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
        }
        buffers = arrayOf(
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888),
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        )
        nextBuffer = 0
    }

    private fun scheduleRetry(delayMs: Long) {
        if (running) {
            handler.removeCallbacks(captureRunnable)
            handler.postDelayed(captureRunnable, delayMs)
        }
    }

    private companion object {
        const val TAG = "AdReverse.MaxMirror"
    }
}
