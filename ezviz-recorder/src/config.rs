//! Runtime configuration loaded strictly from JSON (JNI) or environment variables (CLI).
//!
//! No RTSP URLs, usernames, or verification codes are ever hardcoded.

use std::fmt;
use std::path::PathBuf;

use serde::{Deserialize, Serialize};
use url::Url;

use crate::time_path::parse_utc_offset_minutes;

pub const DEFAULT_SEGMENT_DURATION_SECS: u64 = 600;
pub const DEFAULT_READ_TIMEOUT_SECS: u64 = 12;
pub const DEFAULT_FRAGMENT_MIN_MS: u64 = 1_000;
pub const DEFAULT_FRAGMENT_MAX_MS: u64 = 2_000;
pub const DEFAULT_UTC_OFFSET_MINUTES: i32 = 360; // UTC+06:00

/// Recorder engine configuration.
#[derive(Clone, Serialize, Deserialize)]
pub struct RecorderConfig {
    /// Full RTSP URL (e.g. `rtsp://<camera-ip>:554/h264/ch1/main/av_stream` or
    /// `rtsp://<camera-ip>:554/Streaming/Channels/101`).
    pub rtsp_url: String,
    /// RTSP Digest Auth username.
    #[serde(default)]
    pub username: String,
    /// RTSP Digest Auth password (camera 6-letter verification code).
    #[serde(default)]
    pub password: String,
    /// Root directory for rotated fMP4 files (`<output_dir>/YYYY-MM-DD/HH-MM-SS.mp4`).
    pub output_dir: PathBuf,
    /// Segment rotation target duration in seconds (default 600 = 10 minutes).
    #[serde(default = "default_segment_duration_secs")]
    pub segment_duration_secs: u64,
    /// Fixed UTC offset in minutes (default 360 = +06:00).
    #[serde(default = "default_utc_offset_minutes")]
    pub utc_offset_minutes: i32,
    /// Optional record audio track toggle (default false).
    #[serde(default)]
    pub record_audio: bool,
    /// Maximum total bytes stored in `output_dir`; 0 disables FIFO pruning.
    #[serde(default)]
    pub max_storage_bytes: u64,
    /// Active frame read timeout in seconds before forcing disconnect (default 12).
    #[serde(default = "default_read_timeout_secs")]
    pub read_timeout_secs: u64,
    /// Minimum elapsed fragment duration in ms before cutting on a keyframe (default 1000).
    #[serde(default = "default_fragment_min_ms")]
    pub fragment_min_ms: u64,
    /// Maximum elapsed fragment duration in ms before flushing even without a keyframe (default 2000).
    #[serde(default = "default_fragment_max_ms")]
    pub fragment_max_ms: u64,
}

impl fmt::Debug for RecorderConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RecorderConfig")
            .field("rtsp_url", &redact_url_userinfo(&self.rtsp_url))
            .field("username", &self.username)
            .field("password", &"<redacted>")
            .field("output_dir", &self.output_dir)
            .field("segment_duration_secs", &self.segment_duration_secs)
            .field("utc_offset_minutes", &self.utc_offset_minutes)
            .field("record_audio", &self.record_audio)
            .field("max_storage_bytes", &self.max_storage_bytes)
            .field("read_timeout_secs", &self.read_timeout_secs)
            .field("fragment_min_ms", &self.fragment_min_ms)
            .field("fragment_max_ms", &self.fragment_max_ms)
            .finish()
    }
}

fn default_segment_duration_secs() -> u64 {
    DEFAULT_SEGMENT_DURATION_SECS
}

fn default_utc_offset_minutes() -> i32 {
    DEFAULT_UTC_OFFSET_MINUTES
}

fn default_read_timeout_secs() -> u64 {
    DEFAULT_READ_TIMEOUT_SECS
}

fn default_fragment_min_ms() -> u64 {
    DEFAULT_FRAGMENT_MIN_MS
}

fn default_fragment_max_ms() -> u64 {
    DEFAULT_FRAGMENT_MAX_MS
}

