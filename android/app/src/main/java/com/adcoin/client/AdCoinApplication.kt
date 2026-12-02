package com.adcoin.client

import android.app.Application

/**
 * Application bootstrap. Display brightness and screen-on behavior are left
 * to Android and the user; the background service only keeps CPU work alive.
 */
class AdCoinApplication : Application()
