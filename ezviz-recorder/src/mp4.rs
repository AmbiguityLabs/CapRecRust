//! Minimal ISO/IEC 14496-12 fragmented MP4 (fMP4) muxer (zero transcoding, stream-copy only).
//!
//! Emits an initialization segment (`ftyp` + `moov` with `mvex`/`trex`), followed by
//! self-contained `moof` (`mfhd`, `traf` with `tfhd`/`tfdt`/`trun`) + `mdat` fragments.
//! Every fragment flushes cleanly to the `Sink` so sudden power loss leaves all prior
//! flushed fragments playable.

use std::fmt;

/// Seconds between MP4 epoch (1904-01-01) and Unix epoch (1970-01-01).
const MP4_EPOCH_OFFSET_SECS: i64 = 2_082_844_800;

/// ISO BMFF sample flags for a random-access-point (sync/IDR) video sample.
pub const SAMPLE_FLAG_SYNC: u32 = 0x0200_0000;
/// ISO BMFF sample flags for a non-sync (predicted) video sample.
pub const SAMPLE_FLAG_NON_SYNC: u32 = 0x0101_0000;

/// Errors returned by the fMP4 muxer without panicking.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MuxError(pub String);

impl MuxError {
    fn new(msg: impl Into<String>) -> Self {
        Self(msg.into())
    }
}

impl fmt::Display for MuxError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for MuxError {}

/// Video track configuration used to build the `moov` initialization segment.
#[derive(Debug, Clone)]
pub struct VideoTrackConfig {
    pub clock_rate: u32,
    pub width: u16,
    pub height: u16,
    /// Complete ISO BMFF VisualSampleEntry box (`avc1` + `avcC` or `hvc1` + `hvcC`).
    pub sample_entry: Vec<u8>,
}

/// Optional audio track configuration (e.g. AAC `mp4a` + `esds`).
#[derive(Debug, Clone)]
pub struct AudioTrackConfig {
    pub clock_rate: u32,
    /// Complete ISO BMFF AudioSampleEntry box (`mp4a` + `esds`).
    pub sample_entry: Vec<u8>,
}

#[derive(Debug)]
struct QueuedVideoSample {
    duration: u32,
    flags: u32,
    data: Vec<u8>,
}

#[derive(Debug)]
struct QueuedAudioSample {
    duration: u32,
    data: Vec<u8>,
}

#[derive(Debug)]
struct PendingVideo {
    timestamp: i64,
    is_keyframe: bool,
    data: Vec<u8>,
}

/// Fragmented MP4 muxer holding at most 1 lookahead video frame plus the current 1-2s fragment.
pub struct Fmp4Muxer {
    video_clock_rate: u32,
    audio_clock_rate: Option<u32>,
    has_audio: bool,
    fragment_seq: u32,
    video_base_decode_time: u64,
    audio_base_decode_time: u64,
    video_frag_duration: u64,
    audio_frag_duration: u64,
    default_video_duration: u32,
    last_good_video_duration: u32,
    pending_video: Option<PendingVideo>,
    video_samples: Vec<QueuedVideoSample>,
    audio_samples: Vec<QueuedAudioSample>,
    video_payload_bytes: usize,
    audio_payload_bytes: usize,
    segment_video_ticks: u64,
}

impl Fmp4Muxer {
    /// Creates a new muxer instance for a single `.mp4` segment.
    pub fn new(video_clock_rate: u32, audio_clock_rate: Option<u32>, nominal_fps: Option<f32>) -> Result<Self, MuxError> {
        if video_clock_rate == 0 {
            return Err(MuxError::new("video clock_rate must be non-zero"));
        }
        if audio_clock_rate == Some(0) {
            return Err(MuxError::new("audio clock_rate must be non-zero"));
        }
        let default_video_duration = match nominal_fps {
            Some(fps) if fps.is_finite() && fps > 0.5 && fps <= 240.0 => {
                ((video_clock_rate as f64) / (fps as f64))
                    .round()
                    .clamp(1.0, video_clock_rate as f64) as u32
            }
            _ => (video_clock_rate / 25).max(1),
        };
        Ok(Self {
            video_clock_rate,
            audio_clock_rate,
            has_audio: audio_clock_rate.is_some(),
            fragment_seq: 1,
            video_base_decode_time: 0,
            audio_base_decode_time: 0,
            video_frag_duration: 0,
            audio_frag_duration: 0,
            default_video_duration,
            last_good_video_duration: default_video_duration,
            pending_video: None,
            video_samples: Vec::with_capacity(64),
            audio_samples: Vec::with_capacity(64),
            video_payload_bytes: 0,
            audio_payload_bytes: 0,
            segment_video_ticks: 0,
        })
    }

    /// Returns elapsed duration of all finalized + queued samples in the current segment (seconds).
    pub fn segment_elapsed_secs(&self) -> f64 {
        (self.segment_video_ticks as f64) / (self.video_clock_rate as f64)
    }

    /// Returns elapsed duration of the current unflushed fragment (milliseconds).
    pub fn fragment_elapsed_ms(&self) -> u64 {
        (self.video_frag_duration.saturating_mul(1_000)) / u64::from(self.video_clock_rate)
    }

    /// Returns `true` if there is any buffered video or audio sample waiting to flush.
    pub fn has_buffered_data(&self) -> bool {
        self.pending_video.is_some() || !self.video_samples.is_empty() || !self.audio_samples.is_empty()
    }

