from contextlib import closing
import os
from pathlib import Path, PureWindowsPath
import re

import requests
from database import get_db_connection

LRC_DIR = Path(__file__).resolve().parents[1] / "LRC"
LRC_LIMIT = 512 * 1024


def _read_lrc(stem: str) -> str | None:
    # Never interpret metadata as paths, device names or alternate data streams.
    name = stem + ".lrc"
    if not stem or re.search(r'[<>:"/\\|?*\x00-\x1f]', stem) or PureWindowsPath(name).is_reserved():
        return None
    path = LRC_DIR / name
    try:
        if path.is_symlink() or not path.is_file():
            return None
        with path.open("rb") as f:
            data = f.read(LRC_LIMIT + 1)
    except OSError:
        return None
    if len(data) > LRC_LIMIT:
        return None
    encodings = ("utf-16",) if data.startswith((b"\xff\xfe", b"\xfe\xff")) else ("utf-8-sig", "gb18030")
    for encoding in encodings:
        try:
            text = data.decode(encoding).strip()
        except UnicodeError:
            continue
        return text if text and "\x00" not in text else None
    return None


def folder_lyrics(song_id: int) -> str | None:
    direct = _read_lrc(f"song_{song_id}")
    if direct:
        return direct
    # Avoid a metadata query for installations without local lyrics.
    try:
        with os.scandir(LRC_DIR) as files:
            if not any(f.name.lower().endswith(".lrc") for f in files):
                return None
    except OSError:
        return None
    with closing(get_db_connection()) as conn, closing(conn.cursor()) as cursor:
        cursor.execute("""
            SELECT s.Title, s.FilePath, a.Name AS ArtistName
            FROM Songs s
            LEFT JOIN Song_Artist_Mapping m ON m.SongID = s.SongID
            LEFT JOIN Artists a ON a.ArtistID = m.ArtistID
            WHERE s.SongID = ? ORDER BY m.ArtistID
        """, (song_id,))
        rows = cursor.fetchall()
    if not rows:
        return None
    title = (rows[0].Title or "").strip()
    artists = [r.ArtistName.strip() for r in rows if r.ArtistName and r.ArtistName.strip()]
    candidates = []
    if title and artists:
        for artist in ("、".join(artists), artists[0]):
            candidates.extend((f"{artist} - {title}", f"{title} - {artist}"))
    candidates.extend((PureWindowsPath(rows[0].FilePath or "").stem, title))
    for stem in dict.fromkeys(candidates):
        if re.fullmatch(r"song_\d+", stem, re.I):
            continue
        text = _read_lrc(stem)
        if not text:
            continue
        if stem.casefold() == title.casefold():
            with closing(get_db_connection()) as conn, closing(conn.cursor()) as cursor:
                cursor.execute("SELECT TOP 1 SongID FROM Songs WHERE Title = ? AND SongID <> ?",
                               (title, song_id))
                if cursor.fetchone():
                    continue
        return text
    return None


# ── NetEase Cloud Music API ────────────────────────────────────────
# ``/api/search/get/web`` may now return an encrypted string in ``result``.
# Keep only plain-JSON endpoints here so callers can parse ``result.songs``.
NETEASE_SEARCH_APIS = (
    "https://music.163.com/api/search/get",
    "https://music.163.com/api/cloudsearch/pc",
)
NETEASE_LYRIC_API = "https://music.163.com/api/song/lyric"

HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
        "AppleWebKit/537.36 (KHTML, like Gecko) "
        "Chrome/120.0.0.0 Safari/537.36"
    ),
    "Referer": "https://music.163.com/",
}


def _extract_netease_song_id(data: object) -> int | None:
    """Extract the first valid NetEase song ID from a plain search payload."""
    if not isinstance(data, dict):
        return None

    result = data.get("result")
    if not isinstance(result, dict):
        # Some legacy endpoints return an encrypted string here; do not call
        # ``.get`` on it or the lyrics route logs ``'str' object has no attribute 'get'``.
        return None

    songs = result.get("songs")
    if not isinstance(songs, list):
        return None

    for song in songs:
        if not isinstance(song, dict):
            continue
        song_id = song.get("id")
        try:
            return int(song_id)
        except (TypeError, ValueError):
            continue
    return None


def _extract_lyrics_text(data: object) -> str | None:
    """Extract usable LRC text from a NetEase lyric payload."""
    if not isinstance(data, dict):
        return None

    for key in ("lrc", "tlyric"):
        block = data.get(key)
        if isinstance(block, dict):
            lyric = block.get("lyric")
            if isinstance(lyric, str) and lyric.strip():
                return lyric
    return None


