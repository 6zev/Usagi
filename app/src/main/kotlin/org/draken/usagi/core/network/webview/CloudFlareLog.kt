package org.draken.usagi.core.network.webview

import android.util.Log

/**
 * Diagnostics for the Cloudflare pipeline. Every decision of the resolvers is logged here so a
 * single `adb logcat -s UsagiCF` shows why a challenge was or was not treated as solved, which
 * page was actually loaded, and whether the clearance cookie ever appeared.
 *
 * Logging is unconditional on purpose: a release build is exactly the one where this information
 * is needed, and `Log.isLoggable(TAG, DEBUG)` is false there unless a property is set.
 */
internal object CloudFlareLog {
	internal const val TAG = "UsagiCF"

	internal fun d(message: String) {
		Log.d(TAG, message)
	}

	internal fun w(message: String) {
		Log.w(TAG, message)
	}
}
