//! Cooperative RTSP-over-TCP recording engine backed by a single-threaded Tokio runtime.

use std::num::NonZeroU32;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use futures::StreamExt;
use retina::client::{
    Credentials, InitialTimestampPolicy, PlayOptions, ReceiverReportPolicy, Session, SessionGroup,
    SessionOptions, SetupOptions, StreamDirection, TcpTransportOptions, TeardownPolicy, Transport,
};
use retina::codec::{CodecItem, FrameFormat, ParametersRef};
use tokio::sync::watch;

use crate::config::{redact_url_userinfo, RecorderConfig};
use crate::mp4::{AudioTrackConfig, Fmp4Muxer, VideoTrackConfig};
use crate::sink::{LocalFileSink, Sink};
use crate::state::{BackoffSchedule, EngineState, SharedStatus};
use crate::time_path::{now_unix_secs, should_rotate_segment};

/// Return codes for the JNI / controller contract.
pub const CODE_OK: i32 = 0;
pub const CODE_INVALID_CONFIG: i32 = 1;
pub const CODE_ALREADY_RUNNING: i32 = 2;
pub const CODE_SPAWN_FAILED: i32 = 3;
pub const CODE_NOT_RUNNING: i32 = 4;
pub const CODE_STOP_TIMEOUT: i32 = 5;
pub const CODE_JNI_ERROR: i32 = 6;
pub const CODE_PANIC: i32 = -1;

/// Maximum time to wait for a cooperative stop before returning `CODE_STOP_TIMEOUT`.
const STOP_JOIN_TIMEOUT: Duration = Duration::from_secs(2);
/// Maximum time allowed for polite RTSP TEARDOWN on close/stop.
const TEARDOWN_WAIT_TIMEOUT: Duration = Duration::from_millis(400);
/// Bound on incoming RTSP control message headers/bodies (SDP responses are a few KiB).
const MAX_RTSP_MESSAGE_BYTES: usize = 256 * 1024;
/// Maximum forward RTP timestamp jump tolerated before retina flags an error.
const MAX_RTP_JUMP_SECS: u32 = 10;

/// Additional stream statistics surfaced to the standalone `probe_record` CLI.
#[derive(Debug, Default, Clone)]
pub struct ProbeMetrics {
    pub codec: String,
    pub width: u32,
    pub height: u32,
    pub keyframes: u64,
    pub video_frames: u64,
    pub audio_frames: u64,
    pub media_bytes: u64,
    pub first_frame_at: Option<Instant>,
    pub last_frame_at: Option<Instant>,
    pub audio_status: String,
}

impl ProbeMetrics {
    /// Computes measured bitrate in Mbps over the active media span (if >= 0.1s).
    pub fn measured_mbps(&self) -> f64 {
        let (Some(start), Some(end)) = (self.first_frame_at, self.last_frame_at) else {
            return 0.0;
        };
        let elapsed = end.saturating_duration_since(start).as_secs_f64();
        if elapsed < 0.1 {
            return 0.0;
        }
        ((self.media_bytes as f64) * 8.0) / (elapsed * 1_000_000.0)
    }

    /// Projects storage size in decimal GB (10^9 bytes) for 8 continuous hours at measured Mbps.
    pub fn projected_8h_gb(&self) -> f64 {
        let mbps = self.measured_mbps();
        // Mbps * 1_000_000 / 8 bytes/sec * 28_800 sec / 1_000_000_000 bytes/GB = Mbps * 3.6
        mbps * 3.6
    }
}

#[derive(Default)]
struct RunningHandle {
    stop_flag: Option<Arc<AtomicBool>>,
    stop_tx: Option<watch::Sender<bool>>,
    done_rx: Option<std::sync::mpsc::Receiver<()>>,
    join: Option<JoinHandle<()>>,
}

/// Process-global controller wrapped by JNI entry points and usable directly from Rust/CLI.
pub struct RecorderController {
    status: SharedStatus,
    probe: Arc<Mutex<ProbeMetrics>>,
    handle: Mutex<RunningHandle>,
}

impl Default for RecorderController {
    fn default() -> Self {
        Self::new()
    }
}

impl RecorderController {
    pub fn new() -> Self {
        Self {
            status: SharedStatus::new(),
            probe: Arc::new(Mutex::new(ProbeMetrics::default())),
            handle: Mutex::new(RunningHandle::default()),
        }
    }

