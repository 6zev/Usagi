package org.draken.usagi.browser.cloudflare

import org.draken.usagi.browser.BrowserCallback

interface CloudFlareCallback : BrowserCallback {
	override fun onTitleChanged(
		title: CharSequence,
		subtitle: CharSequence?,
	) = Unit

	fun onPageLoaded()

	fun onCheckPassed()

	fun onLoopDetected()

	/**
	 * The challenge document could not be loaded because the platform rejected its certificate.
	 * Without this the screen would just sit on a blank page until the user gave up.
	 */
	fun onSslError(
		url: String,
		errorCode: Int,
	) = Unit
}