    /// Builds the `ftyp` + `moov` initialization segment bytes.
    pub fn build_init_segment(
        video: &VideoTrackConfig,
        audio: Option<&AudioTrackConfig>,
        creation_unix_secs: i64,
    ) -> Result<Vec<u8>, MuxError> {
        if video.clock_rate == 0 {
            return Err(MuxError::new("video clock_rate must be non-zero"));
        }
        if video.sample_entry.len() < 8 {
            return Err(MuxError::new("video sample entry box is too short"));
        }
        if let Some(a) = audio {
            if a.clock_rate == 0 {
                return Err(MuxError::new("audio clock_rate must be non-zero"));
            }
            if a.sample_entry.len() < 8 {
                return Err(MuxError::new("audio sample entry box is too short"));
            }
        }

        let mp4_time = unix_to_mp4_time(creation_unix_secs);
        let next_track_id: u32 = if audio.is_some() { 3 } else { 2 };

        let mut buf = Vec::with_capacity(1024);

        // ftyp
        write_box(&mut buf, *b"ftyp", |b| {
            b.extend_from_slice(b"isom"); // major_brand
            b.extend_from_slice(&512u32.to_be_bytes()); // minor_version
            b.extend_from_slice(b"isom");
            b.extend_from_slice(b"iso5");
            b.extend_from_slice(b"iso6");
            b.extend_from_slice(b"mp41");
            Ok(())
        })?;

        // moov
        write_box(&mut buf, *b"moov", |moov| {
            write_mvhd(moov, mp4_time, next_track_id)?;
            write_video_trak(moov, 1, mp4_time, video)?;
            if let Some(a) = audio {
                write_audio_trak(moov, 2, mp4_time, a)?;
            }
            write_box(moov, *b"mvex", |mvex| {
                write_trex(mvex, 1, 0)?;
                if audio.is_some() {
                    // Mark all audio frames as sync samples by default.
                    write_trex(mvex, 2, SAMPLE_FLAG_SYNC)?;
                }
                Ok(())
            })?;
            Ok(())
        })?;

        Ok(buf)
    }

    /// Computes duration of the pending frame when the next frame arrives with `next_ts`.
    fn resolve_duration(&mut self, prev_ts: i64, next_ts: i64) -> u32 {
        let delta = next_ts.saturating_sub(prev_ts);
        let max_reasonable = i64::from(self.video_clock_rate).saturating_mul(5);
        let max_learn = i64::from(self.video_clock_rate).saturating_mul(2);
        if delta > 0 && delta <= max_reasonable {
            let dur = delta as u32;
            if delta <= max_learn {
                self.last_good_video_duration = dur;
            }
            dur
        } else {
            self.last_good_video_duration.max(1)
        }
    }

    /// Finalizes `pending_video` (using `next_ts` if provided, otherwise last observed duration)
    /// and moves it into the current fragment queue.
    fn commit_pending_video(&mut self, next_ts: Option<i64>) {
        let Some(prev) = self.pending_video.take() else {
            return;
        };
        let duration = match next_ts {
            Some(ts) => self.resolve_duration(prev.timestamp, ts),
            None => self.last_good_video_duration.max(self.default_video_duration).max(1),
        };
        let flags = if prev.is_keyframe {
            SAMPLE_FLAG_SYNC
        } else {
            SAMPLE_FLAG_NON_SYNC
        };
        let len = prev.data.len();
        self.video_payload_bytes = self.video_payload_bytes.saturating_add(len);
        self.video_frag_duration = self.video_frag_duration.saturating_add(u64::from(duration));
        self.segment_video_ticks = self.segment_video_ticks.saturating_add(u64::from(duration));
        self.video_samples.push(QueuedVideoSample {
            duration,
            flags,
            data: prev.data,
        });
    }

    /// Feeds a video frame into the muxer.
    ///
    /// If the frame boundary warrants flushing the *preceding* fragment (either an IDR arrives
    /// after `fragment_min_ms`, or elapsed fragment duration hits `fragment_max_ms`), this commits
    /// the prior frame's exact duration using `timestamp` and returns `Some(fragment_bytes)`
    /// BEFORE buffering the new frame so IDR-aligned fragments always start on a keyframe.
    pub fn push_video_frame(
        &mut self,
        timestamp: i64,
        is_keyframe: bool,
        data: Vec<u8>,
        fragment_min_ms: u64,
        fragment_max_ms: u64,
    ) -> Result<Option<Vec<u8>>, MuxError> {
        if data.is_empty() {
            return Ok(None);
        }

        // Commit previous frame now that we know the exact inter-frame timestamp delta.
        self.commit_pending_video(Some(timestamp));

        let frag_ms = self.fragment_elapsed_ms();
        let should_flush = !self.video_samples.is_empty()
            && ((is_keyframe && frag_ms >= fragment_min_ms) || frag_ms >= fragment_max_ms);

        let flushed = if should_flush {
            self.flush_fragment_internal()?
        } else {
            None
        };

        self.pending_video = Some(PendingVideo {
            timestamp,
            is_keyframe,
            data,
        });
        Ok(flushed)
    }

    /// Finalizes the pending frame using `next_ts` (if rotating at a new keyframe) and flushes
    /// all queued video/audio samples into a `moof` + `mdat` fragment.
    pub fn flush_with_next_timestamp(&mut self, next_ts: Option<i64>) -> Result<Option<Vec<u8>>, MuxError> {
        self.commit_pending_video(next_ts);
        self.flush_fragment_internal()
    }

    /// Queues a raw audio frame (e.g. raw AAC access unit) into the current fragment.
    pub fn push_audio_frame(&mut self, duration: u32, data: Vec<u8>) -> Result<(), MuxError> {
        if !self.has_audio || self.audio_clock_rate.is_none() || data.is_empty() {
            return Ok(());
        }
        let dur = duration.max(1);
        self.audio_payload_bytes = self.audio_payload_bytes.saturating_add(data.len());
        self.audio_frag_duration = self.audio_frag_duration.saturating_add(u64::from(dur));
        self.audio_samples.push(QueuedAudioSample {
            duration: dur,
            data,
        });
        Ok(())
    }

