package app.winters.octo.playback

import app.winters.octo.subsonic.PlanBody
import app.winters.octo.subsonic.TransitionPlanAnswer

// How long a pair the server has no plan for is believed before it is asked
// about again: AudioMuse-AI analyses new songs over time.
const val PLAN_NONE_RETRY_MS = 10 * 60_000L

// How many pairs' plans are kept.
private const val PLANS_KEPT = 64

// What is known of a pair's plan.
sealed interface PlanLookup {
    // The server's plan, checked.
    data class Ready(val plan: PlanBody) : PlanLookup

    // The server is working one out: ask again shortly.
    data object Pending : PlanLookup

    // No plan: blend the player's own way.
    data object None : PlanLookup
}

// Whether a plan can be played: a start, a length and a step, both songs'
// faders, and where the incoming song comes in.
fun PlanBody.isPlayable(): Boolean {
    val entry = to.start
    return start >= 0 && duration > 0 && step > 0 &&
        from.volume.isNotEmpty() && to.volume.isNotEmpty() &&
        entry != null && entry >= 0 &&
        listOf(start, duration, step, entry).all { it.isFinite() }
}

// The blends a server planned for pairs of its songs (getTransitionPlan),
// asked once and kept. `fetch` asks the server about one pair by the songs'
// ids there, and gives null when it could not be asked.
class TransitionPlans(
    private val fetch: suspend (String, String) -> TransitionPlanAnswer?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val ready = object : LinkedHashMap<String, PlanBody>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PlanBody>) = size > PLANS_KEPT
    }

    // When each pair was last found to have no plan.
    private val none = HashMap<String, Long>()

    // The pair's plan, asking the server unless it is here or lately had none.
    suspend fun plan(from: String, to: String): PlanLookup {
        val key = "$from\n$to"
        synchronized(this) {
            ready[key]?.let { return PlanLookup.Ready(it) }
            none[key]?.let { at -> if (now() - at < PLAN_NONE_RETRY_MS) return PlanLookup.None }
        }
        val answer = try {
            fetch(from, to)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        } ?: return PlanLookup.None
        val plan = answer.plan?.takeIf { answer.ready && it.isPlayable() }
        synchronized(this) {
            when {
                plan != null -> {
                    ready[key] = plan
                    none.remove(key)
                }
                !answer.pending -> {
                    none[key] = now()
                    if (none.size > PLANS_KEPT * 4) none.clear()
                }
            }
        }
        return when {
            plan != null -> PlanLookup.Ready(plan)
            answer.pending -> PlanLookup.Pending
            else -> PlanLookup.None
        }
    }

    // Forgets everything, as when the server changes.
    fun clear() = synchronized(this) {
        ready.clear()
        none.clear()
    }
}
