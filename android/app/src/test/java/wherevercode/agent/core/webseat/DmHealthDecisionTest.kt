package wherevercode.agent.core.webseat

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Direct-DM health decision, classifier-integrated
 * (mirror iOS DmHealthDecisionTests): a SOFT verdict from
 * the pure classifier (blank page / no composer / zero
 * viewport after serial-recycle rebuild) must still ask
 * the page; only hard login/blocked verdicts fail the
 * round without asking.
 */
class DmHealthDecisionTest {

    private fun decisionFor(
        href: String,
        sameSite: Boolean = true,
        composer: Boolean = true,
        innerWidth: Int = 390,
        innerHeight: Int = 844,
    ): DirectDmPolicy.HealthDecision {
        val classified = WebSeatHealthPolicy.classify(
            href = href,
            sameSite = sameSite,
            composer = composer,
            visibleComposer = composer,
            sendPresent = true,
            innerWidth = innerWidth,
            innerHeight = innerHeight,
        )
        val health = when (classified) {
            WebSeatHealthPolicy.Health.OK ->
                WebSeatSession.Health.OK
            WebSeatHealthPolicy.Health.SOFT ->
                WebSeatSession.Health.SOFT
            WebSeatHealthPolicy.Health.HARD_LOGIN ->
                WebSeatSession.Health.HARD_LOGIN
            WebSeatHealthPolicy.Health.HARD_BLOCKED ->
                WebSeatSession.Health.HARD_BLOCKED
        }
        return DirectDmPolicy.healthDecision(health)
    }

    @Test
    fun softClassifierVerdictsStillAsk() {
        assertEquals(DirectDmPolicy.HealthDecision.ASK,
            decisionFor("https://chatgpt.com/"))
        assertEquals(DirectDmPolicy.HealthDecision.ASK,
            decisionFor("about:blank", sameSite = false,
                composer = false))
        assertEquals(DirectDmPolicy.HealthDecision.ASK,
            decisionFor("https://chatgpt.com/", composer = false))
        assertEquals(DirectDmPolicy.HealthDecision.ASK,
            decisionFor("https://chatgpt.com/",
                innerWidth = 0, innerHeight = 0))
    }

    @Test
    fun hardClassifierVerdictsBlock() {
        assertEquals(DirectDmPolicy.HealthDecision.FAIL_LOGIN,
            decisionFor("https://chatgpt.com/auth/login"))
        assertEquals(
            DirectDmPolicy.HealthDecision.FAIL_UNAVAILABLE,
            decisionFor(
                "https://chatgpt.com/app-unavailable-in-region"))
    }
}
