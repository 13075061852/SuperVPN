//! Warm each independent tunnel, then measure completed samples over one
//! shared wall-clock window. Warmup never contributes to bytes or rates.
use super::{http::Direction, with_core, Endpoint, Failure, Probe, Tunnel};
use serde_json::{json, Value};
use std::{
    collections::VecDeque,
    path::Path,
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        mpsc,
    },
    thread,
    time::{Duration, Instant},
};

const LANES: usize = 4;
const WARMUP: usize = 128 * 1024;
const WINDOW: Duration = Duration::from_secs(10);
const MAX_BYTES: u64 = 2 << 30;
const TICK: Duration = Duration::from_millis(250);

fn millis(duration: Duration) -> f64 {
    duration.as_secs_f64() * 1000.
}
fn mbps(bytes: u64, duration: Duration) -> f64 {
    bytes as f64 * 8. / (millis(duration) * 1000.)
}
fn chunk_size(direction: Direction, size: usize, elapsed: Duration) -> usize {
    ((size as f64 / elapsed.as_secs_f64()) as usize).clamp(WARMUP, direction.max_size())
}

struct Sampler(VecDeque<(Duration, u64)>);
impl Sampler {
    fn new() -> Self {
        Self(VecDeque::from([(Duration::ZERO, 0)]))
    }
    fn sample(&mut self, direction: Direction, elapsed: Duration, bytes: u64) -> Value {
        self.0.push_back((elapsed, bytes));
        while self.0.len() > 2 && self.0[1].0 + Duration::from_secs(1) <= elapsed {
            self.0.pop_front();
        }
        let (since, prior) = self.0[0];
        let window = elapsed - since;
        json!({"transferred":bytes,"live":{"direction":direction.key(),"bytes":bytes,"mbps":mbps(bytes-prior,window),"windowMs":millis(window)}})
    }
}

struct Lane<'a> {
    session: Tunnel<'a>,
    size: usize,
}
struct Phase {
    direction: Direction,
    started: Instant,
    duration: Duration,
    remaining: AtomicU64,
    live: AtomicU64,
}
#[derive(Default)]
struct Totals {
    bytes: u64,
    samples: u64,
    error: Option<Failure>,
}
impl Phase {
    fn measure(&self, probe: &Probe, mut lane: Lane) -> Totals {
        let mut result = Totals::default();
        while !probe.stopped() {
            let elapsed = self.started.elapsed();
            if elapsed >= self.duration {
                break;
            }
            // Reserve before sending, so concurrent lanes cannot overshoot.
            let available = self
                .remaining
                .update(Ordering::Relaxed, Ordering::Relaxed, |left| {
                    left.saturating_sub(lane.size as u64)
                });
            let size = available.min(lane.size as u64) as usize;
            if size == 0 {
                break;
            }
            let timeout = (self.duration - elapsed + Duration::from_secs(2))
                .clamp(Duration::from_millis(500), Duration::from_secs(10));
            let sample = lane
                .session
                .transfer(self.direction, size, timeout, |count| {
                    self.live.fetch_add(count as u64, Ordering::Relaxed);
                });
            match sample {
                Ok(elapsed) => {
                    result.bytes += size as u64;
                    result.samples += 1;
                    lane.size = chunk_size(self.direction, size, elapsed);
                }
                Err(error) => {
                    result.error = Some(error);
                    break;
                }
            }
        }
        result
    }
}

