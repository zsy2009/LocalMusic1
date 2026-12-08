"""Refresh embedded cover art while keeping earlier cover files available."""

import argparse
import base64
import hashlib
import io
import os
import subprocess
import sys
import tempfile
from collections import Counter, defaultdict
from contextlib import closing
from pathlib import Path
from urllib.parse import urlsplit

import mutagen
from mutagen.flac import Picture
from mutagen.id3 import ID3
from PIL import Image

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT / "backend"))

from audio_quality import media_tool
from database import get_db_connection

COVERS_DIR = ROOT / "backend" / "covers"
IMAGE_EXTENSIONS = {"JPEG": ".jpg", "PNG": ".png", "GIF": ".gif", "WEBP": ".webp", "BMP": ".bmp", "AVIF": ".avif"}


def picture_data(audio):
    pictures = getattr(audio, "pictures", None) or ()
    for picture in sorted(pictures, key=lambda item: item.type != 3):
        yield picture.data

    tags = getattr(audio, "tags", None)
    if isinstance(tags, ID3):
        for picture in sorted(tags.getall("APIC"), key=lambda item: item.type != 3):
            yield picture.data
    elif tags:
        for encoded in tags.get("metadata_block_picture", ()):
            try:
                yield Picture(base64.b64decode(encoded)).data
            except (ValueError, mutagen.MutagenError):
                continue


def ffmpeg_picture(source, ffmpeg):
    try:
        result = subprocess.run(
            [ffmpeg, "-nostdin", "-v", "error", "-i", str(source),
             "-map", "0:v:0", "-c:v", "copy", "-frames:v", "1", "-f", "image2pipe", "pipe:1"],
            capture_output=True, timeout=12,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    except (OSError, subprocess.TimeoutExpired):
        return b""
    return result.stdout


def inspect_image(data, checked):
    digest = hashlib.sha256(data).hexdigest()
    if digest not in checked:
        extension = None
        try:
            with Image.open(io.BytesIO(data)) as image:
                if image.format in IMAGE_EXTENSIONS:
                    image.load()
                    extension = IMAGE_EXTENSIONS[image.format]
        except (OSError, ValueError, SyntaxError, EOFError, Image.DecompressionBombError):
            pass
        checked[digest] = extension
    return digest, checked[digest]


def stored_cover(cover_path, directory, checked):
    if not cover_path:
        return None
    prefix, _, filename = urlsplit(cover_path).path.rpartition("/")
    if prefix != "/covers" or not filename or filename in (".", "..") or Path(filename).name != filename:
        return None
    try:
        data = (directory / filename).read_bytes()
    except OSError:
        return None
    digest, extension = inspect_image(data, checked)
    return digest if extension else None


def save_cover(path, data):
    temp = None
    try:
        with tempfile.NamedTemporaryFile(dir=path.parent, suffix=".tmp", delete=False) as file:
            temp = Path(file.name)
            file.write(data)
        os.replace(temp, path)
    finally:
        if temp:
            temp.unlink(missing_ok=True)


def album_key(row, source):
    album = (row.Album or "").strip().casefold()
    return (os.path.normcase(str(source.parent)), album) if album else None


def refresh_covers(directory=COVERS_DIR, *, dry_run=False):
    with closing(get_db_connection()) as conn, closing(conn.cursor()) as cursor:
        cursor.execute("SELECT SongID, FilePath, CoverPath, Album FROM Songs ORDER BY SongID")
        songs = cursor.fetchall()

    checked = {}
    old_digests = {}
    paths = {}
    for old_path in sorted({row.CoverPath for row in songs if row.CoverPath}):
        digest = stored_cover(old_path, directory, checked)
        if digest:
            old_digests[old_path] = digest
            paths.setdefault(digest, old_path)

    if not dry_run:
        directory.mkdir(parents=True, exist_ok=True)
    ffmpeg = media_tool("ffmpeg")
    album_covers = defaultdict(dict)
    missing = []
    updates = []
    stats = Counter(songs=len(songs))

    for row in songs:
        source = Path(row.FilePath)
        album = album_key(row, source)
        existing = old_digests.get(row.CoverPath)
        try:
            audio = mutagen.File(source)
        except (OSError, mutagen.MutagenError):
            audio = None
        if audio is None:
            stats["audio_unreadable"] += 1

        cover_path = None
        for data in picture_data(audio):
            digest, extension = inspect_image(data, checked)
            if extension:
                break
        else:
            extension = None
            if source.suffix.lower() == ".flac" and source.is_file() and ffmpeg and (not existing or audio is None):
                data = ffmpeg_picture(source, ffmpeg)
                if data:
                    digest, extension = inspect_image(data, checked)
                    if extension:
                        stats["ffmpeg_recovered"] += 1
        if not extension and not existing:
            for suffix in IMAGE_EXTENSIONS.values():
                try:
                    data = source.with_suffix(suffix).read_bytes()
                except OSError:
                    continue
                digest, extension = inspect_image(data, checked)
                if extension:
                    stats["sidecar_recovered"] += 1
                    break

        if extension:
            stats["source_covers"] += 1
            if digest == existing:
                cover_path = row.CoverPath
            else:
                cover_path = paths.get(digest)
                if not cover_path:
                    filename = f"{digest}{extension}"
                    try:
                        if not dry_run:
                            save_cover(directory / filename, data)
                    except OSError:
                        stats["write_failed"] += 1
                    else:
                        cover_path = paths[digest] = f"/covers/{filename}"
                        stats["new_files"] += 1
            if album and cover_path:
                album_covers[album][digest] = cover_path
        if not cover_path:
            if existing:
                stats["previous_preserved"] += 1
            else:
                missing.append((row, album, audio is None))
        if cover_path and cover_path != row.CoverPath:
            updates.append((cover_path, row.SongID, row.FilePath, row.CoverPath or ""))
            if not existing:
                stats["recovered"] += 1

    for row, album, unreadable in missing:
        candidates = album_covers.get(album, {})
        if len(candidates) == 1:
            cover_path = next(iter(candidates.values()))
            updates.append((cover_path, row.SongID, row.FilePath, row.CoverPath or ""))
            stats["album_recovered"] += 1
            stats["recovered"] += 1
        else:
            stats["unresolved"] += 1
            if Path(row.FilePath).suffix.lower() == ".flac":
                stats["unresolved_flac"] += 1
            if unreadable:
                stats["unresolved_unreadable"] += 1

    stats["planned_updates"] = len(updates)
    if updates and not dry_run:
        with closing(get_db_connection()) as conn, closing(conn.cursor()) as cursor:
            for update in updates:
                cursor.execute(
                    "UPDATE Songs SET CoverPath = ? WHERE SongID = ? AND FilePath = ? AND ISNULL(CoverPath, '') = ?",
                    update,
                )
                stats["updated"] += cursor.rowcount
            conn.commit()
    return stats


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dry-run", action="store_true", help="Inspect the library without writing files or updating the database.")
    args = parser.parse_args()
    print(dict(refresh_covers(dry_run=args.dry_run)))