    /// Finalizes and returns the currently buffered fragment (`moof` + `mdat`), leaving
    /// `pending_video` intact unless called via `flush_with_next_timestamp`.
    fn flush_fragment_internal(&mut self) -> Result<Option<Vec<u8>>, MuxError> {
        if self.video_samples.is_empty() && self.audio_samples.is_empty() {
            return Ok(None);
        }

        let total_payload = self
            .video_payload_bytes
            .checked_add(self.audio_payload_bytes)
            .ok_or_else(|| MuxError::new("fragment payload size overflow"))?;
        let mdat_len_usize = 8usize
            .checked_add(total_payload)
            .ok_or_else(|| MuxError::new("mdat size overflow"))?;
        let _mdat_len =
            u32::try_from(mdat_len_usize).map_err(|_| MuxError::new("mdat exceeds u32::MAX"))?;

        let seq = self.fragment_seq;
        let video_base = self.video_base_decode_time;
        let audio_base = self.audio_base_decode_time;
        let has_video = !self.video_samples.is_empty();
        let has_audio = !self.audio_samples.is_empty();

        let mut video_data_offset_pos: Option<usize> = None;
        let mut audio_data_offset_pos: Option<usize> = None;

        let mut out = Vec::with_capacity(256 + mdat_len_usize);
        write_box(&mut out, *b"moof", |moof| {
            write_box(moof, *b"mfhd", |mfhd| {
                mfhd.extend_from_slice(&0u32.to_be_bytes()); // version + flags
                mfhd.extend_from_slice(&seq.to_be_bytes());
                Ok(())
            })?;

            if has_video {
                write_box(moof, *b"traf", |traf| {
                    // tfhd: version 0, flags = 0x020000 (default-base-is-moof)
                    write_box(traf, *b"tfhd", |tfhd| {
                        tfhd.extend_from_slice(&0x0002_0000u32.to_be_bytes());
                        tfhd.extend_from_slice(&1u32.to_be_bytes()); // track_ID = 1
                        Ok(())
                    })?;
                    // tfdt: version 1 (64-bit baseMediaDecodeTime)
                    write_box(traf, *b"tfdt", |tfdt| {
                        tfdt.extend_from_slice(&0x0100_0000u32.to_be_bytes());
                        tfdt.extend_from_slice(&video_base.to_be_bytes());
                        Ok(())
                    })?;
                    // trun: data-offset | sample-duration | sample-size | sample-flags
                    write_box(traf, *b"trun", |trun| {
                        let count = u32::try_from(self.video_samples.len())
                            .map_err(|_| MuxError::new("video sample count exceeds u32::MAX"))?;
                        trun.extend_from_slice(&0x0000_0701u32.to_be_bytes());
                        trun.extend_from_slice(&count.to_be_bytes());
                        video_data_offset_pos = Some(trun.len());
                        trun.extend_from_slice(&0i32.to_be_bytes()); // patched below
                        for sample in &self.video_samples {
                            let sz = u32::try_from(sample.data.len())
                                .map_err(|_| MuxError::new("video sample exceeds u32::MAX"))?;
                            trun.extend_from_slice(&sample.duration.to_be_bytes());
                            trun.extend_from_slice(&sz.to_be_bytes());
                            trun.extend_from_slice(&sample.flags.to_be_bytes());
                        }
                        Ok(())
                    })?;
                    Ok(())
                })?;
            }

            if has_audio {
                write_box(moof, *b"traf", |traf| {
                    write_box(traf, *b"tfhd", |tfhd| {
                        tfhd.extend_from_slice(&0x0002_0000u32.to_be_bytes());
                        tfhd.extend_from_slice(&2u32.to_be_bytes()); // track_ID = 2
                        Ok(())
                    })?;
                    write_box(traf, *b"tfdt", |tfdt| {
                        tfdt.extend_from_slice(&0x0100_0000u32.to_be_bytes());
                        tfdt.extend_from_slice(&audio_base.to_be_bytes());
                        Ok(())
                    })?;
                    // trun: data-offset | sample-duration | sample-size
                    write_box(traf, *b"trun", |trun| {
                        let count = u32::try_from(self.audio_samples.len())
                            .map_err(|_| MuxError::new("audio sample count exceeds u32::MAX"))?;
                        trun.extend_from_slice(&0x0000_0301u32.to_be_bytes());
                        trun.extend_from_slice(&count.to_be_bytes());
                        audio_data_offset_pos = Some(trun.len());
                        trun.extend_from_slice(&0i32.to_be_bytes()); // patched below
                        for sample in &self.audio_samples {
                            let sz = u32::try_from(sample.data.len())
                                .map_err(|_| MuxError::new("audio sample exceeds u32::MAX"))?;
                            trun.extend_from_slice(&sample.duration.to_be_bytes());
                            trun.extend_from_slice(&sz.to_be_bytes());
                        }
                        Ok(())
                    })?;
                    Ok(())
                })?;
            }
            Ok(())
        })?;

        let moof_len = out.len();
        let video_offset = i32::try_from(moof_len.saturating_add(8))
            .map_err(|_| MuxError::new("video data_offset exceeds i32::MAX"))?;
        let audio_offset = i32::try_from(
            moof_len
                .saturating_add(8)
                .saturating_add(self.video_payload_bytes),
        )
        .map_err(|_| MuxError::new("audio data_offset exceeds i32::MAX"))?;

        // Patch trun data_offset fields relative to start of `moof`.
        if let Some(pos) = video_data_offset_pos {
            patch_i32_be(&mut out, pos, video_offset)?;
        }
        if let Some(pos) = audio_data_offset_pos {
            patch_i32_be(&mut out, pos, audio_offset)?;
        }

        // mdat
        write_box(&mut out, *b"mdat", |mdat| {
            for sample in &self.video_samples {
                mdat.extend_from_slice(&sample.data);
            }
            for sample in &self.audio_samples {
                mdat.extend_from_slice(&sample.data);
            }
            Ok(())
        })?;

        // Advance sequence number and decode timelines only after fragment serializes cleanly.
        self.fragment_seq = self.fragment_seq.wrapping_add(1).max(1);
        self.video_base_decode_time = self
            .video_base_decode_time
            .saturating_add(self.video_frag_duration);
        self.audio_base_decode_time = self
            .audio_base_decode_time
            .saturating_add(self.audio_frag_duration);
        self.video_frag_duration = 0;
        self.audio_frag_duration = 0;
        self.video_payload_bytes = 0;
        self.audio_payload_bytes = 0;
        self.video_samples.clear();
        self.audio_samples.clear();

        Ok(Some(out))
    }
}