    fn lock_handle(&self) -> std::sync::MutexGuard<'_, RunningHandle> {
        match self.handle.lock() {
            Ok(g) => g,
            Err(p) => p.into_inner(),
        }
    }

    fn lock_probe(&self) -> std::sync::MutexGuard<'_, ProbeMetrics> {
        match self.probe.lock() {
            Ok(g) => g,
            Err(p) => p.into_inner(),
        }
    }

    /// Starts the recording engine from a validated JSON configuration string.
    pub fn start_json(&self, config_json: &str) -> i32 {
        let cfg = match RecorderConfig::from_json(config_json) {
            Ok(c) => c,
            Err(err) => {
                self.status.set_last_error(err);
                return CODE_INVALID_CONFIG;
            }
        };
        self.start(cfg)
    }

    /// Starts the recording engine using the provided configuration.
    pub fn start(&self, config: RecorderConfig) -> i32 {
        if let Err(err) = config.validate() {
            self.status.set_last_error(err);
            return CODE_INVALID_CONFIG;
        }

        let mut slot = self.lock_handle();
        if let Some(join) = slot.join.as_ref() {
            if !join.is_finished() {
                return CODE_ALREADY_RUNNING;
            }
            if let Some(finished) = slot.join.take() {
                let _ = finished.join();
            }
        }

        let stop_flag = Arc::new(AtomicBool::new(false));
        let (stop_tx, stop_rx) = watch::channel(false);
        let (done_tx, done_rx) = std::sync::mpsc::channel();

        self.status.mark_session_started();
        *self.lock_probe() = ProbeMetrics::default();

        let status = self.status.clone();
        let probe = Arc::clone(&self.probe);
        let flag_for_thread = Arc::clone(&stop_flag);

        let spawned = thread::Builder::new()
            .name("ezviz-rtsp".to_string())
            .spawn(move || {
                let mut sink = LocalFileSink::new(
                    config.output_dir.clone(),
                    config.utc_offset_minutes,
                    config.max_storage_bytes,
                );
                run_worker_thread(config, &mut sink, status, probe, flag_for_thread, stop_rx);
                let _ = done_tx.send(());
            });

        match spawned {
            Ok(join) => {
                slot.stop_flag = Some(stop_flag);
                slot.stop_tx = Some(stop_tx);
                slot.done_rx = Some(done_rx);
                slot.join = Some(join);
                CODE_OK
            }
            Err(err) => {
                self.status
                    .set_last_error(format!("failed to spawn worker thread: {err}"));
                CODE_SPAWN_FAILED
            }
        }
    }

    /// Requests cooperative stop and waits up to 2 seconds for clean flush and shutdown.
    pub fn stop(&self) -> i32 {
        let (stop_flag, stop_tx, done_rx, has_join) = {
            let mut slot = self.lock_handle();
            if slot.join.is_none() && slot.stop_flag.is_none() {
                return CODE_NOT_RUNNING;
            }
            let flag = slot.stop_flag.clone();
            let tx = slot.stop_tx.clone();
            let rx = slot.done_rx.take();
            let has_join = slot.join.is_some();
            (flag, tx, rx, has_join)
        };

        if let Some(flag) = stop_flag {
            flag.store(true, Ordering::Release);
        }
        if let Some(tx) = stop_tx {
            let _ = tx.send(true);
        }

        if let Some(rx) = done_rx {
            match rx.recv_timeout(STOP_JOIN_TIMEOUT) {
                Ok(()) | Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => {
                    let handle = {
                        let mut slot = self.lock_handle();
                        slot.stop_flag = None;
                        slot.stop_tx = None;
                        slot.done_rx = None;
                        slot.join.take()
                    };
                    if let Some(h) = handle {
                        let _ = h.join();
                    }
                    CODE_OK
                }
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {
                    // Keep `join` and `done_rx` intact while the old worker is still alive
                    // so a subsequent `start()` cannot spawn a concurrent second engine.
                    let finished_handle = {
                        let mut slot = self.lock_handle();
                        if slot.join.as_ref().is_some_and(|j| j.is_finished()) {
                            slot.stop_flag = None;
                            slot.stop_tx = None;
                            slot.done_rx = None;
                            slot.join.take()
                        } else {
                            slot.done_rx = Some(rx);
                            None
                        }
                    };
                    if let Some(h) = finished_handle {
                        let _ = h.join();
                        return CODE_OK;
                    }
                    self.status
                        .set_last_error("stop timed out waiting for worker shutdown");
                    CODE_STOP_TIMEOUT
                }
            }
        } else if has_join {
            // Another stop() call is currently waiting on shutdown; clean up if already exited.
            let finished_handle = {
                let mut slot = self.lock_handle();
                if slot.join.as_ref().is_some_and(|j| j.is_finished()) {
                    slot.stop_flag = None;
                    slot.stop_tx = None;
                    slot.join.take()
                } else {
                    None
                }
            };
            if let Some(h) = finished_handle {
                let _ = h.join();
                CODE_OK
            } else {
                CODE_STOP_TIMEOUT
            }
        } else {
            let mut slot = self.lock_handle();
            slot.stop_flag = None;
            slot.stop_tx = None;
            CODE_OK
        }
    }

    /// Returns the JSON status snapshot required by JNI `get_status_json()`.
    pub fn status_json(&self) -> String {
        let snap = self.status.snapshot();
        serde_json::to_string(&snap).unwrap_or_else(|e| {
            format!(
                r#"{{"state":"IDLE","codec":"","bytes_written":0,"active_file":"","segments_completed":0,"reconnect_count":0,"last_error":"status serialization failed: {}","uptime_secs":0,"events":[]}}"#,
                e.to_string().replace('"', "'")
            )
        })
    }

    /// Records an error into `last_error` and the 32-entry RAM ring buffer.
    pub fn record_error(&self, err: impl Into<String>) {
        self.status.set_last_error(err);
    }

    /// Returns a snapshot of probe metrics (used by `probe_record`).
    pub fn probe_metrics(&self) -> ProbeMetrics {
        self.lock_probe().clone()
    }

    /// Returns `true` if the worker thread is still running.
    pub fn is_running(&self) -> bool {
        let slot = self.lock_handle();
        slot.join.as_ref().is_some_and(|j| !j.is_finished())
    }
}

