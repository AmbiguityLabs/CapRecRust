//! Explicit recording engine state machine, backoff schedule, metrics snapshot, and
//! 32-entry in-memory ring buffer (zero disk log spam).

use std::collections::VecDeque;
use std::fmt;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde::Serialize;

/// Maximum number of status/error events retained in RAM.
pub const EVENT_RING_CAPACITY: usize = 32;

/// Exponential backoff ladder required by spec: 1s -> 2s -> 5s -> 15s -> 30s.
pub const BACKOFF_LADDER_SECS: [u64; 5] = [1, 2, 5, 15, 30];

/// Sustained healthy recording duration after which backoff resets to step 0.
pub const HEALTHY_RESET_SECS: u64 = 60;

/// Explicit engine lifecycle states:
/// `IDLE -> CONNECTING -> RECORDING -> BACKOFF_WAIT -> STOPPING -> IDLE`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum EngineState {
    Idle,
    Connecting,
    Recording,
    BackoffWait,
    Stopping,
}

impl EngineState {
    /// Returns the uppercase wire string used in status JSON.
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Idle => "IDLE",
            Self::Connecting => "CONNECTING",
            Self::Recording => "RECORDING",
            Self::BackoffWait => "BACKOFF_WAIT",
            Self::Stopping => "STOPPING",
        }
    }

    /// Validates whether a transition from `self` to `next` is legal.
    pub fn can_transition_to(self, next: Self) -> bool {
        matches!(
            (self, next),
            (Self::Idle, Self::Connecting)
                | (Self::Connecting, Self::Recording)
                | (Self::Connecting, Self::BackoffWait)
                | (Self::Connecting, Self::Stopping)
                | (Self::Recording, Self::BackoffWait)
                | (Self::Recording, Self::Stopping)
                | (Self::BackoffWait, Self::Connecting)
                | (Self::BackoffWait, Self::Stopping)
                | (Self::Stopping, Self::Idle)
        )
    }
}

impl fmt::Display for EngineState {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

/// Tracks exponential backoff step along `1s -> 2s -> 5s -> 15s -> 30s`.
#[derive(Debug, Default, Clone)]
pub struct BackoffSchedule {
    attempt: usize,
}

impl BackoffSchedule {
    pub fn new() -> Self {
        Self { attempt: 0 }
    }

    /// Returns the current backoff delay and advances the ladder (clamped at 30s).
    pub fn next_delay(&mut self) -> Duration {
        let idx = self.attempt.min(BACKOFF_LADDER_SECS.len() - 1);
        let secs = BACKOFF_LADDER_SECS[idx];
        if self.attempt + 1 < BACKOFF_LADDER_SECS.len() {
            self.attempt += 1;
        }
        Duration::from_secs(secs)
    }

    /// Returns the current attempt index (0-based, capped at last ladder index).
    pub fn attempt(&self) -> usize {
        self.attempt
    }

    /// Resets the ladder back to `1s` after sustained healthy recording.
    pub fn reset(&mut self) {
        self.attempt = 0;
    }

    /// Resets the ladder if healthy recording has lasted at least `HEALTHY_RESET_SECS`.
    pub fn maybe_reset_after(&mut self, healthy_elapsed: Duration) -> bool {
        if self.attempt > 0 && healthy_elapsed >= Duration::from_secs(HEALTHY_RESET_SECS) {
            self.reset();
            return true;
        }
        false
    }
}

/// Single event entry in the bounded in-memory ring buffer.
#[derive(Debug, Clone, Serialize)]
pub struct StatusEvent {
    pub unix_secs: i64,
    pub state: EngineState,
    pub message: String,
}

/// Fixed-capacity ring buffer keeping only the most recent 32 events in RAM.
#[derive(Debug)]
pub struct EventRing {
    capacity: usize,
    buf: VecDeque<StatusEvent>,
}

impl EventRing {
    pub fn new(capacity: usize) -> Self {
        Self {
            capacity,
            buf: VecDeque::with_capacity(capacity),
        }
    }

    pub fn push(&mut self, event: StatusEvent) {
        if self.capacity == 0 {
            return;
        }
        if self.buf.len() == self.capacity {
            let _ = self.buf.pop_front();
        }
        self.buf.push_back(event);
    }

