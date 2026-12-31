//! Minimal UTC-offset civil date/time formatting and segment rotation helpers.
//!
//! Avoids pulling `chrono`/`time` into the Android binary by implementing
//! Howard Hinnant's `civil_from_days` algorithm directly in integer arithmetic.

use std::path::{Path, PathBuf};

/// Calendar date and wall-clock time broken down at a fixed UTC offset.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LocalDateTime {
    pub year: i32,
    pub month: u8,
    pub day: u8,
    pub hour: u8,
    pub minute: u8,
    pub second: u8,
}

impl LocalDateTime {
    /// Converts a Unix timestamp in seconds plus a signed UTC offset (in minutes)
    /// into a broken-down local date/time.
    ///
    /// Returns `None` if arithmetic overflows `i64` or the resulting year cannot fit in `i32`.
    pub fn from_unix_secs(unix_secs: i64, utc_offset_minutes: i32) -> Option<Self> {
        let offset_secs = i64::from(utc_offset_minutes).checked_mul(60)?;
        let local_secs = unix_secs.checked_add(offset_secs)?;
        let days = local_secs.div_euclid(86_400);
        let secs_of_day = local_secs.rem_euclid(86_400) as u32;

        let (year, month, day) = civil_from_days(days)?;
        let hour = (secs_of_day / 3_600) as u8;
        let minute = ((secs_of_day % 3_600) / 60) as u8;
        let second = (secs_of_day % 60) as u8;

        Some(Self {
            year,
            month,
            day,
            hour,
            minute,
            second,
        })
    }

    /// Formats the date directory name (`YYYY-MM-DD`).
    pub fn date_dir(&self) -> String {
        format!("{:04}-{:02}-{:02}", self.year, self.month, self.day)
    }

    /// Formats the segment filename (`HH-MM-SS.mp4`).
    pub fn segment_filename(&self) -> String {
        format!("{:02}-{:02}-{:02}.mp4", self.hour, self.minute, self.second)
    }

    /// Formats the relative path (`YYYY-MM-DD/HH-MM-SS.mp4`).
    pub fn relative_segment_path(&self) -> PathBuf {
        PathBuf::from(self.date_dir()).join(self.segment_filename())
    }
}

/// Howard Hinnant's `civil_from_days`: converts days since 1970-01-01 to `(year, month, day)`.
fn civil_from_days(days_since_epoch: i64) -> Option<(i32, u8, u8)> {
    let z = days_since_epoch.checked_add(719_468)?;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64; // [0, 146096]
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365; // [0, 399]
    let y = (yoe as i64) + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100); // [0, 365]
    let mp = (5 * doy + 2) / 153; // [0, 11]
    let d = doy - (153 * mp + 2) / 5 + 1; // [1, 31]
    let m = if mp < 10 { mp + 3 } else { mp - 9 }; // [1, 12]
    let year_i64 = y + i64::from(m <= 2);
    let year = i32::try_from(year_i64).ok()?;
    Some((year, m as u8, d as u8))
}

/// Builds the full segment path `<output_dir>/YYYY-MM-DD/HH-MM-SS.mp4` for the given
/// Unix timestamp and UTC offset in minutes (default `+360` for `UTC+06:00`).
pub fn build_segment_path(output_dir: &Path, unix_secs: i64, utc_offset_minutes: i32) -> Option<PathBuf> {
    let dt = LocalDateTime::from_unix_secs(unix_secs, utc_offset_minutes)?;
    Some(output_dir.join(dt.relative_segment_path()))
}

