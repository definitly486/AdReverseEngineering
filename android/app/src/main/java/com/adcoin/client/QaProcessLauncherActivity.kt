package com.adcoin.client

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Runs in a dedicated process and forwards the QA launch into that process.
 * MultiWindowQaActivity is declared multiprocess=true so Android may host it
 * in the process of this launcher.
 */
open class QaProcessLauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val forwarded = Intent(intent).setClass(this, MultiWindowQaActivity::class.java)
        startActivity(forwarded)
        finish()
    }
}

class QaProcess1Activity : QaProcessLauncherActivity()
class QaProcess2Activity : QaProcessLauncherActivity()
class QaProcess3Activity : QaProcessLauncherActivity()
