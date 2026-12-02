package org.draken.usagi.browser.cloudflare

import android.graphics.Bitmap
import android.net.http.SslError
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.draken.usagi.browser.BrowserClient
import org.draken.usagi.core.network.cookies.MutableCookieJar
import org.draken.usagi.core.network.webview.CHALLENGE_PROBE_SCRIPT
import org.draken.usagi.core.network.webview.ChallengeAction
import org.draken.usagi.core.network.webview.ChallengeContext
import org.draken.usagi.core.network.webview.CloudFlareLog
import org.draken.usagi.core.network.webview.adblock.AdBlock
import org.draken.usagi.core.network.webview.evaluateChallenge
import org.draken.usagi.core.network.webview.isChallengeUrl
import org.draken.usagi.core.network.webview.parseChallengeProbe
import org.draken.usagi.core.util.ext.printStackTraceDebug
import tsuki.network.CloudFlareHelper

private const val LOOP_COUNTER = 5
private const val RECHECK_INTERVAL = 800L
private const val CLICK_HOLD = 60L
private const val MAX_TURNSTILE_CLICKS = 6

class CloudFlareClient(
	private val cookieJar: MutableCookieJar,
	private val callback: CloudFlareCallback,
	adBlock: AdBlock,
	private val targetUrl: String,
	private val sslBypassEnabled: Boolean,
) : BrowserClient(callback, adBlock) {
	private var oldClearance = getClearance()
	private val targetHost = targetUrl.toHttpUrlOrNull()?.host?.removePrefix("www.")
	private var counter = 0
	private var passed = false
	private var turnstileClicks = 0
	private var pageFinished = false
	private var finishedAt = 0L
	private var sawChallenge = false
	private var cleanProbes = 0
	private var lastWebView: WebView? = null
	private val recheck =
		Runnable {
			val view = lastWebView ?: return@Runnable
			if (passed || !view.isAttachedToWindow) return@Runnable
			checkResolved(view)
		}

	override fun onPageStarted(
		view: WebView?,
		url: String?,
		favicon: Bitmap?,
	) {
		super.onPageStarted(view, url, favicon)
		pageFinished = false
		finishedAt = 0L
		sawChallenge = false
		cleanProbes = 0
		turnstileClicks = 0
		CloudFlareLog.d("page started: $url (challenge=${url?.isChallengeUrl() == true})")
		checkClearance(url)
	}

	override fun onPageCommitVisible(
		view: WebView,
		url: String,
	) {
		super.onPageCommitVisible(view, url)
		callback.onPageLoaded()
	}

	override fun onPageFinished(
		webView: WebView,
		url: String,
	) {
		super.onPageFinished(webView, url)
		pageFinished = true
		finishedAt = SystemClock.elapsedRealtime()
		callback.onPageLoaded()
		CloudFlareLog.d("page finished: $url (clearance=${describeClearance()})")
		checkResolved(webView)
	}

	override fun onReceivedHttpError(
		view: WebView?,
		request: WebResourceRequest?,
		errorResponse: WebResourceResponse?,
	) {
		super.onReceivedHttpError(view, request, errorResponse)
		if (request?.isForMainFrame != true) return
		CloudFlareLog.w("http ${errorResponse?.statusCode} on ${request.url} (mitigated=${errorResponse?.responseHeaders?.get("cf-mitigated")})")
	}

	/**
	 * The challenge screen is only used to obtain a clearance cookie, so a certificate the platform
	 * refuses (an intercepting proxy, a blocklisted intermediate) must not silently kill the flow:
	 * OkHttp already trusts everything when the user enabled the global TLS escape hatch, and the
	 * WebView has to match it, otherwise the page can never load and the challenge can never pass.
	 */
	override fun onReceivedSslError(
		view: WebView?,
		handler: SslErrorHandler?,
		error: SslError?,
	) {
		val url = view?.url ?: targetUrl
		CloudFlareLog.w("ssl error ${error?.primaryError} on $url (bypass=$sslBypassEnabled)")
		if (sslBypassEnabled) {
			runCatching { handler?.proceed() }
				.onFailure { it.printStackTraceDebug() }
			return
		}
		runCatching { handler?.cancel() }
		callback.onSslError(url, error?.primaryError ?: -1)
	}

	override fun onReceivedError(
		view: WebView?,
		request: WebResourceRequest?,
		error: WebResourceError?,
	) {
		super.onReceivedError(view, request, error)
		if (request?.isForMainFrame != true) return
		CloudFlareLog.w("load error ${error?.errorCode} ${error?.description} on ${request.url}")
	}

	fun reset() {
		counter = 0
		turnstileClicks = 0
		cleanProbes = 0
		sawChallenge = false
	}

	/** Clearing the Cloudflare cookies moves the baseline, otherwise a reissued clearance is invisible. */
	fun resetClearanceBaseline() {
		oldClearance = getClearance()
	}

	fun hasClearance(): Boolean = getClearance() != null

	fun isPassed(): Boolean = passed

	/**
	 * The page looked solved but the site still refuses the app's own requests. Drop the verdict and
	 * keep watching instead of closing the screen on a pass that changes nothing.
	 */
	fun rejectPass() {
		passed = false
		lastWebView?.let { scheduleRecheck(it) }
	}

	private fun checkClearance(url: String?) {
		if (clearanceChanged()) {
			CloudFlareLog.d("clearance appeared on page start, passing")
			pass()
			return
		}
		if (url?.isChallengeUrl() == true) {
			counter++
			if (counter >= LOOP_COUNTER) {
				CloudFlareLog.w("challenge loop detected after $counter loads")
				reset()
				callback.onLoopDetected()
			}
		} else {
			counter = 0
		}
	}

	private fun checkResolved(webView: WebView) {
		if (passed) return
		if (clearanceChanged()) {
			pass()
			return
		}
		val pageUrl = webView.url ?: return scheduleRecheck(webView)
		webView.evaluateJavascript(CHALLENGE_PROBE_SCRIPT) { result ->
			runCatching {
				if (passed) return@evaluateJavascript
				handleProbe(webView, pageUrl, result)
			}.onFailure {
				it.printStackTraceDebug()
				scheduleRecheck(webView)
			}
		}
	}

	private fun handleProbe(
		webView: WebView,
		pageUrl: String,
		result: String?,
	) {
		if (clearanceChanged()) {
			pass()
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
		val state =
			ChallengeContext(
				probe = probe,
				clearanceChanged = false,
				hasClearance = hasClearance(),
				onChallengePage = pageUrl.isChallengeUrl(),
				sameHost = isSameHost(pageUrl),
				pageFinished = pageFinished,
				cleanForMs = if (finishedAt > 0) SystemClock.elapsedRealtime() - finishedAt else 0L,
				cleanProbes = cleanProbes,
				sawChallenge = sawChallenge,
				clicksLeft = MAX_TURNSTILE_CLICKS - turnstileClicks,
			)
		val action = evaluateChallenge(state)
		CloudFlareLog.d(
			"probe=$result action=$action url=$pageUrl clean=$cleanProbes " +
				"finished=$pageFinished clearance=${describeClearance()}",
		)
		when (action) {
			ChallengeAction.PASS -> {
				pass()
			}

			ChallengeAction.CLICK -> {
				probe.turnstileCenter?.let { clickAt(webView, it) }
				turnstileClicks++
				scheduleRecheck(webView, RECHECK_INTERVAL)
			}

			ChallengeAction.WAIT -> {
				scheduleRecheck(webView)
			}
		}
	}

	/** Taps the Turnstile checkbox for the user; the WebView is on screen here, so a real tap works. */
	private fun clickAt(
		webView: WebView,
		center: Pair<Int, Int>,
	): Boolean {
		val x = center.first.toFloat()
		val y = center.second.toFloat()
		val now = SystemClock.uptimeMillis()
		val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
		val up = MotionEvent.obtain(now, now + CLICK_HOLD, MotionEvent.ACTION_UP, x, y, 0)
		return try {
			webView.dispatchTouchEvent(down)
			webView.dispatchTouchEvent(up)
			true
		} catch (e: Exception) {
			e.printStackTraceDebug()
			false
		} finally {
			down.recycle()
			up.recycle()
		}
	}

	private fun scheduleRecheck(
		webView: WebView,
		delay: Long = RECHECK_INTERVAL,
	) {
		if (passed) return
		lastWebView = webView
		webView.removeCallbacks(recheck)
		webView.postDelayed(recheck, delay)
	}

	private fun pass() {
		if (passed) return
		passed = true
		lastWebView?.removeCallbacks(recheck)
		runCatching { CookieManager.getInstance().flush() }
			.onFailure { it.printStackTraceDebug() }
		CloudFlareLog.d("check passed: url=$targetUrl clearance=${describeClearance()}")
		callback.onCheckPassed()
	}

	private fun isSameHost(pageUrl: String): Boolean {
		val host = pageUrl.toHttpUrlOrNull()?.host?.removePrefix("www.") ?: return false
		return targetHost == null || host == targetHost
	}

	private fun clearanceChanged(): Boolean {
		val clearance = getClearance()
		return clearance != null && clearance != oldClearance
	}

	private fun getClearance() = CloudFlareHelper.getClearanceCookie(cookieJar, targetUrl)

	private fun describeClearance(): String =
		getClearance()
			?.let { "ok(" + it.toString().take(8) + ")" }
			?: "none"
}
