//! A blend the server planned for two songs (this fork: AudioMuse-AI's Smart Fade, which Octo
//! hands out through getTransitionPlan): where the playing song's blend starts, where the next
//! song comes in, how long they overlap, and curves sampled every `step_ms` through the blend
//! for each song's volume, speed and three EQ bands. The engine plays it in place of its own
//! plan, with these differences from AudioMuse-AI's own player: the incoming song's speed
//! follows the ratio of the two speed curves (so the beats stay locked) with its pitch kept, the
//! outgoing song stays at its own speed, and the plan's loudness gains are left to the engine's
//! own ReplayGain.

use std::sync::Arc;

use super::RATE_RANGE;
use super::planner::{TransitionKind, TransitionPlan, seconds};

/// The quietest an EQ curve may take a band, and the most it may lift one, in dB.
const LOWEST_DB: f64 = -60.0;
const HIGHEST_DB: f64 = 12.0;
/// Where an opening high-pass rests when it is fully open.
const OPEN_HIGH_PASS_HZ: f64 = 20.0;
/// A low shelf at this depth or below counts as the high-pass fully closed.
const CLOSED_BASS_DB: f64 = -40.0;
/// The longest blend a plan may ask for.
const LONGEST_OVERLAP_MS: i64 = 60_000;

/// One song's curves through the blend, one value every `step_ms`: volume (0 to 1, a fader on
/// top of the song's own level), speed (1 = normal) and how much to turn down (or up) its highs,
/// mids and bass, in dB. A list may be empty: that curve stays at its rest value.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct ServerCurves {
    pub volume: Vec<f64>,
    #[uniffi(default)]
    pub speed: Vec<f64>,
    #[uniffi(default)]
    pub high_db: Vec<f64>,
    #[uniffi(default)]
    pub mid_db: Vec<f64>,
    #[uniffi(default)]
    pub bass_db: Vec<f64>,
}

/// The blend as the app hands it over. `start_ms` is in the playing song, `entry_ms` in the
/// next one; the filters' corners are `high_hz` (high shelf), `mid_hz` and `mid_q` (peak) and
/// `bass_hz` (low shelf). `incoming_high_pass_hz`, when set, opens a high-pass on the incoming
/// song in place of its low shelf, as its bass curve rises. `kind` names the blend for the log.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct ServerTransition {
    pub kind: String,
    pub start_ms: i64,
    pub entry_ms: i64,
    pub overlap_ms: i64,
    pub step_ms: f64,
    pub high_hz: f64,
    pub mid_hz: f64,
    pub mid_q: f64,
    pub bass_hz: f64,
    #[uniffi(default)]
    pub incoming_high_pass_hz: Option<f64>,
    pub outgoing: ServerCurves,
    pub incoming: ServerCurves,
}

/// One song's curves, checked.
#[derive(Clone, Debug, PartialEq)]
struct Curves {
    volume: Vec<f64>,
    speed: Vec<f64>,
    high_db: Vec<f64>,
    mid_db: Vec<f64>,
    bass_db: Vec<f64>,
}

/// A server's blend, checked and ready for the mixer.
#[derive(Clone, Debug, PartialEq)]
pub struct CurvePlan {
    pub kind: String,
    pub start_ms: i64,
    pub entry_ms: i64,
    pub overlap_ms: i64,
    step_ms: f64,
    pub high_hz: f64,
    pub mid_hz: f64,
    pub mid_q: f64,
    pub bass_hz: f64,
    pub incoming_high_pass_hz: Option<f64>,
    outgoing: Curves,
    incoming: Curves,
}

/// The EQ one song gets at a moment of the blend, in dB, and the incoming song's high-pass
/// corner when it has one.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct CurveEq {
    pub high_db: f64,
    pub mid_db: f64,
    pub bass_db: f64,
    pub high_pass_hz: Option<f64>,
}

impl ServerTransition {
    /// The blend checked, or `None` when it cannot be played: no length or step, a start or
    /// entry before the song, no volume curves, or a value that is not a number. Values out of
    /// range are held to it.
    pub fn to_plan(&self) -> Option<Arc<CurvePlan>> {
        let finite = |v: f64| v.is_finite();
        if self.start_ms < 0
            || self.entry_ms < 0
            || self.overlap_ms <= 0
            || self.overlap_ms > LONGEST_OVERLAP_MS
            || !finite(self.step_ms)
            || self.step_ms <= 0.0
            || ![self.high_hz, self.mid_hz, self.mid_q, self.bass_hz]
                .into_iter()
                .all(|v| finite(v) && v > 0.0)
            || self.incoming_high_pass_hz.is_some_and(|hz| !finite(hz) || hz <= 0.0)
        {
            return None;
        }
        Some(Arc::new(CurvePlan {
            kind: self.kind.trim().to_string(),
            start_ms: self.start_ms,
            entry_ms: self.entry_ms,
            overlap_ms: self.overlap_ms,
            step_ms: self.step_ms,
            high_hz: self.high_hz,
            mid_hz: self.mid_hz,
            mid_q: self.mid_q,
            bass_hz: self.bass_hz,
            incoming_high_pass_hz: self.incoming_high_pass_hz,
            outgoing: checked(&self.outgoing)?,
            incoming: checked(&self.incoming)?,
        }))
    }
}