/// Returns the process-global singleton controller used by Android JNI.
pub fn global_controller() -> &'static RecorderController {
    static INSTANCE: OnceLock<RecorderController> = OnceLock::new();
    INSTANCE.get_or_init(RecorderController::new)
}

fn run_worker_thread<S: Sink>(
    config: RecorderConfig,
    sink: &mut S,
    status: SharedStatus,
    probe: Arc<Mutex<ProbeMetrics>>,
    stop_flag: Arc<AtomicBool>,
    mut stop_rx: watch::Receiver<bool>,
) {
    let rt = match tokio::runtime::Builder::new_current_thread()
        .enable_io()
        .enable_time()
        .build()
    {
        Ok(rt) => rt,
        Err(err) => {
            status.set_last_error(format!("failed to create tokio runtime: {err}"));
            return;
        }
    };

    rt.block_on(async move {
        let mut backoff = BackoffSchedule::new();
        status.record_event(format!(
            "engine starting for {}",
            redact_url_userinfo(&config.rtsp_url)
        ));

        loop {
            if is_stopped(&stop_flag, &stop_rx) {
                break;
            }

            status.transition(EngineState::Connecting, "connecting via RTSP TCP interleaved");

            let session_result = run_single_session(
                &config,
                sink,
                &status,
                &probe,
                &stop_flag,
                &mut stop_rx,
                &mut backoff,
            )
            .await;

            // Ensure sink is always closed cleanly if a session ended unexpectedly.
            if sink.active_id().is_some() {
                if let Err(e) = sink.close_segment() {
                    status.set_last_error(format!("segment close error: {e}"));
                } else {
                    status.increment_segments_completed();
                }
            }

            if is_stopped(&stop_flag, &stop_rx) {
                break;
            }

            match session_result {
                Ok(()) => {
                    // Clean exit without stop flag usually means server closed cleanly; reconnect.
                    status.increment_reconnects();
                    status.set_last_error("stream ended; reconnecting");
                }
                Err(err) => {
                    status.increment_reconnects();
                    status.set_last_error(err);
                }
            }

            let delay = backoff.next_delay();
            status.transition(
                EngineState::BackoffWait,
                format!("waiting {}s before reconnect", delay.as_secs()),
            );

            tokio::select! {
                biased;
                _ = wait_for_stop(&stop_flag, &mut stop_rx) => {
                    break;
                }
                _ = tokio::time::sleep(delay) => {}
            }
        }

        if status.state() != EngineState::Idle {
            status.transition(EngineState::Stopping, "stopping recorder engine");
            if sink.active_id().is_some() {
                if let Err(e) = sink.close_segment() {
                    status.set_last_error(format!("final segment close error: {e}"));
                } else {
                    status.increment_segments_completed();
                }
            }
            status.transition(EngineState::Idle, "engine stopped cleanly");
        }
    });
}

