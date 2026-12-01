package org.draken.usagi.core.network.webview

internal data class ChallengeProbe(
	val known: Boolean,
	val hasChallenge: Boolean,
	val hasTurnstile: Boolean,
	val hasToken: Boolean,
	val hasChlOpt: Boolean,
	val hasChallengePlatform: Boolean,
	val bodyTextLength: Int,
	val readyState: String?,
	val turnstileCenter: Pair<Int, Int>?,
) {
	/**
	 * An unreadable document counts as pending: a callback that arrives as `null` (the page is
	 * still loading or navigating) must never look like a solved challenge.
	 *
	 * `hasChlOpt` and `hasChallengePlatform` are deliberately excluded: a real device log showed both
	 * still present on pages that had already been cleared (`probe="24;;251;complete"`), so keeping
	 * them here made every resolved challenge wait forever. They only feed the "a challenge was seen
	 * here" bookkeeping now.
	 */
	val isPending: Boolean
		get() = !known || hasChallenge || (hasTurnstile && !hasToken)

	/** The document no longer shows any challenge artefact. */
	val isClean: Boolean get() = known && !isPending
}

internal fun parseChallengeProbe(raw: String?): ChallengeProbe {
	val value =
		raw
			?.trim()
			?.removeSurrounding("\"")
			?.replace("\\\"", "")
			.orEmpty()
	val parts = value.split(';')
	val flags = parts[0].trim().toIntOrNull()
	// A negative flag set is the script's own failure marker: nothing was observed at all.
	val known = flags != null && flags >= 0
	val bits = if (known) flags ?: 0 else 0
	val center =
		parts
			.getOrNull(1)
			?.split(',')
			?.takeIf { it.size == 2 }
			?.let { (x, y) ->
				val xi = x.trim().toIntOrNull() ?: return@let null
				val yi = y.trim().toIntOrNull() ?: return@let null
				xi to yi
			}
	return ChallengeProbe(
		known = known,
		hasChallenge = bits and FLAG_CHALLENGE != 0,
		hasTurnstile = bits and FLAG_TURNSTILE != 0,
		hasToken = bits and FLAG_TOKEN != 0,
		hasChlOpt = bits and FLAG_CF_OPT != 0,
		hasChallengePlatform = bits and FLAG_CF_PLATFORM != 0,
		bodyTextLength = parts.getOrNull(2)?.trim()?.toIntOrNull() ?: 0,
		readyState = parts.getOrNull(3)?.trim()?.takeUnless { it.isEmpty() || it == "null" },
		turnstileCenter = center,
	)
}

/**
 * Reports whether the current document still shows a Cloudflare challenge or Turnstile widget,
 * whether the widget already produced a token, and where the widget sits on screen (in device
 * pixels) so the host can tap it when the check needs an interaction.
 *
 * Payload: `flags;x,y;textLength;readyState`, where a negative `flags` means "nothing readable".
 */
internal const val CHALLENGE_PROBE_SCRIPT: String =
	"""
	(function () {
		try {
			var doc = document;
			var body = doc.body || doc.documentElement;
			var text = ((doc.title || '') + ' ' + (body ? (body.innerText || '') : '')).toLowerCase();
			var tokenInput = doc.querySelector('input[name="cf-turnstile-response"]');
			var widget = doc.querySelector('div.cf-turnstile, div#cf-turnstile, div#turnstile-wrapper, iframe[src*="challenges.cloudflare.com"]');
			var chlOpt = typeof window._cf_chl_opt !== 'undefined';
			var platform = !!(doc.querySelector('script[src*="/cdn-cgi/challenge-platform/"], iframe[src*="/cdn-cgi/challenge-platform/"]'));
			var challenge = !!(
				doc.querySelector('form#challenge-form, #challenge-stage, #challenge-running, #cf-challenge-running, #cf-please-wait, #challenge-body-text, #challenge-error-title, #cf-wrapper, .cf-browser-verification') ||
				text.indexOf('just a moment') >= 0 ||
				text.indexOf('verify you are human') >= 0 ||
				text.indexOf('attention required') >= 0 ||
				text.indexOf('needs to review the security') >= 0 ||
				text.indexOf('checking your browser') >= 0
			);
			var center = null;
			if (widget) {
				var rect = widget.getBoundingClientRect();
				if (rect.top < 0 || rect.bottom > window.innerHeight || rect.left < 0 || rect.right > window.innerWidth) {
					widget.scrollIntoView({ block: 'center', inline: 'center' });
					rect = widget.getBoundingClientRect();
				}
				if (rect.width > 4 && rect.height > 4) {
					var ratio = window.devicePixelRatio || 1;
					center = [
						Math.round((rect.left + Math.min(rect.width / 2, 32)) * ratio),
						Math.round((rect.top + Math.min(rect.height / 2, 32)) * ratio)
					];
				}
			}
			var flags = (challenge ? 1 : 0) | (widget ? 2 : 0) | (tokenInput && tokenInput.value ? 4 : 0) |
				(chlOpt ? 8 : 0) | (platform ? 16 : 0);
			var textLength = body ? ((body.innerText || '').length) : 0;
			return flags + (center ? ';' + center[0] + ',' + center[1] : ';') + ';' + textLength + ';' + (doc.readyState || '');
		} catch (e) {
			// -1 sets no flag at all, so the host keeps waiting instead of declaring success
			return '-1';
		}
	})()
	"""

internal const val FLAG_CHALLENGE = 1
internal const val FLAG_TURNSTILE = 2
internal const val FLAG_TOKEN = 4
internal const val FLAG_CF_OPT = 8
internal const val FLAG_CF_PLATFORM = 16
