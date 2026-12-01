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
import org.draken.usagi.core.parser.external.ExtensionActivityTracker
import org.draken.usagi.core.prefs.AppSettings
import org.draken.usagi.core.parser.MangaRepository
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
		 * Loads a page in the challenge WebView and returns the document it rendered.
		 *
		 * Cloudflare challenges a fetch/XHR from a document that was not itself loaded over the
		 * network, but it happily serves a **navigation** that carries the solved session. A device log
		 * confirmed exactly that: the same URL answered 403 to an in-page XHR and 200 to a normal load.
		 * So the replay is a real navigation, and the rendered document is handed back as the body.
		 */
		suspend fun fetchThroughWebView(
			url: String,
			userAgent: String?,
			timeout: Long,
		): WebViewResponse? =
			mutex.withLock {
				withContext(Dispatchers.Main.immediate) {
					val webView = obtainWebView()
					try {
						userAgent?.takeIf { it.isNotBlank() }?.let { webView.settings.userAgentString = it }
						CloudFlareLog.d("webview fetch start: $url")
						val raw =
							try {
								withTimeoutOrNull(timeout) {
									suspendCoroutine<String?> { cont ->
										webView.webViewClient =
											object : WebViewClient() {
												private var resumed = false

												override fun onPageFinished(
													view: WebView,
													pageUrl: String,
												) {
													if (resumed) return
													resumed = true
													view.evaluateJavascript(READ_DOCUMENT_SCRIPT) { result ->
														cont.resume(result)
													}
												}
											}
										webView.loadUrl(url)
									}
								}
							} catch (e: kotlinx.coroutines.CancellationException) {
								throw e
							} catch (e: Exception) {
								CloudFlareLog.w("webview fetch error: ${e.javaClass.simpleName}: ${e.message}")
								null
							}
						val body = unquoteJson(raw)
						CloudFlareLog.d("webview fetch result: ${body?.length} chars for $url")
						body?.takeIf { it.isNotBlank() }?.let { WebViewResponse(status = 200, contentType = null, body = it) }
					} finally {
						webView.reset()
					}
				}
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
							val solved = withTimeoutOrNull(timeout) {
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
			val activity = ExtensionActivityTracker.current() ?: run {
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
