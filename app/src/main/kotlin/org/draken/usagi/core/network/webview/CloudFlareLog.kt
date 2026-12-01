package org.draken.usagi.core.network.webview

import android.util.Log
import org.draken.usagi.BuildConfig

/**
 * Diagnostics for the Cloudflare pipeline. Every decision of the resolvers is logged here so a
 * single `adb logcat -s UsagiCF` shows why a challenge was or was not treated as solved, which
 * page was actually loaded, and whether the clearance cookie ever appeared.
 */
internal object CloudFlareLog {
	internal const val TAG = "UsagiCF"

	internal fun d(message: String) {
		if (BuildConfig.DEBUG || Log.isLoggable(TAG, Log.DEBUG)) {
			Log.d(TAG, message)
		}
	}

	internal fun w(message: String) {
		if (BuildConfig.DEBUG || Log.isLoggable(TAG, Log.WARN)) {
			Log.w(TAG, message)
		}
	}
}
