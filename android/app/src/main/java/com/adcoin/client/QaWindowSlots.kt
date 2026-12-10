package com.adcoin.client
internal object QaWindowSlots {
    const val MAX_WINDOWS = 3
    private val active = mutableSetOf<Int>()
    @Synchronized fun reserve(): Int? {
        val slot = (0 until MAX_WINDOWS).firstOrNull { it !in active } ?: return null
        active += slot; return slot
    }
    @Synchronized fun release(slot: Int) { active -= slot }
}