    pub fn snapshot(&self) -> Vec<StatusEvent> {
        self.buf.iter().cloned().collect()
    }

    pub fn len(&self) -> usize {
        self.buf.len()
    }

    pub fn is_empty(&self) -> bool {
        self.buf.is_empty()
    }
}

/// JSON status payload returned by `get_status_json()`.
#[derive(Debug, Clone, Serialize)]
pub struct StatusSnapshot {
    pub state: EngineState,
    pub codec: String,
    pub bytes_written: u64,
    pub active_file: String,
    pub segments_completed: u64,
    pub reconnect_count: u64,
    pub last_error: String,
    pub uptime_secs: u64,
    pub events: Vec<StatusEvent>,
}

#[derive(Debug)]
struct InnerStatus {
    state: EngineState,
    codec: String,
    bytes_written: u64,
    active_file: String,
    segments_completed: u64,
    reconnect_count: u64,
    last_error: String,
    started_at: Option<Instant>,
    events: EventRing,
}

/// Thread-safe shared state container updated by the single-threaded recording loop
/// and read by JNI `get_status_json()` / CLI telemetry.
#[derive(Debug, Clone)]
pub struct SharedStatus {
    inner: Arc<Mutex<InnerStatus>>,
}

impl Default for SharedStatus {
    fn default() -> Self {
        Self::new()
    }
}

impl SharedStatus {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(Mutex::new(InnerStatus {
                state: EngineState::Idle,
                codec: String::new(),
                bytes_written: 0,
                active_file: String::new(),
                segments_completed: 0,
                reconnect_count: 0,
                last_error: String::new(),
                started_at: None,
                events: EventRing::new(EVENT_RING_CAPACITY),
            })),
        }
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, InnerStatus> {
        match self.inner.lock() {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        }
    }

    pub fn mark_session_started(&self) {
        let mut s = self.lock();
        s.started_at = Some(Instant::now());
        s.bytes_written = 0;
        s.segments_completed = 0;
        s.reconnect_count = 0;
        s.last_error.clear();
        s.codec.clear();
        s.active_file.clear();
    }

    pub fn state(&self) -> EngineState {
        self.lock().state
    }

    /// Transitions the state machine, returning `false` if the transition is invalid.
    pub fn transition(&self, next: EngineState, msg: impl Into<String>) -> bool {
        let mut s = self.lock();
        let current = s.state;
        if current != next && !current.can_transition_to(next) {
            let text = msg.into();
            s.events.push(StatusEvent {
                unix_secs: crate::time_path::now_unix_secs(),
                state: current,
                message: format!("rejected transition {current} -> {next}: {text}"),
            });
            return false;
        }
        s.state = next;
        if next == EngineState::Idle {
            s.started_at = None;
            s.active_file.clear();
        }
        s.events.push(StatusEvent {
            unix_secs: crate::time_path::now_unix_secs(),
            state: next,
            message: msg.into(),
        });
        true
    }

    pub fn record_event(&self, message: impl Into<String>) {
        let mut s = self.lock();
        let st = s.state;
        s.events.push(StatusEvent {
            unix_secs: crate::time_path::now_unix_secs(),
            state: st,
            message: message.into(),
        });
    }

    pub fn set_codec(&self, codec: impl Into<String>) {
        self.lock().codec = codec.into();
    }

    pub fn set_active_file(&self, path: impl Into<String>) {
        self.lock().active_file = path.into();
    }

    pub fn add_bytes(&self, bytes: u64) {
        let mut s = self.lock();
        s.bytes_written = s.bytes_written.saturating_add(bytes);
    }

    pub fn increment_segments_completed(&self) {
        let mut s = self.lock();
        s.segments_completed = s.segments_completed.saturating_add(1);
    }

    pub fn increment_reconnects(&self) {
        let mut s = self.lock();
        s.reconnect_count = s.reconnect_count.saturating_add(1);
    }

    pub fn set_last_error(&self, err: impl Into<String>) {
        let mut s = self.lock();
        let msg = err.into();
        let st = s.state;
        s.last_error = msg.clone();
        s.events.push(StatusEvent {
            unix_secs: crate::time_path::now_unix_secs(),
            state: st,
            message: msg,
        });
    }