fn unix_to_mp4_time(unix_secs: i64) -> u32 {
    let mp4 = unix_secs.saturating_add(MP4_EPOCH_OFFSET_SECS);
    if mp4 <= 0 {
        0
    } else {
        mp4.min(i64::from(u32::MAX)) as u32
    }
}

fn patch_i32_be(buf: &mut [u8], pos: usize, val: i32) -> Result<(), MuxError> {
    let end = pos
        .checked_add(4)
        .ok_or_else(|| MuxError::new("patch offset overflow"))?;
    let slice = buf
        .get_mut(pos..end)
        .ok_or_else(|| MuxError::new("patch offset out of bounds"))?;
    slice.copy_from_slice(&val.to_be_bytes());
    Ok(())
}

/// Writes an ISO BMFF box with checked 32-bit size header (never panics).
pub fn write_box<F>(buf: &mut Vec<u8>, fourcc: [u8; 4], body: F) -> Result<(), MuxError>
where
    F: FnOnce(&mut Vec<u8>) -> Result<(), MuxError>,
{
    let start = buf.len();
    buf.extend_from_slice(&[0, 0, 0, 0, fourcc[0], fourcc[1], fourcc[2], fourcc[3]]);
    body(buf)?;
    let end = buf.len();
    let len = end
        .checked_sub(start)
        .ok_or_else(|| MuxError::new("buffer shrank while writing MP4 box"))?;
    let len_u32 = u32::try_from(len).map_err(|_| MuxError::new("MP4 box exceeds u32::MAX"))?;
    buf[start..start + 4].copy_from_slice(&len_u32.to_be_bytes());
    Ok(())
}

const IDENTITY_MATRIX: [u32; 9] = [
    0x0001_0000, 0, 0, //
    0, 0x0001_0000, 0, //
    0, 0, 0x4000_0000,
];

fn write_mvhd(buf: &mut Vec<u8>, mp4_time: u32, next_track_id: u32) -> Result<(), MuxError> {
    write_box(buf, *b"mvhd", |b| {
        b.extend_from_slice(&0u32.to_be_bytes()); // version 0, flags 0
        b.extend_from_slice(&mp4_time.to_be_bytes());
        b.extend_from_slice(&mp4_time.to_be_bytes());
        b.extend_from_slice(&1_000u32.to_be_bytes()); // timescale = 1000 Hz
        b.extend_from_slice(&0u32.to_be_bytes()); // duration = 0 (fragmented)
        b.extend_from_slice(&0x0001_0000u32.to_be_bytes()); // rate = 1.0
        b.extend_from_slice(&0x0100u16.to_be_bytes()); // volume = 1.0
        b.extend_from_slice(&[0u8; 10]); // reserved
        for m in IDENTITY_MATRIX {
            b.extend_from_slice(&m.to_be_bytes());
        }
        b.extend_from_slice(&[0u8; 24]); // pre_defined
        b.extend_from_slice(&next_track_id.to_be_bytes());
        Ok(())
    })
}

fn write_tkhd(
    buf: &mut Vec<u8>,
    track_id: u32,
    mp4_time: u32,
    volume: u16,
    width: u16,
    height: u16,
) -> Result<(), MuxError> {
    write_box(buf, *b"tkhd", |b| {
        // version 0, flags = 3 (track enabled | track in movie)
        b.extend_from_slice(&0x0000_0003u32.to_be_bytes());
        b.extend_from_slice(&mp4_time.to_be_bytes());
        b.extend_from_slice(&mp4_time.to_be_bytes());
        b.extend_from_slice(&track_id.to_be_bytes());
        b.extend_from_slice(&0u32.to_be_bytes()); // reserved
        b.extend_from_slice(&0u32.to_be_bytes()); // duration = 0
        b.extend_from_slice(&[0u8; 8]); // reserved
        b.extend_from_slice(&0u16.to_be_bytes()); // layer
        b.extend_from_slice(&0u16.to_be_bytes()); // alternate_group
        b.extend_from_slice(&volume.to_be_bytes());
        b.extend_from_slice(&0u16.to_be_bytes()); // reserved
        for m in IDENTITY_MATRIX {
            b.extend_from_slice(&m.to_be_bytes());
        }
        b.extend_from_slice(&(u32::from(width) << 16).to_be_bytes());
        b.extend_from_slice(&(u32::from(height) << 16).to_be_bytes());
        Ok(())
    })
}

