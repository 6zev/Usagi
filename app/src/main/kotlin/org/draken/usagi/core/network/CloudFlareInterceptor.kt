package org.draken.usagi.core.network

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.IOException
import org.draken.usagi.core.exceptions.CloudFlareBlockedException
import org.draken.usagi.core.exceptions.CloudFlareProtectedException
import org.draken.usagi.core.network.cookies.MutableCookieJar
import org.draken.usagi.core.network.webview.CloudFlareLog
import org.draken.usagi.core.network.webview.WebViewExecutor
import tsuki.model.MangaSource
import tsuki.network.CloudFlareHelper
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

private const val CF_MITIGATED = "cf-mitigated"
private const val FALLBACK_TIMEOUT_MS = 15_000L
private const val SOLVE_TIMEOUT_MS = 20_000L
private const val MAX_FALLBACK_FAILURES = 3
private const val MAX_FALLBACK_BODY = 4_000_000
/**
 * Hosts that answered a challenge even though the request was indistinguishable from a browser one.
 * The remaining difference is the TLS fingerprint, which cannot be faked from OkHttp, so those hosts
 * are served by the WebView from then on.
 */
internal object ChallengedHosts {
	private val hosts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

	fun add(host: String) {
		if (hosts.add(host)) CloudFlareLog.w("routing $host through the WebView from now on")
	}

	fun contains(host: String): Boolean = hosts.contains(host)
}

private val IMAGE_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".avif", ".bmp", ".ico", ".svg")

