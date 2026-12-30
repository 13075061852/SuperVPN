//! Isolated batch latency, sustained throughput and route-aware address checks.
//! Callers run these synchronous entry points on dedicated workers.
mod failure;
mod http;
mod local_core;
mod network;
mod speed;
#[cfg(test)]
mod tests;

pub use network::NetworkQueue;
pub use speed::run_speed_test;

use failure::Failure;
use http::{Endpoint, Tunnel};
use local_core::{with_core, Probe};
use serde_json::{json, Value};
use std::{
    path::Path,
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        mpsc,
    },
    thread,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

pub fn concurrency(count: usize) -> usize {
    count.min(32)
}

pub fn test_latency(
    nodes: &[Value],
    config: &Value,
    core: &Path,
    cancel: &AtomicBool,
    mut on_change: impl FnMut(&str, Value),
) -> Result<(), String> {
    if nodes.is_empty() || cancel.load(Ordering::Acquire) {
        return Ok(());
    }
    let target = Endpoint::latency()?;
    let mut report = |index: usize, result: Option<Value>| {
        if cancel.load(Ordering::Acquire) {
            return;
        }
        let state = if let Some(mut state) = result {
            state["checkedAt"] = json!(now_ms());
            state
        } else {
            json!({"status":"testing"})
        };
        on_change(nodes[index]["id"].as_str().unwrap_or_default(), state);
    };
    // Only startup can fail the entire batch. Every subsequent outcome belongs
    // to a specific lane, including loss of the child during a request.
    if let Err(error) = with_core(nodes, config, core, cancel, |probe| {
        batch(nodes.len(), probe, &target, &mut report);
    }) {
        for index in 0..nodes.len() {
            if cancel.load(Ordering::Acquire) {
                break;
            }
            report(index, None);
            report(index, Some(error.result()));
        }
    }
    Ok(())
}

fn batch(
    count: usize,
    probe: &Probe,
    target: &Endpoint,
    report: &mut impl FnMut(usize, Option<Value>),
) {
    let cursor = AtomicUsize::new(0);
    thread::scope(|scope| {
        let (tx, rx) = mpsc::channel();
        for _ in 0..concurrency(count) {
            let tx = tx.clone();
            let cursor = &cursor;
            scope.spawn(move || {
                while !probe.cancelled() {
                    let index = cursor.fetch_add(1, Ordering::Relaxed);
                    if index >= count || tx.send((index, None)).is_err() {
                        break;
                    }
                    let measured = if probe.exited() {
                        Err(Failure::Core)
                    } else {
                        Tunnel::new(probe, index, target).latency(Duration::from_secs(6))
                    };
                    if probe.cancelled() {
                        break;
                    }
                    let result =
                        measured.unwrap_or_else(|error| probe.failure(index, error).result());
                    if tx.send((index, Some(result))).is_err() {
                        break;
                    }
                }
            });
        }
        // Serialize renderer updates in send order; a cancelled run never emits
        // an outstanding result over the state of its successor.
        drop(tx);
        for (index, state) in rx {
            if probe.cancelled() {
                break;
            }
            report(index, state);
        }
    });
}