fn write_mdhd(buf: &mut Vec<u8>, mp4_time: u32, timescale: u32) -> Result<(), MuxError> {
    write_box(buf, *b"mdhd", |b| {
        b.extend_from_slice(&0u32.to_be_bytes()); // version 0, flags 0
        b.extend_from_slice(&mp4_time.to_be_bytes());
        b.extend_from_slice(&mp4_time.to_be_bytes());
        b.extend_from_slice(&timescale.to_be_bytes());
        b.extend_from_slice(&0u32.to_be_bytes()); // duration = 0
        b.extend_from_slice(&0x55C4u16.to_be_bytes()); // language = "und"
        b.extend_from_slice(&0u16.to_be_bytes()); // pre_defined
        Ok(())
    })
}

fn write_hdlr(buf: &mut Vec<u8>, handler_type: [u8; 4], name: &[u8]) -> Result<(), MuxError> {
    write_box(buf, *b"hdlr", |b| {
        b.extend_from_slice(&0u32.to_be_bytes()); // version 0, flags 0
        b.extend_from_slice(&0u32.to_be_bytes()); // pre_defined
        b.extend_from_slice(&handler_type);
        b.extend_from_slice(&[0u8; 12]); // reserved
        b.extend_from_slice(name);
        b.push(0); // NUL terminator
        Ok(())
    })
}

fn write_dinf(buf: &mut Vec<u8>) -> Result<(), MuxError> {
    write_box(buf, *b"dinf", |dinf| {
        write_box(dinf, *b"dref", |dref| {
            dref.extend_from_slice(&0u32.to_be_bytes()); // version 0, flags 0
            dref.extend_from_slice(&1u32.to_be_bytes()); // entry_count = 1
            write_box(dref, *b"url ", |url| {
                // flags = 1 (data is self-contained in this file)
                url.extend_from_slice(&0x0000_0001u32.to_be_bytes());
                Ok(())
            })
        })
    })
}

fn write_empty_stbl(buf: &mut Vec<u8>, sample_entry: &[u8]) -> Result<(), MuxError> {
    write_box(buf, *b"stbl", |stbl| {
        write_box(stbl, *b"stsd", |stsd| {
            stsd.extend_from_slice(&0u32.to_be_bytes()); // version 0, flags 0
            stsd.extend_from_slice(&1u32.to_be_bytes()); // entry_count = 1
            stsd.extend_from_slice(sample_entry);
            Ok(())
        })?;
        write_box(stbl, *b"stts", |b| {
            b.extend_from_slice(&[0u8; 8]); // version/flags + entry_count=0
            Ok(())
        })?;
        write_box(stbl, *b"stsc", |b| {
            b.extend_from_slice(&[0u8; 8]);
            Ok(())
        })?;
        write_box(stbl, *b"stsz", |b| {
            b.extend_from_slice(&[0u8; 12]); // version/flags + sample_size=0 + sample_count=0
            Ok(())
        })?;
        write_box(stbl, *b"stco", |b| {
            b.extend_from_slice(&[0u8; 8]);
            Ok(())
        })?;
        Ok(())
    })
}

fn write_video_trak(
    buf: &mut Vec<u8>,
    track_id: u32,
    mp4_time: u32,
    video: &VideoTrackConfig,
) -> Result<(), MuxError> {
    write_box(buf, *b"trak", |trak| {
        write_tkhd(trak, track_id, mp4_time, 0, video.width, video.height)?;
        write_box(trak, *b"mdia", |mdia| {
            write_mdhd(mdia, mp4_time, video.clock_rate)?;
            write_hdlr(mdia, *b"vide", b"VideoHandler")?;
            write_box(mdia, *b"minf", |minf| {
                write_box(minf, *b"vmhd", |vmhd| {
                    vmhd.extend_from_slice(&0x0000_0001u32.to_be_bytes()); // version 0, flags 1
                    vmhd.extend_from_slice(&[0u8; 8]); // graphicsmode + opcolor
                    Ok(())
                })?;
                write_dinf(minf)?;
                write_empty_stbl(minf, &video.sample_entry)?;
                Ok(())
            })
        })
    })
}

fn write_audio_trak(
    buf: &mut Vec<u8>,
    track_id: u32,
    mp4_time: u32,
    audio: &AudioTrackConfig,
) -> Result<(), MuxError> {
    write_box(buf, *b"trak", |trak| {
        write_tkhd(trak, track_id, mp4_time, 0x0100, 0, 0)?;
        write_box(trak, *b"mdia", |mdia| {
            write_mdhd(mdia, mp4_time, audio.clock_rate)?;
            write_hdlr(mdia, *b"soun", b"SoundHandler")?;
            write_box(mdia, *b"minf", |minf| {
                write_box(minf, *b"smhd", |smhd| {
                    smhd.extend_from_slice(&0u32.to_be_bytes()); // version 0, flags 0
                    smhd.extend_from_slice(&0u32.to_be_bytes()); // balance + reserved
                    Ok(())
                })?;
                write_dinf(minf)?;
                write_empty_stbl(minf, &audio.sample_entry)?;
                Ok(())
            })
        })
    })
}

fn write_trex(buf: &mut Vec<u8>, track_id: u32, default_flags: u32) -> Result<(), MuxError> {
    write_box(buf, *b"trex", |b| {
        b.extend_from_slice(&0u32.to_be_bytes()); // version 0, flags 0
        b.extend_from_slice(&track_id.to_be_bytes());
        b.extend_from_slice(&1u32.to_be_bytes()); // default_sample_description_index
        b.extend_from_slice(&0u32.to_be_bytes()); // default_sample_duration
        b.extend_from_slice(&0u32.to_be_bytes()); // default_sample_size
        b.extend_from_slice(&default_flags.to_be_bytes());
        Ok(())
    })
}

