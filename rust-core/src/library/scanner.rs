use crate::library::cue::parse_cue_bytes;
use crate::library::db::{LibraryDb, TrackInfo};
use lofty::config::ParseOptions;
use lofty::file::{AudioFile, TaggedFileExt};
use lofty::probe::Probe;
use lofty::tag::{Accessor, ItemKey};
use std::collections::hash_map::DefaultHasher;
use std::collections::HashSet;
use std::fs;
use std::hash::{Hash, Hasher};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};
use walkdir::WalkDir;

const SUPPORTED_EXTS: &[&str] = &["mp3", "flac", "wav", "ogg", "m4a", "aac", "opus"];

#[derive(Debug, Clone, uniffi::Record)]
pub struct ScanReport {
    pub scanned_files: u32,
    pub imported_tracks: u32,
    pub skipped_short: u32,
    pub skipped_excluded: u32,
}

/// Scans local directories with Lofty, skips excluded folders and short audio clips (e.g. <30s voice notes),
/// extracts album covers into `cover_cache_dir`, and upserts tracks into SQLite.
pub fn scan_directories(
    db: &LibraryDb,
    roots: &[String],
    cover_cache_dir: &Path,
    min_duration_ms: u64,
) -> Result<ScanReport, String> {
    fs::create_dir_all(cover_cache_dir).map_err(|e| e.to_string())?;
    let excluded = db.list_excluded_folders()?;
    let now_epoch = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);

    let mut report = ScanReport {
        scanned_files: 0,
        imported_tracks: 0,
        skipped_short: 0,
        skipped_excluded: 0,
    };

    let mut seen_canonical: HashSet<PathBuf> = HashSet::new();
    let mut cue_files: Vec<PathBuf> = Vec::new();
    let mut audio_files: Vec<(PathBuf, String)> = Vec::new();

    for root in roots {
        let root_path = fs::canonicalize(root).unwrap_or_else(|_| PathBuf::from(root));
        if !root_path.exists() {
            continue;
        }
        for entry in WalkDir::new(&root_path)
            .follow_links(false)
            .into_iter()
            .filter_map(Result::ok)
        {
            let raw_path = entry.path();
            if !raw_path.is_file() {
                continue;
            }
            let canonical_path =
                fs::canonicalize(raw_path).unwrap_or_else(|_| raw_path.to_path_buf());
            if !seen_canonical.insert(canonical_path.clone()) {
                continue;
            }
            let path = canonical_path.as_path();
            let Some(ext) = path
                .extension()
                .and_then(|e| e.to_str())
                .map(str::to_lowercase)
            else {
                continue;
            };

            let path_str = path.to_string_lossy().to_string();
            if ext == "cue" {
                if excluded.iter().any(|pat| {
                    !pat.is_empty() && path_str.to_lowercase().contains(&pat.to_lowercase())
                }) {
                    continue;
                }
                cue_files.push(canonical_path);
                continue;
            }

            if !SUPPORTED_EXTS.contains(&ext.as_str()) {
                continue;
            }

            report.scanned_files += 1;

            // Check excluded folder patterns
            if excluded
                .iter()
                .any(|pat| !pat.is_empty() && path_str.to_lowercase().contains(&pat.to_lowercase()))
            {
                report.skipped_excluded += 1;
                continue;
            }

            audio_files.push((canonical_path, ext));
        }
    }

    // First import CUE sheets so their backing whole-album audio files are split into virtual sub-tracks.
    let mut cue_referenced_audio: HashSet<PathBuf> = HashSet::new();
    for cue_path in cue_files {
        let Ok(bytes) = fs::read(&cue_path) else {
            continue;
        };
        let Ok(sheet) = parse_cue_bytes(&bytes) else {
            continue;
        };
        let Some(audio_path) = resolve_cue_audio_path(&cue_path, &sheet.audio_file) else {
            continue;
        };
        let canonical_audio = fs::canonicalize(&audio_path).unwrap_or_else(|_| audio_path.clone());
        let Some(audio_ext) = canonical_audio
            .extension()
            .and_then(|e| e.to_str())
            .map(str::to_lowercase)
        else {
            continue;
        };
        let Some(base) =
            read_track_metadata(&canonical_audio, &audio_ext, cover_cache_dir, now_epoch)
        else {
            continue;
        };

        cue_referenced_audio.insert(canonical_audio.clone());
        let audio_path_str = canonical_audio.to_string_lossy();
        let album = sheet.album_title.unwrap_or_else(|| base.album.clone());
        let album_artist = sheet
            .album_performer
            .clone()
            .unwrap_or_else(|| base.album_artist.clone());

        for ct in sheet.tracks {
            let start_ms = ct.start_ms;
            let end_ms = if ct.end_ms > 0 {
                ct.end_ms
            } else {
                base.duration_ms
            };
            let duration_ms = end_ms.saturating_sub(start_ms);
            if min_duration_ms > 0 && duration_ms > 0 && duration_ms < min_duration_ms {
                report.skipped_short += 1;
                continue;
            }
            let artist = ct
                .performer
                .or_else(|| sheet.album_performer.clone())
                .unwrap_or_else(|| base.artist.clone());
            let mut sub_track = base.clone();
            sub_track.path = format!("{audio_path_str}#cue{:02}", ct.track_number);
            sub_track.title = ct.title;
            sub_track.artist = artist;
            sub_track.album = album.clone();
            sub_track.album_artist = album_artist.clone();
            sub_track.track_number = ct.track_number;
            sub_track.duration_ms = duration_ms;
            sub_track.start_ms = start_ms;
            sub_track.end_ms = end_ms;

            db.upsert_track(&sub_track)?;
            report.imported_tracks += 1;
        }
    }

    for (canonical_path, ext) in audio_files {
        if cue_referenced_audio.contains(&canonical_path) {
            continue;
        }
        if let Some(track) = read_track_metadata(&canonical_path, &ext, cover_cache_dir, now_epoch)
        {
            if min_duration_ms > 0 && track.duration_ms > 0 && track.duration_ms < min_duration_ms {
                report.skipped_short += 1;
                continue;
            }
            db.upsert_track(&track)?;
            report.imported_tracks += 1;
        }
    }

    let _ = db.remove_symlink_duplicates();
    let _ = db.remove_missing_files();
    Ok(report)
}

