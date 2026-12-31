//! Output sink trait boundary and crash-safe rotating local file sink with FIFO cleanup.

use std::fmt;
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufWriter, Write};
use std::path::{Path, PathBuf};

use crate::time_path::unique_segment_path;

/// Error returned by a `Sink` implementation.
#[derive(Debug)]
pub struct SinkError {
    pub message: String,
    pub source: Option<io::Error>,
}

impl SinkError {
    pub fn new(message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
            source: None,
        }
    }

    pub fn io(context: impl Into<String>, source: io::Error) -> Self {
        let ctx = context.into();
        Self {
            message: format!("{ctx}: {source}"),
            source: Some(source),
        }
    }
}

impl fmt::Display for SinkError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for SinkError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        self.source.as_ref().map(|e| e as &(dyn std::error::Error + 'static))
    }
}

/// Abstract output boundary so local storage can be swapped for HTTP/R2 later
/// without refactoring the RTSP client or fMP4 muxer core.
pub trait Sink {
    /// Opens a new logical segment starting at `unix_secs` and returns its display identifier.
    fn open_segment(&mut self, unix_secs: i64) -> Result<String, SinkError>;

    /// Appends bytes (init segment or moof+mdat fragment) to the currently open segment.
    fn write_all(&mut self, data: &[u8]) -> Result<(), SinkError>;

    /// Flushes buffered bytes so a sudden crash/power loss preserves prior fragments.
    fn flush(&mut self) -> Result<(), SinkError>;

    /// Flushes, syncs metadata/data, and closes the currently open segment.
    fn close_segment(&mut self) -> Result<(), SinkError>;

    /// Returns the currently open segment identifier, if any.
    fn active_id(&self) -> Option<&str>;
}

/// Minimum bytes written before `flush()` re-runs a full directory FIFO scan.
const MIN_PRUNE_CHECK_BYTES: u64 = 4 * 1024 * 1024;
/// Maximum bytes written before `flush()` re-runs a full directory FIFO scan.
const MAX_PRUNE_CHECK_BYTES: u64 = 64 * 1024 * 1024;

/// Local filesystem `Sink` writing `<output_dir>/YYYY-MM-DD/HH-MM-SS.mp4`.
///
/// Tracks total folder bytes across completed `.mp4` segments and performs FIFO deletion
/// of the oldest closed segments when `max_storage_bytes > 0`, never deleting the active file.
pub struct LocalFileSink {
    output_dir: PathBuf,
    utc_offset_minutes: i32,
    max_storage_bytes: u64,
    active_path: Option<PathBuf>,
    active_path_str: Option<String>,
    writer: Option<BufWriter<File>>,
    segment_bytes_written: u64,
    bytes_since_prune: u64,
    pruned_on_close: bool,
}

impl LocalFileSink {
    pub fn new(output_dir: PathBuf, utc_offset_minutes: i32, max_storage_bytes: u64) -> Self {
        Self {
            output_dir,
            utc_offset_minutes,
            max_storage_bytes,
            active_path: None,
            active_path_str: None,
            writer: None,
            segment_bytes_written: 0,
            bytes_since_prune: 0,
            pruned_on_close: false,
        }
    }

    fn prune_check_threshold(&self) -> u64 {
        (self.max_storage_bytes / 10).clamp(MIN_PRUNE_CHECK_BYTES, MAX_PRUNE_CHECK_BYTES)
    }

    /// Runs FIFO pruning directly against `output_dir`, preserving `active_file` if specified.
    ///
    /// Returns `(deleted_files, reclaimed_bytes)`.
    pub fn prune_storage(&self, active_file: Option<&Path>) -> Result<(usize, u64), SinkError> {
        enforce_fifo_limit(&self.output_dir, self.max_storage_bytes, active_file)
    }

    fn canonical_active(&self) -> Option<&Path> {
        self.active_path.as_deref()
    }
}

