package app.winters.octo.desktop.audio

import app.winters.octo.playback.TransitionPlans
import app.winters.octo.subsonic.PlanBody
import app.winters.octo.subsonic.PlanFilters
import app.winters.octo.subsonic.PlanSong
import app.winters.octo.subsonic.Song
import app.winters.octo.subsonic.TransitionPlanAnswer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

// The desktop hands the engine the blend the server planned from the playing
// song into the next one (this fork: AudioMuse-AI's), asking again while the
// server works it out, and never for a file on this computer.
class EnginePlansTest {
    private val songs = listOf(Song("s1", "One", duration = 200), Song("s2", "Two", duration = 200), Song("s3", "Three", duration = 200))

    private val plan = PlanBody(
        type = "beat_mix",
        start = 190.5,
        duration = 8.0,
        step = 0.5,
        filters = PlanFilters(highHz = 5_000.0, midHz = 900.0, midQ = 0.8, bassHz = 180.0),
        from = PlanSong(volume = listOf(1.0, 0.0), speed = listOf(1.0, 1.01), bassDb = listOf(0.0, -40.0)),
        to = PlanSong(volume = listOf(0.0, 1.0), speed = listOf(0.99, 1.0), start = 12.25, highPassHz = 300.0),
    )

    private fun EnginePlayer.item(id: String) = itemId(state.value.queue.first { it.song.id == id }.key)

    @Test
    fun thePlanFromThePlayingSongIntoTheNextGoesToTheEngine() {
        val engine = FakeEngine()
        val asked = mutableListOf<Pair<String, String>>()
        val kept = TransitionPlans(fetch = { a, b -> asked += a to b; TransitionPlanAnswer(a, b, ready = true, source = "audiomuse", plan = plan) })
        val plans = EnginePlans(CoroutineScope(Dispatchers.Unconfined), { kept }, { serverSongId(it) { null } }, engine::setServerTransition)
        val p = EnginePlayer(engine, { SongAddress("file:///${it.id}.flac") }, Random(3), clock = { 0 }, plans = plans)
        p.play(songs, 0, shuffle = false)
        assertEquals(listOf("s1" to "s2"), asked)
        val sent = engine.serverTransitions.getValue(p.item("s1") to p.item("s2"))
        assertEquals("beat_mix", sent.kind)
        assertEquals(190_500L, sent.startMs)
        assertEquals(12_250L, sent.entryMs)
        assertEquals(8_000L, sent.overlapMs)
        assertEquals(500.0, sent.stepMs, 0.0)
        assertEquals(0.8, sent.midQ, 0.0)
        assertEquals(300.0, sent.incomingHighPassHz!!, 0.0)
        assertEquals(listOf(0.0, -40.0), sent.outgoing.bassDb)
        assertEquals(listOf(0.99, 1.0), sent.incoming.speed)
    }

    @Test
    fun aPendingPlanIsAskedAgainUntilItIsReady() {
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        var asks = 0
        val sent = mutableListOf<Triple<String, String, app.winters.octo.audio.ServerTransition>>()
        val kept = TransitionPlans(fetch = { a, b ->
            asks++
            if (asks < 3) TransitionPlanAnswer(a, b, pending = true) else TransitionPlanAnswer(a, b, ready = true, plan = plan)
        })
        val plans = EnginePlans(scope, { kept }, { it.id }, { a, b, t -> sent += Triple(a, b, t) }, askAgainMs = 1_000, patienceMs = 10_000)
        val (one, two) = songs.take(2).mapIndexed { i, s -> app.winters.octo.desktop.player.QueueEntry(i + 1L, s) }
        plans.follow(one, two)
        plans.follow(one, two)
        scope.advanceUntilIdle()
        assertEquals(3, asks)
        assertEquals(1, sent.size)
        assertEquals("q:1" to "q:2", sent[0].first to sent[0].second)
    }

    @Test
    fun aPairWithAFileOnThisComputerOrNoServerIsNotAsked() {
        val asked = mutableListOf<Pair<String, String>>()
        val kept = TransitionPlans(fetch = { a, b -> asked += a to b; null })
        val (one, local) = listOf(Song("s1", "One"), Song("${LOCAL_PREFIX}C:/a.flac", "Here")).mapIndexed { i, s -> app.winters.octo.desktop.player.QueueEntry(i + 1L, s) }
        EnginePlans(CoroutineScope(Dispatchers.Unconfined), { kept }, { serverSongId(it) { null } }, { _, _, _ -> }).follow(one, local)
        EnginePlans(CoroutineScope(Dispatchers.Unconfined), { null }, { it.id }, { _, _, _ -> }).follow(one, one.copy(key = 9))
        assertTrue(asked.isEmpty())
    }

    @Test
    fun aPlanWithoutAnEntryIsNotHandedOver() {
        assertNull(plan.copy(to = plan.to.copy(start = null)).toEngine())
        assertNull(plan.copy(duration = 0.0).toEngine())
    }
}