pub fn read_track_metadata(
    path: &Path,
    ext: &str,
    cover_cache_dir: &Path,
    added_at: i64,
) -> Option<TrackInfo> {
    let fallback_title = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("Unknown Title")
        .to_string();
    let folder = path
        .parent()
        .and_then(|p| p.file_name())
        .and_then(|s| s.to_str())
        .unwrap_or("Music")
        .to_string();

    let tagged = Probe::open(path)
        .ok()?
        .options(ParseOptions::new())
        .read()
        .ok()?;

    let props = tagged.properties();
    let duration_ms = props.duration().as_millis() as u64;
    let sample_rate = props.sample_rate().unwrap_or(44_100);
    let bit_depth = props.bit_depth().unwrap_or(16) as u32;
    let bitrate_kbps = props.audio_bitrate().unwrap_or(0);

    let tag = tagged.primary_tag().or_else(|| tagged.first_tag());
    let raw_title = tag
        .and_then(|t| t.title().map(std::borrow::Cow::into_owned))
        .filter(|s| !s.trim().is_empty());
    let raw_artist = tag
        .and_then(|t| t.artist().map(std::borrow::Cow::into_owned))
        .filter(|s| !s.trim().is_empty());

    // Smart filename parsing when embedded artist/title tags are missing (e.g. "Dehors-曾舜晞.mp3" or "Artist - Title.mp3")
    let (title, artist) = match (raw_title, raw_artist) {
        (Some(t), Some(a)) => (t, a),
        (t_opt, Some(a)) => (t_opt.unwrap_or(fallback_title), a),
        (t_opt, None) => {
            let base = t_opt.unwrap_or(fallback_title);
            split_title_artist(&base).unwrap_or((base, "未知歌手".to_string()))
        }
    };
    let album = tag
        .and_then(|t| t.album().map(std::borrow::Cow::into_owned))
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "未知专辑".to_string());
    let album_artist = tag
        .and_then(|t| t.get_string(&ItemKey::AlbumArtist).map(str::to_string))
        .unwrap_or_else(|| artist.clone());
    let track_number = tag.and_then(Accessor::track).unwrap_or(0);
    let year = tag.and_then(Accessor::year).unwrap_or(0);

    let replay_gain_db = tag
        .and_then(|t| t.get_string(&ItemKey::ReplayGainTrackGain))
        .and_then(|s| s.replace("dB", "").trim().parse::<f32>().ok())
        .unwrap_or(0.0);

    let cover_path = tag
        .and_then(|t| t.pictures().first())
        .and_then(|pic| cache_cover(cover_cache_dir, &album, &artist, pic.data()))
        .or_else(|| {
            let folder_key = if album == "未知专辑" {
                &folder
            } else {
                &album
            };
            find_folder_cover(path)
                .and_then(|bytes| cache_cover(cover_cache_dir, folder_key, &artist, &bytes))
        });

    let format_label = ext.to_uppercase();

    Some(TrackInfo {
        id: 0,
        path: path.to_string_lossy().to_string(),
        title,
        artist,
        album,
        album_artist,
        folder,
        track_number,
        year,
        duration_ms,
        sample_rate,
        bit_depth,
        bitrate_kbps,
        format_label,
        cover_path,
        replay_gain_db,
        is_favorite: false,
        play_count: 0,
        last_played_at: 0,
        added_at,
        resume_ms: 0,
        start_ms: 0,
        end_ms: 0,
    })
}