/// Removes any embedded username/password from an RTSP URL before surfacing in events/logs.
pub fn redact_url_userinfo(raw: &str) -> String {
    match Url::parse(raw) {
        Ok(mut u) => {
            if !u.username().is_empty() {
                let _ = u.set_username("REDACTED");
            }
            if u.password().is_some() {
                let _ = u.set_password(Some("REDACTED"));
            }
            u.to_string()
        }
        Err(_) => "<invalid-url>".to_string(),
    }
}

impl RecorderConfig {
    /// Parses configuration from a JSON string and validates all fields.
    pub fn from_json(json: &str) -> Result<Self, String> {
        let cfg: Self =
            serde_json::from_str(json).map_err(|e| format!("invalid config JSON: {e}"))?;
        cfg.validate()?;
        Ok(cfg)
    }

    /// Loads configuration strictly from environment variables for the CLI probe binary.
    ///
    /// Required: `RTSP_URL`, `OUT_DIR`.
    /// Optional: `RTSP_USER`, `RTSP_PASS`, `SEGMENT_DURATION_SECS`, `UTC_OFFSET` (e.g. `+06:00`),
    /// `RECORD_AUDIO` (`1`/`true`), `MAX_STORAGE_BYTES`, `READ_TIMEOUT_SECS`.
    pub fn from_env() -> Result<Self, String> {
        let rtsp_url = std::env::var("RTSP_URL")
            .map_err(|_| "missing required env var RTSP_URL".to_string())?;
        let output_dir = PathBuf::from(
            std::env::var("OUT_DIR").map_err(|_| "missing required env var OUT_DIR".to_string())?,
        );
        let username = std::env::var("RTSP_USER").unwrap_or_default();
        let password = std::env::var("RTSP_PASS").unwrap_or_default();
        let segment_duration_secs = match std::env::var("SEGMENT_DURATION_SECS") {
            Ok(v) if !v.trim().is_empty() => v
                .trim()
                .parse::<u64>()
                .map_err(|_| format!("invalid SEGMENT_DURATION_SECS: '{v}'"))?,
            _ => DEFAULT_SEGMENT_DURATION_SECS,
        };
        let utc_offset_minutes = match std::env::var("UTC_OFFSET") {
            Ok(v) if !v.trim().is_empty() => parse_utc_offset_minutes(&v)?,
            _ => DEFAULT_UTC_OFFSET_MINUTES,
        };
        let record_audio = match std::env::var("RECORD_AUDIO") {
            Ok(v) => matches!(v.trim().to_ascii_lowercase().as_str(), "1" | "true" | "yes"),
            Err(_) => false,
        };
        let max_storage_bytes = match std::env::var("MAX_STORAGE_BYTES") {
            Ok(v) if !v.trim().is_empty() => v
                .trim()
                .parse::<u64>()
                .map_err(|_| format!("invalid MAX_STORAGE_BYTES: '{v}'"))?,
            _ => 0,
        };
        let read_timeout_secs = match std::env::var("READ_TIMEOUT_SECS") {
            Ok(v) if !v.trim().is_empty() => v
                .trim()
                .parse::<u64>()
                .map_err(|_| format!("invalid READ_TIMEOUT_SECS: '{v}'"))?,
            _ => DEFAULT_READ_TIMEOUT_SECS,
        };

        let cfg = Self {
            rtsp_url,
            username,
            password,
            output_dir,
            segment_duration_secs,
            utc_offset_minutes,
            record_audio,
            max_storage_bytes,
            read_timeout_secs,
            fragment_min_ms: DEFAULT_FRAGMENT_MIN_MS,
            fragment_max_ms: DEFAULT_FRAGMENT_MAX_MS,
        };
        cfg.validate()?;
        Ok(cfg)
    }

