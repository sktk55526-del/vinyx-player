use crate::library::db::LibraryDb;
use std::fs;
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

/// Exports a playlist to standard `#EXTM3U` / `.m3u8` format.
pub fn export_playlist_m3u(
    db: &LibraryDb,
    playlist_id: i64,
    output_path: &Path,
) -> Result<u32, String> {
    let tracks = db.list_playlist_tracks(playlist_id)?;
    let mut lines = Vec::with_capacity(tracks.len() * 2 + 1);
    lines.push("#EXTM3U".to_string());
    for t in &tracks {
        let secs = t.duration_ms / 1000;
        lines.push(format!("#EXTINF:{},{} - {}", secs, t.artist, t.title));
        lines.push(t.path.clone());
    }
    fs::write(output_path, lines.join("\n")).map_err(|e| e.to_string())?;
    Ok(tracks.len() as u32)
}

/// Imports an `.m3u` / `.m3u8` file into a new or existing playlist by matching file path or filename.
pub fn import_playlist_m3u(
    db: &LibraryDb,
    m3u_path: &Path,
    playlist_name: &str,
) -> Result<u32, String> {
    let content = fs::read_to_string(m3u_path).map_err(|e| e.to_string())?;
    let all_tracks = db.list_tracks()?;
    let now_epoch = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);

    let pid = match db.create_playlist(playlist_name, now_epoch) {
        Ok(id) => id,
        Err(_) => db
            .list_playlists()?
            .into_iter()
            .find(|p| p.name == playlist_name)
            .map(|p| p.id)
            .ok_or_else(|| "Failed to create or locate playlist".to_string())?,
    };

    let mut matched = 0u32;
    for raw in content.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let target_name = Path::new(line)
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or(line)
            .to_lowercase();

        if let Some(found) = all_tracks.iter().find(|t| {
            t.path == line
                || Path::new(&t.path)
                    .file_name()
                    .and_then(|s| s.to_str())
                    .map(|n| n.to_lowercase() == target_name)
                    .unwrap_or(false)
        }) {
            db.add_track_to_playlist(pid, found.id)?;
            matched += 1;
        }
    }

    Ok(matched)
}
