package org.draken.usagi.core.network.webview

/** What the host should do with the page it is currently looking at. */
internal enum class ChallengeAction {
	/** The challenge is solved (or there was none): stop waiting. */
	PASS,

	/** A Turnstile widget is waiting for a tap at [ChallengeContext.probe]'s centre. */
	CLICK,

	/** Still unresolved: poll again. */
	WAIT,
}

internal data class ChallengeContext(
	val probe: ChallengeProbe,
	/** A clearance cookie appeared (or changed) during this session. */
	val clearanceChanged: Boolean,
	/** A clearance cookie currently exists for the target host, however old. */
	val hasClearance: Boolean,
	/** The current URL is a Cloudflare challenge endpoint. */
	val onChallengePage: Boolean,
	/** The page belongs to the host that was actually requested. */
	val sameHost: Boolean,
	val pageFinished: Boolean,
	/** How long the document has been loaded, or `0` when it never finished. */
	val cleanForMs: Long,
	/** Consecutive probes that found a finished, unchanged, challenge-free document. */
	val cleanProbes: Int,
	/** A challenge artefact was observed at some point during this navigation. */
	val sawChallenge: Boolean,
	val clicksLeft: Int,
) {
	val turnstileTappable: Boolean
		get() = probe.hasTurnstile && !probe.hasToken && clicksLeft > 0 && probe.turnstileCenter != null
}

/** Minimum visible text for a document to count as the site's real content. */
internal const val MIN_CONTENT_TEXT = 200
internal const val CLEAN_PASS_PROBES = 3
internal const val CLEAN_PASS_DELAY = 6_000L

/**
 * Single decision point for every Cloudflare resolver in the app: the visible challenge screen and
 * the headless WebView executor used to disagree, which let a solved-looking page be reported as a
 * pass while the clearance cookie was still missing.
 *
 * A pass is only ever reported on hard evidence:
 *  - a clearance cookie that changed during this attempt, or
 *  - a clean document of the requested host that either followed a challenge or stayed stable.
 */
internal fun evaluateChallenge(ctx: ChallengeContext): ChallengeAction {
	if (ctx.clearanceChanged) {
		return ChallengeAction.PASS
	}
	if (ctx.probe.isPending) {
		return if (ctx.turnstileTappable) ChallengeAction.CLICK else ChallengeAction.WAIT
	}
	// Clean document and a clearance cookie: the site already accepted this session.
	if (ctx.hasClearance && ctx.sameHost && ctx.pageFinished) {
		return ChallengeAction.PASS
	}
	// A challenge endpoint that renders nothing is still a challenge, never a pass.
	if (ctx.onChallengePage) {
		return ChallengeAction.WAIT
	}
	if (!ctx.pageFinished || !ctx.sameHost) {
		return ChallengeAction.WAIT
	}
	// The challenge widget was there and the page is now real content of the same host.
	if (ctx.sawChallenge && ctx.probe.bodyTextLength >= MIN_CONTENT_TEXT) {
		return ChallengeAction.PASS
	}
	if (ctx.cleanProbes >= CLEAN_PASS_PROBES && ctx.cleanForMs >= CLEAN_PASS_DELAY) {
		return ChallengeAction.PASS
	}
	return ChallengeAction.WAIT
}

/** A URL served by Cloudflare's challenge platform rather than by the site itself. */
internal fun String.isChallengeUrl(): Boolean {
	val value = lowercase()
	return value.contains("/cdn-cgi/challenge-platform/") ||
		value.contains("/cdn-cgi/l/chk_captcha") ||
		value.contains("challenges.cloudflare.com")
}
