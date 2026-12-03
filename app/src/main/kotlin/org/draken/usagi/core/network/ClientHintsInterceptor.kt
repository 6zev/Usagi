package org.draken.usagi.core.network

import okhttp3.Interceptor
import okhttp3.Response
import org.draken.usagi.core.network.webview.CloudFlareLog
import java.util.Locale

/**
 * Sends the headers a Chromium browser sends and OkHttp does not.
 *
 * Cloudflare zones that publish `critical-ch: Sec-CH-UA-*` treat a client without client hints as
 * not-a-browser and keep answering the challenge. A network capture of the real browser on this
 * site shows the full set:
 *
 *   sec-ch-ua, sec-ch-ua-full-version-list, sec-ch-ua-arch, sec-ch-ua-bitness, sec-ch-ua-mobile,
 *   sec-ch-ua-model, sec-ch-ua-platform, sec-ch-ua-platform-version,
 *   sec-fetch-dest / mode / site / user, upgrade-insecure-requests, sec-gpc, dnt
 *
 * Everything is derived from the user agent actually being sent, so the hints can never contradict
 * the UA (which is what makes Cloudflare reject a request).
 */
class ClientHintsInterceptor : Interceptor {
	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val userAgent = request.header(CommonHeaders.USER_AGENT)
		val accept = request.header("Accept").orEmpty().lowercase()
		val documentLike = request.method == "GET" && (accept.isEmpty() || accept.contains("text/html"))
		val builder = request.newBuilder()
		var added = 0
		ClientHints.forUserAgent(userAgent, documentLike).forEach { (name, value) ->
			if (request.header(name) == null) {
				builder.header(name, value)
				added++
			}
		}
		if (added > 0 && request.url.isHttps) {
			CloudFlareLog.d("hints added ($added) for ${request.url.host}")
		}
		return chain.proceed(builder.build())
	}
}

internal object ClientHints {
	private val chromeMajor = Regex("""Chrome/(\d+)""", RegexOption.IGNORE_CASE)
	private val androidVersion = Regex("""Android (\d+)""", RegexOption.IGNORE_CASE)
	private val modelPattern = Regex("""Android [\d.]+;\s*([^;)]+?)(?:\s+Build/|;|\))""", RegexOption.IGNORE_CASE)

	fun forUserAgent(
		userAgent: String?,
		documentLike: Boolean = false,
	): Map<String, String> {
		if (userAgent.isNullOrBlank()) return emptyMap()
		// Client hints are a Chromium feature; anything else would contradict the UA.
		val major = chromeMajor.find(userAgent)?.groupValues?.getOrNull(1) ?: return emptyMap()
		val full = "$major.0.0.0"
		val q = "\""
		val brands =
			listOf("Not;A=Brand" to "8", "Chromium" to major, "Google Chrome" to major)
				.joinToString(", ") { (brand, version) -> "$q$brand$q;v=$q$version$q" }
		val brandsFull =
			listOf("Not;A=Brand" to "8.0.0.0", "Chromium" to full, "Google Chrome" to full)
				.joinToString(", ") { (brand, version) -> "$q$brand$q;v=$q$version$q" }
		val mobile = if (userAgent.contains("Mobile", ignoreCase = true)) "?1" else "?0"
		val platformVersion = androidVersion.find(userAgent)?.groupValues?.getOrNull(1)?.let { "$it.0.0" }
		val model = modelPattern.find(userAgent)?.groupValues?.getOrNull(1)?.trim()

		return buildMap {
			put("sec-ch-ua", brands)
			put("sec-ch-ua-full-version-list", brandsFull)
			put("sec-ch-ua-mobile", mobile)
			put("sec-ch-ua-platform", "\"Android\"")
			put("sec-ch-ua-arch", "\"\"")
			put("sec-ch-ua-bitness", "\"\"")
			platformVersion?.let { put("sec-ch-ua-platform-version", "\"$it\"") }
			model?.let { put("sec-ch-ua-model", "\"$it\"") }
			if (documentLike) {
				put("sec-fetch-dest", "document")
				put("sec-fetch-mode", "navigate")
				put("sec-fetch-site", "same-origin")
				put("sec-fetch-user", "?1")
			} else {
				put("sec-fetch-dest", "empty")
				put("sec-fetch-mode", "cors")
				put("sec-fetch-site", "same-origin")
			}
			put("upgrade-insecure-requests", "1")
			put("sec-gpc", "1")
			put("dnt", "1")
			put("accept-language", acceptLanguage())
		}
	}

	private fun acceptLanguage(): String {
		val locale = Locale.getDefault()
		val tag = locale.toLanguageTag()
		val language = locale.language
		return if (tag.equals(language, ignoreCase = true)) {
			"$language,$language;q=0.8"
		} else {
			"$tag,$language;q=0.8"
		}
	}
}
