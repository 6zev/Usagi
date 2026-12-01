package org.draken.usagi.core.network.webview

import org.junit.Assert.assertEquals
import org.junit.Test

class ChallengeVerdictTest {
	private fun probe(
		flags: String = "0",
		center: String = "",
	): ChallengeProbe = parseChallengeProbe("\"$flags;$center;800;complete\"")

	private fun context(
		probe: ChallengeProbe,
		clearanceChanged: Boolean = false,
		hasClearance: Boolean = false,
		onChallengePage: Boolean = false,
		sameHost: Boolean = true,
		pageFinished: Boolean = true,
		cleanForMs: Long = 0L,
		cleanProbes: Int = 0,
		sawChallenge: Boolean = false,
		clicksLeft: Int = 6,
	) = ChallengeContext(
		probe = probe,
		clearanceChanged = clearanceChanged,
		hasClearance = hasClearance,
		onChallengePage = onChallengePage,
		sameHost = sameHost,
		pageFinished = pageFinished,
		cleanForMs = cleanForMs,
		cleanProbes = cleanProbes,
		sawChallenge = sawChallenge,
		clicksLeft = clicksLeft,
	)

	@Test
	fun `a new clearance cookie always passes`() {
		assertEquals(
			ChallengeAction.PASS,
			evaluateChallenge(context(probe("11"), clearanceChanged = true)),
		)
	}

	@Test
	fun `a rendered wall waits even with a stale clearance cookie`() {
		assertEquals(
			ChallengeAction.WAIT,
			evaluateChallenge(context(probe("11"), hasClearance = true)),
		)
	}

	@Test
	fun `an idle turnstile is clicked instead of waited on`() {
		assertEquals(
			ChallengeAction.CLICK,
			evaluateChallenge(context(probe("3", "60,240"))),
		)
	}

	@Test
	fun `a turnstile without coordinates only waits`() {
		assertEquals(
			ChallengeAction.WAIT,
			evaluateChallenge(context(probe("3"))),
		)
	}

	@Test
	fun `a turnstile is not clicked once the click budget is spent`() {
		assertEquals(
			ChallengeAction.WAIT,
			evaluateChallenge(context(probe("3", "60,240"), clicksLeft = 0)),
		)
	}

	@Test
	fun `an empty challenge endpoint is never a pass`() {
		assertEquals(
			ChallengeAction.WAIT,
			evaluateChallenge(
				context(
					probe = probe("0"),
					onChallengePage = true,
					cleanForMs = 60_000,
					cleanProbes = 99,
					sawChallenge = true,
				),
			),
		)
	}

	@Test
	fun `content of the requested host after a challenge passes`() {
		assertEquals(
			ChallengeAction.PASS,
			evaluateChallenge(context(probe("0"), sawChallenge = true)),
		)
	}

	@Test
	fun `a different host after a challenge waits`() {
		assertEquals(
			ChallengeAction.WAIT,
			evaluateChallenge(context(probe("0"), sawChallenge = true, sameHost = false)),
		)
	}

	@Test
	fun `a clean document that never loaded is not a pass`() {
		assertEquals(
			ChallengeAction.WAIT,
			evaluateChallenge(context(probe("0"), pageFinished = false, sawChallenge = true)),
		)
	}

	@Test
	fun `a stable clean document passes after the settle window`() {
		assertEquals(
			ChallengeAction.PASS,
			evaluateChallenge(
				context(probe("0"), cleanForMs = CLEAN_PASS_DELAY, cleanProbes = CLEAN_PASS_PROBES),
			),
		)
	}

	@Test
	fun `a fresh clean document still waits`() {
		assertEquals(
			ChallengeAction.WAIT,
			evaluateChallenge(context(probe("0"), cleanForMs = 900, cleanProbes = 1)),
		)
	}

	@Test
	fun `a clean page with a clearance cookie passes without waiting`() {
		assertEquals(
			ChallengeAction.PASS,
			evaluateChallenge(context(probe("0"), hasClearance = true)),
		)
	}

	@Test
	fun `a challenge on another host is not solved by a clearance cookie`() {
		assertEquals(
			ChallengeAction.WAIT,
			evaluateChallenge(context(probe("0"), hasClearance = true, sameHost = false)),
		)
	}

	@Test
	fun `a page too thin to be content waits`() {
		val thin = parseChallengeProbe("\"0;;12;complete\"")
		assertEquals(
			ChallengeAction.WAIT,
			evaluateChallenge(context(thin, sawChallenge = true)),
		)
	}

	@Test
	fun `an unreadable document waits`() {
		assertEquals(
			ChallengeAction.WAIT,
			evaluateChallenge(context(parseChallengeProbe("\"-1\""), sawChallenge = true)),
		)
	}
}
