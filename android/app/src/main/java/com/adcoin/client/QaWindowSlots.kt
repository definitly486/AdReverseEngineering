package com.adcoin.client

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log

internal object QaWindowSlots {
    const val MAX_WINDOWS = 50
    private const val TAG = "AdReverse.QaSlots"

    private fun providerUri(context: Context): Uri =
        Uri.parse("content://${context.packageName}.qa_slots")

    fun reserve(context: Context): Int? = runCatching {
        val result = context.contentResolver.call(
            providerUri(context), QaSlotProvider.METHOD_RESERVE, null, null
        )
        result?.getInt(QaSlotProvider.KEY_SLOT, -1)?.takeIf { it >= 0 }
    }.onFailure { Log.e(TAG, "Unable to reserve QA slot through provider", it) }.getOrNull()

    fun release(context: Context, slot: Int) {
        if (slot < 0) return
        runCatching {
            context.contentResolver.call(
                providerUri(context),
                QaSlotProvider.METHOD_RELEASE,
                null,
                Bundle().apply { putInt(QaSlotProvider.KEY_SLOT, slot) }
            )
        }.onFailure { Log.e(TAG, "Unable to release QA slot $slot through provider", it) }
    }
}
