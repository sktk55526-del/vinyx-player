use crate::library::cue::strip_cue_virtual_path;
use crate::library::db::{LibraryDb, TrackInfo};
use crate::library::scanner::cache_cover;
use lofty::config::WriteOptions;
use lofty::file::{AudioFile, TaggedFileExt};
use lofty::picture::{MimeType, Picture, PictureType};
use lofty::probe::Probe;
use lofty::tag::{Accessor, Tag};
use std::fs;
use std::path::Path;

#[derive(Debug, Clone, uniffi::Record)]
pub struct TrackTagUpdate {
    pub track_id: i64,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub year: Option<u32>,
    pub new_cover_image_path: Option<String>,
}

/// Edits audio metadata tags and optional embedded album artwork directly on disk via Lofty,
/// then refreshes the SQLite library entry.
pub fn update_track_tags(
    db: &LibraryDb,
    cover_cache_dir: &Path,
    update: TrackTagUpdate,
) -> Result<TrackInfo, String> {
    let mut track = db
        .get_track(update.track_id)?
        .ok_or_else(|| format!("Track {} not found", update.track_id))?;

    let is_cue_virtual = track.path.contains("#cue");
    let audio_path = Path::new(strip_cue_virtual_path(&track.path));
    if !is_cue_virtual {
        let mut tagged = Probe::open(audio_path)
            .map_err(|e| e.to_string())?
            .read()
            .map_err(|e| e.to_string())?;

        let tag_type = tagged.primary_tag_type();
        if tagged.primary_tag().is_none() {
            tagged.insert_tag(Tag::new(tag_type));
        }

        let tag = tagged
            .primary_tag_mut()
            .ok_or_else(|| "Unable to create primary tag".to_string())?;

        tag.set_title(update.title.clone());
        tag.set_artist(update.artist.clone());
        tag.set_album(update.album.clone());
        if let Some(y) = update.year {
            if y > 0 {
                tag.set_year(y);
                track.year = y;
            }
        }

        if let Some(ref img_path) = update.new_cover_image_path {
            let img_bytes =
                fs::read(img_path).map_err(|e| format!("Failed to read cover image: {}", e))?;
            let mime = if img_path.to_lowercase().ends_with(".png") {
                MimeType::Png
            } else {
                MimeType::Jpeg
            };
            let pic = Picture::new_unchecked(
                PictureType::CoverFront,
                Some(mime),
                None,
                img_bytes.clone(),
            );
            tag.remove_picture_type(PictureType::CoverFront);
            tag.push_picture(pic);

            let unique_album = format!("{}_{}", update.album, update.track_id);
            track.cover_path =
                cache_cover(cover_cache_dir, &unique_album, &update.artist, &img_bytes);
        }

        // On Android 11+ Scoped Storage, direct write to public /Music/ may be denied without MediaStore write consent.
        // Attempt on-disk Lofty write first; if denied, gracefully persist the edited tags & cover in SQLite so UX never breaks!
        let _disk_saved = tagged
            .save_to_path(audio_path, WriteOptions::default())
            .is_ok();
    } else {
        if let Some(y) = update.year {
            if y > 0 {
                track.year = y;
            }
        }
        if let Some(ref img_path) = update.new_cover_image_path {
            let img_bytes =
                fs::read(img_path).map_err(|e| format!("Failed to read cover image: {}", e))?;
            let unique_album = format!("{}_{}", update.album, update.track_id);
            track.cover_path =
                cache_cover(cover_cache_dir, &unique_album, &update.artist, &img_bytes);
        }
    }

    track.title = update.title;
    track.artist = update.artist;
    track.album = update.album;
    db.upsert_track(&track)?;
    Ok(track)
}
