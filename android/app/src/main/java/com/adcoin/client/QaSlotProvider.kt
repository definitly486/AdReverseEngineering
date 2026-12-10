package com.adcoin.client

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock

/**
 * Slot allocator hosted in the default app process. Other QA processes use
 * ContentResolver.call(), so the three-window limit is shared across processes.
 */
class QaSlotProvider : ContentProvider() {
    private val activeSlots = mutableSetOf<Int>()
    private val slotCooldownUntil = mutableMapOf<Int, Long>()

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return synchronized(activeSlots) {
            when (method) {
                METHOD_RESERVE -> {
                    val now = SystemClock.elapsedRealtime()
                    val slot = (0 until QaWindowSlots.MAX_WINDOWS)
                        .firstOrNull { it !in activeSlots && now >= (slotCooldownUntil[it] ?: 0L) }
                    if (slot != null) {
                        activeSlots += slot
                        slotCooldownUntil.remove(slot)
                    }
                    Bundle().apply { putInt(KEY_SLOT, slot ?: -1) }
                }
                METHOD_RELEASE -> {
                    val slot = extras?.getInt(KEY_SLOT, -1) ?: -1
                    if (slot >= 0) {
                        activeSlots.remove(slot)
                        slotCooldownUntil[slot] = SystemClock.elapsedRealtime() + QA_SLOT_COOLDOWN_MS
                    }
                    Bundle().apply { putBoolean(KEY_RELEASED, slot >= 0) }
                }
                else -> null
            }
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val METHOD_RESERVE = "reserve_qa_slot"
        const val METHOD_RELEASE = "release_qa_slot"
        const val KEY_SLOT = "slot"
        const val KEY_RELEASED = "released"
        private const val QA_SLOT_COOLDOWN_MS = 1_000L
    }
}