/// Resolves a non-colliding segment path if two segments happen to open within the same
/// wall-clock second (for example after an immediate reconnect or SPS/PPS change).
///
/// The first segment uses `HH-MM-SS.mp4`; subsequent collisions in the same second use
/// `HH-MM-SS_1.mp4`, `HH-MM-SS_2.mp4`, ... up to `999`.
pub fn unique_segment_path(output_dir: &Path, unix_secs: i64, utc_offset_minutes: i32) -> Option<PathBuf> {
    let dt = LocalDateTime::from_unix_secs(unix_secs, utc_offset_minutes)?;
    let dir = output_dir.join(dt.date_dir());
    let base = dir.join(dt.segment_filename());
    if !base.exists() {
        return Some(base);
    }
    let stem = format!("{:02}-{:02}-{:02}", dt.hour, dt.minute, dt.second);
    for idx in 1..=999u16 {
        let candidate = dir.join(format!("{stem}_{idx}.mp4"));
        if !candidate.exists() {
            return Some(candidate);
        }
    }
    None
}

/// Parses an ISO UTC offset string like `"+06:00"`, `"-05:30"`, or `"Z"` into minutes.
pub fn parse_utc_offset_minutes(s: &str) -> Result<i32, String> {
    let trimmed = s.trim();
    if trimmed.eq_ignore_ascii_case("Z") {
        return Ok(0);
    }
    let (sign, rest) = if let Some(r) = trimmed.strip_prefix('+') {
        (1, r)
    } else if let Some(r) = trimmed.strip_prefix('-') {
        (-1, r)
    } else {
        return Err(format!("invalid UTC offset '{trimmed}': expected +HH:MM, -HH:MM, or Z"));
    };
    let (h_str, m_str) = rest
        .split_once(':')
        .ok_or_else(|| format!("invalid UTC offset '{trimmed}': missing ':'"))?;
    if h_str.is_empty()
        || m_str.is_empty()
        || !h_str.bytes().all(|b| b.is_ascii_digit())
        || !m_str.bytes().all(|b| b.is_ascii_digit())
    {
        return Err(format!("invalid UTC offset '{trimmed}': expected +HH:MM, -HH:MM, or Z"));
    }
    let hours: i32 = h_str
        .parse()
        .map_err(|_| format!("invalid UTC offset hours in '{trimmed}'"))?;
    let minutes: i32 = m_str
        .parse()
        .map_err(|_| format!("invalid UTC offset minutes in '{trimmed}'"))?;
    if !(0..=14).contains(&hours) || !(0..=59).contains(&minutes) {
        return Err(format!("UTC offset out of range in '{trimmed}'"));
    }
    let total = hours * 60 + minutes;
    if total > 14 * 60 {
        return Err(format!("UTC offset out of range in '{trimmed}'"));
    }
    Ok(sign * total)
}

/// Determines whether a segment should rotate on the current frame.
///
/// Rotation is permitted ONLY on an IDR/random-access-point keyframe once elapsed segment
/// duration reaches `segment_duration_secs`, OR when codec parameters change mid-stream.
pub fn should_rotate_segment(
    elapsed_secs: f64,
    segment_duration_secs: u64,
    is_keyframe: bool,
    params_changed: bool,
) -> bool {
    if params_changed && is_keyframe {
        return true;
    }
    if segment_duration_secs == 0 {
        return false;
    }
    is_keyframe && elapsed_secs >= (segment_duration_secs as f64)
}