fn checked(curves: &ServerCurves) -> Option<Curves> {
    let held = |values: &[f64], low: f64, high: f64| -> Option<Vec<f64>> {
        values.iter().map(|v| v.is_finite().then(|| v.clamp(low, high))).collect()
    };
    if curves.volume.is_empty() {
        return None;
    }
    Some(Curves {
        volume: held(&curves.volume, 0.0, 1.0)?,
        speed: held(&curves.speed, 1.0 - RATE_RANGE, 1.0 + RATE_RANGE)?,
        high_db: held(&curves.high_db, LOWEST_DB, HIGHEST_DB)?,
        mid_db: held(&curves.mid_db, LOWEST_DB, HIGHEST_DB)?,
        bass_db: held(&curves.bass_db, LOWEST_DB, HIGHEST_DB)?,
    })
}

impl CurvePlan {
    /// The plan the player schedules: the server's start, entry and length, no filter sweeps,
    /// tempo matching or bar lock of the engine's own (the curves carry them).
    pub fn transition_plan(&self) -> TransitionPlan {
        // Upstream's fixed crossfade for the rest (no curve weight, sweeps, tempo matching or bar
        // lock of the engine's own: the curves carry them), with the server's times.
        let end_ms = self.start_ms + self.overlap_ms;
        TransitionPlan {
            start_ms: self.start_ms,
            entry_ms: self.entry_ms,
            overlap_ms: self.overlap_ms,
            kind: TransitionKind::Blend,
            reason: format!(
                "server blend ({}) at {} over {}, in at {}",
                if self.kind.is_empty() { "unnamed" } else { &self.kind },
                seconds(self.start_ms),
                seconds(self.overlap_ms),
                seconds(self.entry_ms)
            ),
            ..TransitionPlan::fixed_crossfade(end_ms, self.overlap_ms, "")
        }
    }

    /// The two songs' faders `t` of the way through the blend (0 to 1).
    pub fn gains(&self, t: f64) -> (f64, f64) {
        (self.at(&self.outgoing.volume, t, 1.0), self.at(&self.incoming.volume, t, 1.0))
    }

    /// The incoming song's rate `t` of the way through: its speed against the outgoing song's,
    /// so its beats stay on the outgoing song's while that one plays at its own speed.
    pub fn incoming_rate(&self, t: f64) -> f64 {
        let outgoing = self.at(&self.outgoing.speed, t, 1.0);
        let incoming = self.at(&self.incoming.speed, t, 1.0);
        (incoming / outgoing).clamp(1.0 - RATE_RANGE, 1.0 + RATE_RANGE)
    }

    /// Whether the incoming song's rate moves from 1 at any point.
    pub fn changes_rate(&self) -> bool {
        let points = self.outgoing.speed.len().max(self.incoming.speed.len()).max(2);
        (0..points).any(|i| (self.incoming_rate(i as f64 / (points - 1) as f64) - 1.0).abs() > 1e-4)
    }

    /// The outgoing song's EQ `t` of the way through.
    pub fn outgoing_eq(&self, t: f64) -> CurveEq {
        self.eq(&self.outgoing, t, None)
    }

    /// The incoming song's EQ `t` of the way through. With a high-pass, its corner closes in
    /// from fully open as the bass curve goes down, and the low shelf is left flat.
    pub fn incoming_eq(&self, t: f64) -> CurveEq {
        self.eq(&self.incoming, t, self.incoming_high_pass_hz)
    }

    fn eq(&self, curves: &Curves, t: f64, high_pass: Option<f64>) -> CurveEq {
        let bass_db = self.at(&curves.bass_db, t, 0.0);
        let (bass_db, high_pass_hz) = match high_pass {
            Some(corner) => {
                let closed = (bass_db / CLOSED_BASS_DB).clamp(0.0, 1.0);
                (0.0, Some(OPEN_HIGH_PASS_HZ + (corner - OPEN_HIGH_PASS_HZ).max(0.0) * closed))
            }
            None => (bass_db, None),
        };
        CurveEq {
            high_db: self.at(&curves.high_db, t, 0.0),
            mid_db: self.at(&curves.mid_db, t, 0.0),
            bass_db,
            high_pass_hz,
        }
    }