fn is_stopped(stop_flag: &AtomicBool, stop_rx: &watch::Receiver<bool>) -> bool {
    stop_flag.load(Ordering::Acquire) || *stop_rx.borrow()
}

async fn wait_for_stop(stop_flag: &AtomicBool, stop_rx: &mut watch::Receiver<bool>) {
    if is_stopped(stop_flag, stop_rx) {
        return;
    }
    while stop_rx.changed().await.is_ok() {
        if is_stopped(stop_flag, stop_rx) {
            return;
        }
    }
}

/// Runs a single RTSP TCP-interleaved session until stop, EOF, timeout, or protocol error.
async fn run_single_session<S: Sink>(
    config: &RecorderConfig,
    sink: &mut S,
    status: &SharedStatus,
    probe: &Arc<Mutex<ProbeMetrics>>,
    stop_flag: &AtomicBool,
    stop_rx: &mut watch::Receiver<bool>,
    backoff: &mut BackoffSchedule,
) -> Result<(), String> {
    let (url, creds_opt) = config.parsed_url_and_credentials()?;
    let read_timeout = Duration::from_secs(config.read_timeout_secs);
    let session_group = Arc::new(SessionGroup::default());

    let mut session_opts = SessionOptions::default()
        .session_group(Arc::clone(&session_group))
        .teardown(TeardownPolicy::Auto)
        .max_message_size(MAX_RTSP_MESSAGE_BYTES)
        .receiver_reports(ReceiverReportPolicy::Always);

    if let Some((username, password)) = creds_opt {
        session_opts = session_opts.creds(Some(Credentials { username, password }));
    }

    // Android network binding note:
    // retina 0.4.23 exposes `SessionOptions::bind(Option<IpAddr>)` for source-IP binding,
    // but does NOT expose a pre-connect raw socket fd hook for `Network.bindSocket(fd)`.
    // On Android, bind the process/app to the camera Wi-Fi `Network` from Kotlin before
    // invoking `start(...)`, or patch `retina`'s `Connection::connect_bound` to invoke a
    // `bind_fd_protect` callback if per-socket binding alongside mobile data is required.

    let mut described = tokio::select! {
        biased;
        _ = wait_for_stop(stop_flag, stop_rx) => return Ok(()),
        res = tokio::time::timeout(read_timeout, Session::describe(url, session_opts)) => {
            match res {
                Ok(Ok(s)) => s,
                Ok(Err(e)) => return Err(format!("RTSP DESCRIBE failed: {e}")),
                Err(_) => return Err(format!("RTSP DESCRIBE timed out after {}s", config.read_timeout_secs)),
            }
        }
    };

    // Detect H.264 / H.265 video track dynamically from SDP.
    let video_idx = described
        .streams()
        .iter()
        .position(|s| {
            s.direction() == StreamDirection::Receiving
                && s.media().eq_ignore_ascii_case("video")
                && (s.encoding_name().eq_ignore_ascii_case("h264")
                    || s.encoding_name().eq_ignore_ascii_case("h265"))
        })
        .ok_or_else(|| "no supported receiving H.264/H.265 video stream found in SDP".to_string())?;

    let video_encoding = described.streams()[video_idx].encoding_name().to_string();
    let mut active_codec_label = video_encoding.clone();
    let video_clock_rate = described.streams()[video_idx].clock_rate_hz();
    let video_nominal_fps = described.streams()[video_idx].framerate();
    status.set_codec(&video_encoding);

    // Optional AAC audio track (stream-copy only; non-AAC like G.711 is skipped without transcoding).
    let mut audio_idx: Option<usize> = None;
    let mut audio_clock_rate: Option<u32> = None;
    if config.record_audio {
        if let Some(idx) = described.streams().iter().position(|s| {
            s.direction() == StreamDirection::Receiving
                && s.media().eq_ignore_ascii_case("audio")
                && s.encoding_name().eq_ignore_ascii_case("mpeg4-generic")
        }) {
            audio_idx = Some(idx);
            audio_clock_rate = Some(described.streams()[idx].clock_rate_hz());
            update_probe(probe, |p| p.audio_status = "aac".to_string());
        } else if let Some(other) = described
            .streams()
            .iter()
            .find(|s| s.direction() == StreamDirection::Receiving && s.media() == "audio")
        {
            let msg = format!(
                "audio stream '{}' skipped (only AAC stream-copy supported in fMP4)",
                other.encoding_name()
            );
            status.record_event(msg.clone());
            update_probe(probe, |p| p.audio_status = msg);
        } else {
            update_probe(probe, |p| p.audio_status = "none".to_string());
        }
    }

    // Force TCP Interleaved ONLY with MP4 framing (4-byte NAL length prefix, no inline param sets).
    let setup_video = SetupOptions::default()
        .transport(Transport::Tcp(TcpTransportOptions::default()))
        .frame_format(FrameFormat::MP4);

    tokio::select! {
        biased;
        _ = wait_for_stop(stop_flag, stop_rx) => return Ok(()),
        res = tokio::time::timeout(read_timeout, described.setup(video_idx, setup_video)) => {
            match res {
                Ok(Ok(())) => {}
                Ok(Err(e)) => return Err(format!("RTSP video SETUP failed: {e}")),
                Err(_) => return Err(format!("RTSP video SETUP timed out after {}s", config.read_timeout_secs)),
            }
        }
    }

    if let Some(a_idx) = audio_idx {
        let setup_audio = SetupOptions::default()
            .transport(Transport::Tcp(TcpTransportOptions::default()))
            .frame_format(FrameFormat::MP4);
        tokio::select! {
            biased;
            _ = wait_for_stop(stop_flag, stop_rx) => return Ok(()),
            res = tokio::time::timeout(read_timeout, described.setup(a_idx, setup_audio)) => {
                match res {
                    Ok(Ok(())) => {}
                    Ok(Err(e)) => {
                        let msg = format!("audio SETUP failed, continuing video-only: {e}");
                        status.record_event(msg.clone());
                        update_probe(probe, |p| p.audio_status = msg);
                        audio_idx = None;
                        audio_clock_rate = None;
                    }
                    Err(_) => return Err(format!("RTSP audio SETUP timed out after {}s", config.read_timeout_secs)),
                }
            }
        }
    }

    let mut play_opts = PlayOptions::default().initial_timestamp(InitialTimestampPolicy::Permissive);
    if let Some(max_jump) = NonZeroU32::new(MAX_RTP_JUMP_SECS) {
        play_opts = play_opts.enforce_timestamps_with_max_jump_secs(max_jump);
    }

    let playing = tokio::select! {
        biased;
        _ = wait_for_stop(stop_flag, stop_rx) => return Ok(()),
        res = tokio::time::timeout(read_timeout, described.play(play_opts)) => {
            match res {
                Ok(Ok(p)) => p,
                Ok(Err(e)) => return Err(format!("RTSP PLAY failed: {e}")),
                Err(_) => return Err(format!("RTSP PLAY timed out after {}s", config.read_timeout_secs)),
            }
        }
    };

    let mut demuxed = playing
        .demuxed()
        .map_err(|e| format!("failed to initialize RTSP demuxer: {e}"))?;

    // Check if audio sample entry is usable from SDP; if not, fall back to video-only cleanly.
    let mut audio_track_cfg: Option<AudioTrackConfig> = None;
    if let (Some(a_idx), Some(a_rate)) = (audio_idx, audio_clock_rate) {
        if let Some(ParametersRef::Audio(ap)) = demuxed.streams()[a_idx].parameters() {
            match ap.mp4_sample_entry().build() {
                Ok(sample_entry) => {
                    audio_track_cfg = Some(AudioTrackConfig {
                        clock_rate: a_rate,
                        sample_entry,
                    });
                }
                Err(e) => {
                    let msg = format!("audio mp4 sample entry unsupported, skipping audio: {e}");
                    status.record_event(msg.clone());
                    update_probe(probe, |p| p.audio_status = msg);
                    audio_idx = None;
                }
            }
        }
    }

    let mut muxer: Option<Fmp4Muxer> = None;
    let mut active_has_audio = false;
    let mut healthy_since: Option<Instant> = None;
    status.record_event(format!("PLAY accepted for {video_encoding}; waiting for first keyframe"));

    let session_outcome: Result<(), String> = loop {
        if is_stopped(stop_flag, stop_rx) {
            break Ok(());
        }

        let item = tokio::select! {
            biased;
            _ = wait_for_stop(stop_flag, stop_rx) => break Ok(()),
            res = tokio::time::timeout(read_timeout, demuxed.next()) => {
                match res {
                    Ok(Some(Ok(item))) => item,
                    Ok(Some(Err(e))) => break Err(format!("RTSP stream error: {e}")),
                    Ok(None) => break Err("RTSP server closed connection".to_string()),
                    Err(_) => break Err(format!("active read timeout: no frames for {}s", config.read_timeout_secs)),
                }
            }
        };

        // Reset exponential backoff only after sustained healthy recording (post-first-IDR).
        if let Some(since) = healthy_since {
            if backoff.maybe_reset_after(since.elapsed()) {
                status.record_event("backoff reset after sustained healthy recording");
            }
        }

        match item {
            CodecItem::VideoFrame(vf) if vf.stream_id() == video_idx => {
                let is_key = vf.is_random_access_point();
                let params_changed = vf.has_new_parameters();
                let ts_val = vf.timestamp().timestamp();

                if muxer.is_none() && !is_key {
                    continue;
                }

                let Some(ParametersRef::Video(vp)) = demuxed.streams()[video_idx].parameters() else {
                    continue;
                };

                let (w, h) = vp.pixel_dimensions();
                if muxer.is_none() || params_changed {
                    let codec_label = vp.rfc6381_codec().to_string();
                    status.set_codec(&codec_label);
                    update_probe(probe, |p| {
                        p.codec = codec_label.clone();
                        p.width = w;
                        p.height = h;
                    });
                    active_codec_label = codec_label;
                }

                // Open the very first segment strictly on an IDR/keyframe.
                if muxer.is_none() {
                    // If audio was requested but SDP didn't carry config yet, check once more here.
                    if audio_track_cfg.is_none() {
                        if let (Some(a_idx), Some(a_rate)) = (audio_idx, audio_clock_rate) {
                            if let Some(ParametersRef::Audio(ap)) =
                                demuxed.streams()[a_idx].parameters()
                            {
                                if let Ok(sample_entry) = ap.mp4_sample_entry().build() {
                                    audio_track_cfg = Some(AudioTrackConfig {
                                        clock_rate: a_rate,
                                        sample_entry,
                                    });
                                }
                            }
                        }
                    }

                    let video_cfg = VideoTrackConfig {
                        clock_rate: video_clock_rate,
                        width: u16::try_from(w).unwrap_or(0),
                        height: u16::try_from(h).unwrap_or(0),
                        sample_entry: match vp.mp4_sample_entry().build() {
                            Ok(entry) => entry,
                            Err(e) => break Err(format!("failed to build video sample entry: {e}")),
                        },
                    };
                    let init = match Fmp4Muxer::build_init_segment(
                        &video_cfg,
                        audio_track_cfg.as_ref(),
                        now_unix_secs(),
                    ) {
                        Ok(b) => b,
                        Err(e) => break Err(format!("failed to build fMP4 init segment: {e}")),
                    };

                    let seg_id = match sink.open_segment(now_unix_secs()) {
                        Ok(id) => id,
                        Err(e) => break Err(format!("failed to open segment: {e}")),
                    };
                    if let Err(e) = sink.write_all(&init).and_then(|()| sink.flush()) {
                        break Err(format!("failed to write init segment: {e}"));
                    }
                    status.set_active_file(seg_id);
                    status.add_bytes(init.len() as u64);
                    healthy_since = Some(Instant::now());
                    status.transition(
                        EngineState::Recording,
                        format!("recording {active_codec_label} stream"),
                    );
                    active_has_audio = audio_track_cfg.is_some();

                    muxer = Some(
                        match Fmp4Muxer::new(
                            video_clock_rate,
                            if active_has_audio { audio_clock_rate } else { None },
                            video_nominal_fps,
                        ) {
                            Ok(m) => m,
                            Err(e) => break Err(format!("failed to init fMP4 muxer: {e}")),
                        },
                    );
                } else if let Some(ref mut m) = muxer {
                    if should_rotate_segment(
                        m.segment_elapsed_secs(),
                        config.segment_duration_secs,
                        is_key,
                        params_changed,
                    ) {
                        // Finalize previous segment using the new IDR's timestamp for exact tail duration.
                        match m.flush_with_next_timestamp(Some(ts_val)) {
                            Ok(Some(tail)) => {
                                if let Err(e) = sink.write_all(&tail).and_then(|()| sink.flush()) {
                                    break Err(format!("failed to flush tail fragment on rotate: {e}"));
                                }
                                status.add_bytes(tail.len() as u64);
                            }
                            Ok(None) => {}
                            Err(e) => {
                                break Err(format!("failed to mux tail fragment on rotate: {e}"));
                            }
                        }
                        if let Err(e) = sink.close_segment() {
                            break Err(format!("failed to close segment on rotate: {e}"));
                        }
                        status.increment_segments_completed();

                        let video_cfg = VideoTrackConfig {
                            clock_rate: video_clock_rate,
                            width: u16::try_from(w).unwrap_or(0),
                            height: u16::try_from(h).unwrap_or(0),
                            sample_entry: match vp.mp4_sample_entry().build() {
                                Ok(entry) => entry,
                                Err(e) => break Err(format!("failed to build rotated video sample entry: {e}")),
                            },
                        };
                        let init = match Fmp4Muxer::build_init_segment(
                            &video_cfg,
                            audio_track_cfg.as_ref(),
                            now_unix_secs(),
                        ) {
                            Ok(b) => b,
                            Err(e) => break Err(format!("failed to build rotated init segment: {e}")),
                        };
                        let seg_id = match sink.open_segment(now_unix_secs()) {
                            Ok(id) => id,
                            Err(e) => break Err(format!("failed to open rotated segment: {e}")),
                        };
                        if let Err(e) = sink.write_all(&init).and_then(|()| sink.flush()) {
                            break Err(format!("failed to write rotated init segment: {e}"));
                        }
                        status.set_active_file(seg_id);
                        status.add_bytes(init.len() as u64);
                        active_has_audio = audio_track_cfg.is_some();

                        *m = match Fmp4Muxer::new(
                            video_clock_rate,
                            if active_has_audio { audio_clock_rate } else { None },
                            video_nominal_fps,
                        ) {
                            Ok(new_m) => new_m,
                            Err(e) => break Err(format!("failed to reinit fMP4 muxer: {e}")),
                        };
                    }
                }

                let frame_data = vf.into_data();
                let frame_len = frame_data.len() as u64;
                if let Some(ref mut m) = muxer {
                    match m.push_video_frame(
                        ts_val,
                        is_key,
                        frame_data,
                        config.fragment_min_ms,
                        config.fragment_max_ms,
                    ) {
                        Ok(Some(frag)) => {
                            if let Err(e) = sink.write_all(&frag).and_then(|()| sink.flush()) {
                                break Err(format!("failed to flush fMP4 fragment: {e}"));
                            }
                            status.add_bytes(frag.len() as u64);
                        }
                        Ok(None) => {}
                        Err(e) => break Err(format!("fMP4 mux error: {e}")),
                    }
                }

                let now = Instant::now();
                update_probe(probe, |p| {
                    if p.first_frame_at.is_none() {
                        p.first_frame_at = Some(now);
                    }
                    p.last_frame_at = Some(now);
                    p.video_frames = p.video_frames.saturating_add(1);
                    if is_key {
                        p.keyframes = p.keyframes.saturating_add(1);
                    }
                    p.media_bytes = p.media_bytes.saturating_add(frame_len);
                });
            }
            CodecItem::AudioFrame(af) if Some(af.stream_id()) == audio_idx && active_has_audio => {
                if let Some(ref mut m) = muxer {
                    let bytes = af.data().to_vec();
                    let len = bytes.len() as u64;
                    if let Err(e) = m.push_audio_frame(af.frame_length().get(), bytes) {
                        break Err(format!("audio mux error: {e}"));
                    }
                    update_probe(probe, |p| {
                        p.audio_frames = p.audio_frames.saturating_add(1);
                        p.media_bytes = p.media_bytes.saturating_add(len);
                    });
                }
            }
            _ => {}
        }
    };

    // Flush any remaining buffered samples before closing the segment and tearing down RTSP.
    if let Some(ref mut m) = muxer {
        if m.has_buffered_data() {
            match m.flush_with_next_timestamp(None) {
                Ok(Some(tail)) => {
                    if let Err(e) = sink.write_all(&tail).and_then(|()| sink.flush()) {
                        status.set_last_error(format!("failed to flush final fragment: {e}"));
                    } else {
                        status.add_bytes(tail.len() as u64);
                    }
                }
                Ok(None) => {}
                Err(e) => status.set_last_error(format!("final fragment mux error: {e}")),
            }
        }
    }

    if sink.active_id().is_some() {
        if let Err(e) = sink.close_segment() {
            status.set_last_error(format!("segment close error: {e}"));
        } else {
            status.increment_segments_completed();
        }
    }

    drop(demuxed);
    let _ = tokio::time::timeout(TEARDOWN_WAIT_TIMEOUT, session_group.await_teardown()).await;

    session_outcome
}