    pub fn snapshot(&self) -> StatusSnapshot {
        let s = self.lock();
        let uptime_secs = if s.state == EngineState::Idle {
            0
        } else {
            s.started_at.map(|t| t.elapsed().as_secs()).unwrap_or(0)
        };
        StatusSnapshot {
            state: s.state,
            codec: s.codec.clone(),
            bytes_written: s.bytes_written,
            active_file: s.active_file.clone(),
            segments_completed: s.segments_completed,
            reconnect_count: s.reconnect_count,
            last_error: s.last_error.clone(),
            uptime_secs,
            events: s.events.snapshot(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn valid_and_invalid_state_transitions() {
        assert!(EngineState::Idle.can_transition_to(EngineState::Connecting));
        assert!(EngineState::Connecting.can_transition_to(EngineState::Recording));
        assert!(EngineState::Connecting.can_transition_to(EngineState::BackoffWait));
        assert!(EngineState::Connecting.can_transition_to(EngineState::Stopping));
        assert!(EngineState::Recording.can_transition_to(EngineState::BackoffWait));
        assert!(EngineState::Recording.can_transition_to(EngineState::Stopping));
        assert!(EngineState::BackoffWait.can_transition_to(EngineState::Connecting));
        assert!(EngineState::BackoffWait.can_transition_to(EngineState::Stopping));
        assert!(EngineState::Stopping.can_transition_to(EngineState::Idle));

        // Disallowed jumps
        assert!(!EngineState::Idle.can_transition_to(EngineState::Recording));
        assert!(!EngineState::Idle.can_transition_to(EngineState::BackoffWait));
        assert!(!EngineState::Recording.can_transition_to(EngineState::Idle));
        assert!(!EngineState::Connecting.can_transition_to(EngineState::Idle));
        assert!(!EngineState::BackoffWait.can_transition_to(EngineState::Recording));
        assert!(!EngineState::Stopping.can_transition_to(EngineState::Recording));

        let status = SharedStatus::new();
        assert_eq!(status.state(), EngineState::Idle);
        assert!(!status.transition(EngineState::Recording, "illegal"));
        assert_eq!(status.state(), EngineState::Idle);
        assert!(status.transition(EngineState::Connecting, "dial"));
        assert!(status.transition(EngineState::Recording, "streaming"));
        assert!(status.transition(EngineState::BackoffWait, "timeout"));
        assert!(status.transition(EngineState::Connecting, "retry"));
        assert!(status.transition(EngineState::Stopping, "stop requested"));
        assert!(status.transition(EngineState::Idle, "stopped"));
    }

    #[test]
    fn backoff_ladder_progression_and_reset() {
        let mut backoff = BackoffSchedule::new();
        assert_eq!(backoff.next_delay(), Duration::from_secs(1));
        assert_eq!(backoff.next_delay(), Duration::from_secs(2));
        assert_eq!(backoff.next_delay(), Duration::from_secs(5));
        assert_eq!(backoff.next_delay(), Duration::from_secs(15));
        assert_eq!(backoff.next_delay(), Duration::from_secs(30));
        assert_eq!(backoff.next_delay(), Duration::from_secs(30));

        assert!(!backoff.maybe_reset_after(Duration::from_secs(59)));
        assert_eq!(backoff.attempt(), 4);
        assert!(backoff.maybe_reset_after(Duration::from_secs(60)));
        assert_eq!(backoff.attempt(), 0);
        assert_eq!(backoff.next_delay(), Duration::from_secs(1));
    }

    #[test]
    fn ring_buffer_caps_at_32_events() {
        let mut ring = EventRing::new(EVENT_RING_CAPACITY);
        for i in 0..50 {
            ring.push(StatusEvent {
                unix_secs: i,
                state: EngineState::Recording,
                message: format!("ev-{i}"),
            });
        }
        assert_eq!(ring.len(), 32);
        let snap = ring.snapshot();
        assert_eq!(snap[0].message, "ev-18");
        assert_eq!(snap[31].message, "ev-49");
    }
}
