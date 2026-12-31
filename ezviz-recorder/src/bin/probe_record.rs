//! Standalone CLI probe binary for testing against an EZVIZ camera without Android.
//!
//! Environment variables (no hardcoded URLs or passwords):
//! - `RTSP_URL` (required) — e.g. `rtsp://<ip>:554/h264/ch1/main/av_stream` or `/Streaming/Channels/101`
//! - `RTSP_USER` (optional) — Digest Auth username
//! - `RTSP_PASS` (optional) — camera verification code
//! - `OUT_DIR` (required) — directory for `<YYYY-MM-DD>/<HH-MM-SS>.mp4`
//! - `DURATION_SECS` (optional, default 30) — run duration before clean cooperative stop
//! - `SEGMENT_DURATION_SECS` (optional, default 600)
//! - `UTC_OFFSET` (optional, default `+06:00`)
//! - `RECORD_AUDIO` (optional, default `false`)
//! - `MAX_STORAGE_BYTES` (optional, default `0`)

#![deny(clippy::unwrap_used, clippy::expect_used)]

use std::process::ExitCode;
use std::time::{Duration, Instant};

use ezviz_recorder::config::RecorderConfig;
use ezviz_recorder::engine::{RecorderController, CODE_OK};

fn main() -> ExitCode {
    let config = match RecorderConfig::from_env() {
        Ok(cfg) => cfg,
        Err(err) => {
            eprintln!("config error: {err}");
            return ExitCode::from(1);
        }
    };

    let duration_secs: u64 = match std::env::var("DURATION_SECS") {
        Ok(v) if !v.trim().is_empty() => match v.trim().parse::<u64>() {
            Ok(secs) if secs >= 1 => secs,
            _ => {
                eprintln!("invalid DURATION_SECS '{v}': expected positive integer seconds");
                return ExitCode::from(1);
            }
        },
        _ => 30,
    };

    let ctrl = RecorderController::new();
    let rc = ctrl.start(config);
    if rc != CODE_OK {
        eprintln!("failed to start recorder (code {rc}): {}", ctrl.status_json());
        return ExitCode::from(2);
    }

    let deadline = Instant::now() + Duration::from_secs(duration_secs);
    while Instant::now() < deadline && ctrl.is_running() {
        std::thread::sleep(Duration::from_millis(250));
    }

    let stop_rc = ctrl.stop();
    let metrics = ctrl.probe_metrics();
    let status = ctrl.status_json();

    let resolution = if metrics.width > 0 && metrics.height > 0 {
        format!("{}x{}", metrics.width, metrics.height)
    } else {
        "unknown".to_string()
    };
    let mbps = metrics.measured_mbps();
    let proj_8h = metrics.projected_8h_gb();

    println!("=== probe_record summary ===");
    println!("codec:           {}", if metrics.codec.is_empty() { "unknown" } else { &metrics.codec });
    println!("resolution:      {resolution}");
    println!("video_frames:    {}", metrics.video_frames);
    println!("keyframes:       {}", metrics.keyframes);
    println!("audio_frames:    {} ({})", metrics.audio_frames, if metrics.audio_status.is_empty() { "disabled" } else { &metrics.audio_status });
    println!("measured_mbps:   {mbps:.3}");
    println!("projected_8h_gb: {proj_8h:.3}");
    println!("stop_code:       {stop_rc}");
    println!("status_json:     {status}");

    if stop_rc == CODE_OK {
        ExitCode::SUCCESS
    } else {
        ExitCode::from(3)
    }
}