    /// Validates URL scheme, host, timeouts, and UTC offset bounds.
    pub fn validate(&self) -> Result<(), String> {
        let parsed = Url::parse(&self.rtsp_url)
            .map_err(|e| format!("invalid rtsp_url: {e}"))?;
        if parsed.scheme() != "rtsp" {
            return Err(format!(
                "unsupported URL scheme '{}': only 'rtsp' over TCP interleaved is permitted",
                parsed.scheme()
            ));
        }
        if parsed.host_str().is_none() {
            return Err("rtsp_url is missing host".to_string());
        }
        if self.output_dir.as_os_str().is_empty() {
            return Err("output_dir must not be empty".to_string());
        }
        if !(-14 * 60..=14 * 60).contains(&self.utc_offset_minutes) {
            return Err(format!(
                "utc_offset_minutes {} out of range [-840, 840]",
                self.utc_offset_minutes
            ));
        }
        if self.read_timeout_secs == 0 {
            return Err("read_timeout_secs must be >= 1".to_string());
        }
        if self.fragment_max_ms == 0 || self.fragment_min_ms > self.fragment_max_ms {
            return Err(
                "fragment_max_ms must be >= 1 and fragment_min_ms <= fragment_max_ms".to_string(),
            );
        }
        Ok(())
    }

    /// Returns parsed `Url` and effective credentials (preferring explicit config fields
    /// and falling back to userinfo embedded in `rtsp_url` only if explicit fields are empty).
    pub fn parsed_url_and_credentials(&self) -> Result<(Url, Option<(String, String)>), String> {
        let mut parsed =
            Url::parse(&self.rtsp_url).map_err(|e| format!("invalid rtsp_url: {e}"))?;
        let url_user = parsed.username().to_string();
        let url_pass = parsed.password().map(ToString::to_string);

        // Strip any embedded credentials before handing the URL to retina so auth is explicit.
        if !url_user.is_empty() || url_pass.is_some() {
            let _ = parsed.set_username("");
            let _ = parsed.set_password(None);
        }

        let creds = if !self.password.is_empty() {
            let user = if !self.username.is_empty() {
                self.username.clone()
            } else {
                url_user
            };
            Some((user, self.password.clone()))
        } else if url_pass.is_some() || !url_user.is_empty() {
            let user = if !url_user.is_empty() {
                url_user
            } else {
                self.username.clone()
            };
            Some((user, url_pass.unwrap_or_default()))
        } else if !self.username.is_empty() {
            Some((self.username.clone(), String::new()))
        } else {
            None
        };
        Ok((parsed, creds))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn config_json_defaults_and_redaction() {
        let raw = r#"{
            "rtsp_url": "rtsp://admin:SECRET@192.0.2.10:554/h264/ch1/main/av_stream",
            "username": "u",
            "password": "p",
            "output_dir": "/tmp/out"
        }"#;
        let cfg = RecorderConfig::from_json(raw).expect("valid config");
        assert_eq!(cfg.segment_duration_secs, 600);
        assert_eq!(cfg.utc_offset_minutes, 360);
        assert!(!cfg.record_audio);
        assert_eq!(cfg.read_timeout_secs, 12);
        assert_eq!(cfg.max_storage_bytes, 0);

        let dbg = format!("{cfg:?}");
        assert!(!dbg.contains("SECRET"));
        assert!(!dbg.contains("\"p\""));

        let (url, creds) = cfg.parsed_url_and_credentials().expect("parsed");
        assert_eq!(url.username(), "");
        assert!(url.password().is_none());
        assert_eq!(creds, Some(("u".to_string(), "p".to_string())));
    }

    #[test]
    fn rejects_non_rtsp_scheme() {
        let raw = r#"{
            "rtsp_url": "rtsps://192.0.2.10:322/Streaming/Channels/101",
            "output_dir": "/tmp/out"
        }"#;
        assert!(RecorderConfig::from_json(raw).is_err());
    }

    #[test]
    fn uses_url_password_when_explicit_password_is_empty() {
        let raw = r#"{
            "rtsp_url": "rtsp://admin:MYCODE@192.0.2.10:554/h264/ch1/main/av_stream",
            "username": "admin",
            "password": "",
            "output_dir": "/tmp/out"
        }"#;
        let cfg = RecorderConfig::from_json(raw).expect("valid config");
        let (url, creds) = cfg.parsed_url_and_credentials().expect("parsed");
        assert_eq!(url.username(), "");
        assert!(url.password().is_none());
        assert_eq!(creds, Some(("admin".to_string(), "MYCODE".to_string())));
    }
}
