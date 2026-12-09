package app.winters.octo.playback

import app.winters.octo.subsonic.PlanBody
import app.winters.octo.subsonic.PlanSong
import app.winters.octo.subsonic.TransitionPlanAnswer
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The blends a server planned, asked once and kept: a ready plan stays, a
// pending one is asked again, and a pair with none is left alone a while.
class TransitionPlansTest {
    private val plan = PlanBody(
        type = "crossfade",
        start = 200.0,
        duration = 6.0,
        step = 1.0,
        from = PlanSong(volume = listOf(1.0, 0.0)),
        to = PlanSong(volume = listOf(0.0, 1.0), start = 10.0),
    )

    @Test
    fun aReadyPlanIsKeptAndAPendingOneIsAskedAgain() = runTest {
        val answers = ArrayDeque(
            listOf(
                TransitionPlanAnswer("a", "b", ready = false, pending = true),
                TransitionPlanAnswer("a", "b", ready = true, source = "audiomuse", plan = plan),
            ),
        )
        var asked = 0
        val plans = TransitionPlans(fetch = { _, _ -> asked++; answers.removeFirst() })
        assertEquals(PlanLookup.Pending, plans.plan("a", "b"))
        assertEquals(PlanLookup.Ready(plan), plans.plan("a", "b"))
        assertEquals(PlanLookup.Ready(plan), plans.plan("a", "b"))
        assertEquals(2, asked, "kept once ready")
    }

    @Test
    fun aPairWithNoPlanIsAskedAgainOnlyAfterAWhile() = runTest {
        var clock = 0L
        var asked = 0
        val plans = TransitionPlans(fetch = { a, b -> asked++; TransitionPlanAnswer(a, b) }, now = { clock })
        assertEquals(PlanLookup.None, plans.plan("a", "b"))
        clock += PLAN_NONE_RETRY_MS - 1
        assertEquals(PlanLookup.None, plans.plan("a", "b"))
        assertEquals(1, asked)
        clock += 1
        plans.plan("a", "b")
        assertEquals(2, asked)
    }

    @Test
    fun aPlanThatCannotBePlayedIsNone() = runTest {
        val broken = plan.copy(to = plan.to.copy(start = null))
        val plans = TransitionPlans(fetch = { a, b -> TransitionPlanAnswer(a, b, ready = true, plan = broken) })
        assertEquals(PlanLookup.None, plans.plan("a", "b"))
        assertFalse(broken.isPlayable())
        assertTrue(plan.isPlayable())
        assertFalse(plan.copy(step = 0.0).isPlayable())
        assertFalse(plan.copy(from = PlanSong()).isPlayable())
    }

    @Test
    fun aServerThatCannotBeAskedGivesNone() = runTest {
        val plans = TransitionPlans(fetch = { _, _ -> throw java.io.IOException("down") })
        assertEquals(PlanLookup.None, plans.plan("a", "b"))
    }
}