impl Sink for LocalFileSink {
    fn open_segment(&mut self, unix_secs: i64) -> Result<String, SinkError> {
        if self.writer.is_some() {
            self.close_segment()?;
        }

        let target = unique_segment_path(&self.output_dir, unix_secs, self.utc_offset_minutes)
            .ok_or_else(|| SinkError::new("failed to compute unique segment path"))?;

        if let Some(parent) = target.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| SinkError::io(format!("create_dir_all {}", parent.display()), e))?;
        }

        // Prune before opening unless close_segment() just ran it (avoids double full-tree scan).
        if self.max_storage_bytes > 0 && !self.pruned_on_close {
            let _ = enforce_fifo_limit(&self.output_dir, self.max_storage_bytes, None)?;
            self.bytes_since_prune = 0;
        }
        self.pruned_on_close = false;

        let file = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&target)
            .map_err(|e| SinkError::io(format!("open {}", target.display()), e))?;

        let display = target.to_string_lossy().into_owned();
        self.writer = Some(BufWriter::with_capacity(64 * 1024, file));
        self.active_path = Some(target);
        self.active_path_str = Some(display.clone());
        self.segment_bytes_written = 0;
        Ok(display)
    }

    fn write_all(&mut self, data: &[u8]) -> Result<(), SinkError> {
        let writer = self
            .writer
            .as_mut()
            .ok_or_else(|| SinkError::new("write_all called with no open segment"))?;
        writer
            .write_all(data)
            .map_err(|e| SinkError::io("write segment bytes", e))?;
        let len = data.len() as u64;
        self.segment_bytes_written = self.segment_bytes_written.saturating_add(len);
        self.bytes_since_prune = self.bytes_since_prune.saturating_add(len);
        self.pruned_on_close = false;
        Ok(())
    }

    fn flush(&mut self) -> Result<(), SinkError> {
        let writer = self
            .writer
            .as_mut()
            .ok_or_else(|| SinkError::new("flush called with no open segment"))?;
        writer
            .flush()
            .map_err(|e| SinkError::io("flush segment buffer", e))?;
        writer
            .get_ref()
            .sync_data()
            .map_err(|e| SinkError::io("sync_data segment", e))?;
        if self.max_storage_bytes > 0 && self.bytes_since_prune >= self.prune_check_threshold() {
            let _ = enforce_fifo_limit(
                &self.output_dir,
                self.max_storage_bytes,
                self.canonical_active(),
            )?;
            self.bytes_since_prune = 0;
        }
        Ok(())
    }

    fn close_segment(&mut self) -> Result<(), SinkError> {
        let Some(mut writer) = self.writer.take() else {
            self.active_path = None;
            self.active_path_str = None;
            self.segment_bytes_written = 0;
            return Ok(());
        };
        let wrote_any = self.segment_bytes_written > 0;
        self.segment_bytes_written = 0;
        let active_path = self.active_path.take();
        self.active_path_str = None;

        if !wrote_any {
            drop(writer);
            if let Some(path) = active_path {
                let _ = fs::remove_file(&path);
                if let Some(parent) = path.parent() {
                    if parent != self.output_dir {
                        let _ = fs::remove_dir(parent);
                    }
                }
            }
            return Ok(());
        }

        let flush_res = writer
            .flush()
            .map_err(|e| SinkError::io("flush on segment close", e));
        let sync_res = writer
            .get_ref()
            .sync_all()
            .map_err(|e| SinkError::io("sync_all on segment close", e));
        drop(writer);

        flush_res?;
        sync_res?;

        if self.max_storage_bytes > 0 {
            let _ = enforce_fifo_limit(&self.output_dir, self.max_storage_bytes, None)?;
            self.bytes_since_prune = 0;
            self.pruned_on_close = true;
        }
        Ok(())
    }

    fn active_id(&self) -> Option<&str> {
        self.active_path_str.as_deref()
    }
}

impl Drop for LocalFileSink {
    fn drop(&mut self) {
        if self.writer.is_some() {
            let _ = self.close_segment();
        }
    }
}

#[derive(Debug)]
struct StoredSegment {
    path: PathBuf,
    sort_key: (String, String, u32),
    size: u64,
}

/// Computes `(date_dir, base_hms, collision_idx)` so `00-00-00.mp4` < `00-00-00_1.mp4` < `00-00-00_10.mp4`.
fn segment_sort_key(root: &Path, path: &Path) -> (String, String, u32) {
    let rel = path.strip_prefix(root).unwrap_or(path);
    let mut comps = rel.components();
    let first = comps
        .next()
        .map(|c| c.as_os_str().to_string_lossy().into_owned())
        .unwrap_or_default();
    let file_name = path
        .file_stem()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_default();
    let (base, idx) = match file_name.split_once('_') {
        Some((b, n)) => match n.parse::<u32>() {
            Ok(parsed) => (b.to_string(), parsed),
            Err(_) => (file_name, 0),
        },
        None => (file_name, 0),
    };
    (first, base, idx)
}

fn collect_mp4_files(root: &Path, dir: &Path, out: &mut Vec<StoredSegment>) -> Result<(), SinkError> {
    let entries = match fs::read_dir(dir) {
        Ok(e) => e,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(SinkError::io(format!("read_dir {}", dir.display()), e)),
    };

    for entry in entries {
        let entry = entry.map_err(|e| SinkError::io(format!("read_dir entry {}", dir.display()), e))?;
        let path = entry.path();
        let meta = match entry.metadata() {
            Ok(m) => m,
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Err(e) => return Err(SinkError::io(format!("metadata {}", path.display()), e)),
        };
        if meta.is_dir() {
            collect_mp4_files(root, &path, out)?;
        } else if meta.is_file()
            && path
                .extension()
                .and_then(|s| s.to_str())
                .is_some_and(|ext| ext.eq_ignore_ascii_case("mp4"))
        {
            out.push(StoredSegment {
                sort_key: segment_sort_key(root, &path),
                size: meta.len(),
                path,
            });
        }
    }
    Ok(())
}

