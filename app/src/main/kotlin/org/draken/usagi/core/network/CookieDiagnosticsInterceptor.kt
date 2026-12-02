package org.draken.usagi.core.network

import okhttp3.Interceptor
import okhttp3.Response
import org.draken.usagi.core.network.webview.CloudFlareLog

/**
 * Network-level view of a blocked request: by the time an application interceptor runs, OkHttp has
 * not added the cookie header yet, so "no cookie" seen there proves nothing. This runs right before
 * the request leaves the process, which is where the cookie and user agent can be compared with the
 * ones the solving WebView used.
 */
class CookieDiagnosticsInterceptor : Interceptor {
	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val response = chain.proceed(request)
		val challenged = response.code == 403 || response.header("cf-mitigated") != null
		if (!challenged) return response
		val cookieNames =
			request
				.header("Cookie")
				?.split(';')
				?.map { it.substringBefore('=').trim() }
				?.filter { it.isNotEmpty() }
		CloudFlareLog.w(
			"wire ${request.method} ${request.url} -> ${response.code} " +
				"cookies=$cookieNames ua=${request.header("User-Agent")?.take(70)}",
		)
		return response
	}
}