    /// A curve's value `t` of the way through the blend, joining its points with straight lines;
    /// `rest` for an empty curve, its last point past its end.
    fn at(&self, values: &[f64], t: f64, rest: f64) -> f64 {
        let Some(&last) = values.last() else { return rest };
        let x = t.clamp(0.0, 1.0) * self.overlap_ms as f64 / self.step_ms;
        let i = x.floor() as usize;
        if i + 1 >= values.len() {
            return last;
        }
        let f = x - i as f64;
        values[i] + (values[i + 1] - values[i]) * f
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn curves(volume: Vec<f64>) -> ServerCurves {
        ServerCurves { volume, speed: vec![], high_db: vec![], mid_db: vec![], bass_db: vec![] }
    }

    fn transition() -> ServerTransition {
        ServerTransition {
            kind: "beat_mix".into(),
            start_ms: 200_000,
            entry_ms: 12_000,
            overlap_ms: 8_000,
            step_ms: 2_000.0,
            high_hz: 6_000.0,
            mid_hz: 1_000.0,
            mid_q: 0.7,
            bass_hz: 200.0,
            incoming_high_pass_hz: None,
            outgoing: ServerCurves {
                speed: vec![1.0, 1.0, 1.02, 1.02, 1.02],
                bass_db: vec![0.0, -10.0, -20.0, -30.0, -40.0],
                ..curves(vec![1.0, 0.75, 0.5, 0.25, 0.0])
            },
            incoming: ServerCurves { speed: vec![1.02; 5], ..curves(vec![0.0, 0.25, 0.5, 0.75, 1.0]) },
        }
    }

    #[test]
    fn curves_are_read_between_their_points_and_held_past_their_ends() {
        let plan = transition().to_plan().expect("a plan");
        assert_eq!(plan.gains(0.0), (1.0, 0.0));
        let (out, inn) = plan.gains(0.125);
        assert!((out - 0.875).abs() < 1e-9 && (inn - 0.125).abs() < 1e-9, "{out} {inn}");
        assert_eq!(plan.gains(1.0), (0.0, 1.0));
        assert_eq!(plan.gains(7.0), (0.0, 1.0));
        assert!((plan.outgoing_eq(0.5).bass_db + 20.0).abs() < 1e-9);
        assert_eq!(
            plan.incoming_eq(0.5),
            CurveEq { high_db: 0.0, mid_db: 0.0, bass_db: 0.0, high_pass_hz: None }
        );
    }

    #[test]
    fn the_incoming_rate_is_its_speed_against_the_outgoing_songs() {
        let plan = transition().to_plan().expect("a plan");
        assert!((plan.incoming_rate(0.0) - 1.02).abs() < 1e-9);
        assert!((plan.incoming_rate(1.0) - 1.0).abs() < 1e-9, "both at 1.02: in step");
        assert!(plan.changes_rate());
        let steady = ServerTransition {
            outgoing: curves(vec![1.0, 0.0]),
            incoming: curves(vec![0.0, 1.0]),
            ..transition()
        };
        assert!(!steady.to_plan().expect("a plan").changes_rate());
    }

    #[test]
    fn an_opening_high_pass_takes_the_place_of_the_low_shelf() {
        let plan = ServerTransition {
            incoming_high_pass_hz: Some(400.0),
            incoming: ServerCurves {
                bass_db: vec![-40.0, -30.0, -20.0, -10.0, 0.0],
                ..curves(vec![0.0, 0.25, 0.5, 0.75, 1.0])
            },
            ..transition()
        }
        .to_plan()
        .expect("a plan");
        assert_eq!(plan.incoming_eq(0.0).high_pass_hz, Some(400.0));
        assert_eq!(plan.incoming_eq(0.0).bass_db, 0.0);
        let half = plan.incoming_eq(0.5).high_pass_hz.expect("a corner");
        assert!((half - 210.0).abs() < 1e-6, "{half}");
        assert_eq!(plan.incoming_eq(1.0).high_pass_hz, Some(20.0));
    }

    #[test]
    fn a_plan_that_cannot_be_played_is_refused_and_odd_values_are_held() {
        assert!(ServerTransition { overlap_ms: 0, ..transition() }.to_plan().is_none());
        assert!(ServerTransition { step_ms: 0.0, ..transition() }.to_plan().is_none());
        assert!(ServerTransition { start_ms: -1, ..transition() }.to_plan().is_none());
        assert!(ServerTransition { mid_q: f64::NAN, ..transition() }.to_plan().is_none());
        assert!(ServerTransition { incoming: curves(vec![]), ..transition() }.to_plan().is_none());
        assert!(
            ServerTransition { incoming: curves(vec![0.0, f64::INFINITY]), ..transition() }
                .to_plan()
                .is_none()
        );
        let loud =
            ServerTransition { incoming: curves(vec![0.0, 3.0]), ..transition() }.to_plan().expect("a plan");
        assert_eq!(loud.gains(1.0).1, 1.0, "a fader never goes past full");
        let plan = transition().to_plan().expect("a plan").transition_plan();
        assert_eq!((plan.start_ms, plan.entry_ms, plan.overlap_ms), (200_000, 12_000, 8_000));
        assert_eq!(plan.kind, TransitionKind::Blend);
        assert!(plan.reason.contains("beat_mix"), "{}", plan.reason);
    }
}