/// Returns current Unix timestamp in seconds, returning 0 only if the clock precedes 1970.
pub fn now_unix_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn utc_plus_6_midnight_rollover() {
        // 2026-12-31T18:00:00Z == 2027-01-01T00:00:00+06:00
        // 2026-12-31 18:00:00 UTC = let's compute exact epoch:
        // Days from 1970-01-01 to 2027-01-01:
        // 57 years; leap years in [1970, 2026]: 1972..=2024 step 4 => (2024-1972)/4 + 1 = 14 leaps.
        // 57 * 365 + 14 = 20805 + 14 = 20819 days.
        // 2027-01-01T00:00:00Z = 20819 * 86400 = 1_798_761_600.
        // Minus 6 hours (21600) => 1_798_740_000.
        let unix_utc = 1_798_740_000_i64;
        let dt_utc = LocalDateTime::from_unix_secs(unix_utc, 0).expect("valid utc");
        assert_eq!(dt_utc.date_dir(), "2026-12-31");
        assert_eq!(dt_utc.segment_filename(), "18-00-00.mp4");

        let dt_bd = LocalDateTime::from_unix_secs(unix_utc, 360).expect("valid bd");
        assert_eq!(dt_bd.date_dir(), "2027-01-01");
        assert_eq!(dt_bd.segment_filename(), "00-00-00.mp4");

        let path = build_segment_path(Path::new("/rec"), unix_utc, 360).expect("path");
        assert_eq!(path, PathBuf::from("/rec/2027-01-01/00-00-00.mp4"));
    }

    #[test]
    fn leap_day_handling() {
        // 2024-02-29T23:59:59Z = 2024 is leap; days to 2024-01-01 = 54*365 + 13 = 19723
        // Jan (31) + Feb 28 days = 59 => day 19782 is 2024-02-29
        let unix = 19_782_i64 * 86_400 + 86_399;
        let dt_utc = LocalDateTime::from_unix_secs(unix, 0).expect("valid");
        assert_eq!(dt_utc.date_dir(), "2024-02-29");
        assert_eq!(dt_utc.segment_filename(), "23-59-59.mp4");

        let dt_bd = LocalDateTime::from_unix_secs(unix, 360).expect("valid");
        assert_eq!(dt_bd.date_dir(), "2024-03-01");
        assert_eq!(dt_bd.segment_filename(), "05-59-59.mp4");
    }

    #[test]
    fn epoch_and_negative_offset() {
        let dt_epoch = LocalDateTime::from_unix_secs(0, 0).expect("epoch");
        assert_eq!(dt_epoch.date_dir(), "1970-01-01");
        assert_eq!(dt_epoch.segment_filename(), "00-00-00.mp4");

        let dt_neg = LocalDateTime::from_unix_secs(0, -300).expect("neg");
        assert_eq!(dt_neg.date_dir(), "1969-12-31");
        assert_eq!(dt_neg.segment_filename(), "19-00-00.mp4");
    }

    #[test]
    fn parse_offsets() {
        assert_eq!(parse_utc_offset_minutes("+06:00").expect("ok"), 360);
        assert_eq!(parse_utc_offset_minutes("-05:30").expect("ok"), -330);
        assert_eq!(parse_utc_offset_minutes("Z").expect("ok"), 0);
        assert!(parse_utc_offset_minutes("06:00").is_err());
        assert!(parse_utc_offset_minutes("+15:00").is_err());
        assert!(parse_utc_offset_minutes("+06:60").is_err());
    }

    #[test]
    fn rotation_cuts_only_on_keyframe() {
        assert!(!should_rotate_segment(599.9, 600, true, false));
        assert!(!should_rotate_segment(600.0, 600, false, false));
        assert!(!should_rotate_segment(615.0, 600, false, false));
        assert!(should_rotate_segment(600.0, 600, true, false));
        assert!(should_rotate_segment(12.0, 600, true, true));
        assert!(!should_rotate_segment(12.0, 600, false, true));
        assert!(!should_rotate_segment(9999.0, 0, true, false));
    }

    #[test]
    fn unique_path_disambiguates_same_second() {
        let dir = std::env::temp_dir().join(format!(
            "ezviz_time_path_test_{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let unix = 1_798_740_000_i64;
        let p0 = unique_segment_path(&dir, unix, 360).expect("p0");
        assert_eq!(p0, dir.join("2027-01-01/00-00-00.mp4"));
        std::fs::create_dir_all(p0.parent().expect("parent")).expect("mkdir");
        std::fs::write(&p0, b"x").expect("write");

        let p1 = unique_segment_path(&dir, unix, 360).expect("p1");
        assert_eq!(p1, dir.join("2027-01-01/00-00-00_1.mp4"));
        let _ = std::fs::remove_dir_all(&dir);
    }
}
