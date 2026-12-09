package app.winters.octo.subsonic

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// A blend Octo hands out from AudioMuse-AI (getTransitionPlan), and the
// answers while it is being worked out and when there is none.
class TransitionPlansTest {
    private val server = MockWebServer()

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    private fun client() = SubsonicClient(server.url("/"), Credentials("winters", "secret"), OkHttpClient())

    private fun answer(body: String) = server.enqueue(MockResponse.Builder().body(body).build())

    private fun ok(inner: String) = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"octo","openSubsonic":true,$inner}}"""

    @Test
    fun aReadyPlanIsReadWithItsCurvesAndFilters() = runTest {
        answer(
            ok(
                """"transitionPlan":{"from":"nd-1","to":"nd-2","ready":true,"source":"audiomuse","plan":{
                "type":"beat_mix","start":201.5,"duration":8,"middle":4,"step":0.5,
                "filters":{"high_hz":6000,"mid_hz":1000,"mid_q":0.7,"bass_hz":200},
                "from":{"gain":0.9,"speed":[1,1.01],"volume":[1,0],"high_db":[0,-40],"mid_db":[0,-12],"bass_db":[0,-40]},
                "to":{"gain":1.1,"speed":[0.99,1],"volume":[0,1],"high_db":[-40,0],"mid_db":[-12,0],"bass_db":[-40,0],
                      "start":12.25,"highpass_hz":null,"continue_from":20.25},
                "tempo_from":124,"confidence":"high"}}""",
            ),
        )
        val got = client().transitionPlan("nd-1", "nd-2")
        val request = server.takeRequest()
        assertTrue(request.target, request.target.startsWith("/rest/getTransitionPlan"))
        assertTrue(request.target.contains("from=nd-1") && request.target.contains("to=nd-2"))
        assertTrue(got.ready)
        assertEquals(PLAN_SOURCE_AUDIOMUSE, got.source)
        val plan = got.plan!!
        assertEquals("beat_mix", plan.type)
        assertEquals(201.5, plan.start, 0.0)
        assertEquals(8.0, plan.duration, 0.0)
        assertEquals(0.5, plan.step, 0.0)
        assertEquals(0.7, plan.filters.midQ, 0.0)
        assertEquals(listOf(1.0, 0.0), plan.from.volume)
        assertEquals(listOf(0.0, -40.0), plan.from.bassDb)
        assertEquals(12.25, plan.to.start!!, 0.0)
        assertNull(plan.to.highPassHz)
    }

    @Test
    fun aPendingAnswerAndOneWithoutAPlanSaySo() = runTest {
        answer(ok(""""transitionPlan":{"from":"nd-1","to":"nd-2","ready":false,"pending":true}"""))
        answer(ok(""""transitionPlan":{"from":"nd-1","to":"Yt9aZ","ready":false,"pending":false}"""))
        val pending = client().transitionPlan("nd-1", "nd-2")
        assertFalse(pending.ready)
        assertTrue(pending.pending)
        assertNull(pending.plan)
        val none = client().transitionPlan("nd-1", "Yt9aZ")
        assertFalse(none.ready || none.pending)
    }
}