/// Parsed ISO BMFF box header used for structural verification.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BoxSpan {
    pub fourcc: [u8; 4],
    pub offset: usize,
    pub size: usize,
    pub payload_offset: usize,
}

/// Walks consecutive sibling boxes within `data`, validating exact sizes and bounds.
pub fn parse_boxes(data: &[u8]) -> Result<Vec<BoxSpan>, MuxError> {
    let mut out = Vec::new();
    let mut pos = 0usize;
    while pos < data.len() {
        if data.len() - pos < 8 {
            return Err(MuxError::new(format!(
                "truncated box header at offset {pos} ({} bytes left)",
                data.len() - pos
            )));
        }
        let size_u32 = u32::from_be_bytes([data[pos], data[pos + 1], data[pos + 2], data[pos + 3]]);
        let fourcc = [data[pos + 4], data[pos + 5], data[pos + 6], data[pos + 7]];
        let size = size_u32 as usize;
        if size < 8 {
            return Err(MuxError::new(format!(
                "invalid box size {size} for {:?} at offset {pos}",
                std::str::from_utf8(&fourcc).unwrap_or("????")
            )));
        }
        let end = pos
            .checked_add(size)
            .ok_or_else(|| MuxError::new("box end overflow"))?;
        if end > data.len() {
            return Err(MuxError::new(format!(
                "box {:?} at offset {pos} claims size {size} exceeding buffer {}",
                std::str::from_utf8(&fourcc).unwrap_or("????"),
                data.len()
            )));
        }
        out.push(BoxSpan {
            fourcc,
            offset: pos,
            size,
            payload_offset: pos + 8,
        });
        pos = end;
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn synthetic_avc1_sample_entry() -> Vec<u8> {
        let mut entry = Vec::new();
        write_box(&mut entry, *b"avc1", |b| {
            b.extend_from_slice(&0u32.to_be_bytes());
            b.extend_from_slice(&1u32.to_be_bytes());
            b.extend_from_slice(&[0u8; 16]);
            b.extend_from_slice(&1280u16.to_be_bytes());
            b.extend_from_slice(&720u16.to_be_bytes());
            b.extend_from_slice(&[
                0x00, 0x48, 0x00, 0x00, 0x00, 0x48, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
            ]);
            b.extend_from_slice(&[0u8; 32]);
            b.extend_from_slice(&[0x00, 0x18, 0xff, 0xff]);
            write_box(b, *b"avcC", |avcc| {
                // Minimal valid-shaped AVCDecoderConfigurationRecord
                avcc.extend_from_slice(&[1, 0x42, 0x00, 0x1f, 0xff, 0xe1, 0x00, 0x04, 0x67, 0x42, 0x00, 0x1f, 0x01, 0x00, 0x04, 0x68, 0xce, 0x38, 0x80]);
                Ok(())
            })
        })
        .expect("avc1");
        entry
    }

    #[test]
    fn validates_init_and_fragment_box_structure_and_offsets() {
        let video = VideoTrackConfig {
            clock_rate: 90_000,
            width: 1280,
            height: 720,
            sample_entry: synthetic_avc1_sample_entry(),
        };
        let init = Fmp4Muxer::build_init_segment(&video, None, 1_798_740_000).expect("init");
        let top = parse_boxes(&init).expect("top boxes");
        assert_eq!(top.len(), 2);
        assert_eq!(&top[0].fourcc, b"ftyp");
        assert_eq!(&top[1].fourcc, b"moov");

        let moov_children = parse_boxes(&init[top[1].payload_offset..top[1].offset + top[1].size])
            .expect("moov children");
        let moov_types: Vec<&[u8; 4]> = moov_children.iter().map(|b| &b.fourcc).collect();
        assert_eq!(moov_types, vec![b"mvhd", b"trak", b"mvex"]);

        let mut mux = Fmp4Muxer::new(90_000, None, Some(25.0)).expect("muxer");
        // Push 1.0s of 25fps frames; flushing happens when next IDR arrives at >= 1000ms.
        let mut fragments = Vec::new();
        for i in 0..26 {
            let ts = i * 3_600;
            let is_idr = i == 0 || i == 25;
            if let Some(frag) = mux
                .push_video_frame(ts, is_idr, vec![0, 0, 0, 2, 0x65, i as u8], 1_000, 2_000)
                .expect("push")
            {
                fragments.push(frag);
            }
        }
        assert_eq!(fragments.len(), 1);
        let frag = &fragments[0];
        let fboxes = parse_boxes(frag).expect("frag boxes");
        assert_eq!(fboxes.len(), 2);
        assert_eq!(&fboxes[0].fourcc, b"moof");
        assert_eq!(&fboxes[1].fourcc, b"mdat");

        let moof_len = fboxes[0].size;
        let moof_payload = &frag[fboxes[0].payload_offset..moof_len];
        let moof_children = parse_boxes(moof_payload).expect("moof");
        assert_eq!(&moof_children[0].fourcc, b"mfhd");
        assert_eq!(&moof_children[1].fourcc, b"traf");

        let traf_payload = &moof_payload
            [moof_children[1].payload_offset..moof_children[1].offset + moof_children[1].size];
        let traf_children = parse_boxes(traf_payload).expect("traf");
        let traf_types: Vec<&[u8; 4]> = traf_children.iter().map(|b| &b.fourcc).collect();
        assert_eq!(traf_types, vec![b"tfhd", b"tfdt", b"trun"]);

        // Check trun data_offset points exactly to start of mdat payload (moof_len + 8).
        let trun_payload = &traf_payload[traf_children[2].payload_offset..];
        let data_offset = i32::from_be_bytes([
            trun_payload[8],
            trun_payload[9],
            trun_payload[10],
            trun_payload[11],
        ]) as usize;
        assert_eq!(data_offset, moof_len + 8);
        assert_eq!(fboxes[1].size, 8 + 25 * 6);

        // Flush final pending frame cleanly.
        let tail = mux.flush_with_next_timestamp(None).expect("tail").expect("some");
        let tboxes = parse_boxes(&tail).expect("tail boxes");
        assert_eq!(&tboxes[0].fourcc, b"moof");
        assert_eq!(&tboxes[1].fourcc, b"mdat");
        assert_eq!(tboxes[1].size, 8 + 6);
    }

    #[test]
    fn muxes_dual_track_video_and_audio_offsets() {
        let video = VideoTrackConfig {
            clock_rate: 90_000,
            width: 1920,
            height: 1080,
            sample_entry: synthetic_avc1_sample_entry(),
        };
        let mut audio_entry = Vec::new();
        write_box(&mut audio_entry, *b"mp4a", |b| {
            b.extend_from_slice(&[0u8; 28]);
            Ok(())
        })
        .expect("mp4a");
        let audio = AudioTrackConfig {
            clock_rate: 16_000,
            sample_entry: audio_entry,
        };
        let init = Fmp4Muxer::build_init_segment(&video, Some(&audio), 1_798_740_000).expect("init");
        let top = parse_boxes(&init).expect("top");
        let moov = parse_boxes(&init[top[1].payload_offset..top[1].offset + top[1].size]).expect("moov");
        assert_eq!(
            moov.iter().map(|b| &b.fourcc).collect::<Vec<_>>(),
            vec![b"mvhd", b"trak", b"trak", b"mvex"]
        );

        let mut mux = Fmp4Muxer::new(90_000, Some(16_000), Some(20.0)).expect("mux");
        let _ = mux.push_video_frame(0, true, vec![1; 20], 1_000, 2_000).expect("v0");
        mux.push_audio_frame(1024, vec![2; 12]).expect("a0");
        let frag = mux.flush_with_next_timestamp(Some(4_500)).expect("flush").expect("some");
        let fboxes = parse_boxes(&frag).expect("frag");
        let moof_len = fboxes[0].size;
        let moof_payload = &frag[fboxes[0].payload_offset..moof_len];
        let moof_children = parse_boxes(moof_payload).expect("moof");
        assert_eq!(moof_children.len(), 3); // mfhd, traf(video), traf(audio)

        let v_traf_payload = &moof_payload
            [moof_children[1].payload_offset..moof_children[1].offset + moof_children[1].size];
        let a_traf_payload = &moof_payload
            [moof_children[2].payload_offset..moof_children[2].offset + moof_children[2].size];
        let v_traf = parse_boxes(v_traf_payload).expect("v_traf");
        let a_traf = parse_boxes(a_traf_payload).expect("a_traf");

        let v_trun = &v_traf_payload[v_traf[2].payload_offset..];
        let a_trun = &a_traf_payload[a_traf[2].payload_offset..];
        let v_off = i32::from_be_bytes([v_trun[8], v_trun[9], v_trun[10], v_trun[11]]) as usize;
        let a_off = i32::from_be_bytes([a_trun[8], a_trun[9], a_trun[10], a_trun[11]]) as usize;
        assert_eq!(v_off, moof_len + 8);
        assert_eq!(a_off, moof_len + 8 + 20);
        assert_eq!(fboxes[1].size, 8 + 20 + 12);
    }

    #[test]
    fn generates_valid_h264_fmp4_verified_by_ffprobe_if_available() {
        let ffprobe = std::process::Command::new("ffprobe")
            .arg("-version")
            .output();
        if !matches!(ffprobe, Ok(o) if o.status.success()) {
            return;
        }
        let ffmpeg = std::process::Command::new("ffmpeg")
            .arg("-version")
            .output();
        if !matches!(ffmpeg, Ok(o) if o.status.success()) {
            return;
        }

        // Generate a real 2s H.264 Annex-B elementary stream via ffmpeg testsrc, then mux
        // its NALs through our Fmp4Muxer and verify the resulting .mp4 with ffprobe.
        let tmp = std::env::temp_dir().join(format!("ezviz_mp4_ffprobe_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).expect("mkdir");
        let h264_path = tmp.join("sample.h264");
        let gen = std::process::Command::new("ffmpeg")
            .args([
                "-y",
                "-f",
                "lavfi",
                "-i",
                "testsrc=size=160x120:rate=10",
                "-t",
                "2",
                "-c:v",
                "libx264",
                "-profile:v",
                "baseline",
                "-g",
                "10",
                "-bf",
                "0",
                "-pix_fmt",
                "yuv420p",
                "-f",
                "h264",
            ])
            .arg(&h264_path)
            .output()
            .expect("ffmpeg gen");
        assert!(gen.status.success(), "ffmpeg failed: {}", String::from_utf8_lossy(&gen.stderr));

        let raw = std::fs::read(&h264_path).expect("read h264");
        let nals = split_annex_b(&raw);
        let sps = nals.iter().find(|n| (n[0] & 0x1f) == 7).expect("sps");
        let pps = nals.iter().find(|n| (n[0] & 0x1f) == 8).expect("pps");

        let mut avcc = vec![1, sps[1], sps[2], sps[3], 0xff, 0xe1];
        avcc.extend_from_slice(&(sps.len() as u16).to_be_bytes());
        avcc.extend_from_slice(sps);
        avcc.push(1);
        avcc.extend_from_slice(&(pps.len() as u16).to_be_bytes());
        avcc.extend_from_slice(pps);

        let mut entry = Vec::new();
        write_box(&mut entry, *b"avc1", |b| {
            b.extend_from_slice(&0u32.to_be_bytes());
            b.extend_from_slice(&1u32.to_be_bytes());
            b.extend_from_slice(&[0u8; 16]);
            b.extend_from_slice(&160u16.to_be_bytes());
            b.extend_from_slice(&120u16.to_be_bytes());
            b.extend_from_slice(&[
                0x00, 0x48, 0x00, 0x00, 0x00, 0x48, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
            ]);
            b.extend_from_slice(&[0u8; 32]);
            b.extend_from_slice(&[0x00, 0x18, 0xff, 0xff]);
            write_box(b, *b"avcC", |c| {
                c.extend_from_slice(&avcc);
                Ok(())
            })
        })
        .expect("avc1");

        let video_cfg = VideoTrackConfig {
            clock_rate: 90_000,
            width: 160,
            height: 120,
            sample_entry: entry,
        };
        let mut out_mp4 = Fmp4Muxer::build_init_segment(&video_cfg, None, 1_798_740_000).expect("init");
        let mut mux = Fmp4Muxer::new(90_000, None, Some(10.0)).expect("mux");

        let mut frame_idx = 0i64;
        for nal in nals {
            let nal_type = nal[0] & 0x1f;
            if nal_type != 1 && nal_type != 5 {
                continue;
            }
            let mut framed = Vec::with_capacity(4 + nal.len());
            framed.extend_from_slice(&(nal.len() as u32).to_be_bytes());
            framed.extend_from_slice(nal);
            if let Some(frag) = mux
                .push_video_frame(frame_idx * 9_000, nal_type == 5, framed, 1_000, 2_000)
                .expect("push")
            {
                out_mp4.extend_from_slice(&frag);
            }
            frame_idx += 1;
        }
        assert!(frame_idx >= 15, "expected at least 15 video frames");
        if let Some(tail) = mux.flush_with_next_timestamp(None).expect("tail") {
            out_mp4.extend_from_slice(&tail);
        }

        let mp4_path = tmp.join("out.mp4");
        std::fs::write(&mp4_path, &out_mp4).expect("write mp4");

        let probe = std::process::Command::new("ffprobe")
            .args([
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "stream=codec_name,width,height,nb_read_frames",
                "-count_frames",
                "-of",
                "csv=p=0",
            ])
            .arg(&mp4_path)
            .output()
            .expect("ffprobe");
        assert!(
            probe.status.success(),
            "ffprobe failed: {}",
            String::from_utf8_lossy(&probe.stderr)
        );
        let stdout = String::from_utf8_lossy(&probe.stdout).trim().to_string();
        assert_eq!(stdout, format!("h264,160,120,{frame_idx}"));

        // Verify top-level box sequence and simulate mid-fragment crash truncation.
        let boxes = parse_boxes(&out_mp4).expect("top boxes");
        assert!(boxes.len() >= 6, "expected ftyp + moov + >=2 moof/mdat pairs");
        assert_eq!(&boxes[0].fourcc, b"ftyp");
        assert_eq!(&boxes[1].fourcc, b"moov");
        assert_eq!(&boxes[2].fourcc, b"moof");
        assert_eq!(&boxes[3].fourcc, b"mdat");

        let truncated_end = out_mp4.len().saturating_sub(10);
        let crash_path = tmp.join("crash.mp4");
        std::fs::write(&crash_path, &out_mp4[..truncated_end]).expect("write crash mp4");
        let crash_probe = std::process::Command::new("ffprobe")
            .args([
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "stream=codec_name,width,height,nb_read_frames",
                "-count_frames",
                "-of",
                "csv=p=0",
            ])
            .arg(&crash_path)
            .output()
            .expect("crash ffprobe");
        assert!(
            crash_probe.status.success(),
            "crash-truncated fMP4 must remain readable: {}",
            String::from_utf8_lossy(&crash_probe.stderr)
        );
        let crash_out = String::from_utf8_lossy(&crash_probe.stdout).trim().to_string();
        assert!(
            crash_out.starts_with("h264,160,120,"),
            "unexpected crash ffprobe output: {crash_out}"
        );
        let recovered_frames: i64 = crash_out
            .rsplit(',')
            .next()
            .expect("frame count")
            .parse()
            .expect("int");
        assert!(
            recovered_frames >= 10,
            "expected first 1s GOP (10 frames) to survive mid-fragment crash, got {recovered_frames}"
        );

        let _ = std::fs::remove_dir_all(&tmp);
    }

    fn split_annex_b(data: &[u8]) -> Vec<&[u8]> {
        let mut starts = Vec::new();
        let mut i = 0;
        while i + 3 < data.len() {
            if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
                starts.push((i, 3));
                i += 3;
            } else if i + 4 < data.len()
                && data[i] == 0
                && data[i + 1] == 0
                && data[i + 2] == 0
                && data[i + 3] == 1
            {
                starts.push((i, 4));
                i += 4;
            } else {
                i += 1;
            }
        }
        let mut nals = Vec::new();
        for (idx, &(pos, sc_len)) in starts.iter().enumerate() {
            let nal_start = pos + sc_len;
            let nal_end = starts.get(idx + 1).map(|&(p, _)| p).unwrap_or(data.len());
            if nal_start < nal_end {
                nals.push(&data[nal_start..nal_end]);
            }
        }
        nals
    }
}
