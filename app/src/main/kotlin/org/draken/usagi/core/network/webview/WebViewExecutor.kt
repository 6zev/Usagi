package org.draken.usagi.core.network.webview

import android.content.Context
import android.content.res.Resources
import android.util.AndroidRuntimeException
import android.view.View
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.MainThread
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.draken.usagi.core.exceptions.CloudFlareException
import org.draken.usagi.core.network.cookies.MutableCookieJar
import org.draken.usagi.core.network.proxy.ProxyProvider
import org.draken.usagi.core.parser.MangaRepository
import org.draken.usagi.core.parser.external.ExtensionActivityTracker
import org.draken.usagi.core.prefs.AppSettings
import org.draken.usagi.core.util.ext.configureForParser
import org.draken.usagi.core.util.ext.printStackTraceDebug
import tsuki.model.MangaSource
import tsuki.util.runCatchingCancellable
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/** A document the challenge WebView fetched on behalf of the app's HTTP stack. */
data class WebViewResponse(
	val status: Int,
	val contentType: String?,
	val body: String,
)

@Singleton
class WebViewExecutor
	@Inject
	constructor(
		@ApplicationContext private val context: Context,
		private val proxyProvider: ProxyProvider,
		private val cookieJar: MutableCookieJar,
		private val settings: AppSettings,
		private val mangaRepositoryFactoryProvider: Provider<MangaRepository.Factory>,
	) {
		private var webViewCached: WeakReference<WebView>? = null

		/** Origin whose document the transport currently has loaded; reused to avoid a reload per call. */
		private var loadedOrigin: String? = null

		private val mutex = Mutex()
		private val challengeCoordinator = HostChallengeCoordinator()

		val defaultUserAgent: String? by lazy {
			try {
				WebSettings.getDefaultUserAgent(context)
			} catch (e: AndroidRuntimeException) {
				e.printStackTraceDebug()
				// Probably WebView is not available
				null
			}
		}

		suspend fun evaluateJs(
			baseUrl: String?,
			script: String,
		): String? =
			mutex.withLock {
				withContext(Dispatchers.Main.immediate) {
					val webView = obtainWebView()
					try {
						if (!baseUrl.isNullOrEmpty()) {
							suspendCoroutine { cont ->
								webView.webViewClient = ContinuationResumeWebViewClient(cont)
								webView.loadDataWithBaseURL(baseUrl, " ", "text/html", null, null)
							}
						}
						suspendCoroutine { cont ->
							webView.evaluateJavascript(script) { result ->
								cont.resume(result?.takeUnless { it == "null" })
							}
						}
					} finally {
						webView.reset()
					}
				}
			}

		/**
		 * Fetches a URL through the challenge WebView, on behalf of the app's HTTP stack.
		 *
		 * Cloudflare refuses a request that comes from a document which was never loaded over the
		 * network, so the WebView first loads the site's own origin (which also solves any challenge)
		 * and then performs the request from inside that real document. Plain GETs that the in-page
		 * fetch cannot satisfy are re-read through a navigation, which is always served.
		 */
		suspend fun fetchThroughWebView(
			url: String,
			method: String,
			requestHeaders: Map<String, String>,
			body: ByteArray?,
			timeout: Long,
		): WebViewResponse? =
			mutex.withLock {
				withContext(Dispatchers.Main.immediate) {
					val webView = obtainWebView()
					val origin = url.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}/" } ?: return@withContext null
					try {
						CloudFlareLog.d("webview fetch start: $method $url")
						if (loadedOrigin != origin) {
							if (!awaitPage(webView, origin, timeout)) {
								CloudFlareLog.w("origin did not load: $origin")
								return@withContext null
							}
							settleChallenge(webView, SETTLE_TIMEOUT_MS)
							loadedOrigin = origin
						}
						val inPage = runInPageFetch(webView, url, method, requestHeaders, body, timeout)
						val usable =
							inPage != null && inPage.status in 200..299 && !looksLikeChallenge(inPage.body)
						val fetched: WebViewResponse? =
							if (usable) {
								inPage
							} else {
								// The page the fetch came from was itself still on the challenge, so it answered
								// with the challenge page. A navigation is what Cloudflare solves: reload the
								// origin (that is where the clearance is earned) and ask again.
								CloudFlareLog.d("in-page fetch blocked for $url, reloading the origin first")
								loadedOrigin = null
								if (awaitPage(webView, origin, timeout)) {
									settleChallenge(webView, SETTLE_TIMEOUT_MS)
									loadedOrigin = origin
									val retried = runInPageFetch(webView, url, method, requestHeaders, body, timeout)
									if (retried != null && retried.status in 200..299 && !looksLikeChallenge(retried.body)) {
										retried
									} else {
										navigateOrSubmit(webView, url, method, body, timeout)
									}
								} else {
									navigateOrSubmit(webView, url, method, body, timeout)
								}
							}
						CloudFlareLog.d("webview fetch result: ${fetched?.status}/${fetched?.body?.length} for $url")
						fetched
					} catch (e: kotlinx.coroutines.CancellationException) {
						throw e
					} catch (e: Exception) {
						CloudFlareLog.w("webview fetch error: ${e.javaClass.simpleName}: ${e.message}")
						webView.reset()
						loadedOrigin = null
						null
					}
				}
			}

		/** Drops the page the transport keeps loaded, so the next fetch starts from a clean WebView. */
		suspend fun releaseTransportPage() {
			mutex.withLock {
				withContext(Dispatchers.Main.immediate) {
					loadedOrigin = null
					webViewCached?.get()?.reset()
				}
			}
		}

		private suspend fun awaitPage(
			webView: WebView,
			url: String,
			timeout: Long,
		): Boolean =
			withTimeoutOrNull(timeout) {
				suspendCoroutine<Unit> { cont ->
					var done = false
					webView.webViewClient =
						object : WebViewClient() {
							override fun onPageFinished(
								view: WebView,
								pageUrl: String,
							) {
								if (done) return
								done = true
								cont.resume(Unit)
							}
						}
					webView.loadUrl(url)
				}
			} != null

		private suspend fun evaluate(
			webView: WebView,
			script: String,
			timeout: Long,
		): String? =
			withTimeoutOrNull(timeout) {
				suspendCoroutine<String?> { cont ->
					webView.evaluateJavascript(script) { cont.resume(it) }
				}
			}

		/**
		 * Waits until the loaded document stops showing a challenge, tapping a Turnstile widget when it
		 * asks for a click. Cloudflare only clears the page once its own script has run, so a fetch
		 * issued the instant `onPageFinished` fires lands on the challenge page.
		 */
		private suspend fun settleChallenge(
			webView: WebView,
			timeout: Long,
		): Boolean {
			val deadline = android.os.SystemClock.elapsedRealtime() + timeout
			var clicks = 0
			while (android.os.SystemClock.elapsedRealtime() < deadline) {
				val probe = parseChallengeProbe(evaluate(webView, CHALLENGE_PROBE_SCRIPT, 2_000))
				CloudFlareLog.d(
					"settle probe clean=${probe.isClean} challenge=${probe.hasChallenge} " +
						"turnstile=${probe.hasTurnstile} token=${probe.hasToken} text=${probe.bodyTextLength}",
				)
				if (probe.isClean) return true
				if (probe.hasTurnstile && !probe.hasToken && clicks < MAX_TURNSTILE_CLICKS) {
					clicks++
					CloudFlareLog.d("settle tapping the turnstile widget ($clicks)")
					probe.turnstileCenter?.let { clickAt(webView, it) }
				}
				kotlinx.coroutines.delay(POLL_INTERVAL_MS)
			}
			return false
		}

		private fun clickAt(
			view: WebView,
			center: Pair<Int, Int>,
		) {
			val now = android.os.SystemClock.uptimeMillis()
			val down = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, center.first.toFloat(), center.second.toFloat(), 0)
			val up = android.view.MotionEvent.obtain(now, now + 60, android.view.MotionEvent.ACTION_UP, center.first.toFloat(), center.second.toFloat(), 0)
			runCatching {
				view.dispatchTouchEvent(down)
				view.dispatchTouchEvent(up)
			}
			down.recycle()
			up.recycle()
		}

		private suspend fun navigateOrSubmit(
			webView: WebView,
			url: String,
			method: String,
			body: ByteArray?,
			timeout: Long,
		): WebViewResponse? {
			CloudFlareLog.d("replaying $url as a navigation")
			return if (method.equals("GET", ignoreCase = true)) {
				loadDocument(webView, url, timeout)
			} else {
				submitForm(webView, url, body, timeout)
			}
		}

		private suspend fun loadDocument(
			webView: WebView,
			url: String,
			timeout: Long,
		): WebViewResponse? {
			// Reading the document after a timed-out load would return the page we were already on.
			if (!awaitPage(webView, url, timeout)) return null
			val body = unquoteJson(evaluate(webView, READ_DOCUMENT_SCRIPT, timeout))
			return body?.takeIf { it.isNotBlank() }?.let { WebViewResponse(200, null, it) }
		}

		/**
		 * POSTs cannot be replayed by a plain navigation, but a form submit *is* a navigation, and a
		 * navigation is what Cloudflare serves. Fields are posted from the already loaded page.
		 */
		private suspend fun submitForm(
			webView: WebView,
			url: String,
			body: ByteArray?,
			timeout: Long,
		): WebViewResponse? {
			val fields = parseFormBody(body)
			if (fields == null) {
				CloudFlareLog.d("cannot replay $url as a form: unsupported body")
				return null
			}
			CloudFlareLog.d("form replay for $url (${fields.size} field(s))")
			val raw =
				withTimeoutOrNull(timeout) {
					suspendCoroutine<String?> { cont ->
						var resumed = false
						webView.webViewClient =
							object : WebViewClient() {
								override fun onPageFinished(
									view: WebView,
									pageUrl: String,
								) {
									if (resumed) return
									resumed = true
									view.evaluateJavascript(READ_DOCUMENT_SCRIPT) { cont.resume(it) }
								}
							}
						webView.evaluateJavascript(formScript(url, fields), null)
					}
				}
			val text = unquoteJson(raw) ?: return null
			return text.takeIf { it.isNotBlank() }?.let { WebViewResponse(200, null, it) }
		}

		private fun parseFormBody(body: ByteArray?): List<Pair<String, String>>? {
			// An empty form still submits as a POST navigation, which is all some ajax endpoints need.
			if (body == null || body.isEmpty()) return emptyList()
			val text = String(body, Charsets.UTF_8)
			val pairs =
				text.split('&').mapNotNull { part ->
					val index = part.indexOf('=')
					if (index <= 0) return@mapNotNull null
					val name = java.net.URLDecoder.decode(part.substring(0, index), "UTF-8")
					val value = java.net.URLDecoder.decode(part.substring(index + 1), "UTF-8")
					name to value
				}
			return pairs.takeIf { it.isNotEmpty() && it.size == text.split('&').size }
		}

		private fun formScript(
			url: String,
			fields: List<Pair<String, String>>,
		): String {
			val data =
				fields.joinToString(",") {
					"['${escapeJs(it.first)}','${escapeJs(it.second)}']"
				}
			return """
				(function () {
					try {
						var form = document.createElement('form');
						form.method = 'POST';
						form.action = '${escapeJs(url)}';
						form.style.display = 'none';
						[$data].forEach(function (pair) {
							var input = document.createElement('input');
							input.type = 'hidden';
							input.name = pair[0];
							input.value = pair[1];
							form.appendChild(input);
						});
						document.body.appendChild(form);
						form.submit();
					} catch (e) { }
				})()
			"""
		}

		private suspend fun runInPageFetch(
			webView: WebView,
			url: String,
			method: String,
			requestHeaders: Map<String, String>,
			body: ByteArray?,
			timeout: Long,
		): WebViewResponse? {
			// A synchronous XHR is refused by current Chromium, so the fetch is started and its
			// result polled; `fetch` also carries the browser's own headers, which is what the site
			// checks before answering a JSON endpoint.
			// The script returns a boolean, which `evaluate` cannot hand back as a string, so the
			// kick-off result says nothing: start it and read what it stores.
			evaluate(webView, fetchScript(url, method, requestHeaders, body), timeout)
			val deadline = android.os.SystemClock.elapsedRealtime() + timeout
			while (android.os.SystemClock.elapsedRealtime() < deadline) {
				val value = unquoteJson(evaluate(webView, FETCH_RESULT_SCRIPT, 2_000))
				if (value != null) {
					val parsed = parseAsyncPayload(value)
					CloudFlareLog.d("in-page fetch for $url -> ${parsed?.status ?: "error"} (${parsed?.body?.length ?: 0} chars)")
					return parsed
				}
				kotlinx.coroutines.delay(120)
			}
			CloudFlareLog.d("in-page fetch timed out for $url")
			return null
		}

		suspend fun tryResolveCaptcha(
			exception: CloudFlareException,
			timeout: Long,
		): Boolean {
			val host = exception.url.toHttpUrlOrNull()?.host ?: return false
			return challengeCoordinator.resolve(host) {
				resolveCaptcha(exception, timeout)
			}
		}

		private suspend fun resolveCaptcha(
			exception: CloudFlareException,
			timeout: Long,
		): Boolean =
			mutex.withLock {
				CloudFlareLog.d("headless challenge for ${exception.url} (timeout=${timeout}ms, ua=${exception.requestHeaders["User-Agent"]?.take(24)})")
				runCatchingCancellable {
					withContext(Dispatchers.Main.immediate) {
						val webView = obtainWebView()
						try {
							val solved =
								withTimeoutOrNull(timeout) {
									suspendCancellableCoroutine<Unit> { cont ->
										webView.webViewClient =
											CaptchaContinuationClient(
												cookieJar = cookieJar,
												targetUrl = exception.url,
												continuation = cont,
												sslBypassEnabled = settings.isSSLBypassEnabled,
											)
										webView.loadUrl(exception.url, exception.requestHeaders.toMap())
									}
								} != null
							CloudFlareLog.d("headless challenge result=$solved for ${exception.url}")
							solved
						} finally {
							webView.reset()
						}
					}
				}.onFailure { e ->
					exception.addSuppressed(e)
					e.printStackTraceDebug()
				}.getOrDefault(false)
			}

		private suspend fun obtainWebView(): WebView {
			webViewCached?.get()?.let {
				return it
			}
			return withContext(Dispatchers.Main.immediate) {
				webViewCached?.get()?.let {
					return@withContext it
				}
				WebView(context).also {
					it.configureForParser(null)
					it.settings.useWideViewPort = false
					it.settings.loadWithOverviewMode = false
					it.layoutOffscreen()
					it.attachForRendering()
					webViewCached = WeakReference(it)
					proxyProvider.applyWebViewConfig()
					it.onResume()
					it.resumeTimers()
				}
			}
		}

		@MainThread
		private fun WebView.reset() {
			loadedOrigin = null
			stopLoading()
			webViewClient = WebViewClient()
			settings.userAgentString = defaultUserAgent
			loadDataWithBaseURL(null, " ", "text/html", null, null)
			clearHistory()
			detachFromRendering()
		}

		/**
		 * Chromium only produces frames for a WebView that is part of a window, and `requestAnimationFrame`
		 * never fires without frames. Cloudflare's managed challenge batches its whole fingerprint through
		 * rAF, so a detached view stalls on the spinner until the resolve times out.
		 *
		 * The view is inserted as the *first* child of the Activity content, so the real UI is drawn on
		 * top of it and keeps receiving every touch; it is transparent enough to be invisible and is
		 * detached again as soon as the challenge is over.
		 */
		@MainThread
		private fun WebView.attachForRendering() {
			if (parent != null) return
			val activity =
				ExtensionActivityTracker.current() ?: run {
					CloudFlareLog.d("no resumed activity, challenge WebView stays detached (rAF disabled)")
					return
				}
			val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
			runCatching {
				alpha = RENDER_ALPHA
				isFocusable = false
				isFocusableInTouchMode = false
				root.addView(
					this,
					0,
					ViewGroup.LayoutParams(
						ViewGroup.LayoutParams.MATCH_PARENT,
						ViewGroup.LayoutParams.MATCH_PARENT,
					),
				)
				CloudFlareLog.d("challenge WebView attached to ${activity.javaClass.simpleName}")
			}.onFailure {
				it.printStackTraceDebug()
				detachFromRendering()
			}
		}

		@MainThread
		private fun WebView.detachFromRendering() {
			val host = parent as? ViewGroup
			runCatching { host?.removeView(this) }
				.onFailure { it.printStackTraceDebug() }
			if (host != null) CloudFlareLog.d("challenge WebView detached")
			alpha = 1f
			isFocusable = true
			isFocusableInTouchMode = true
		}

		private fun escapeJs(value: String): String =
			value
				.replace("\\", "\\\\")
				.replace("'", "\\'")
				.replace("\n", "\\n")
				.replace("\r", "\\r")

		private fun fetchScript(
			url: String,
			method: String,
			requestHeaders: Map<String, String>,
			body: ByteArray?,
		): String {
			// Headers a page is not allowed to set are dropped instead of throwing inside the script.
			val forbidden = setOf("cookie", "host", "content-length", "connection", "accept-encoding", "referer", "origin", "user-agent")
			val headerObject =
				requestHeaders.entries
					.filterNot { forbidden.contains(it.key.lowercase()) }
					.joinToString(",", "{", "}") { "'${escapeJs(it.key)}':'${escapeJs(it.value)}'" }
			val bodyLiteral =
				body
					?.takeIf { it.isNotEmpty() }
					?.let { "atob('" + android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) + "')" }
					?: "null"
			return """
				(function () {
					try {
						window.__usagiFetch = null;
						var init = {
							method: '${escapeJs(method)}',
							credentials: 'include',
							headers: $headerObject
						};
						var payload = $bodyLiteral;
						if (payload !== null) { init.body = payload; }
						fetch('${escapeJs(url)}', init)
							.then(function (r) {
								return r.text().then(function (t) {
									window.__usagiFetch = JSON.stringify({
										s: r.status,
										ct: r.headers.get('content-type') || '',
										b: t
									});
								});
							})
							.catch(function (e) {
								window.__usagiFetch = JSON.stringify({s: 0, ct: '', b: 'ERR:' + e});
							});
						return true;
					} catch (e) {
						return false;
					}
				})()
			"""
		}

		private fun parseAsyncPayload(value: String): WebViewResponse? {
			val json = runCatching { org.json.JSONObject(value) }.getOrNull() ?: return null
			val status = json.optInt("s", 0)
			if (status <= 0) return null
			return WebViewResponse(
				status = status,
				contentType = json.optString("ct").takeUnless { it.isEmpty() },
				body = json.optString("b"),
			)
		}

		private fun looksLikeChallenge(body: String): Boolean = body.contains("__cf_chl_opt") || body.contains("Just a moment", ignoreCase = true)

		/** `evaluateJavascript` hands back a JSON string; this undoes the escaping. */
		private fun unquoteJson(raw: String?): String? {
			if (raw == null || raw == "null") return null
			return runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull()
		}

		private companion object {
			/** Low enough to be invisible, non-zero because a fully transparent view is never drawn. */
			private const val RENDER_ALPHA = 0.02f

			/** How long a page may take to clear its own challenge before the fetch is attempted. */
			private const val SETTLE_TIMEOUT_MS = 12_000L
			private const val POLL_INTERVAL_MS = 350L
			private const val MAX_TURNSTILE_CLICKS = 3

			/** Reads what the asynchronous fetch stored, or null while it is still running. */
			private const val FETCH_RESULT_SCRIPT = "window.__usagiFetch ? window.__usagiFetch : null"

			/** Html for real pages, plain text for API endpoints, otherwise the JSON comes back wrapped. */
			private const val READ_DOCUMENT_SCRIPT = """
				(function () {
					try {
						var type = (document.contentType || '').toLowerCase();
						var body = document.body;
						if (type.indexOf('json') >= 0 || type.indexOf('text/plain') >= 0) {
							return body ? (body.innerText || '') : '';
						}
						var root = document.documentElement;
						return root ? (root.outerHTML || '') : '';
					} catch (e) {
						return '';
					}
				})()
			"""
		}
	}

/**
 * An unattached WebView has no window, so it has no size and the page never lays out. Cloudflare
 * and Turnstile need a real viewport (and the widget needs real coordinates) to pass.
 */
private fun WebView.layoutOffscreen() {
	runCatching {
		val metrics = Resources.getSystem().displayMetrics
		val width = metrics.widthPixels
		val height = metrics.heightPixels
		if (width <= 0 || height <= 0) return
		layoutParams = ViewGroup.LayoutParams(width, height)
		measure(
			View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
			View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
		)
		layout(0, 0, width, height)
	}
}
