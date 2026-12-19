use crate::audio::engine::QueueState;
use crate::library::cue::strip_cue_virtual_path;
use rusqlite::{params, Connection, OptionalExtension};
use std::path::Path;

#[derive(Debug, Clone, uniffi::Record)]
pub struct TrackInfo {
    pub id: i64,
    pub path: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub album_artist: String,
    pub folder: String,
    pub track_number: u32,
    pub year: u32,
    pub duration_ms: u64,
    pub sample_rate: u32,
    pub bit_depth: u32,
    pub bitrate_kbps: u32,
    pub format_label: String,
    pub cover_path: Option<String>,
    pub replay_gain_db: f32,
    pub is_favorite: bool,
    pub play_count: u32,
    pub last_played_at: i64,
    pub added_at: i64,
    pub resume_ms: u64,
    pub start_ms: u64,
    pub end_ms: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct GroupSummary {
    pub name: String,
    pub subtitle: String,
    pub track_count: u32,
    pub cover_path: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct PlaylistSummary {
    pub id: i64,
    pub name: String,
    pub track_count: u32,
    pub cover_path: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct DeviceEqProfile {
    pub device_key: String,
    pub enabled: bool,
    pub bands_db: Vec<f32>,
    pub autoeq_name: Option<String>,
    pub autoeq_raw_txt: Option<String>,
}

pub struct LibraryDb {
    conn: Connection,
}

impl LibraryDb {
    pub fn open<P: AsRef<Path>>(db_path: P) -> Result<Self, String> {
        let conn = Connection::open(db_path).map_err(|e| e.to_string())?;
        let db = Self { conn };
        db.init_schema()?;
        Ok(db)
    }

    fn init_schema(&self) -> Result<(), String> {
        self.conn
            .execute_batch(
                r#"
                PRAGMA journal_mode = WAL;
                PRAGMA foreign_keys = ON;

                CREATE TABLE IF NOT EXISTS tracks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    path TEXT NOT NULL UNIQUE,
                    title TEXT NOT NULL,
                    artist TEXT NOT NULL,
                    album TEXT NOT NULL,
                    album_artist TEXT NOT NULL DEFAULT '',
                    folder TEXT NOT NULL,
                    track_number INTEGER NOT NULL DEFAULT 0,
                    year INTEGER NOT NULL DEFAULT 0,
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    sample_rate INTEGER NOT NULL DEFAULT 44100,
                    bit_depth INTEGER NOT NULL DEFAULT 16,
                    bitrate_kbps INTEGER NOT NULL DEFAULT 0,
                    format_label TEXT NOT NULL DEFAULT 'AUDIO',
                    cover_path TEXT,
                    replay_gain_db REAL NOT NULL DEFAULT 0.0,
                    is_favorite INTEGER NOT NULL DEFAULT 0,
                    play_count INTEGER NOT NULL DEFAULT 0,
                    last_played_at INTEGER NOT NULL DEFAULT 0,
                    added_at INTEGER NOT NULL DEFAULT 0,
                    resume_ms INTEGER NOT NULL DEFAULT 0,
                    start_ms INTEGER NOT NULL DEFAULT 0,
                    end_ms INTEGER NOT NULL DEFAULT 0
                );

                CREATE VIRTUAL TABLE IF NOT EXISTS tracks_fts USING fts5(
                    title, artist, album, folder,
                    content='tracks',
                    content_rowid='id'
                );

                CREATE TRIGGER IF NOT EXISTS tracks_ai AFTER INSERT ON tracks BEGIN
                    INSERT INTO tracks_fts(rowid, title, artist, album, folder)
                    VALUES (new.id, new.title, new.artist, new.album, new.folder);
                END;

                CREATE TRIGGER IF NOT EXISTS tracks_ad AFTER DELETE ON tracks BEGIN
                    INSERT INTO tracks_fts(tracks_fts, rowid, title, artist, album, folder)
                    VALUES ('delete', old.id, old.title, old.artist, old.album, old.folder);
                END;

                CREATE TRIGGER IF NOT EXISTS tracks_au AFTER UPDATE OF title, artist, album, folder ON tracks BEGIN
                    INSERT INTO tracks_fts(tracks_fts, rowid, title, artist, album, folder)
                    VALUES ('delete', old.id, old.title, old.artist, old.album, old.folder);
                    INSERT INTO tracks_fts(rowid, title, artist, album, folder)
                    VALUES (new.id, new.title, new.artist, new.album, new.folder);
                END;

                CREATE TABLE IF NOT EXISTS playlists (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL UNIQUE,
                    created_at INTEGER NOT NULL DEFAULT 0
                );

                CREATE TABLE IF NOT EXISTS playlist_tracks (
                    playlist_id INTEGER NOT NULL,
                    track_id INTEGER NOT NULL,
                    position INTEGER NOT NULL,
                    PRIMARY KEY (playlist_id, track_id),
                    FOREIGN KEY (playlist_id) REFERENCES playlists(id) ON DELETE CASCADE,
                    FOREIGN KEY (track_id) REFERENCES tracks(id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS excluded_folders (
                    folder_pattern TEXT PRIMARY KEY
                );

                CREATE TABLE IF NOT EXISTS queues (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    track_ids_json TEXT NOT NULL,
                    current_index INTEGER NOT NULL DEFAULT 0,
                    position_ms INTEGER NOT NULL DEFAULT 0,
                    is_active INTEGER NOT NULL DEFAULT 0
                );

                CREATE TABLE IF NOT EXISTS device_eq_profiles (
                    device_key TEXT PRIMARY KEY,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    bands_json TEXT NOT NULL,
                    autoeq_name TEXT,
                    autoeq_raw_txt TEXT
                );

                CREATE TABLE IF NOT EXISTS settings (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );

                CREATE TABLE IF NOT EXISTS cached_lyrics (
                    track_id INTEGER PRIMARY KEY,
                    lrc_text TEXT NOT NULL,
                    FOREIGN KEY (track_id) REFERENCES tracks(id) ON DELETE CASCADE
                );
                "#,
            )
            .map_err(|e| e.to_string())?;

        // Safe schema migration for existing v1.0/v1.1 databases missing CUE range columns
        let _ = self.conn.execute(
            "ALTER TABLE tracks ADD COLUMN start_ms INTEGER NOT NULL DEFAULT 0",
            [],
        );
        let _ = self.conn.execute(
            "ALTER TABLE tracks ADD COLUMN end_ms INTEGER NOT NULL DEFAULT 0",
            [],
        );

        // Seed default folder blacklist for voice notes & ringtones if empty
        let count: i64 = self
            .conn
            .query_row("SELECT COUNT(*) FROM excluded_folders", [], |r| r.get(0))
            .unwrap_or(0);
        if count == 0 {
            for pat in [
                "Ringtones",
                "Notifications",
                "Alarms",
                "CallRecordings",
                "MicroMsg",
            ] {
                let _ = self.conn.execute(
                    "INSERT OR IGNORE INTO excluded_folders(folder_pattern) VALUES (?1)",
                    params![pat],
                );
            }
        }
        let _ = self.remove_symlink_duplicates();
        Ok(())
    }

    pub fn remove_symlink_duplicates(&self) -> Result<usize, String> {
        let deleted = self
            .conn
            .execute(
                r#"
                DELETE FROM tracks
                WHERE path LIKE '/sdcard/%'
                  AND EXISTS (
                      SELECT 1 FROM tracks t2
                      WHERE t2.path = '/storage/emulated/0/' || substr(tracks.path, 9)
                  )
                "#,
                [],
            )
            .map_err(|e| e.to_string())?;
        Ok(deleted)
    }

    pub fn upsert_track(&self, t: &TrackInfo) -> Result<i64, String> {
        self.conn
            .execute(
                r#"
                INSERT INTO tracks (
                    path, title, artist, album, album_artist, folder, track_number, year,
                    duration_ms, sample_rate, bit_depth, bitrate_kbps, format_label,
                    cover_path, replay_gain_db, added_at, start_ms, end_ms
                ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18)
                ON CONFLICT(path) DO UPDATE SET
                    title=excluded.title,
                    artist=excluded.artist,
                    album=excluded.album,
                    album_artist=excluded.album_artist,
                    folder=excluded.folder,
                    track_number=excluded.track_number,
                    year=excluded.year,
                    duration_ms=excluded.duration_ms,
                    sample_rate=excluded.sample_rate,
                    bit_depth=excluded.bit_depth,
                    bitrate_kbps=excluded.bitrate_kbps,
                    format_label=excluded.format_label,
                    cover_path=COALESCE(excluded.cover_path, tracks.cover_path),
                    replay_gain_db=excluded.replay_gain_db,
                    start_ms=excluded.start_ms,
                    end_ms=excluded.end_ms
                "#,
                params![
                    t.path,
                    t.title,
                    t.artist,
                    t.album,
                    t.album_artist,
                    t.folder,
                    t.track_number,
                    t.year,
                    t.duration_ms as i64,
                    t.sample_rate,
                    t.bit_depth,
                    t.bitrate_kbps,
                    t.format_label,
                    t.cover_path,
                    t.replay_gain_db,
                    t.added_at,
                    t.start_ms as i64,
                    t.end_ms as i64,
                ],
            )
            .map_err(|e| e.to_string())?;

        let id: i64 = self
            .conn
            .query_row(
                "SELECT id FROM tracks WHERE path = ?1",
                params![t.path],
                |r| r.get(0),
            )
            .map_err(|e| e.to_string())?;
        Ok(id)
    }

    fn row_to_track(r: &rusqlite::Row<'_>) -> rusqlite::Result<TrackInfo> {
        Ok(TrackInfo {
            id: r.get(0)?,
            path: r.get(1)?,
            title: r.get(2)?,
            artist: r.get(3)?,
            album: r.get(4)?,
            album_artist: r.get(5)?,
            folder: r.get(6)?,
            track_number: r.get(7)?,
            year: r.get(8)?,
            duration_ms: u64::try_from(r.get::<_, i64>(9)?).unwrap_or(0),
            sample_rate: r.get(10)?,
            bit_depth: r.get(11)?,
            bitrate_kbps: r.get(12)?,
            format_label: r.get(13)?,
            cover_path: r.get(14)?,
            replay_gain_db: r.get(15)?,
            is_favorite: r.get::<_, i64>(16)? != 0,
            play_count: r.get(17)?,
            last_played_at: r.get(18)?,
            added_at: r.get(19)?,
            resume_ms: u64::try_from(r.get::<_, i64>(20)?).unwrap_or(0),
            start_ms: u64::try_from(r.get::<_, i64>(21)?).unwrap_or(0),
            end_ms: u64::try_from(r.get::<_, i64>(22)?).unwrap_or(0),
        })
    }

    const TRACK_SELECT: &'static str = "SELECT id, path, title, artist, album, album_artist, folder, track_number, year, duration_ms, sample_rate, bit_depth, bitrate_kbps, format_label, cover_path, replay_gain_db, is_favorite, play_count, last_played_at, added_at, resume_ms, start_ms, end_ms FROM tracks";

    pub fn list_tracks(&self) -> Result<Vec<TrackInfo>, String> {
        let sql = format!("{} ORDER BY title COLLATE NOCASE ASC", Self::TRACK_SELECT);
        let mut stmt = self.conn.prepare(&sql).map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], Self::row_to_track)
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    pub fn get_track(&self, id: i64) -> Result<Option<TrackInfo>, String> {
        let sql = format!("{} WHERE id = ?1", Self::TRACK_SELECT);
        self.conn
            .query_row(&sql, params![id], Self::row_to_track)
            .optional()
            .map_err(|e| e.to_string())
    }

    pub fn search_tracks(&self, query: &str) -> Result<Vec<TrackInfo>, String> {
        let trimmed = query.trim();
        if trimmed.is_empty() {
            return self.list_tracks();
        }
        // Fast SQLite FTS5 prefix search first (blazing fast on 10,000+ tracks)
        let fts_tokens: Vec<String> = trimmed
            .split_whitespace()
            .map(|w| format!("\"{}\"*", w.replace('"', "")))
            .collect();
        if !fts_tokens.is_empty() {
            let fts_query = fts_tokens.join(" ");
            let fts_sql = format!(
                "{} WHERE id IN (SELECT rowid FROM tracks_fts WHERE tracks_fts MATCH ?1) ORDER BY play_count DESC, title COLLATE NOCASE ASC LIMIT 200",
                Self::TRACK_SELECT
            );
            if let Ok(mut stmt) = self.conn.prepare(&fts_sql) {
                if let Ok(rows) = stmt.query_map(params![fts_query], Self::row_to_track) {
                    if let Ok(found) = rows.collect::<Result<Vec<_>, _>>() {
                        if !found.is_empty() {
                            return Ok(found);
                        }
                    }
                }
            }
        }

        // Fallback to substring LIKE for mid-word CJK matches
        let like = format!("%{}%", trimmed);
        let sql = format!(
            "{} WHERE title LIKE ?1 OR artist LIKE ?1 OR album LIKE ?1 OR folder LIKE ?1 ORDER BY play_count DESC, title COLLATE NOCASE ASC LIMIT 200",
            Self::TRACK_SELECT
        );
        let mut stmt = self.conn.prepare(&sql).map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(params![like], Self::row_to_track)
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    pub fn remove_missing_files(&self) -> Result<usize, String> {
        let tracks = self.list_tracks()?;
        let mut removed = 0usize;
        for t in tracks {
            let real_path = strip_cue_virtual_path(&t.path);
            if !Path::new(real_path).exists() {
                let _ = self
                    .conn
                    .execute("DELETE FROM tracks WHERE id = ?1", params![t.id]);
                removed += 1;
            }
        }
        Ok(removed)
    }

    pub fn list_albums(&self) -> Result<Vec<GroupSummary>, String> {
        let mut stmt = self
            .conn
            .prepare(
                "SELECT album, MIN(artist), COUNT(*), MAX(cover_path) FROM tracks GROUP BY album ORDER BY album COLLATE NOCASE ASC",
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], |r| {
                Ok(GroupSummary {
                    name: r.get(0)?,
                    subtitle: r.get(1)?,
                    track_count: r.get(2)?,
                    cover_path: r.get(3)?,
                })
            })
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    pub fn list_artists(&self) -> Result<Vec<GroupSummary>, String> {
        let mut stmt = self
            .conn
            .prepare(
                "SELECT artist, COUNT(DISTINCT album) || ' 张专辑', COUNT(*), MAX(cover_path) FROM tracks GROUP BY artist ORDER BY artist COLLATE NOCASE ASC",
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], |r| {
                Ok(GroupSummary {
                    name: r.get(0)?,
                    subtitle: r.get(1)?,
                    track_count: r.get(2)?,
                    cover_path: r.get(3)?,
                })
            })
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    pub fn list_folders(&self) -> Result<Vec<GroupSummary>, String> {
        let mut stmt = self
            .conn
            .prepare(
                "SELECT folder, COUNT(*) || ' 首歌曲', COUNT(*), MAX(cover_path) FROM tracks GROUP BY folder ORDER BY folder COLLATE NOCASE ASC",
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], |r| {
                Ok(GroupSummary {
                    name: r.get(0)?,
                    subtitle: r.get(1)?,
                    track_count: r.get(2)?,
                    cover_path: r.get(3)?,
                })
            })
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    pub fn list_tracks_by_filter(&self, kind: &str, value: &str) -> Result<Vec<TrackInfo>, String> {
        let col = match kind {
            "album" => "album",
            "artist" => "artist",
            "folder" => "folder",
            _ => return self.list_tracks(),
        };
        let sql = format!(
            "{} WHERE {} = ?1 ORDER BY track_number ASC, title COLLATE NOCASE ASC",
            Self::TRACK_SELECT,
            col
        );
        let mut stmt = self.conn.prepare(&sql).map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(params![value], Self::row_to_track)
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    pub fn toggle_favorite(&self, track_id: i64) -> Result<bool, String> {
        self.conn
            .execute(
                "UPDATE tracks SET is_favorite = CASE WHEN is_favorite = 0 THEN 1 ELSE 0 END WHERE id = ?1",
                params![track_id],
            )
            .map_err(|e| e.to_string())?;
        let fav: i64 = self
            .conn
            .query_row(
                "SELECT is_favorite FROM tracks WHERE id = ?1",
                params![track_id],
                |r| r.get(0),
            )
            .map_err(|e| e.to_string())?;
        Ok(fav != 0)
    }

    pub fn list_favorites(&self) -> Result<Vec<TrackInfo>, String> {
        let sql = format!(
            "{} WHERE is_favorite = 1 ORDER BY title COLLATE NOCASE ASC",
            Self::TRACK_SELECT
        );
        let mut stmt = self.conn.prepare(&sql).map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], Self::row_to_track)
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    pub fn record_play(&self, track_id: i64, now_epoch: i64) -> Result<(), String> {
        self.conn
            .execute(
                "UPDATE tracks SET play_count = play_count + 1, last_played_at = ?2 WHERE id = ?1",
                params![track_id, now_epoch],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn save_resume_position(&self, track_id: i64, position_ms: u64) -> Result<(), String> {
        self.conn
            .execute(
                "UPDATE tracks SET resume_ms = ?2 WHERE id = ?1",
                params![track_id, position_ms as i64],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn list_recently_played(&self, limit: u32) -> Result<Vec<TrackInfo>, String> {
        let sql = format!(
            "{} WHERE last_played_at > 0 ORDER BY last_played_at DESC LIMIT ?1",
            Self::TRACK_SELECT
        );
        let mut stmt = self.conn.prepare(&sql).map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(params![limit], Self::row_to_track)
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    pub fn list_most_played(&self, limit: u32) -> Result<Vec<TrackInfo>, String> {
        let sql = format!(
            "{} WHERE play_count > 0 ORDER BY play_count DESC, last_played_at DESC LIMIT ?1",
            Self::TRACK_SELECT
        );
        let mut stmt = self.conn.prepare(&sql).map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(params![limit], Self::row_to_track)
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    pub fn list_recently_added(&self, limit: u32) -> Result<Vec<TrackInfo>, String> {
        let sql = format!(
            "{} ORDER BY added_at DESC, id DESC LIMIT ?1",
            Self::TRACK_SELECT
        );
        let mut stmt = self.conn.prepare(&sql).map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(params![limit], Self::row_to_track)
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    // --- Playlists ---
    pub fn create_playlist(&self, name: &str, now_epoch: i64) -> Result<i64, String> {
        self.conn
            .execute(
                "INSERT INTO playlists(name, created_at) VALUES (?1, ?2)",
                params![name.trim(), now_epoch],
            )
            .map_err(|e| e.to_string())?;
        Ok(self.conn.last_insert_rowid())
    }

    pub fn delete_playlist(&self, playlist_id: i64) -> Result<(), String> {
        self.conn
            .execute("DELETE FROM playlists WHERE id = ?1", params![playlist_id])
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn add_track_to_playlist(&self, playlist_id: i64, track_id: i64) -> Result<(), String> {
        let next_pos: i64 = self
            .conn
            .query_row(
                "SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_tracks WHERE playlist_id = ?1",
                params![playlist_id],
                |r| r.get(0),
            )
            .unwrap_or(0);
        self.conn
            .execute(
                "INSERT OR IGNORE INTO playlist_tracks(playlist_id, track_id, position) VALUES (?1, ?2, ?3)",
                params![playlist_id, track_id, next_pos],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn remove_track_from_playlist(
        &self,
        playlist_id: i64,
        track_id: i64,
    ) -> Result<(), String> {
        self.conn
            .execute(
                "DELETE FROM playlist_tracks WHERE playlist_id = ?1 AND track_id = ?2",
                params![playlist_id, track_id],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn list_playlists(&self) -> Result<Vec<PlaylistSummary>, String> {
        let mut stmt = self
            .conn
            .prepare(
                r#"
                SELECT p.id, p.name, COUNT(pt.track_id), MAX(t.cover_path)
                FROM playlists p
                LEFT JOIN playlist_tracks pt ON pt.playlist_id = p.id
                LEFT JOIN tracks t ON t.id = pt.track_id
                GROUP BY p.id
                ORDER BY p.created_at DESC
                "#,
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], |r| {
                Ok(PlaylistSummary {
                    id: r.get(0)?,
                    name: r.get(1)?,
                    track_count: r.get(2)?,
                    cover_path: r.get(3)?,
                })
            })
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    pub fn list_playlist_tracks(&self, playlist_id: i64) -> Result<Vec<TrackInfo>, String> {
        let sql = "SELECT t.id, t.path, t.title, t.artist, t.album, t.album_artist, t.folder, t.track_number, t.year, t.duration_ms, t.sample_rate, t.bit_depth, t.bitrate_kbps, t.format_label, t.cover_path, t.replay_gain_db, t.is_favorite, t.play_count, t.last_played_at, t.added_at, t.resume_ms, t.start_ms, t.end_ms FROM tracks t INNER JOIN playlist_tracks pt ON pt.track_id = t.id WHERE pt.playlist_id = ?1 ORDER BY pt.position ASC";
        let mut stmt = self.conn.prepare(sql).map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map(params![playlist_id], Self::row_to_track)
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    // --- Excluded folders ---
    pub fn list_excluded_folders(&self) -> Result<Vec<String>, String> {
        let mut stmt = self
            .conn
            .prepare("SELECT folder_pattern FROM excluded_folders ORDER BY folder_pattern ASC")
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], |r| r.get(0))
            .map_err(|e| e.to_string())?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(|e| e.to_string())
    }

    pub fn add_excluded_folder(&self, pattern: &str) -> Result<(), String> {
        self.conn
            .execute(
                "INSERT OR IGNORE INTO excluded_folders(folder_pattern) VALUES (?1)",
                params![pattern.trim()],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn remove_excluded_folder(&self, pattern: &str) -> Result<(), String> {
        self.conn
            .execute(
                "DELETE FROM excluded_folders WHERE folder_pattern = ?1",
                params![pattern],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    // --- Persisted Multiple Queues ---
    pub fn save_queues(&self, queues: &[QueueState], active_id: &str) -> Result<(), String> {
        let tx = self
            .conn
            .unchecked_transaction()
            .map_err(|e| e.to_string())?;
        tx.execute("DELETE FROM queues", [])
            .map_err(|e| e.to_string())?;
        for q in queues {
            let json = serde_json::to_string(&q.track_ids).unwrap_or_else(|_| "[]".to_string());
            let is_active = if q.id == active_id { 1 } else { 0 };
            tx.execute(
                "INSERT INTO queues(id, name, track_ids_json, current_index, position_ms, is_active) VALUES (?1,?2,?3,?4,?5,?6)",
                params![q.id, q.name, json, q.current_index, q.position_ms as i64, is_active],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn load_queues(&self) -> Result<(Vec<QueueState>, Option<String>), String> {
        let mut stmt = self
            .conn
            .prepare("SELECT id, name, track_ids_json, current_index, position_ms, is_active FROM queues")
            .map_err(|e| e.to_string())?;
        let mut active_id = None;
        let mut queues = Vec::new();
        let rows = stmt
            .query_map([], |r| {
                let id: String = r.get(0)?;
                let name: String = r.get(1)?;
                let json: String = r.get(2)?;
                let current_index: u32 = r.get(3)?;
                let position_ms: i64 = r.get(4)?;
                let is_active: i64 = r.get(5)?;
                Ok((
                    id,
                    name,
                    json,
                    current_index,
                    u64::try_from(position_ms).unwrap_or(0),
                    is_active != 0,
                ))
            })
            .map_err(|e| e.to_string())?;

        for row in rows {
            let (id, name, json, current_index, position_ms, is_active) =
                row.map_err(|e| e.to_string())?;
            let track_ids: Vec<i64> = serde_json::from_str(&json).unwrap_or_default();
            if is_active {
                active_id = Some(id.clone());
            }
            queues.push(QueueState {
                id,
                name,
                track_ids,
                current_index,
                position_ms,
            });
        }
        Ok((queues, active_id))
    }

    // --- Per-Device EQ Profiles ---
    pub fn save_device_eq(&self, profile: &DeviceEqProfile) -> Result<(), String> {
        let json = serde_json::to_string(&profile.bands_db)
            .unwrap_or_else(|_| "[0,0,0,0,0,0,0,0,0,0]".to_string());
        self.conn
            .execute(
                r#"
                INSERT INTO device_eq_profiles(device_key, enabled, bands_json, autoeq_name, autoeq_raw_txt)
                VALUES (?1, ?2, ?3, ?4, ?5)
                ON CONFLICT(device_key) DO UPDATE SET
                    enabled=excluded.enabled,
                    bands_json=excluded.bands_json,
                    autoeq_name=excluded.autoeq_name,
                    autoeq_raw_txt=excluded.autoeq_raw_txt
                "#,
                params![
                    profile.device_key,
                    if profile.enabled { 1 } else { 0 },
                    json,
                    profile.autoeq_name,
                    profile.autoeq_raw_txt,
                ],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn load_device_eq(&self, device_key: &str) -> Result<Option<DeviceEqProfile>, String> {
        self.conn
            .query_row(
                "SELECT device_key, enabled, bands_json, autoeq_name, autoeq_raw_txt FROM device_eq_profiles WHERE device_key = ?1",
                params![device_key],
                |r| {
                    let json: String = r.get(2)?;
                    let bands_db: Vec<f32> = serde_json::from_str(&json).unwrap_or_else(|_| vec![0.0; 10]);
                    Ok(DeviceEqProfile {
                        device_key: r.get(0)?,
                        enabled: r.get::<_, i64>(1)? != 0,
                        bands_db,
                        autoeq_name: r.get(3)?,
                        autoeq_raw_txt: r.get(4)?,
                    })
                },
            )
            .optional()
            .map_err(|e| e.to_string())
    }

    // --- Key-Value Settings ---
    pub fn set_setting(&self, key: &str, value: &str) -> Result<(), String> {
        self.conn
            .execute(
                "INSERT INTO settings(key, value) VALUES (?1, ?2) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                params![key, value],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn get_setting(&self, key: &str) -> Result<Option<String>, String> {
        self.conn
            .query_row(
                "SELECT value FROM settings WHERE key = ?1",
                params![key],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())
    }

    // --- Cached Online Lyrics & Covers ---
    pub fn save_cached_lyrics(&self, track_id: i64, lrc_text: &str) -> Result<(), String> {
        self.conn
            .execute(
                "INSERT INTO cached_lyrics(track_id, lrc_text) VALUES (?1, ?2) ON CONFLICT(track_id) DO UPDATE SET lrc_text = excluded.lrc_text",
                params![track_id, lrc_text],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn get_cached_lyrics(&self, track_id: i64) -> Result<Option<String>, String> {
        self.conn
            .query_row(
                "SELECT lrc_text FROM cached_lyrics WHERE track_id = ?1",
                params![track_id],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())
    }

    pub fn update_track_cover_path(&self, track_id: i64, cover_path: &str) -> Result<(), String> {
        self.conn
            .execute(
                "UPDATE tracks SET cover_path = ?1 WHERE id = ?2",
                params![cover_path, track_id],
            )
            .map_err(|e| e.to_string())?;
        Ok(())
    }
}
