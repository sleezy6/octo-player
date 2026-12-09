package app.winters.octo.subsonic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// The OpenSubsonic extension an Octo server lists while it hands out blends
// a server planned for two songs (getTransitionPlan; this fork: AudioMuse-AI's
// Smart Fade, through Octo). Library songs only.
const val OCTO_TRANSITION_PLANS = "octoTransitionPlans"

// Who made a plan, as the server says it.
const val PLAN_SOURCE_AUDIOMUSE = "audiomuse"

// The corners of the filters a plan's EQ curves drive, in Hz: the high shelf,
// the mid peak (with its width) and the low shelf.
@Serializable
data class PlanFilters(
    @SerialName("high_hz") val highHz: Double = 6_000.0,
    @SerialName("mid_hz") val midHz: Double = 1_000.0,
    @SerialName("mid_q") val midQ: Double = 0.7,
    @SerialName("bass_hz") val bassHz: Double = 200.0,
)

// One song through the blend, one value every `step` seconds: its fader
// (`volume`, 0 to 1), its playback rate (`speed`) and how far its highs, mids
// and bass are turned down, in dB. The incoming song also says where it comes
// in (`start`, seconds into it) and, for some blends, the corner of a
// high-pass it opens through.
@Serializable
data class PlanSong(
    val gain: Double = 1.0,
    val speed: List<Double> = emptyList(),
    val volume: List<Double> = emptyList(),
    @SerialName("high_db") val highDb: List<Double> = emptyList(),
    @SerialName("mid_db") val midDb: List<Double> = emptyList(),
    @SerialName("bass_db") val bassDb: List<Double> = emptyList(),
    val start: Double? = null,
    @SerialName("highpass_hz") val highPassHz: Double? = null,
    @SerialName("continue_from") val continueFrom: Double? = null,
)

// The plan itself, as AudioMuse-AI writes it: its kind (beat_mix, crossfade,
// ...), where the blend starts in the playing song and how long it runs, in
// seconds, and the step between the curves' points.
@Serializable
data class PlanBody(
    val type: String = "",
    val start: Double = -1.0,
    val duration: Double = 0.0,
    val middle: Double? = null,
    val step: Double = 0.0,
    val filters: PlanFilters = PlanFilters(),
    val from: PlanSong = PlanSong(),
    val to: PlanSong = PlanSong(),
)

// The server's answer for a pair of songs. When `ready`, `plan` is the plan
// and `source` who made it. When not, `pending` says the server is working
// one out (ask again shortly) rather than having none (blend as usual).
@Serializable
data class TransitionPlanAnswer(
    val from: String = "",
    val to: String = "",
    val ready: Boolean = false,
    val pending: Boolean = false,
    val source: String = "",
    val plan: PlanBody? = null,
) {
    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            explicitNulls = false
        }

        // An answer as JSON, as the server writes it.
        fun parse(text: String): TransitionPlanAnswer = json.decodeFromString(serializer(), text)
    }
}