@Singleton
class CloudFlareInterceptor
	@Inject
	constructor(
		private val webViewExecutorProvider: Provider<WebViewExecutor>,
		private val cookieJar: MutableCookieJar,
	) : Interceptor {
		private val fallbackFailures = ConcurrentHashMap<String, Int>()

		override fun intercept(chain: Interceptor.Chain): Response {
			val request = alignUserAgent(chain.request())
			// Once a host is known to refuse this client no matter what (cookie, user agent and
			// client hints all present and still challenged), asking OkHttp again only produces a
			// wall. Hand every such request to the WebView, which is the client the site accepts.
			if (ChallengedHosts.contains(request.url.host) && !isBinaryRequest(request)) {
				tryWebViewFallback(request)?.let { return it }
			}
			val response = chain.proceed(request)
			val protection = CloudFlareHelper.checkResponseForProtection(response)
			val mitigated = response.header(CF_MITIGATED)
			if (protection != CloudFlareHelper.PROTECTION_NOT_DETECTED || response.code >= 400 || mitigated != null) {
				CloudFlareLog.d(
					"${request.method} ${request.url} -> ${response.code} " +
						"mitigated=$mitigated protection=$protection clearance=${hasClearance(request)}",
				)
			}
			if (protection == CloudFlareHelper.PROTECTION_BLOCKED) {
				response.closeThrowing(
					CloudFlareBlockedException(
						url = request.url.toString(),
						source = request.tag(MangaSource::class.java),
					),
				)
			}
			// Cloudflare answers with 200/403/503 and marks the body with `cf-mitigated`; the helper
			// alone misses the 403 case, which used to reach the parser as content.
			val challenged =
				protection == CloudFlareHelper.PROTECTION_CAPTCHA ||
					mitigated.equals("challenge", ignoreCase = true) ||
					mitigated.equals("managed", ignoreCase = true)
			if (!challenged) {
				return response
			}
			ChallengedHosts.add(request.url.host)
			response.closeQuietly()
			// A clearance earned by the WebView is bound to that client, so OkHttp can still be refused
			// while the same URL loads fine in the page. Replay it there before giving up.
			tryWebViewFallback(request)?.let { return it }
			// Nothing could be replayed: solve the challenge for this host in the WebView (which taps
			// the Turnstile widget when it asks for a click) and give the original request one retry.
			if (solveForHost(request)) {
				val retried = chain.proceed(request)
				if (!isChallenged(retried)) {
					return retried
				}
				retried.closeQuietly()
			}
			throw CloudFlareProtectedException(
				url = request.url.toString(),
				source = request.tag(MangaSource::class.java),
				headers = request.headers,
			)
		}

		/**
		 * A clearance is bound to the user agent that earned it, and the WebView solves with its own
		 * default one. Requests to a host that already holds a clearance are therefore sent with that
		 * same string, whatever the extension declared.
		 */
		private fun alignUserAgent(request: Request): Request {
			val cleared =
				runCatching {
					CloudFlareHelper.getClearanceCookie(cookieJar, request.url.toString()) != null
				}.getOrDefault(false)
			if (!cleared) return request
			val webViewAgent =
				runCatching { webViewExecutorProvider.get().defaultUserAgent }.getOrNull()
					?: return request
			if (request.header(CommonHeaders.USER_AGENT) == webViewAgent) return request
			CloudFlareLog.d("aligning user agent for ${request.url.host}")
			return request
				.newBuilder()
				.header(CommonHeaders.USER_AGENT, webViewAgent)
				.build()
		}

		private fun isChallenged(response: Response): Boolean {
			val mitigated = response.header(CF_MITIGATED)
			return response.code == 403 ||
				mitigated.equals("challenge", ignoreCase = true) ||
				mitigated.equals("managed", ignoreCase = true)
		}

		/** Runs the challenge solver for the request's host; the solver clicks a Turnstile when needed. */
		private fun solveForHost(request: Request): Boolean =
			runCatching {
				val source = request.tag(MangaSource::class.java) ?: return false
				val exception =
					CloudFlareProtectedException(
						url = request.url.toString(),
						source = source,
						headers = request.headers,
					)
				runBlocking {
					// A clearance that the site already refused stays refused; drop it so the solver
					// earns a fresh one for the user agent both sides now agree on.
					runCatching {
						cookieJar.removeCookies(request.url) { cookie ->
							CloudFlareHelper.isCloudFlareCookie(cookie.name)
						}
					}.onFailure { CloudFlareLog.w("cookie cleanup failed: ${it.javaClass.simpleName}") }
					webViewExecutorProvider.get().tryResolveCaptcha(exception, SOLVE_TIMEOUT_MS)
				}
			}.onFailure {
				CloudFlareLog.w("solve failed: ${it.javaClass.simpleName}: ${it.message}")
			}.getOrDefault(false)

		private fun hasClearance(request: Request): Boolean =
			runCatching {
				CloudFlareHelper.getClearanceCookie(cookieJar, request.url.toString()) != null
			}.getOrDefault(false)

		private fun tryWebViewFallback(request: Request): Response? {
			if (!request.method.equals("GET", ignoreCase = true) &&
				!request.method.equals("POST", ignoreCase = true)
			) {
				return null
			}
			// The replay decodes the body as text, so binary fetches must keep using OkHttp.
			if (isBinaryRequest(request)) return null
			val host = request.url.host
			if ((fallbackFailures[host] ?: 0) >= MAX_FALLBACK_FAILURES) return null
			// No clearance required: the transport's first navigation is what earns it, and a host
			// without one can never be served by OkHttp alone.
			CloudFlareLog.d("fallback engaged for $host (clearance=${hasClearance(request)})")
			val fetched =
				runCatching {
					runBlocking {
						withTimeoutOrNull(FALLBACK_TIMEOUT_MS + 5_000L) {
							webViewExecutorProvider
								.get()
								.fetchThroughWebView(
									url = request.url.toString(),
									method = request.method,
									requestHeaders = request.headers.toMap(),
									body = request.bodyBytes(),
									timeout = FALLBACK_TIMEOUT_MS,
								)
						}
					}
				}.onFailure {
					CloudFlareLog.w("webview fallback error: ${it.javaClass.simpleName}: ${it.message}")
				}.getOrNull()
			if (fetched == null || fetched.status !in 200..299 ||
				fetched.body.length > MAX_FALLBACK_BODY || looksLikeChallenge(fetched.body)
			) {
				fallbackFailures[host] = (fallbackFailures[host] ?: 0) + 1
				CloudFlareLog.w("webview fallback failed for ${request.url} (status=${fetched?.status})")
				return null
			}
			fallbackFailures.remove(host)
			CloudFlareLog.w(
				"webview fallback served ${request.url} (${fetched.status}, ${fetched.body.length} chars)",
			)
			val mediaType = fetched.contentType?.toMediaTypeOrNull() ?: "text/html".toMediaTypeOrNull()
			return Response
				.Builder()
				.request(request)
				.protocol(Protocol.HTTP_1_1)
				.code(fetched.status)
				.message("OK")
				.body(fetched.body.toResponseBody(mediaType))
				.build()
		}

		private fun Request.bodyBytes(): ByteArray? =
			runCatching {
				body?.let { body ->
					okio.Buffer().use { buffer ->
						body.writeTo(buffer)
						buffer.readByteArray()
					}
				}
			}.getOrNull()

		private fun isBinaryRequest(request: Request): Boolean {
			val accept = request.header("Accept").orEmpty().lowercase()
			if (accept.contains("image/")) return true
			val path = request.url.encodedPath.lowercase()
			return IMAGE_EXTENSIONS.any { path.endsWith(it) }
		}

		private fun looksLikeChallenge(body: String): Boolean = body.contains("__cf_chl_opt") || body.contains("Just a moment", ignoreCase = true)

		private fun Response.closeQuietly() {
			try {
				close()
			} catch (e: Exception) {
				CloudFlareLog.w("closing the challenged response failed: ${e.javaClass.simpleName}")
			}
		}

		private fun Response.closeThrowing(error: IOException): Nothing {
			try {
				close()
			} catch (e: Exception) {
				error.addSuppressed(e)
			}
			throw error
		}
	}
