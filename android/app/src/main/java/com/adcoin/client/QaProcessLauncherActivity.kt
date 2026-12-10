package com.adcoin.client

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log

/**
 * Runs in a dedicated process and forwards the QA launch into that process.
 * MultiWindowQaActivity is declared multiprocess=true so Android may host it
 * in the process of this launcher.
 */
open class QaProcessLauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val processName = if (android.os.Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName() else "unknown"
        Log.i(TAG, "QA_PROCESS_LAUNCHER class=${javaClass.simpleName} pid=${android.os.Process.myPid()} process=$processName slot=${intent.getIntExtra(MultiWindowQaActivity.EXTRA_SLOT, -1)}")
        val forwarded = Intent(intent).setClass(this, MultiWindowQaActivity::class.java)
        startActivity(forwarded)
        finish()
    }
}

class QaProcess1Activity : QaProcessLauncherActivity()
class QaProcess2Activity : QaProcessLauncherActivity()
class QaProcess3Activity : QaProcessLauncherActivity()

private const val TAG = "AdReverse.QaProcess"
