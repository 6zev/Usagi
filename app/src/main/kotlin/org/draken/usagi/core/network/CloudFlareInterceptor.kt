package org.draken.usagi.core.network

import okhttp3.Interceptor
import okhttp3.Response
import okio.IOException
import org.draken.usagi.core.exceptions.CloudFlareBlockedException
import org.draken.usagi.core.exceptions.CloudFlareProtectedException
import org.draken.usagi.core.network.webview.CloudFlareLog
import tsuki.model.MangaSource
import tsuki.network.CloudFlareHelper

class CloudFlareInterceptor : Interceptor {
	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val response = chain.proceed(request)
		val protection = CloudFlareHelper.checkResponseForProtection(response)
		if (protection != CloudFlareHelper.PROTECTION_NOT_DETECTED || response.code >= 400) {
			CloudFlareLog.d(
				"${request.method} ${request.url} -> ${response.code} " +
					"mitigated=${response.header("cf-mitigated")} " +
					"clearance=${request.header("Cookie")?.contains("cf_clearance")}" +
					" protection=$protection",
			)
		}
		return when (protection) {
			CloudFlareHelper.PROTECTION_BLOCKED -> {
				response.closeThrowing(
					CloudFlareBlockedException(
						url = request.url.toString(),
						source = request.tag(MangaSource::class.java),
					),
				)
			}

			CloudFlareHelper.PROTECTION_CAPTCHA -> {
				response.closeThrowing(
					CloudFlareProtectedException(
						url = request.url.toString(),
						source = request.tag(MangaSource::class.java),
						headers = request.headers,
					),
				)
			}

			else -> {
				if (response.isMitigatedChallenge()) {
					response.closeThrowing(
						CloudFlareProtectedException(
							url = request.url.toString(),
							source = request.tag(MangaSource::class.java),
							headers = request.headers,
						),
					)
				} else {
					response
				}
			}
		}
	}

	/**
	 * Cloudflare can serve a challenge with a 200 status and mark it with `cf-mitigated`. The
	 * helper only looks at 403/503 bodies, so those pages would otherwise reach the parser as
	 * content.
	 */
	private fun Response.isMitigatedChallenge(): Boolean = code == 200 && header("cf-mitigated")?.equals("challenge", ignoreCase = true) == true

	private fun Response.closeThrowing(error: IOException): Nothing {
		try {
			close()
		} catch (e: Exception) {
			error.addSuppressed(e)
		}
		throw error
	}
}
