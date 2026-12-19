use encoding_rs::{Encoding, GB18030, UTF_16BE, UTF_16LE};
use lofty::file::TaggedFileExt;
use lofty::probe::Probe;
use lofty::tag::ItemKey;
use std::collections::BTreeMap;
use std::fs;
use std::path::Path;

#[derive(Debug, Clone, uniffi::Record)]
pub struct LyricLine {
    pub time_ms: u64,
    pub text: String,
    pub translation: Option<String>,
}

/// Decodes raw `.lrc` file bytes into UTF-8 text by auto-detecting common encodings:
/// - UTF-8 BOM, UTF-16 LE BOM, UTF-16 BE BOM
/// - BOM-less UTF-16 LE / UTF-16 BE (detected via NUL-byte stride heuristic)
/// - Valid UTF-8
/// - Chinese GBK / GB2312 / GB18030 fallback (NetEase / QQ Music / KuGou `.lrc` files)
pub fn decode_lrc_bytes(bytes: &[u8]) -> String {
    if bytes.is_empty() {
        return String::new();
    }

    if let Some((encoding, bom_len)) = Encoding::for_bom(bytes) {
        let (decoded, _) = encoding.decode_without_bom_handling(&bytes[bom_len..]);
        return decoded.into_owned();
    }

    // Detect BOM-less UTF-16 LE / BE before UTF-8 check, because NUL bytes are valid UTF-8.
    if bytes.len() >= 4 && bytes.len().is_multiple_of(2) {
        let sample_len = bytes.len().min(256) & !1;
        let sample_pairs = sample_len / 2;
        let mut nul_even = 0usize;
        let mut nul_odd = 0usize;
        for chunk in bytes[..sample_len].as_chunks::<2>().0 {
            if chunk[0] == 0 {
                nul_even += 1;
            }
            if chunk[1] == 0 {
                nul_odd += 1;
            }
        }
        if nul_odd > sample_pairs / 4 && nul_odd >= nul_even * 4 {
            let (decoded, _) = UTF_16LE.decode_without_bom_handling(bytes);
            return decoded.into_owned();
        }
        if nul_even > sample_pairs / 4 && nul_even >= nul_odd * 4 {
            let (decoded, _) = UTF_16BE.decode_without_bom_handling(bytes);
            return decoded.into_owned();
        }
    }

    if let Ok(utf8) = std::str::from_utf8(bytes) {
        return utf8.trim_start_matches('\u{feff}').to_string();
    }

    let (decoded, _, _) = GB18030.decode(bytes);
    decoded.into_owned()
}

/// Loads synced lyrics for an audio track:
/// 1) Companion `.lrc` (or `.LRC`) file next to the audio file with encoding auto-detection
/// 2) Embedded `LYRICS` / `USLT` tag inside the audio file via Lofty
pub fn load_lyrics_for_track<P: AsRef<Path>>(audio_path: P) -> Vec<LyricLine> {
    let path = audio_path.as_ref();
    let candidate_paths = [path.with_extension("lrc"), path.with_extension("LRC")];
    for lrc_path in candidate_paths {
        if lrc_path.exists() {
            if let Ok(bytes) = fs::read(&lrc_path) {
                let content = decode_lrc_bytes(&bytes);
                let parsed = parse_lrc(&content);
                if !parsed.is_empty() {
                    return parsed;
                }
            }
        }
    }

    // Fallback to embedded lyrics inside audio metadata
    if let Ok(probe) = Probe::open(path) {
        if let Ok(tagged) = probe.read() {
            if let Some(tag) = tagged.primary_tag().or_else(|| tagged.first_tag()) {
                if let Some(raw) = tag.get_string(&ItemKey::Lyrics) {
                    return parse_lrc_or_plain(raw);
                }
            }
        }
    }

    Vec::new()
}

/// Parses synced LRC text, falling back to plain unsynced lines (spaced 4s apart) when no timestamps exist.
pub fn parse_lrc_or_plain(raw: &str) -> Vec<LyricLine> {
    let parsed = parse_lrc(raw);
    if !parsed.is_empty() {
        return parsed;
    }
    raw.trim_start_matches('\u{feff}')
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty())
        .enumerate()
        .map(|(i, l)| LyricLine {
            time_ms: i as u64 * 4000,
            text: l.to_string(),
            translation: None,
        })
        .collect()
}

/// Parses standard LRC format including:
/// - `[mm:ss.xx]` or `[mm:ss.xxx]`
/// - Multiple timestamps per line `[00:12.00][01:02.00]Chorus`
/// - `[offset:+/-ms]` calibration
/// - Bilingual lyrics: lines sharing the exact same timestamp merge into `text` + `translation`
pub fn parse_lrc(content: &str) -> Vec<LyricLine> {
    let mut offset_ms: i64 = 0;
    let mut entries: Vec<(i64, String)> = Vec::new();

    for raw_line in content.trim_start_matches('\u{feff}').lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if let Some(inner) = line
            .strip_prefix("[offset:")
            .and_then(|s| s.strip_suffix(']'))
        {
            if let Ok(val) = inner.trim().parse::<i64>() {
                offset_ms = val;
            }
            continue;
        }

        let mut timestamps = Vec::new();
        let mut rest = line;
        while rest.starts_with('[') {
            if let Some(close) = rest.find(']') {
                let tag = &rest[1..close];
                if let Some(ms) = parse_timestamp(tag) {
                    timestamps.push(ms);
                    rest = &rest[close + 1..];
                } else {
                    // Metadata tag like [ti:...], [ar:...] -> stop parsing this line
                    timestamps.clear();
                    break;
                }
            } else {
                break;
            }
        }

        let text = rest.trim();
        if !timestamps.is_empty() && !text.is_empty() {
            for ts in timestamps {
                entries.push((ts, text.to_string()));
            }
        }
    }

    // Merge identical timestamps into bilingual (text + translation)
    let mut merged: BTreeMap<u64, LyricLine> = BTreeMap::new();
    for (ts, text) in entries {
        let adjusted = (ts + offset_ms).max(0) as u64;
        merged
            .entry(adjusted)
            .and_modify(|existing| {
                if existing.translation.is_none() && existing.text != text {
                    existing.translation = Some(text.clone());
                }
            })
            .or_insert(LyricLine {
                time_ms: adjusted,
                text,
                translation: None,
            });
    }

    merged.into_values().collect()
}

fn parse_timestamp(tag: &str) -> Option<i64> {
    let (min_str, sec_part) = tag.split_once(':')?;
    let mins: i64 = min_str.trim().parse().ok()?;
    let (sec_str, frac_str) = match sec_part.split_once('.') {
        Some((s, f)) => (s, Some(f)),
        None => (sec_part, None),
    };
    let secs: i64 = sec_str.trim().parse().ok()?;
    let millis: i64 = match frac_str {
        Some(f) => {
            let digits: String = f.trim().chars().take(3).collect();
            match digits.len() {
                0 => 0,
                1 => digits.parse::<i64>().ok()? * 100,
                2 => digits.parse::<i64>().ok()? * 10,
                _ => digits.parse::<i64>().ok()?,
            }
        }
        None => 0,
    };
    Some(mins * 60_000 + secs * 1_000 + millis)
}

/// Returns the index of the currently active lyric line for `position_ms`, if any.
pub fn find_active_line(lines: &[LyricLine], position_ms: u64) -> Option<u32> {
    if lines.is_empty() {
        return None;
    }
    let idx = lines.partition_point(|l| l.time_ms <= position_ms);
    if idx == 0 {
        None
    } else {
        Some((idx - 1) as u32)
    }
}