/// Deletes the oldest `.mp4` segments inside `output_dir` until total `.mp4` bytes are
/// `<= max_storage_bytes` (or no deletable closed segments remain).
///
/// `active_file` is strictly excluded from deletion even if total size still exceeds the cap.
pub fn enforce_fifo_limit(
    output_dir: &Path,
    max_storage_bytes: u64,
    active_file: Option<&Path>,
) -> Result<(usize, u64), SinkError> {
    if max_storage_bytes == 0 {
        return Ok((0, 0));
    }

    let mut segments = Vec::new();
    collect_mp4_files(output_dir, output_dir, &mut segments)?;
    segments.sort_by(|a, b| a.sort_key.cmp(&b.sort_key).then_with(|| a.path.cmp(&b.path)));

    let mut total_bytes: u64 = segments.iter().fold(0u64, |acc, s| acc.saturating_add(s.size));
    if total_bytes <= max_storage_bytes {
        return Ok((0, 0));
    }

    let active_canon = active_file.and_then(|p| fs::canonicalize(p).ok());
    let mut deleted_count = 0usize;
    let mut reclaimed_bytes = 0u64;

    for seg in segments {
        if total_bytes <= max_storage_bytes {
            break;
        }
        let is_active = match active_file {
            Some(act) => {
                if seg.path == act {
                    true
                } else if let Some(ref act_c) = active_canon {
                    fs::canonicalize(&seg.path).ok().as_ref() == Some(act_c)
                } else {
                    false
                }
            }
            None => false,
        };
        if is_active {
            continue;
        }

        match fs::remove_file(&seg.path) {
            Ok(()) => {
                reclaimed_bytes = reclaimed_bytes.saturating_add(seg.size);
                deleted_count += 1;
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(SinkError::io(format!("remove_file {}", seg.path.display()), e)),
        }
        total_bytes = total_bytes.saturating_sub(seg.size);

        // Clean up date subdirectory if it became empty (never remove output_dir itself).
        if let Some(parent) = seg.path.parent() {
            if parent != output_dir {
                let _ = fs::remove_dir(parent);
            }
        }
    }

    Ok((deleted_count, reclaimed_bytes))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn unique_test_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "ezviz_sink_test_{tag}_{}_{}",
            std::process::id(),
            crate::time_path::now_unix_secs()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).expect("mkdir");
        dir
    }

    #[test]
    fn fifo_deletes_oldest_and_never_deletes_active_file() {
        let dir = unique_test_dir("fifo_active");
        let d1 = dir.join("2026-12-30");
        let d2 = dir.join("2026-12-31");
        fs::create_dir_all(&d1).expect("d1");
        fs::create_dir_all(&d2).expect("d2");

        let f1 = d1.join("23-50-00.mp4");
        let f2 = d2.join("00-00-00.mp4");
        let f3 = d2.join("00-00-00_1.mp4");
        let f_active = d2.join("00-00-00_10.mp4");

        fs::write(&f1, vec![1u8; 100]).expect("f1");
        fs::write(&f2, vec![2u8; 100]).expect("f2");
        fs::write(&f3, vec![3u8; 100]).expect("f3");
        fs::write(&f_active, vec![4u8; 250]).expect("f_active");

        // Cap at 200 bytes; even though active file alone is 250 bytes, it MUST survive.
        let (deleted, reclaimed) =
            enforce_fifo_limit(&dir, 200, Some(&f_active)).expect("prune ok");
        assert_eq!(deleted, 3);
        assert_eq!(reclaimed, 300);
        assert!(!f1.exists());
        assert!(!f2.exists());
        assert!(!f3.exists());
        assert!(!d1.exists(), "empty date dir should be removed");
        assert!(f_active.exists(), "active file must never be deleted");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn fifo_keeps_newest_closed_segments_within_limit() {
        let dir = unique_test_dir("fifo_cap");
        let d = dir.join("2026-12-31");
        fs::create_dir_all(&d).expect("d");

        let f1 = d.join("01-00-00.mp4");
        let f2 = d.join("01-10-00.mp4");
        let f3 = d.join("01-20-00.mp4");
        fs::write(&f1, vec![0u8; 100]).expect("f1");
        fs::write(&f2, vec![0u8; 100]).expect("f2");
        fs::write(&f3, vec![0u8; 100]).expect("f3");

        let (deleted, reclaimed) = enforce_fifo_limit(&dir, 200, None).expect("prune ok");
        assert_eq!(deleted, 1);
        assert_eq!(reclaimed, 100);
        assert!(!f1.exists());
        assert!(f2.exists());
        assert!(f3.exists());

        let _ = fs::remove_dir_all(&dir);
    }
}
