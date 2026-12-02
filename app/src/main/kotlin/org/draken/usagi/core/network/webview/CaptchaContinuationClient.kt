package org.draken.usagi.core.network.webview

import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.draken.usagi.core.network.cookies.MutableCookieJar
import org.draken.usagi.core.util.ext.printStackTraceDebug
import tsuki.network.CloudFlareHelper
import java.io.IOException
import kotlin.coroutines.Continuation

/**
 * Loads a Cloudflare-protected page in the shared WebView and completes only once the challenge
 * is actually gone. A finished page is not enough: Cloudflare serves its challenge at the
 * requested URL, so the URL alone cannot tell a wall from the real content. The document is
 * inspected instead, and a Turnstile widget that asks for a tap is clicked for the user.
 *
 * The pass/fail policy is shared with the visible challenge screen ([evaluateChallenge]) so the
 * headless path can never report a success the screen would call a wait.
 */
class CaptchaContinuationClient(
	private val cookieJar: MutableCookieJar,
	private val targetUrl: String,
	continuation: Continuation<Unit>,
	private val sslBypassEnabled: Boolean,
) : ContinuationResumeWebViewClient(continuation) {
	private val oldClearance = CloudFlareHelper.getClearanceCookie(cookieJar, targetUrl)
	private val targetHost = targetUrl.toHttpUrlOrNull()?.host?.removePrefix("www.")
	private val handler = Handler(Looper.getMainLooper())
	private var lastView: WebView? = null
	private var pageFinished = false
	private var finished = false
	private var finishedAt = 0L
	private var turnstileClicks = 0
	private var sawChallenge = false
	private var cleanProbes = 0

	override fun onPageFinished(
		view: WebView?,
		url: String?,
	) {
		pageFinished = true
		finishedAt = SystemClock.elapsedRealtime()
		CloudFlareLog.d("headless finished: $url (clearance=${describeClearance()})")
		checkResolved(view)
	}

	override fun onPageStarted(
		view: WebView?,
		url: String?,
		favicon: Bitmap?,
	) {
		pageFinished = false
		finishedAt = 0L
		cleanProbes = 0
		sawChallenge = false
		turnstileClicks = 0
		CloudFlareLog.d("headless start: $url")
		scheduleCheck(view ?: lastView)
	}

	override fun onPageCommitVisible(
		view: WebView,
		url: String,
	) {
		checkResolved(view)
	}

	override fun onReceivedError(
		view: WebView?,
		request: WebResourceRequest?,
		error: WebResourceError?,
	) {
		if (request?.isForMainFrame != true) return
		// A load that was replaced or stopped reports as an unknown error, not a real failure
		if (error?.errorCode == WebViewClient.ERROR_UNKNOWN) return
		CloudFlareLog.w("headless load error ${error?.errorCode} ${error?.description} on ${request.url}")
		fail(view, IOException("Failed to load ${request.url}: ${error?.description}"))
	}

	/**
	 * A certificate the platform refuses otherwise leaves this client polling a blank document
	 * until the whole resolve times out. Follow the app-wide escape hatch, or fail loudly.
	 */
	override fun onReceivedSslError(
		view: WebView?,
		handler: SslErrorHandler?,
		error: SslError?,
	) {
		val url = view?.url ?: targetUrl
		CloudFlareLog.w("headless ssl error ${error?.primaryError} on $url (bypass=$sslBypassEnabled)")
		if (sslBypassEnabled) {
			runCatching { handler?.proceed() }
				.onFailure { it.printStackTraceDebug() }
			return
		}
		runCatching { handler?.cancel() }
		fail(view, IOException("Untrusted certificate on $url", null))
	}

	private fun fail(
		view: WebView?,
		error: Throwable,
	) {
		if (finished) return
		finished = true
		handler.removeCallbacksAndMessages(null)
		super.resumeContinuationWithException(view, error)
	}

	override fun resumeContinuation(view: WebView?) {
		if (finished) return
		finished = true
		handler.removeCallbacksAndMessages(null)
		CloudFlareLog.d("headless resolved: $targetUrl (clearance=${describeClearance()})")
		super.resumeContinuation(view)
	}

	private fun checkResolved(view: WebView?) {
		if (finished) return
		if (view != null) lastView = view
		if (!isContinuationActive()) {
			stop()
			return
		}
		if (clearanceChanged()) {
			resumeContinuation(view)
			return
		}
		val webView = view ?: lastView ?: return scheduleCheck(null)
		webView.evaluateJavascript(CHALLENGE_PROBE_SCRIPT) { result ->
			runCatching { handleProbe(webView, result) }
				.onFailure {
					it.printStackTraceDebug()
					scheduleCheck(webView)
				}
		}
	}

	private fun handleProbe(
		webView: WebView,
		result: String?,
	) {
		if (finished) return
		if (!isContinuationActive()) {
			stop()
			return
		}
		if (clearanceChanged()) {
			resumeContinuation(webView)
			return
		}
		val probe = parseChallengeProbe(result)
		if (probe.hasChallenge || probe.hasChlOpt || probe.hasChallengePlatform) {
			sawChallenge = true
		}
		if (probe.isPending) {
			cleanProbes = 0
		} else {
			cleanProbes++
		}
		val pageUrl = webView.url ?: targetUrl
		val state =
			ChallengeContext(
				probe = probe,
				clearanceChanged = false,
				hasClearance = CloudFlareHelper.getClearanceCookie(cookieJar, targetUrl) != null,
				onChallengePage = pageUrl.isChallengeUrl(),
				sameHost = isSameHost(pageUrl),
				pageFinished = pageFinished,
				cleanForMs = if (finishedAt > 0) SystemClock.elapsedRealtime() - finishedAt else 0L,
				cleanProbes = cleanProbes,
				sawChallenge = sawChallenge,
				clicksLeft = MAX_TURNSTILE_CLICKS - turnstileClicks,
			)
		val action = evaluateChallenge(state)
		CloudFlareLog.d("headless probe=$result action=$action url=$pageUrl clean=$cleanProbes")
		when (action) {
			ChallengeAction.PASS -> {
				resumeContinuation(webView)
			}

			ChallengeAction.CLICK -> {
				probe.turnstileCenter?.let { clickAt(webView, it) }
				turnstileClicks++
				scheduleCheck(webView)
			}

			ChallengeAction.WAIT -> {
				scheduleCheck(webView)
			}
		}
	}

	private fun scheduleCheck(view: WebView?) {
		if (finished || !isContinuationActive()) return
		handler.removeCallbacksAndMessages(null)
		handler.postDelayed({ checkResolved(view) }, POLL_INTERVAL)
	}

	private fun stop() {
		finished = true
		handler.removeCallbacksAndMessages(null)
	}

	private fun clearanceChanged(): Boolean {
		val clearance = CloudFlareHelper.getClearanceCookie(cookieJar, targetUrl)
		return clearance != null && clearance != oldClearance
	}

	private fun isSameHost(pageUrl: String): Boolean {
		val host = pageUrl.toHttpUrlOrNull()?.host?.removePrefix("www.") ?: return false
		return targetHost == null || host == targetHost
	}

	private fun clickAt(
		view: WebView,
		center: Pair<Int, Int>,
	) {
		val x = center.first.toFloat()
		val y = center.second.toFloat()
		val now = SystemClock.uptimeMillis()
		val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
		val up = MotionEvent.obtain(now, now + CLICK_HOLD, MotionEvent.ACTION_UP, x, y, 0)
		runCatching {
			view.dispatchTouchEvent(down)
			view.dispatchTouchEvent(up)
		}
		down.recycle()
		up.recycle()
	}

	private fun describeClearance(): String =
		CloudFlareHelper
			.getClearanceCookie(cookieJar, targetUrl)
			?.let { "ok(" + it.toString().take(8) + ")" }
			?: "none"

	private companion object {
		private const val POLL_INTERVAL = 400L
		private const val CLICK_HOLD = 60L
		private const val MAX_TURNSTILE_CLICKS = 3
	}
}
