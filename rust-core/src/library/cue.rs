use crate::lyrics::parser::decode_lrc_bytes;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CueTrack {
    pub track_number: u32,
    pub title: String,
    pub performer: Option<String>,
    pub start_ms: u64,
    pub end_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CueSheet {
    pub album_title: Option<String>,
    pub album_performer: Option<String>,
    pub audio_file: String,
    pub tracks: Vec<CueTrack>,
}

/// Strips any `#cueNN` virtual track suffix to obtain the real backing audio file path.
pub fn strip_cue_virtual_path(path: &str) -> &str {
    path.split_once("#cue").map_or(path, |(real, _)| real)
}

/// Decodes raw `.cue` bytes (UTF-8 / UTF-8 BOM / UTF-16 LE/BE / GBK/GB18030) and parses the CUE sheet.
pub fn parse_cue_bytes(bytes: &[u8]) -> Result<CueSheet, String> {
    let text = decode_lrc_bytes(bytes);
    parse_cue_str(&text)
}

/// Parses CUE sheet text, extracting album metadata, referenced `FILE`, and each `TRACK` with `INDEX 01`.
pub fn parse_cue_str(content: &str) -> Result<CueSheet, String> {
    let mut album_title: Option<String> = None;
    let mut album_performer: Option<String> = None;
    let mut audio_file: Option<String> = None;
    let mut tracks: Vec<CueTrack> = Vec::new();
    let mut current_track: Option<CueTrack> = None;

    for raw_line in content.trim_start_matches('\u{feff}').lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        let upper = line.to_ascii_uppercase();

        if upper.starts_with("FILE ") {
            if let Some(fname) = parse_file_directive(&line[5..]) {
                audio_file = Some(fname);
            }
            continue;
        }

        if upper.starts_with("TRACK ") {
            if let Some(prev) = current_track.take() {
                tracks.push(prev);
            }
            let mut parts = line.split_whitespace();
            let _kw = parts.next();
            let num = parts
                .next()
                .and_then(|s| s.parse::<u32>().ok())
                .unwrap_or((tracks.len() + 1) as u32);
            current_track = Some(CueTrack {
                track_number: num,
                title: format!("Track {num:02}"),
                performer: None,
                start_ms: 0,
                end_ms: 0,
            });
            continue;
        }

        if upper.starts_with("TITLE ") {
            let val = unquote(line[6..].trim());
            if !val.is_empty() {
                if let Some(ref mut tr) = current_track {
                    tr.title = val;
                } else {
                    album_title = Some(val);
                }
            }
            continue;
        }

        if upper.starts_with("PERFORMER ") {
            let val = unquote(line[10..].trim());
            if !val.is_empty() {
                if let Some(ref mut tr) = current_track {
                    tr.performer = Some(val);
                } else {
                    album_performer = Some(val);
                }
            }
            continue;
        }

        if upper.starts_with("INDEX ") {
            if let Some(ref mut tr) = current_track {
                let mut parts = line.split_whitespace();
                let _kw = parts.next();
                let idx_num = parts.next();
                let time_str = parts.next();
                if idx_num == Some("01") {
                    if let Some(ms) = time_str.and_then(parse_cue_timestamp) {
                        tr.start_ms = ms;
                    }
                }
            }
        }
    }

    if let Some(last) = current_track.take() {
        tracks.push(last);
    }

    let audio_file = audio_file
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "CUE sheet missing FILE directive".to_string())?;
    if tracks.is_empty() {
        return Err("CUE sheet contains no TRACK entries".to_string());
    }

    // Fill each track's end_ms from the next track's start_ms (last track stays 0 = until EOF).
    for i in 0..tracks.len().saturating_sub(1) {
        let next_start = tracks[i + 1].start_ms;
        if next_start >= tracks[i].start_ms {
            tracks[i].end_ms = next_start;
        }
    }

    Ok(CueSheet {
        album_title,
        album_performer,
        audio_file,
        tracks,
    })
}

fn parse_file_directive(rest: &str) -> Option<String> {
    let trimmed = rest.trim();
    if let Some(after_open) = trimmed.strip_prefix('"') {
        if let Some(close) = after_open.find('"') {
            return Some(after_open[..close].to_string());
        }
    }
    trimmed.split_whitespace().next().map(str::to_string)
}

fn unquote(s: &str) -> String {
    let trimmed = s.trim();
    if trimmed.len() >= 2 && trimmed.starts_with('"') && trimmed.ends_with('"') {
        trimmed[1..trimmed.len() - 1].trim().to_string()
    } else {
        trimmed.to_string()
    }
}

/// Parses CUE timestamp `mm:ss:ff` (75 frames per second) into milliseconds.
fn parse_cue_timestamp(raw: &str) -> Option<u64> {
    let mut parts = raw.trim().split(':');
    let mins: u64 = parts.next()?.parse().ok()?;
    let secs: u64 = parts.next()?.parse().ok()?;
    let frames: u64 = parts.next()?.parse().ok()?;
    Some(mins * 60_000 + secs * 1_000 + (frames * 1_000) / 75)
}
