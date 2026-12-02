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
import org.draken.usagi.core.network.CommonHeaders
import org.draken.usagi.core.network.cookies.MutableCookieJar
import org.draken.usagi.core.network.proxy.ProxyProvider
import org.draken.usagi.core.parser.MangaParserRepository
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

		/** Origins where an in-page fetch is refused, so later GETs skip straight to a navigation. */
		private val navigationOnlyOrigins = mutableSetOf<String>()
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
			userAgent: String?,
			timeout: Long,
			/** Reading the URL by navigation only makes sense for pages: an API path would come back as HTML. */
			allowNavigation: Boolean,
		): WebViewResponse? =
			mutex.withLock {
				withContext(Dispatchers.Main.immediate) {
					val webView = obtainWebView()
					val origin = url.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}/" } ?: return@withContext null
					try {
						userAgent?.takeIf { it.isNotBlank() }?.let { webView.settings.userAgentString = it }
						CloudFlareLog.d("webview fetch start: $method $url")
						if (loadedOrigin != origin) {
							awaitPage(webView, origin, timeout)
							loadedOrigin = origin
						}
						val isGet = method.equals("GET", ignoreCase = true)
						val fetched =
							if (navigationOnlyOrigins.contains(origin)) {
								if (isGet && allowNavigation) loadDocument(webView, url, timeout) else null
							} else {
								val inPage = runInPageFetch(webView, url, method, requestHeaders, body, timeout)
								if (inPage != null && inPage.status in 200..299 && !looksLikeChallenge(inPage.body)) {
									inPage
								} else if (isGet && allowNavigation) {
									CloudFlareLog.d("in-page fetch refused for $url, reading it by navigation")
									navigationOnlyOrigins.add(origin)
									loadDocument(webView, url, timeout)
								} else {
									null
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
		) {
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
			}
		}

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

		private suspend fun loadDocument(
			webView: WebView,
			url: String,
			timeout: Long,
		): WebViewResponse? {
			awaitPage(webView, url, timeout)
			val body = unquoteJson(evaluate(webView, READ_DOCUMENT_SCRIPT, timeout))
			return body?.takeIf { it.isNotBlank() }?.let { WebViewResponse(200, null, it) }
		}

		private suspend fun runInPageFetch(
			webView: WebView,
			url: String,
			method: String,
			requestHeaders: Map<String, String>,
			body: ByteArray?,
			timeout: Long,
		): WebViewResponse? {
			val script = fetchScript(url, method, requestHeaders, body)
			return parseFetchPayload(evaluate(webView, script, timeout))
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
							val userAgent = exception.requestHeaders["User-Agent"] ?: exception.source.getUserAgent()
							userAgent?.let {
								webView.settings.userAgentString = it
							}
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

		private fun MangaSource.getUserAgent(): String? {
			val repository = mangaRepositoryFactoryProvider.get().create(this) as? MangaParserRepository
			return repository?.getRequestHeaders()?.get(CommonHeaders.USER_AGENT)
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
			val headerPairs =
				requestHeaders.entries.joinToString(",") {
					"['${escapeJs(it.key)}','${escapeJs(it.value)}']"
				}
			val bodyLiteral =
				body
					?.takeIf { it.isNotEmpty() }
					?.let { "'" + android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) + "'" }
					?.let { "atob($it)" }
					?: "null"
			return """
				(function () {
					try {
						var x = new XMLHttpRequest();
						x.open('${escapeJs(method)}', '${escapeJs(url)}', false);
						x.withCredentials = true;
						[$headerPairs].forEach(function (h) {
							try { x.setRequestHeader(h[0], h[1]); } catch (e) { }
						});
						x.send($bodyLiteral);
						var text = x.responseText || '';
						var encoded = btoa(unescape(encodeURIComponent(text)));
						return x.status + '|' + (x.getResponseHeader('Content-Type') || '') + '|' + encoded;
					} catch (e) {
						return '0||';
					}
				})()
			"""
		}

		private fun parseFetchPayload(raw: String?): WebViewResponse? {
			val value = unquoteJson(raw) ?: return null
			val parts = value.split('|', limit = 3)
			if (parts.size < 3) return null
			val status = parts[0].trim().toIntOrNull() ?: return null
			if (status <= 0) return null
			val bytes =
				runCatching { android.util.Base64.decode(parts[2], android.util.Base64.DEFAULT) }
					.getOrNull() ?: return null
			return WebViewResponse(
				status = status,
				contentType = parts[1].trim().takeUnless { it.isEmpty() },
				body = String(bytes, Charsets.UTF_8),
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
