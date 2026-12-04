"""Read original audio properties and cache alternate playback files."""

import hashlib
import json
import os
import shutil
import subprocess
import tempfile
from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path
from threading import Lock, Semaphore

from mutagen import MutagenError
from mutagen.flac import FLAC
from mutagen.mp3 import MP3
from mutagen.wave import WAVE


DATA_DIR = Path(__file__).resolve().parent / "data"
CACHE_DIR = DATA_DIR / "audio_quality"
PROCESS_FLAGS = getattr(subprocess, "CREATE_NO_WINDOW", 0)
ENCODE_SLOTS = Semaphore(2)
CACHE_LOCKS = tuple(Lock() for _ in range(32))


@dataclass(frozen=True)
class AudioInfo:
    codec_name: str = ""
    sample_rate: int = 0
    bit_rate: int = 0
    bits_per_sample: int = 0
    is_lossless: bool = False


@dataclass(frozen=True)
class Profile:
    extension: str
    mime: str
    arguments: tuple[str, ...]


PROFILES = {
    "hires": Profile("flac", "audio/flac", ("-c:a", "flac", "-ar", "96000", "-sample_fmt", "s32", "-bits_per_raw_sample", "24")),
    "lossless": Profile("flac", "audio/flac", ("-c:a", "flac", "-ar", "44100", "-sample_fmt", "s16")),
    "high": Profile("mp3", "audio/mpeg", ("-c:a", "libmp3lame", "-b:a", "320k", "-ar", "44100", "-ac", "2")),
    "standard": Profile("m4a", "audio/mp4", ("-c:a", "aac", "-b:a", "120k", "-ar", "44100", "-ac", "2", "-movflags", "+faststart")),
}


def media_tool(name):
    executable = name + ".exe" if os.name == "nt" else name
    local = DATA_DIR / "ffmpeg" / "bin" / executable
    return str(local) if local.is_file() else shutil.which(executable)


def audio_info(source):
    stat = source.stat()
    return _read_audio_info(source, stat.st_size, stat.st_mtime_ns)


@lru_cache(maxsize=2048)
def _read_audio_info(source, _size, _modified):
    parser = {".flac": FLAC, ".mp3": MP3, ".wav": WAVE}.get(source.suffix.lower())
    if parser is not None:
        try:
            info = parser(source).info
            if parser is FLAC:
                return AudioInfo("flac", info.sample_rate, info.bitrate, info.bits_per_sample, True)
            if parser is MP3:
                return AudioInfo("mp3", info.sample_rate, info.bitrate)
            if info.audio_format == 1:
                return AudioInfo("wav", info.sample_rate, info.bitrate, info.bits_per_sample, True)
        except (MutagenError, OSError, ValueError):
            pass
    return _probe_audio(source)


def _positive_int(value):
    try:
        return max(0, int(value))
    except (TypeError, ValueError):
        return 0


def _probe_audio(source):
    ffprobe = media_tool("ffprobe")
    if not ffprobe:
        return AudioInfo()
    try:
        result = subprocess.run(
            [ffprobe, "-v", "error", "-select_streams", "a:0", "-show_streams", "-show_format", "-of", "json", str(source)],
            capture_output=True, check=True, timeout=15, creationflags=PROCESS_FLAGS,
        )
        data = json.loads(result.stdout)
        stream = next(iter(data.get("streams", [])), {})
        codec = stream.get("codec_name", "")
        return AudioInfo(
            codec,
            _positive_int(stream.get("sample_rate")),
            _positive_int(stream.get("bit_rate")) or _positive_int(data.get("format", {}).get("bit_rate")),
            _positive_int(stream.get("bits_per_raw_sample")) or _positive_int(stream.get("bits_per_sample")),
            codec.startswith("pcm_") or codec in {"flac", "alac", "ape", "tta"},
        )
    except (OSError, ValueError, subprocess.SubprocessError):
        return AudioInfo()


def _matches_profile(info, quality):
    if quality == "hires":
        return info.is_lossless and info.sample_rate == 96000 and info.bits_per_sample == 24
    if quality == "lossless":
        return info.is_lossless and info.sample_rate == 44100 and info.bits_per_sample == 16
    return quality == "high" and info.codec_name == "mp3" and info.bit_rate == 320000


def available_qualities(info, ffmpeg):
    options = ["original"]
    if info.is_lossless and info.sample_rate >= 96000 and info.bits_per_sample >= 24:
        if ffmpeg or _matches_profile(info, "hires"):
            options.append("hires")
    if info.is_lossless and info.sample_rate >= 44100 and info.bits_per_sample >= 16:
        if ffmpeg or _matches_profile(info, "lossless"):
            options.append("lossless")
    if _matches_profile(info, "high") or (ffmpeg and (info.is_lossless or info.bit_rate > 320000)):
        options.append("high")
    if ffmpeg and (info.is_lossless or info.bit_rate > 120000):
        options.append("standard")
    return options


def playback_file(source, quality):
    """Return the path, MIME override and actual quality for a stream request."""
    if quality == "original":
        return source, None, quality

    info = audio_info(source)
    ffmpeg = media_tool("ffmpeg")
    if quality not in available_qualities(info, ffmpeg):
        return source, None, "original"
    if _matches_profile(info, quality):
        return source, None, quality

    profile = PROFILES[quality]
    stat = source.stat()
    source_version = repr((stat.st_size, stat.st_mtime_ns, quality, profile.arguments)).encode()
    key = hashlib.sha256(os.fsencode(str(source)) + b"\0" + source_version).hexdigest()
    output = CACHE_DIR / f"{key}.{profile.extension}"
    if output.is_file():
        return output, profile.mime, quality

    with CACHE_LOCKS[int(key[:2], 16) % len(CACHE_LOCKS)]:
        if not output.is_file():
            with ENCODE_SLOTS:
                _encode(source, output, ffmpeg, profile)
    return output, profile.mime, quality


def _encode(source, output, ffmpeg, profile):
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=output.parent, suffix=f".{profile.extension}", prefix=".encoding-", delete=False) as pending:
        temporary = Path(pending.name)
    try:
        subprocess.run(
            [ffmpeg, "-nostdin", "-v", "error", "-y", "-i", str(source), "-map", "0:a:0", "-map_metadata", "-1",
             *profile.arguments, "-threads", "2", str(temporary)],
            stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, check=True, timeout=180, creationflags=PROCESS_FLAGS,
        )
        if temporary.stat().st_size == 0:
            raise OSError("FFmpeg produced an empty audio file")
        try:
            os.replace(temporary, output)
        except OSError:
            if not output.is_file():
                raise
    finally:
        temporary.unlink(missing_ok=True)
