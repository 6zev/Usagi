package org.draken.usagi.browser.cloudflare

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.view.Menu
import android.view.MenuItem
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.view.isInvisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.draken.usagi.R
import org.draken.usagi.browser.BaseBrowserActivity
import org.draken.usagi.core.exceptions.CloudFlareProtectedException
import org.draken.usagi.core.exceptions.resolve.CaptchaHandler
import org.draken.usagi.core.model.MangaSource
import org.draken.usagi.core.nav.AppRouter
import org.draken.usagi.core.network.CommonHeaders
import org.draken.usagi.core.network.MangaHttpClient
import org.draken.usagi.core.network.cookies.MutableCookieJar
import org.draken.usagi.core.network.webview.CloudFlareLog
import org.draken.usagi.core.parser.MangaParserRepository
import org.draken.usagi.core.util.ext.getDisplayMessage
import org.draken.usagi.core.util.ext.printStackTraceDebug
import tsuki.model.MangaSource
import tsuki.network.CloudFlareHelper
import tsuki.util.ifNullOrEmpty
import tsuki.util.runCatchingCancellable
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@AndroidEntryPoint
class CloudFlareActivity :
	BaseBrowserActivity(),
	CloudFlareCallback {
	private var pendingResult = RESULT_CANCELED
	private var restarts = 0

	@Inject
	lateinit var cookieJar: MutableCookieJar

	@Inject
	lateinit var captchaHandler: CaptchaHandler

	@Inject
	@MangaHttpClient
	lateinit var httpClient: OkHttpClient

	private lateinit var cfClient: CloudFlareClient
	private var challengeRepository: MangaParserRepository? = null
	private var challengeSource: tsuki.model.MangaSource? = null
	private var verifying = false
	private var verifyFailures = 0

	/** Verification must never make the screen hang; the app's client is allowed 60s. */
	private val verifyClient by lazy {
		httpClient
			.newBuilder()
			.callTimeout(VERIFY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
			.build()
	}

	override fun onCreate2(
		savedInstanceState: Bundle?,
		source: MangaSource,
		repository: MangaParserRepository?,
	) {
		setDisplayHomeAsUp(isEnabled = true, showUpAsClose = true)
		val url = intent?.dataString
		if (url.isNullOrEmpty()) {
			finishAfterTransition()
			return
		}
		challengeRepository = repository
		challengeSource = source
		CloudFlareLog.d("challenge screen for $url (sslBypass=$sslBypassEnabled)")
		cfClient = CloudFlareClient(cookieJar, this, adBlock, url, sslBypassEnabled)
		viewBinding.webView.webViewClient = cfClient
		lifecycleScope.launch {
			try {
				proxyProvider.applyWebViewConfig()
			} catch (e: Exception) {
				Snackbar.make(viewBinding.webView, e.getDisplayMessage(resources), Snackbar.LENGTH_LONG).show()
			}
			if (savedInstanceState == null) {
				// A clearance that already failed once is refused again on every retry, and Cloudflare
				// only issues a fresh one after the stale cookie is gone.
				url.toHttpUrlOrNull()?.let { target ->
					CloudFlareLog.d("dropping stale cloudflare cookies before solving")
					clearCfCookies(target)
					cfClient.resetClearanceBaseline()
				}
				onTitleChanged(getString(R.string.loading_), url)
				viewBinding.webView.loadUrl(url)
				scheduleWatchdog()
			}
		}
	}

	override fun onCreateOptionsMenu(menu: Menu?): Boolean {
		menuInflater.inflate(R.menu.opt_captcha, menu)
		return super.onCreateOptionsMenu(menu)
	}

	override fun onOptionsItemSelected(item: MenuItem): Boolean =
		when (item.itemId) {
			android.R.id.home -> {
				viewBinding.webView.stopLoading()
				finishAfterTransition()
				true
			}

			R.id.action_retry -> {
				restartCheck()
				true
			}

			else -> {
				super.onOptionsItemSelected(item)
			}
		}

	override fun finish() {
		setResult(pendingResult)
		super.finish()
	}

	override fun onLoadingStateChanged(isLoading: Boolean) = Unit

	override fun onPageLoaded() {
		viewBinding.progressBar.isInvisible = true
	}

	override fun onLoopDetected() {
		restartCheck()
	}

	override fun onSslError(
		url: String,
		errorCode: Int,
	) {
		val host = url.toHttpUrlOrNull()?.host ?: url
		Snackbar
			.make(
				viewBinding.webView,
				getString(R.string.ignore_ssl_errors) + ": " + host + " (" + errorCode + ")",
				Snackbar.LENGTH_LONG,
			).show()
	}

	/**
	 * A challenge page turning clean is not proof that the site accepted us: the cookie can be stale,
	 * scoped elsewhere, or still unusable for the app's own TLS stack. Ask the same client the source
	 * will use, and only then report success.
	 */
	override fun onCheckPassed() {
		if (verifying) return
		verifying = true
		lifecycleScope.launch {
			val cleared = verifyCleared()
			verifying = false
			if (!cleared) {
				verifyFailures++
				CloudFlareLog.w("challenge looked solved but the request is still blocked (attempt $verifyFailures)")
				cfClient.rejectPass()
				if (verifyFailures >= MAX_VERIFY_FAILURES) {
					CloudFlareLog.w("giving up: the site keeps refusing this session")
					finishAfterTransition()
				} else if (!cfClient.hasClearance()) {
					restartCheck()
				}
				return@launch
			}
			pendingResult = RESULT_OK
			runCatching { CookieManager.getInstance().flush() }
				.onFailure { it.printStackTraceDebug() }
			val source = intent?.getStringExtra(AppRouter.KEY_SOURCE)
			if (source != null) {
				runCatchingCancellable {
					captchaHandler.discard(MangaSource(source))
				}.onFailure {
					it.printStackTraceDebug()
				}
			}
			finishAfterTransition()
		}
	}

	/** Repeats the blocked request through the app's client; a wall still answered means "not solved". */
	private suspend fun verifyCleared(): Boolean =
		withContext(Dispatchers.IO) {
			val url = intent?.dataString?.toHttpUrlOrNull() ?: return@withContext true
			val userAgent =
				challengeRepository?.getRequestHeaders()?.get(CommonHeaders.USER_AGENT)
					?: intent?.getStringExtra(AppRouter.KEY_USER_AGENT)
			val request =
				runCatching {
					Request
						.Builder()
						.url(url)
						.apply {
							userAgent?.let { header(CommonHeaders.USER_AGENT, it) }
							challengeSource?.let { tag(tsuki.model.MangaSource::class.java, it) }
						}.build()
				}.getOrElse {
					it.printStackTraceDebug()
					return@withContext true
				}
			val cookieNames =
				runCatching { cookieJar.loadForRequest(url).map { it.name } }
					.onFailure { CloudFlareLog.w("cannot read the cookie jar: ${it.javaClass.simpleName}") }
					.getOrNull()
			CloudFlareLog.d("verify cookies=$cookieNames ua=${userAgent?.take(40)} url=$url")
			runCatching {
				verifyClient.newCall(request).execute().use { response ->
					val mitigated = response.header("cf-mitigated")
					val blocked = response.code >= 400 || mitigated != null
					CloudFlareLog.d("verify ${response.code} mitigated=$mitigated blocked=$blocked url=$url")
					!blocked
				}
			}.onFailure {
				CloudFlareLog.w("verify failed: ${it.javaClass.simpleName}: ${it.message}")
			}.getOrDefault(false)
		}

	override fun onTitleChanged(
		title: CharSequence,
		subtitle: CharSequence?,
	) {
		setTitle(title)
		supportActionBar?.subtitle =
			subtitle
				?.toString()
				?.toHttpUrlOrNull()
				?.host
				.ifNullOrEmpty { subtitle }
	}

	/**
	 * Some zones keep serving the challenge even after the widget disappears. If the screen is still
	 * unresolved after a while, reload it once instead of leaving the user on a dead page.
	 */
	private fun scheduleWatchdog() {
		viewBinding.webView.postDelayed(watchdog, WATCHDOG_DELAY)
	}

	private val watchdog =
		Runnable {
			if (isFinishing || isDestroyed) return@Runnable
			if (cfClient.isPassed()) return@Runnable
			CloudFlareLog.w("no resolution after ${WATCHDOG_DELAY}ms, reloading the challenge once")
			restartCheck()
		}

	private fun restartCheck() {
		viewBinding.webView.removeCallbacks(watchdog)
		if (restarts++ >= MAX_RESTARTS) {
			CloudFlareLog.w("giving up after $restarts challenge reloads")
			finishAfterTransition()
			return
		}
		lifecycleScope.launch {
			viewBinding.webView.stopLoading()
			yield()
			cfClient.reset()
			val targetUrl = intent?.dataString?.toHttpUrlOrNull()
			if (targetUrl != null) {
				// A clearance earned in this session must survive a reload: wiping it is what made a
				// solved challenge look unsolved and sent the caller straight back into the wall.
				// Only a second failure means the stored cookie itself is dead and worth dropping.
				if (restarts > 1 || !cfClient.hasClearance()) {
					CloudFlareLog.d("restart #$restarts: clearing stale cloudflare cookies")
					clearCfCookies(targetUrl)
				}
				cfClient.resetClearanceBaseline()
				viewBinding.webView.loadUrl(targetUrl.toString())
				scheduleWatchdog()
			}
		}
	}

	private suspend fun clearCfCookies(url: HttpUrl) =
		runInterruptible(Dispatchers.Default) {
			cookieJar.removeCookies(url) { cookie ->
				CloudFlareHelper.isCloudFlareCookie(cookie.name)
			}
		}

	class Contract : ActivityResultContract<CloudFlareProtectedException, Boolean>() {
		override fun createIntent(
			context: Context,
			input: CloudFlareProtectedException,
		): Intent = AppRouter.cloudFlareResolveIntent(context, input)

		override fun parseResult(
			resultCode: Int,
			intent: Intent?,
		): Boolean = resultCode == RESULT_OK
	}

	companion object {
		const val TAG = "CloudFlareActivity"
		private const val MAX_RESTARTS = 3
		private const val WATCHDOG_DELAY = 15_000L
		private const val VERIFY_TIMEOUT_SECONDS = 10L
		private const val MAX_VERIFY_FAILURES = 2
	}
}