fn update_probe<F: FnOnce(&mut ProbeMetrics)>(probe: &Arc<Mutex<ProbeMetrics>>, f: F) {
    let mut guard = match probe.lock() {
        Ok(g) => g,
        Err(p) => p.into_inner(),
    };
    f(&mut guard);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sink::SinkError;
    use std::path::PathBuf;

    struct MemorySink {
        active: Option<String>,
        bytes: Vec<u8>,
        flushes: usize,
        closes: usize,
    }

    impl Sink for MemorySink {
        fn open_segment(&mut self, _unix_secs: i64) -> Result<String, SinkError> {
            let id = "mem.mp4".to_string();
            self.active = Some(id.clone());
            Ok(id)
        }
        fn write_all(&mut self, data: &[u8]) -> Result<(), SinkError> {
            self.bytes.extend_from_slice(data);
            Ok(())
        }
        fn flush(&mut self) -> Result<(), SinkError> {
            self.flushes += 1;
            Ok(())
        }
        fn close_segment(&mut self) -> Result<(), SinkError> {
            self.active = None;
            self.closes += 1;
            Ok(())
        }
        fn active_id(&self) -> Option<&str> {
            self.active.as_deref()
        }
    }

    #[test]
    fn graceful_cancellation_stops_within_2_seconds_during_backoff() {
        // Point at a closed localhost port (RFC 5737 / unreachable loopback port) so connect fails fast
        // and enters BACKOFF_WAIT; stop() must interrupt immediately well under 2 seconds.
        let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind ephemeral");
        let port = listener.local_addr().expect("addr").port();
        drop(listener); // Ensure port is closed immediately.

        let ctrl = RecorderController::new();
        let cfg = RecorderConfig {
            rtsp_url: format!("rtsp://127.0.0.1:{port}/h264/ch1/main/av_stream"),
            username: String::new(),
            password: String::new(),
            output_dir: std::env::temp_dir().join("ezviz_cancel_test"),
            segment_duration_secs: 600,
            utc_offset_minutes: 360,
            record_audio: false,
            max_storage_bytes: 0,
            read_timeout_secs: 2,
            fragment_min_ms: 1_000,
            fragment_max_ms: 2_000,
        };
        assert_eq!(ctrl.start(cfg), CODE_OK);
        std::thread::sleep(Duration::from_millis(150));

        let t0 = Instant::now();
        let stop_rc = ctrl.stop();
        let elapsed = t0.elapsed();
        assert_eq!(stop_rc, CODE_OK);
        assert!(
            elapsed < Duration::from_secs(2),
            "stop took too long: {elapsed:?}"
        );

        let snap: serde_json::Value =
            serde_json::from_str(&ctrl.status_json()).expect("valid status json");
        assert_eq!(snap["state"], "IDLE");
    }

    #[test]
    fn graceful_cancellation_handles_pre_stopped_flag() {
        let mut sink = MemorySink {
            active: None,
            bytes: Vec::new(),
            flushes: 0,
            closes: 0,
        };
        let status = SharedStatus::new();
        let probe = Arc::new(Mutex::new(ProbeMetrics::default()));
        let stop_flag = Arc::new(AtomicBool::new(true));
        let (_tx, rx) = watch::channel(true);
        let cfg = RecorderConfig {
            rtsp_url: "rtsp://127.0.0.1:554/Streaming/Channels/101".to_string(),
            username: String::new(),
            password: String::new(),
            output_dir: PathBuf::from("/tmp"),
            segment_duration_secs: 600,
            utc_offset_minutes: 360,
            record_audio: false,
            max_storage_bytes: 0,
            read_timeout_secs: 12,
            fragment_min_ms: 1_000,
            fragment_max_ms: 2_000,
        };
        run_worker_thread(cfg, &mut sink, status.clone(), probe, stop_flag, rx);
        assert_eq!(status.state(), EngineState::Idle);
        assert_eq!(sink.closes, 0);
    }

    #[test]
    fn rejects_invalid_config_and_double_start() {
        let ctrl = RecorderController::new();
        assert_eq!(ctrl.start_json("{not json"), CODE_INVALID_CONFIG);
        assert_eq!(ctrl.stop(), CODE_NOT_RUNNING);

        let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().expect("addr").port();
        drop(listener);

        let json = format!(
            r#"{{"rtsp_url":"rtsp://127.0.0.1:{port}/Streaming/Channels/101","output_dir":"/tmp/ezviz_dup"}}"#
        );
        assert_eq!(ctrl.start_json(&json), CODE_OK);
        assert_eq!(ctrl.start_json(&json), CODE_ALREADY_RUNNING);
        assert_eq!(ctrl.stop(), CODE_OK);
    }
}
