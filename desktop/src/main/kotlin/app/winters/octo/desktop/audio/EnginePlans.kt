package app.winters.octo.desktop.audio

import app.winters.octo.audio.ServerCurves
import app.winters.octo.audio.ServerTransition
import app.winters.octo.desktop.player.QueueEntry
import app.winters.octo.playback.PlanLookup
import app.winters.octo.playback.TransitionPlans
import app.winters.octo.subsonic.PlanBody
import app.winters.octo.subsonic.PlanSong
import app.winters.octo.subsonic.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// How often a pair whose plan the server is still working out is asked about
// again, and for how long: the engine decides a blend some seconds before the
// playing song ends, and a plan that comes later is no use to it.
const val PLAN_ASK_AGAIN_MS = 3_000L
const val PLAN_PATIENCE_MS = 120_000L

// How many pairs are remembered as handed their plan, or being asked about.
private const val PAIRS_KEPT = 128

// Hands the engine the blend the server planned from the playing song into
// the next one (this fork: AudioMuse-AI's Smart Fade, through Octo), so it
// plays that blend instead of planning its own. `plans` gives the server's
// kept plans, or null when it makes none; `serverIdOf` a song's id there, or
// null for a song that is not the server's library song.
class EnginePlans(
    private val scope: CoroutineScope,
    private val plans: () -> TransitionPlans?,
    private val serverIdOf: (Song) -> String?,
    private val send: (fromItemId: String, toItemId: String, plan: ServerTransition) -> Unit,
    private val askAgainMs: Long = PLAN_ASK_AGAIN_MS,
    private val patienceMs: Long = PLAN_PATIENCE_MS,
) {
    // Pairs of queue entries already handled, or being asked about.
    private val handled = LinkedHashSet<Pair<Long, Long>>()

    // Asks for the plan from `current` into `next` once, and hands it over
    // when there is one.
    fun follow(current: QueueEntry?, next: QueueEntry?) {
        if (current == null || next == null) return
        val source = plans() ?: return
        val from = serverIdOf(current.song) ?: return
        val to = serverIdOf(next.song) ?: return
        val pair = current.key to next.key
        synchronized(handled) {
            if (!handled.add(pair)) return
            if (handled.size > PAIRS_KEPT) handled.remove(handled.first())
        }
        scope.launch {
            var waited = 0L
            while (true) {
                when (val found = source.plan(from, to)) {
                    is PlanLookup.Ready -> {
                        found.plan.toEngine()?.let { send(itemId(current.key), itemId(next.key), it) }
                        return@launch
                    }
                    PlanLookup.None -> return@launch
                    PlanLookup.Pending -> {
                        if (waited >= patienceMs) return@launch
                        delay(askAgainMs)
                        waited += askAgainMs
                    }
                }
            }
        }
    }
}

// The plan as the engine takes it, or null when it cannot be played. Its
// times come in seconds; the engine's are milliseconds.
fun PlanBody.toEngine(): ServerTransition? {
    val entry = to.start ?: return null
    if (start < 0 || duration <= 0 || step <= 0 || entry < 0) return null
    return ServerTransition(
        kind = type,
        startMs = Math.round(start * 1_000.0),
        entryMs = Math.round(entry * 1_000.0),
        overlapMs = Math.round(duration * 1_000.0),
        stepMs = step * 1_000.0,
        highHz = filters.highHz,
        midHz = filters.midHz,
        midQ = filters.midQ,
        bassHz = filters.bassHz,
        incomingHighPassHz = to.highPassHz,
        outgoing = from.curves(),
        incoming = to.curves(),
    )
}

private fun PlanSong.curves() = ServerCurves(volume = volume, speed = speed, highDb = highDb, midDb = midDb, bassDb = bassDb)