def _cache_and_return(cursor, conn, song_id: int, lyrics_text: str | None) -> str | None:
    """Persist lyrics into SongLyrics and return the text."""
    if lyrics_text:
        cursor.execute(
            "INSERT INTO SongLyrics (SongID, LyricsText) VALUES (?, ?)",
            (song_id, lyrics_text),
        )
        conn.commit()
    return lyrics_text


def get_or_fetch_lyrics(song_id: int, *, cached_only: bool = False) -> str | None:
    """Return synced lyrics for *song_id*, fetching from NetEase on cache miss.

    Steps
    -----
    1. Check the ``SongLyrics`` cache table.
    2. If missing, look up Title / first Artist from ``Songs`` + ``Artists``.
    3. Search NetEase for the track ID via plain-JSON search endpoints.
    4. Fetch LRC lyrics via ``/api/song/lyric`` using the ID.
    5. Persist the result and return it.  Return ``None`` if nothing found.
    """
    conn = get_db_connection()
    cursor = conn.cursor()

    # ── Step 1: check local cache ───────────────────────────────────
    cursor.execute(
        "SELECT LyricsText FROM SongLyrics WHERE SongID = ?", (song_id,)
    )
    row = cursor.fetchone()
    if row or cached_only:
        cursor.close()
        conn.close()
        return row.LyricsText if row else None

    # ── Step 2: fetch song metadata (Title, first Artist) ───────────
    cursor.execute("""
        SELECT s.Title,
               (SELECT TOP 1 a.Name
                FROM Song_Artist_Mapping sam
                JOIN Artists a ON a.ArtistID = sam.ArtistID
                WHERE sam.SongID = s.SongID
                ORDER BY a.ArtistID) AS FirstArtist
        FROM Songs s
        WHERE s.SongID = ?
    """, (song_id,))
    meta = cursor.fetchone()

    if meta is None:
        cursor.close()
        conn.close()
        return None

    title = meta.Title or ""
    artist = meta.FirstArtist or ""

    # Step 3: search NetEase for the song ID
    netease_song_id: int | None = None

    query = f"{title} {artist}".strip()
    # Windows can redirect stdout to a GBK log that cannot encode song names.
    print(f"[NetEase search] local song id: {song_id}")
    for search_api in NETEASE_SEARCH_APIS:
        try:
            resp = requests.get(
                search_api,
                params={"s": query, "type": 1, "limit": 3, "offset": 0},
                headers=HEADERS,
                timeout=5,
            )
            resp.raise_for_status()
            data = resp.json()
            netease_song_id = _extract_netease_song_id(data)
            if netease_song_id is not None:
                print(f"[NetEase search] found song id: {netease_song_id}")
                break

            result_type = type(data.get("result")).__name__ if isinstance(data, dict) else type(data).__name__
            print(f"[NetEase search] unusable payload ({search_api}, result={result_type})")

        except requests.exceptions.Timeout:
            print(f"[NetEase search] timeout: {search_api}")
        except Exception as exc:
            print(f"[NetEase search] error ({search_api}): {str(exc)!a}")

    if netease_song_id is None:
        print("[NetEase search] no matched song")

    if netease_song_id is None:
        cursor.close()
        conn.close()
        return None

    # ── Step 4: fetch LRC lyrics by song ID ─────────────────────────
    lyrics_text: str | None = None

    try:
        print(f"[NetEase lyric] id={netease_song_id}")
        resp = requests.get(
            NETEASE_LYRIC_API,
            params={"id": netease_song_id, "lv": 1, "kv": 1, "tv": -1},
            headers=HEADERS,
            timeout=5,
        )
        resp.raise_for_status()
        data = resp.json()

        lyrics_text = _extract_lyrics_text(data)
        if lyrics_text:
            print(f"[NetEase lyric] fetched LRC ({len(lyrics_text)} chars)")
        else:
            print("[NetEase lyric] no lyric text in payload")

    except requests.exceptions.Timeout:
        print("[NetEase lyric] timeout")
    except Exception as exc:
        print(f"[NetEase lyric] error: {str(exc)!a}")

    # ── Step 5: cache & return ──────────────────────────────────────
    result = _cache_and_return(cursor, conn, song_id, lyrics_text)
    cursor.close()
    conn.close()
    return result