fn resolve_cue_audio_path(cue_path: &Path, audio_file: &str) -> Option<PathBuf> {
    let parent = cue_path.parent()?;
    let direct = parent.join(audio_file);
    if direct.is_file() {
        return Some(direct);
    }
    // Fallback: match same stem with any supported audio extension (common when .wav was transcoded to .flac)
    let stem = Path::new(audio_file).file_stem()?.to_str()?;
    for ext in SUPPORTED_EXTS {
        let candidate = parent.join(format!("{stem}.{ext}"));
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}

pub fn cache_cover(cache_dir: &Path, album: &str, artist: &str, bytes: &[u8]) -> Option<String> {
    if bytes.is_empty() {
        return None;
    }
    let mut hasher = DefaultHasher::new();
    album.hash(&mut hasher);
    artist.hash(&mut hasher);
    let key = hasher.finish();
    let out_path: PathBuf = cache_dir.join(format!("cover_{:x}.img", key));
    if !out_path.exists() {
        let _ = fs::write(&out_path, bytes);
    }
    Some(out_path.to_string_lossy().to_string())
}

fn find_folder_cover(audio_path: &Path) -> Option<Vec<u8>> {
    const COVER_NAMES: &[&str] = &[
        "cover.jpg",
        "folder.jpg",
        "front.jpg",
        "album.jpg",
        "cover.jpeg",
        "folder.jpeg",
        "cover.png",
        "folder.png",
        "front.png",
        "album.png",
    ];
    let parent = audio_path.parent()?;
    let entries = fs::read_dir(parent).ok()?;
    let mut candidates: Vec<(usize, PathBuf)> = Vec::new();
    for entry in entries.flatten() {
        let p = entry.path();
        if !p.is_file() {
            continue;
        }
        if let Some(name) = p.file_name().and_then(|n| n.to_str()) {
            let lower = name.to_ascii_lowercase();
            if let Some(priority) = COVER_NAMES.iter().position(|&c| c == lower) {
                candidates.push((priority, p));
            }
        }
    }
    candidates.sort_by_key(|(priority, _)| *priority);
    for (_, cover_path) in candidates {
        if let Ok(bytes) = fs::read(&cover_path) {
            if !bytes.is_empty() {
                return Some(bytes);
            }
        }
    }
    None
}

fn split_title_artist(raw: &str) -> Option<(String, String)> {
    let sep = if raw.contains(" - ") {
        " - "
    } else if raw.contains('-') {
        "-"
    } else {
        return None;
    };
    let (p1, p2) = raw.split_once(sep)?;
    let a = p1.trim();
    let b = p2.trim();
    if a.is_empty() || b.is_empty() {
        return None;
    }
    Some((a.to_string(), b.to_string()))
}
