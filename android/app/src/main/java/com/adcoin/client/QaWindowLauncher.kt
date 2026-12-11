package com.adcoin.client

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Single entry point for opening a QA window.
 * Both the account's "QA-окно" button and automatic relaunch use this exact
 * intent construction, slot reservation and task flags.
 */
object QaWindowLauncher {
    private const val TAG = "AdReverse.QaWindowLauncher"

    fun launch(
        context: Context,
        accountLabel: String,
        accountTag: String,
        accountKey: String,
        autoRelaunch: Boolean
    ): Boolean {
        val slot = QaWindowSlots.reserve(context)
        if (slot == null) {
            Log.w(TAG, "QA launch skipped: no free slot accountTag=$accountTag")
            return false
        }

        return try {
            val targetActivity = when (slot) {
                0 -> QaProcess1Activity::class.java
                1 -> QaProcess2Activity::class.java
                2 -> QaProcess3Activity::class.java
                3 -> QaProcess4Activity::class.java
                4 -> QaProcess5Activity::class.java
                5 -> QaProcess6Activity::class.java
                6 -> QaProcess7Activity::class.java
                7 -> QaProcess8Activity::class.java
                8 -> QaProcess9Activity::class.java
                9 -> QaProcess10Activity::class.java
                10 -> QaProcess11Activity::class.java
                11 -> QaProcess12Activity::class.java
                12 -> QaProcess13Activity::class.java
                13 -> QaProcess14Activity::class.java
                14 -> QaProcess15Activity::class.java
                15 -> QaProcess16Activity::class.java
                16 -> QaProcess17Activity::class.java
                17 -> QaProcess18Activity::class.java
                18 -> QaProcess19Activity::class.java
                19 -> QaProcess20Activity::class.java
                20 -> QaProcess21Activity::class.java
                21 -> QaProcess22Activity::class.java
                22 -> QaProcess23Activity::class.java
                23 -> QaProcess24Activity::class.java
                24 -> QaProcess25Activity::class.java
                25 -> QaProcess26Activity::class.java
                26 -> QaProcess27Activity::class.java
                27 -> QaProcess28Activity::class.java
                28 -> QaProcess29Activity::class.java
                29 -> QaProcess30Activity::class.java
                30 -> QaProcess31Activity::class.java
                31 -> QaProcess32Activity::class.java
                32 -> QaProcess33Activity::class.java
                33 -> QaProcess34Activity::class.java
                34 -> QaProcess35Activity::class.java
                35 -> QaProcess36Activity::class.java
                36 -> QaProcess37Activity::class.java
                37 -> QaProcess38Activity::class.java
                38 -> QaProcess39Activity::class.java
                39 -> QaProcess40Activity::class.java
                40 -> QaProcess41Activity::class.java
                41 -> QaProcess42Activity::class.java
                42 -> QaProcess43Activity::class.java
                43 -> QaProcess44Activity::class.java
                44 -> QaProcess45Activity::class.java
                45 -> QaProcess46Activity::class.java
                46 -> QaProcess47Activity::class.java
                47 -> QaProcess48Activity::class.java
                48 -> QaProcess49Activity::class.java
                49 -> QaProcess50Activity::class.java
                else -> {
                    QaWindowSlots.release(context, slot)
                    Log.e(TAG, "Invalid QA slot=$slot")
                    return false
                }
            }
            val intent = Intent(context, targetActivity).apply {
                putExtra(QaWindowActivity.EXTRA_SLOT, slot)
                putExtra(QaWindowActivity.EXTRA_ACCOUNT_LABEL, accountLabel)
                putExtra(QaWindowActivity.EXTRA_ACCOUNT_TAG, accountTag)
                putExtra(QaWindowActivity.EXTRA_ACCOUNT_KEY, accountKey)
                putExtra(QaWindowActivity.EXTRA_AUTO_LOAD, true)
                putExtra(QaWindowActivity.EXTRA_AUTO_SHOW, true)
                putExtra(QaWindowActivity.EXTRA_AUTO_RELAUNCH, autoRelaunch)
                addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
            Log.i(TAG, "QA_WINDOW_LAUNCH_STARTED slot=$slot accountTag=$accountTag callerActivity=${context is android.app.Activity}")
            true
        } catch (error: Exception) {
            QaWindowSlots.release(context, slot)
            Log.e(TAG, "QA_WINDOW_LAUNCH_FAILED slot=$slot accountTag=$accountTag", error)
            false
        }
    }
}
