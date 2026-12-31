//! Minimal, zero-bloat, crash-safe RTSP-to-fMP4 recording engine for Android (`arm64-v8a`).

#![cfg_attr(not(test), deny(clippy::unwrap_used, clippy::expect_used))]

pub mod config;
pub mod engine;
pub mod jni_api;
pub mod mp4;
pub mod sink;
pub mod state;
pub mod time_path;

// Convenience Rust API matching the JNI contract.
pub use engine::{global_controller, RecorderController};

/// Starts the global recorder engine from JSON config (`0` = ok, non-zero = error code).
pub fn start(config_json: &str) -> i32 {
    global_controller().start_json(config_json)
}

/// Stops the global recorder engine cooperatively (`0` = ok, non-zero = error code).
pub fn stop() -> i32 {
    global_controller().stop()
}

/// Returns status JSON from the global recorder engine.
pub fn get_status_json() -> String {
    global_controller().status_json()
}