pub(super) fn sustained(
    probe: &Probe,
    target: &Endpoint,
    direction: Direction,
    duration: Duration,
    limit: u64,
    update: &mut impl FnMut(Value),
) -> Result<Value, Failure> {
    let name = direction.key();
    update(json!({"phase":format!("warmup-{name}"),"transferred":0,"live":null}));
    let mut first_error = None;
    let mut ready = Vec::new();
    thread::scope(|scope| {
        let (tx, rx) = mpsc::channel();
        for _ in 0..LANES {
            let tx = tx.clone();
            scope.spawn(move || {
                if probe.stopped() {
                    return;
                }
                let mut session = Tunnel::new(probe, 0, target);
                let warm = session.transfer(direction, WARMUP, Duration::from_secs(8), |_| {});
                let _ = tx.send(warm.map(|elapsed| Lane {
                    session,
                    size: chunk_size(direction, WARMUP, elapsed),
                }));
            });
        }
        drop(tx);
        for lane in rx {
            match lane {
                Ok(lane) => ready.push(lane),
                Err(error) => {
                    first_error.get_or_insert(error);
                }
            }
        }
    });
    if probe.stopped() {
        return Err(Failure::Core);
    }
    if ready.is_empty() {
        return Err(first_error.unwrap_or(Failure::Reset));
    }
    update(json!({"phase":name,"live":null}));
    let connections = ready.len();
    let phase = Phase {
        direction,
        started: Instant::now(),
        duration,
        remaining: AtomicU64::new(limit),
        live: AtomicU64::new(0),
    };
    let mut sampler = Sampler::new();
    let mut bytes = 0;
    let mut samples = 0;
    thread::scope(|scope| {
        let (tx, rx) = mpsc::channel();
        let phase = &phase;
        for lane in ready {
            let tx = tx.clone();
            scope.spawn(move || {
                let _ = tx.send(phase.measure(probe, lane));
            });
        }
        drop(tx);
        let mut next = phase.started + TICK;
        loop {
            match rx.recv_timeout(next.saturating_duration_since(Instant::now())) {
                Ok(report) => {
                    bytes += report.bytes;
                    samples += report.samples;
                    first_error = first_error.or(report.error);
                }
                Err(mpsc::RecvTimeoutError::Timeout) => {
                    if probe.stopped() {
                        break;
                    }
                    update(sampler.sample(
                        direction,
                        phase.started.elapsed(),
                        phase.live.load(Ordering::Relaxed),
                    ));
                    next = Instant::now() + TICK;
                }
                Err(mpsc::RecvTimeoutError::Disconnected) => break,
            }
        }
    });
    if probe.stopped() {
        return Err(Failure::Core);
    }
    if samples == 0 {
        return Err(first_error.unwrap_or(Failure::Timeout));
    }
    let elapsed = phase.started.elapsed();
    let mut result = json!({"status":"ok","bytes":bytes,"durationMs":millis(elapsed),
        "samples":samples,"connections":connections,"mbps":mbps(bytes,elapsed)});
    if let Some(error) = first_error {
        result["status"] = json!("partial");
        result["warning"] = probe.failure(0, error).result()["reason"].clone();
    }
    Ok(result)
}

pub fn run_speed_test(
    node: &Value,
    config: &Value,
    core: &Path,
    cancel: &AtomicBool,
    mut on_update: impl FnMut(Value),
) -> Result<(), String> {
    if cancel.load(Ordering::Acquire) {
        return Ok(());
    }
    let latency_target = Endpoint::latency()?;
    let target = Endpoint::throughput()?;
    let mut update = |patch| {
        if !cancel.load(Ordering::Acquire) {
            on_update(patch)
        }
    };
    let outcome = with_core(std::slice::from_ref(node), config, core, cancel, |probe| {
        update(json!({"phase":"latency"}));
        let measured = Tunnel::new(probe, 0, &latency_target).latency(Duration::from_secs(8));
        if probe.cancelled() {
            return;
        }
        let latency = match measured {
            Ok(value) => value,
            Err(error) => {
                update(json!({"phase":"error","error":probe.failure(0,error).result()["reason"]}));
                return;
            }
        };
        update(json!({"latency":latency,"phase":"download","transferred":0}));
        let mut partial = false;
        for direction in [Direction::Download, Direction::Upload] {
            if probe.stopped() {
                update(
                    json!({"phase":"error","error":Failure::Core.result()["reason"],"live":null}),
                );
                return;
            }
            let measured = sustained(probe, &target, direction, WINDOW, MAX_BYTES, &mut update);
            if probe.cancelled() {
                return;
            }
            let result = measured.unwrap_or_else(|error| probe.failure(0, error).result());
            partial |= result["status"] != "ok";
            update(json!({(direction.key()):result,"live":null}));
        }
        update(json!({"phase":if partial {"partial"}else{"done"}}));
    });
    if let Err(error) = outcome {
        update(json!({"phase":"error","error":error.result()["reason"]}));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn wall_rate_sampling_decays_on_stall() {
        let mut sampler = Sampler::new();
        let sample = |s: &mut Sampler, ms| {
            s.sample(Direction::Download, Duration::from_millis(ms), 1_000_000)
        };
        assert_eq!(sample(&mut sampler, 250)["live"]["mbps"], 32.);
        for ms in [500, 750, 1000] {
            sample(&mut sampler, ms);
        }
        assert_eq!(sample(&mut sampler, 1250)["live"]["mbps"], 0.);
        assert_eq!(
            chunk_size(Direction::Upload, WARMUP, Duration::from_millis(1)),
            4 << 20
        );
        assert_eq!(
            chunk_size(Direction::Download, WARMUP, Duration::from_secs(8)),
            WARMUP
        );
    }
}
