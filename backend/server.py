"""
LiveDub Caption-Synced Dubbing Backend

- Pre-fetches YouTube captions (any language -> English) via youtube-transcript-api
- Falls back to yt-dlp + ffmpeg 120s audio chunking + Gemini transcription when a video has zero captions
- Translates in rolling batches with Gemini and pre-renders Male/Female speech via edge-tts
- Auto-cleans cached MP3 folders older than CACHE_MAX_AGE_DAYS (default 4 days)
"""

import asyncio
import json
import logging
import os
import re
import shutil
import subprocess
import time
import urllib.parse
import urllib.request
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional

import edge_tts
from deep_translator import GoogleTranslator
from dotenv import load_dotenv
from fastapi import FastAPI, Header, HTTPException, Query
from fastapi.responses import FileResponse
from google import genai
from google.genai import types
from pydantic import BaseModel
from youtube_transcript_api import YouTubeTranscriptApi

load_dotenv()

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
)
logger = logging.getLogger("livedub")

GEMINI_API_KEYS: List[str] = [
    k.strip()
    for k in (os.getenv("GEMINI_API_KEYS") or os.getenv("GEMINI_API_KEY", "")).split(",")
    if k.strip()
]
GEMINI_API_KEY = GEMINI_API_KEYS[0] if GEMINI_API_KEYS else ""
GEMINI_TRANSLATE_MODEL = os.getenv("GEMINI_TRANSLATE_MODEL", "gemini-3.5-flash-lite")
GEMINI_FALLBACK_MODEL = os.getenv("GEMINI_FALLBACK_MODEL", "gemini-3.6-flash")
GEMINI_MODELS: List[str] = [
    m.strip()
    for m in dict.fromkeys([GEMINI_TRANSLATE_MODEL, GEMINI_FALLBACK_MODEL])
    if m and m.strip()
]
OLLAMA_URL = os.getenv("OLLAMA_URL", "http://172.17.0.1:11434/api/chat")
OLLAMA_MODEL = os.getenv("OLLAMA_MODEL", "translategemma:4b")
DUB_AUTH_TOKEN = os.getenv("DUB_AUTH_TOKEN", "")
CACHE_DIR = Path(os.getenv("LIVEDUB_CACHE_DIR", "/tmp/livedub_cache"))
CACHE_MAX_AGE_DAYS = int(os.getenv("CACHE_MAX_AGE_DAYS", "4"))
YTDLP_COOKIES_FILE = os.getenv("YTDLP_COOKIES_FILE", "")

BATCH_SIZE = 40
TTS_WAVE_SIZE = 10
INITIAL_BATCH_SIZE = 8
LOOKAHEAD_SECONDS = 180.0
MIN_LOOKAHEAD_CUES = 15
MAX_LOOKAHEAD_CUES = 100
AUDIO_CHUNK_SECONDS = 45.0
INITIAL_AUDIO_CHUNK_SECONDS = 30.0
AUDIO_CHUNK_OVERLAP_SECONDS = 2.5

_GEMINI_KEY_COOLDOWNS: Dict[tuple, float] = {}
_GEMINI_CLIENTS: Dict[str, genai.Client] = {}
TTS_SEMAPHORE = asyncio.Semaphore(4)

MALE_POOL = [
    "en-US-AndrewNeural",
    "en-US-BrianNeural",
    "en-US-GuyNeural",
    "en-GB-RyanNeural",
]
FEMALE_POOL = [
    "en-US-AvaNeural",
    "en-US-AriaNeural",
    "en-US-EmmaNeural",
    "en-US-JennyNeural",
    "en-GB-SoniaNeural",
]

VOICES = [
    {"id": "auto", "name": "Auto Multi-Voice (Male/Female + Emotion)", "gender": "Auto"},
    {"id": "auto_pair", "name": "Andrew & Ava (All Male/Female)", "gender": "Auto"},
    {"id": "en-US-AndrewNeural", "name": "Andrew (US Male)", "gender": "Male"},
    {"id": "en-US-BrianNeural", "name": "Brian (US Male)", "gender": "Male"},
    {"id": "en-US-GuyNeural", "name": "Guy (US Male)", "gender": "Male"},
    {"id": "en-GB-RyanNeural", "name": "Ryan (UK Male)", "gender": "Male"},
    {"id": "en-US-AvaNeural", "name": "Ava (US Female)", "gender": "Female"},
    {"id": "en-US-AriaNeural", "name": "Aria (US Female)", "gender": "Female"},
    {"id": "en-US-EmmaNeural", "name": "Emma (US Female)", "gender": "Female"},
    {"id": "en-US-JennyNeural", "name": "Jenny (US Female)", "gender": "Female"},
    {"id": "en-GB-SoniaNeural", "name": "Sonia (UK Female)", "gender": "Female"},
    {"id": "si-LK-SameeraNeural", "name": "Sameera (Sinhala Male)", "gender": "Male"},
    {"id": "si-LK-ThiliniNeural", "name": "Thilini (Sinhala Female)", "gender": "Female"},
]
VALID_VOICE_IDS = {v["id"] for v in VOICES}
FEMALE_VOICE_IDS = {v["id"] for v in VOICES if v["gender"] == "Female"}


def _normalize_target_lang(val: Optional[str]) -> str:
    return "si" if (val or "").strip().lower().startswith("si") else "en"


def _voice_cache_key(voice: str, target_lang: str) -> str:
    return f"{voice}_si" if target_lang == "si" and not voice.startswith("si-") else voice


def _resolve_tts_voice(voice: str, target_lang: str) -> str:
    if target_lang == "si" and voice not in ("auto", "auto_pair") and not voice.startswith("si-"):
        return "si-LK-ThiliniNeural" if voice in FEMALE_VOICE_IDS else "si-LK-SameeraNeural"
    return voice


def _spoken_target_instruction(target_lang: str) -> str:
    if target_lang == "si":
        return (
            "natural, everyday spoken Sri Lankan Sinhala (කතා කරන සිංහල / colloquial conversational style) "
            "written 100% in Sinhala Unicode script (සිංහල අකුරු ONLY). "
            "NEVER use formal written/textbook Sinhala, NEVER use romanized Singlish, and NEVER mix English words "
            "(transliterate names and loanwords into Sinhala script). Use everyday spoken pronouns (ඔයා, එයා, මම, අපි) "
            "and spoken endings (යන්නෙ, කරන්නම්, එපා, නේද, හරිද)"
        )
    return (
        "natural, concise spoken English. NEVER output censored asterisks like s**t or [ __ ] — "
        "always use natural speakable words (e.g. crap, damn, heck) so text-to-speech reads them smoothly"
    )


def _clean_censored_text(text: str) -> str:
    if not text:
        return text
    replacements = [
        (r"\[\s*_+\s*\]", "crap"),
        (r"\bf\*+k(?:ing|ed|er|s)?\b", "freaking"),
        (r"\bs\*+t\b", "crap"),
        (r"\bsh\*t\b", "crap"),
        (r"\bb\*+h\b", "jerk"),
        (r"\ba\*+hole\b", "jerk"),
        (r"\ba\*+\b", "butt"),
        (r"\bd\*+n\b", "damn"),
    ]
    out = text
    for pat, rep in replacements:
        out = re.sub(pat, rep, out, flags=re.IGNORECASE)
    out = out.replace("*", "")
    return re.sub(r"\s{2,}", " ", out).strip()


def _has_sinhala(text: str) -> bool:
    return any("\u0d80" <= ch <= "\u0dff" for ch in text)


def _has_cjk(text: str) -> bool:
    return any("\u4e00" <= ch <= "\u9fff" or "\u3040" <= ch <= "\u30ff" or "\uac00" <= ch <= "\ud7af" for ch in text)


def _has_non_latin(text: str) -> bool:
    return any(ch.isalpha() and ord(ch) > 0x024F for ch in text)

EMOTION_PROSODY = {
    "angry": ("+14%", "+6Hz", "+20%"),
    "happy": ("+10%", "+10Hz", "+5%"),
    "sad": ("-12%", "-10Hz", "+0%"),
    "whisper": ("-10%", "-4Hz", "-10%"),
    "neutral": ("+0%", "+0Hz", "+0%"),
}


@dataclass
class CueItem:
    index: int
    start: float
    duration: float
    source_text: str
    english_text: Optional[str] = None
    speaker_id: str = "S1"
    gender: str = "male"
    emotion: str = "neutral"
    audio_analyzed: bool = False
    rendered_voices: set = field(default_factory=set)


@dataclass
class VideoSession:
    video_id: str
    language_code: str
    language_name: str
    available_languages: List[dict]
    cues: List[CueItem]
    target_lang: str = "en"
    target_voice: str = "en-US-AndrewNeural"
    focus_index: int = 0
    is_audio_fallback: bool = False
    source_url: Optional[str] = None
    audio_stream_url: Optional[str] = None
    transcribed_until: float = 0.0
    transcribed_ranges: List[tuple] = field(default_factory=list)
    next_cue_index: int = 0
    last_saved_at: float = 0.0
    speaker_voice_map: Dict[str, str] = field(default_factory=dict)
    lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    worker_task: Optional[asyncio.Task] = None


SESSIONS: Dict[str, VideoSession] = {}


def check_auth(token_query: Optional[str], token_header: Optional[str]):
    if not DUB_AUTH_TOKEN:
        return
    provided = token_header or token_query or ""
    if provided != DUB_AUTH_TOKEN:
        raise HTTPException(status_code=401, detail="Unauthorized")


def cleanup_old_cache_dirs():
    if not CACHE_DIR.exists():
        return
    cutoff = time.time() - (CACHE_MAX_AGE_DAYS * 86400)
    removed = 0
    for child in CACHE_DIR.iterdir():
        if not child.is_dir() or child.name.startswith("_"):
            continue
        try:
            newest_mtime = child.stat().st_mtime
            for f in child.rglob("*"):
                try:
                    m = f.stat().st_mtime
                    if m > newest_mtime:
                        newest_mtime = m
                except OSError:
                    pass
            if newest_mtime < cutoff:
                shutil.rmtree(child, ignore_errors=True)
                removed += 1
        except Exception as exc:
            logger.warning("Cache cleanup failed for %s: %s", child, exc)
    if removed:
        logger.info("Cleaned up %d expired cache folders (>%d days)", removed, CACHE_MAX_AGE_DAYS)


async def periodic_cache_cleanup():
    try:
        while True:
            await asyncio.to_thread(cleanup_old_cache_dirs)
            await asyncio.sleep(6 * 3600)
    except asyncio.CancelledError:
        pass


def _list_transcripts_compat(video_id: str):
    if hasattr(YouTubeTranscriptApi, "list_transcripts"):
        return YouTubeTranscriptApi.list_transcripts(video_id)
    return YouTubeTranscriptApi().list(video_id)


def _fetch_transcript_entries(transcript_obj) -> List[dict]:
    fetched = transcript_obj.fetch()
    entries = []
    for item in fetched:
        if isinstance(item, dict):
            text = item.get("text", "")
            start = float(item.get("start", 0.0))
            duration = float(item.get("duration", 2.0))
        else:
            text = getattr(item, "text", "")
            start = float(getattr(item, "start", 0.0))
            duration = float(getattr(item, "duration", 2.0))
        clean = " ".join(str(text).replace("\n", " ").split())
        if clean:
            entries.append({"start": start, "duration": max(duration, 1.0), "text": clean})
    return entries


def _ytdlp_cookie_args() -> List[str]:
    if YTDLP_COOKIES_FILE and Path(YTDLP_COOKIES_FILE).is_file():
        return ["--cookies", YTDLP_COOKIES_FILE]
    return []


def _normalize_source_url(source_url: Optional[str]) -> Optional[str]:
    if not source_url:
        return None
    u = source_url.strip()
    if "bilibili.com" in u.lower() or "b23.tv" in u.lower():
        bv = re.search(r"(BV[0-9A-Za-z]{10})", u)
        if bv:
            p = re.search(r"[?&]p=(\d+)", u)
            base = f"https://www.bilibili.com/video/{bv.group(1)}"
            return f"{base}?p={p.group(1)}" if p else base
    return u


def _get_ytdlp_audio_url(video_id: str, source_url: Optional[str] = None) -> str:
    clean_src = _normalize_source_url(source_url)
    url = clean_src if clean_src else f"https://www.youtube.com/watch?v={video_id}"
    fmt = "bestaudio[ext=m4a]/bestaudio/best" if clean_src else "bestaudio/best"
    cmd = ["yt-dlp", *_ytdlp_cookie_args(), "-g", "-f", fmt, "--no-playlist", url]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=30)
    if proc.returncode != 0 or not proc.stdout.strip():
        err = (proc.stderr or "yt-dlp failed").strip().splitlines()[-1]
        raise RuntimeError(err)
    return proc.stdout.strip().splitlines()[0]


def _parse_vtt_ts(ts: str) -> float:
    ts = ts.strip().replace(",", ".")
    parts = ts.split(":")
    try:
        if len(parts) == 3:
            return int(parts[0]) * 3600 + int(parts[1]) * 60 + float(parts[2])
        if len(parts) == 2:
            return int(parts[0]) * 60 + float(parts[1])
    except Exception:
        pass
    return 0.0


def _parse_vtt_cues(raw_text: str) -> List[dict]:
    entries: List[dict] = []
    time_re = re.compile(
        r"(\d{1,2}:)?\d{2}:\d{2}[.,]\d{2,3}\s*-->\s*(\d{1,2}:)?\d{2}:\d{2}[.,]\d{2,3}"
    )
    lines = raw_text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    i = 0
    while i < len(lines):
        line = lines[i].strip()
        if "-->" in line and time_re.search(line):
            parts = line.split("-->")
            start_s = _parse_vtt_ts(parts[0].strip().split()[0])
            end_s = _parse_vtt_ts(parts[1].strip().split()[0])
            i += 1
            text_lines = []
            while i < len(lines) and lines[i].strip():
                cleaned = re.sub(r"<[^>]+>", "", lines[i].strip()).strip()
                if cleaned:
                    text_lines.append(cleaned)
                i += 1
            text = " ".join(text_lines).strip()
            if text and (not entries or entries[-1]["text"] != text):
                entries.append(
                    {
                        "start": start_s,
                        "duration": max(end_s - start_s, 1.0),
                        "text": text,
                    }
                )
        else:
            i += 1
    return entries


def _fetch_ytdlp_subtitles(source_url: str, work_dir: Path) -> Optional[tuple]:
    work_dir.mkdir(parents=True, exist_ok=True)
    for old in work_dir.glob("_sub*"):
        old.unlink(missing_ok=True)
    out_tpl = str(work_dir / "_sub.%(ext)s")
    cmd = [
        "yt-dlp",
        *_ytdlp_cookie_args(),
        "--skip-download",
        "--write-subs",
        "--write-auto-subs",
        "--sub-langs", "en,en-*,zh-Hans,zh-CN,zh,zh-Hant,zh-TW,ja,ko,all",
        "--sub-format", "vtt/srt/best",
        "--no-playlist",
        "-o", out_tpl,
        source_url,
    ]
    subprocess.run(cmd, capture_output=True, text=True, timeout=45)
    sub_files = sorted(
        list(work_dir.glob("_sub*.vtt")) + list(work_dir.glob("_sub*.srt"))
    )
    if not sub_files:
        return None
    # Prefer English or Chinese subtitle track if multiple were downloaded
    chosen = sub_files[0]
    for pref in (".en", ".zh-Hans", ".zh-CN", ".zh", ".ja", ".ko"):
        match = next((f for f in sub_files if pref in f.name), None)
        if match:
            chosen = match
            break
    raw = chosen.read_text(encoding="utf-8", errors="ignore")
    entries = _parse_vtt_cues(raw)
    for f in sub_files:
        f.unlink(missing_ok=True)
    if not entries:
        return None
    parts = chosen.name.split(".")
    lang_code = parts[1] if len(parts) >= 3 else "auto"
    return (lang_code, entries)


def load_external_url_cues(
    video_id: str,
    source_url: str,
    preferred_lang: Optional[str] = None,
    target_lang: str = "en",
) -> VideoSession:
    restored = load_session_from_disk(video_id, preferred_lang, target_lang)
    if restored:
        restored.source_url = source_url
        return restored
    work_dir = CACHE_DIR / video_id
    sub_res = _fetch_ytdlp_subtitles(source_url, work_dir)
    if sub_res:
        lang_code, entries = sub_res
        is_en_src = lang_code.lower().startswith("en")
        cues = [
            CueItem(
                index=i,
                start=float(e["start"]),
                duration=float(e["duration"]),
                source_text=e["text"],
                english_text=e["text"] if (target_lang == "en" and is_en_src) else None,
            )
            for i, e in enumerate(entries)
        ]
        return VideoSession(
            video_id=video_id,
            language_code=lang_code,
            language_name=f"Auto ({lang_code})",
            available_languages=[{"code": lang_code, "name": lang_code, "generated": False}],
            cues=cues,
            target_lang=target_lang,
            source_url=source_url,
            is_audio_fallback=False,
            next_cue_index=len(cues),
        )
    # Fallback: audio transcription via Gemini (works for Bilibili videos without soft CC)
    stream_url = _get_ytdlp_audio_url(video_id, source_url)
    return VideoSession(
        video_id=video_id,
        language_code="audio",
        language_name="Audio AI",
        available_languages=[{"code": "audio", "name": "Audio AI (Auto)", "generated": True}],
        cues=[],
        target_lang=target_lang,
        source_url=source_url,
        is_audio_fallback=True,
        audio_stream_url=stream_url,
        next_cue_index=0,
    )


def _extract_audio_slice_via_proxy(
    stream_url: str,
    start_sec: float,
    duration_sec: float,
    out_path: Path,
    source_url: str,
):
    """Stream audio through a temporary 127.0.0.1 HTTP Range proxy using Python urllib.
    Works for CDNs like Bilibili that return 206 to Python but 403 to ffmpeg's HTTP client."""
    import http.server
    import threading

    low = source_url.lower()
    referer = "https://www.bilibili.tv/" if "bilibili.tv" in low else (
        "https://www.bilibili.com/" if ("bilibili.com" in low or "b23.tv" in low) else source_url
    )
    req_headers = {
        "Referer": referer,
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36",
    }

    class _RangeProxyHandler(http.server.BaseHTTPRequestHandler):
        def _proxy(self, send_body: bool):
            rng = self.headers.get("Range")
            open_match = re.match(r"bytes=(\d+)-$", (rng or "").strip())
            headers_sent = False
            try:
                if open_match:
                    # Bilibili CDN rejects open-ended "bytes=N-" with 403; serve bounded 1 MB chunks
                    pos = int(open_match.group(1))
                    chunk_sz = 1048576
                    total_len = None
                    while True:
                        hdrs = dict(req_headers)
                        end_req = (total_len - 1) if total_len is not None else (pos + chunk_sz - 1)
                        end_req = min(end_req, pos + chunk_sz - 1)
                        hdrs["Range"] = f"bytes={pos}-{end_req}"
                        req = urllib.request.Request(stream_url, headers=hdrs)
                        with urllib.request.urlopen(req, timeout=20) as resp:
                            cr = resp.headers.get("Content-Range", "")
                            if total_len is None and "/" in cr:
                                tot_str = cr.rsplit("/", 1)[-1].strip()
                                if tot_str.isdigit():
                                    total_len = int(tot_str)
                            if not headers_sent:
                                self.send_response(206 if total_len else resp.status)
                                ct = resp.headers.get("Content-Type")
                                if ct:
                                    self.send_header("Content-Type", ct)
                                self.send_header("Accept-Ranges", "bytes")
                                if total_len is not None:
                                    self.send_header("Content-Range", f"bytes {pos}-{total_len - 1}/{total_len}")
                                    self.send_header("Content-Length", str(total_len - pos))
                                self.end_headers()
                                headers_sent = True
                                if not send_body:
                                    return
                            bytes_got = 0
                            while True:
                                data = resp.read(65536)
                                if not data:
                                    break
                                self.wfile.write(data)
                                bytes_got += len(data)
                        pos += bytes_got
                        if bytes_got == 0 or (total_len is not None and pos >= total_len):
                            break
                else:
                    hdrs = dict(req_headers)
                    if rng:
                        hdrs["Range"] = rng
                    req = urllib.request.Request(stream_url, headers=hdrs)
                    with urllib.request.urlopen(req, timeout=20) as resp:
                        self.send_response(resp.status)
                        for h in ("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges"):
                            val = resp.headers.get(h)
                            if val:
                                self.send_header(h, val)
                        self.end_headers()
                        headers_sent = True
                        if send_body:
                            while True:
                                chunk = resp.read(65536)
                                if not chunk:
                                    break
                                self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError):
                return
            except Exception as exc:
                logger.warning("Range proxy upstream error (headers_sent=%s, range=%r): %s", headers_sent, rng, exc)
                if not headers_sent:
                    try:
                        self.send_error(502, str(exc))
                    except Exception:
                        pass

        def do_GET(self):
            self._proxy(send_body=True)

        def do_HEAD(self):
            self._proxy(send_body=False)

        def log_message(self, format, *args):
            return

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _RangeProxyHandler)
    port = server.server_address[1]
    t = threading.Thread(target=server.serve_forever, daemon=True)
    t.start()
    try:
        cmd = [
            "ffmpeg", "-y",
            "-ss", f"{max(0.0, start_sec):.2f}",
            "-t", f"{duration_sec:.2f}",
            "-i", f"http://127.0.0.1:{port}/audio",
            "-vn", "-ar", "16000", "-ac", "1", "-b:a", "24k",
            str(out_path),
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=45)
        if proc.returncode != 0 or not out_path.exists() or out_path.stat().st_size == 0:
            err_tail = (proc.stderr or "").strip().splitlines()
            last_err = err_tail[-1] if err_tail else "proxy ffmpeg failed"
            raise RuntimeError(f"proxy ffmpeg failed: {last_err}")
    finally:
        server.shutdown()
        server.server_close()


def _extract_audio_slice_with_ytdlp(
    source_url: str, start_sec: float, duration_sec: float, out_path: Path
):
    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_base = out_path.with_suffix(".dl")
    for old in out_path.parent.glob(f"{tmp_base.name}*"):
        old.unlink(missing_ok=True)
    end_sec = max(0.0, start_sec) + duration_sec
    cmd = [
        "yt-dlp",
        *_ytdlp_cookie_args(),
        "--no-playlist",
        "-f", "bestaudio/best",
        "--download-sections", f"*{max(0.0, start_sec):.1f}-{end_sec:.1f}",
        "-o", f"{tmp_base}.%(ext)s",
        source_url,
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=120)
    matches = sorted(out_path.parent.glob(f"{tmp_base.name}.*"))
    if proc.returncode != 0 or not matches or matches[0].stat().st_size == 0:
        err_tail = (proc.stderr or "").strip().splitlines()
        last_err = err_tail[-1] if err_tail else "yt-dlp download-sections failed"
        raise RuntimeError(f"yt-dlp slice failed: {last_err}")
    dl_file = matches[0]
    conv = subprocess.run(
        ["ffmpeg", "-y", "-i", str(dl_file), "-vn", "-ar", "16000", "-ac", "1", "-b:a", "24k", str(out_path)],
        capture_output=True, text=True, timeout=60,
    )
    for old in matches:
        old.unlink(missing_ok=True)
    if conv.returncode != 0 or not out_path.exists() or out_path.stat().st_size == 0:
        raise RuntimeError("ffmpeg convert failed after yt-dlp slice")


def _extract_audio_slice_mp3(
    stream_url: str,
    start_sec: float,
    duration_sec: float,
    out_path: Path,
    source_url: Optional[str] = None,
):
    out_path.parent.mkdir(parents=True, exist_ok=True)
    header_args: List[str] = []
    if source_url:
        low = source_url.lower()
        if "bilibili.com" in low or "bilibili.tv" in low or "b23.tv" in low:
            # Bilibili CDN always rejects bare ffmpeg with 403; use bounded Range proxy directly
            _extract_audio_slice_via_proxy(stream_url, start_sec, duration_sec, out_path, source_url)
            return
    cmd = [
        "ffmpeg", "-y",
        "-reconnect", "1",
        "-reconnect_streamed", "1",
        "-reconnect_delay_max", "2",
        *header_args,
        "-ss", f"{max(0.0, start_sec):.2f}",
        "-t", f"{duration_sec:.2f}",
        "-i", stream_url,
        "-vn", "-ar", "16000", "-ac", "1", "-b:a", "24k",
        str(out_path),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=45)
    if proc.returncode != 0 or not out_path.exists() or out_path.stat().st_size == 0:
        err_tail = (proc.stderr or "").strip().splitlines()
        last_err = err_tail[-1] if err_tail else "unknown ffmpeg error"
        if source_url:
            logger.warning("ffmpeg slice failed (%s), retrying via local Range proxy", last_err)
            _extract_audio_slice_via_proxy(stream_url, start_sec, duration_sec, out_path, source_url)
            return
        logger.warning("ffmpeg audio extraction failed for %s: %s", source_url or stream_url[:60], last_err)
        raise RuntimeError(f"ffmpeg audio extraction failed: {last_err}")


WHISPER_ENABLED = os.getenv("WHISPER_ENABLED", "true").lower() in ("1", "true", "yes")
WHISPER_MODEL = os.getenv("WHISPER_MODEL", "small")
WHISPER_LANGUAGE = os.getenv("WHISPER_LANGUAGE", "zh")
_WHISPER_INSTANCE = None
_WHISPER_FAILED = False


def _get_whisper_model():
    global _WHISPER_INSTANCE, _WHISPER_FAILED
    if not WHISPER_ENABLED or _WHISPER_FAILED:
        return None
    if _WHISPER_INSTANCE is not None:
        return _WHISPER_INSTANCE
    try:
        from faster_whisper import WhisperModel
        dl_dir = CACHE_DIR / "_models" / "whisper"
        dl_dir.mkdir(parents=True, exist_ok=True)
        logger.info("Loading local faster-whisper model '%s' (int8, cpu)...", WHISPER_MODEL)
        _WHISPER_INSTANCE = WhisperModel(
            WHISPER_MODEL,
            device="cpu",
            compute_type="int8",
            download_root=str(dl_dir),
        )
        logger.info("Local faster-whisper model '%s' ready", WHISPER_MODEL)
        return _WHISPER_INSTANCE
    except Exception as exc:
        logger.warning("Local faster-whisper unavailable (%s)", exc)
        _WHISPER_FAILED = True
        return None


def _run_whisper_on_mp3_bytes(audio_bytes: bytes) -> List[dict]:
    model = _get_whisper_model()
    if model is None:
        raise RuntimeError("faster-whisper is not available")
    tmp_path = CACHE_DIR / f"_wh_{os.getpid()}_{time.monotonic_ns()}.mp3"
    tmp_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path.write_bytes(audio_bytes)
    try:
        lang = WHISPER_LANGUAGE.strip() or None
        segments, _ = model.transcribe(
            str(tmp_path),
            language=lang,
            vad_filter=True,
            beam_size=1,
        )
        items = []
        for seg in segments:
            txt = (seg.text or "").strip()
            if not txt:
                continue
            items.append({
                "s": float(seg.start),
                "d": max(1.0, float(seg.end) - float(seg.start)),
                "src": txt,
            })
        return items
    finally:
        tmp_path.unlink(missing_ok=True)


async def transcribe_audio_chunk_with_gemini(
    session: VideoSession,
    start_sec: float,
    duration_sec: float = AUDIO_CHUNK_SECONDS,
    is_gap_fill: bool = False,
) -> int:
    if not GEMINI_API_KEYS and not WHISPER_ENABLED:
        raise HTTPException(status_code=500, detail="GEMINI_API_KEY not configured")

    audio_bytes = await asyncio.to_thread(
        _extract_audio_bytes_cached, session, start_sec, duration_sec
    )

    used_whisper = False
    parsed: List[dict] = []
    if _gemini_in_cooldown() or not GEMINI_API_KEYS:
        if WHISPER_ENABLED and _get_whisper_model() is not None:
            logger.info("Gemini in cooldown — using local faster-whisper for %.1f+%.1fs", start_sec, duration_sec)
            parsed = await asyncio.to_thread(_run_whisper_on_mp3_bytes, audio_bytes)
            used_whisper = True
        else:
            raise RuntimeError("All Gemini API keys and models are in quota cooldown")
    else:
        target_desc = _spoken_target_instruction(session.target_lang)
        out_key = "si" if session.target_lang == "si" else "en"
        if is_gap_fill:
            prompt = (
                "This short clip fills a gap between existing subtitles in a video. "
                "ONLY transcribe CLEAR, meaningful spoken sentences (real dialogue). "
                "IGNORE grunts, sighs, breathing, laughter, 'ah', 'humph', 'hmm', 'uh', 'oh', music, and sound effects. "
                "If there is no clear spoken sentence, return [].\n"
                "Return ONLY a JSON array of objects with keys:\n"
                "- 's': start offset in seconds from the beginning of this clip (number)\n"
                "- 'd': duration in seconds (number)\n"
                "- 'src': original spoken text (string)\n"
                f"- '{out_key}': concise, natural {target_desc} translation fitting within 'd' seconds (string)\n"
                "- 'speaker': consistent speaker ID within this clip ('S1', 'S2', ...)\n"
                "- 'gender': strictly 'male' or 'female' based on the voice you hear\n"
                "- 'emotion': one of 'neutral', 'angry', 'happy', 'sad', 'whisper'\n"
            )
        else:
            prompt = (
                "This clip is from a Chinese AI drama / donghua (Mandarin dialogue, cultivation/martial arts/system "
                "terms, fast exchanges, possibly over loud BGM or fighting SFX). "
                "Transcribe EVERY spoken line — do NOT skip short exclamations, warnings, or overlapping speech.\n"
                "Return ONLY a JSON array of objects with keys:\n"
                "- 's': start offset in seconds from the beginning of this clip (number)\n"
                "- 'd': duration in seconds (number)\n"
                "- 'src': original spoken Chinese text (string)\n"
                f"- '{out_key}': concise, natural {target_desc} translation fitting within 'd' seconds (string)\n"
                "- 'speaker': consistent speaker ID within this clip ('S1', 'S2', ...)\n"
                "- 'gender': strictly 'male' or 'female' based on the voice you hear\n"
                "- 'emotion': one of 'neutral', 'angry', 'happy', 'sad', 'whisper'\n"
                "If there is truly no speech (only music/silence), return []."
            )

        def _call(client, model_name):
            return client.models.generate_content(
                model=model_name,
                contents=[
                    types.Part.from_bytes(data=audio_bytes, mime_type="audio/mp3"),
                    prompt,
                ],
                config=types.GenerateContentConfig(
                    response_mime_type="application/json",
                    temperature=0.2,
                ),
            )

        try:
            response = await _call_gemini_with_retry(_call)
            parsed = _parse_gemini_json_list(response.text or "[]")
        except Exception as exc:
            if WHISPER_ENABLED and _get_whisper_model() is not None:
                logger.warning("Gemini audio failed (%s) — falling back to local faster-whisper", exc)
                parsed = await asyncio.to_thread(_run_whisper_on_mp3_bytes, audio_bytes)
                used_whisper = True
            else:
                raise

    out_key = "si" if session.target_lang == "si" else "en"
    added = 0
    new_cues: List[CueItem] = []
    for item in parsed:
        if not isinstance(item, dict):
            continue
        src = str(item.get("src", "")).strip()
        en = str(item.get(out_key) or item.get("en") or item.get("text") or "").strip()
        if used_whisper:
            if not src:
                continue
        else:
            src = src or en
            if not en:
                continue
        if is_gap_fill:
            # Skip non-dialogue filler grunts/interjections that pollute pauses between subtitles
            clean_src = re.sub(r"[\s.,!?。，！？…\"'“”‘’]+", "", src).lower()
            clean_en = re.sub(r"[\s.,!?…\"'“”‘’]+", "", en).lower()
            filler_set = {"ah", "oh", "uh", "um", "hm", "hmm", "humph", "huh", "eh", "ha", "haah", "啊", "哼", "恩", "嗯", "哦", "呃", "唉", "哎", "嘶", "哈"}
            if clean_src in filler_set or clean_en in filler_set:
                continue
        rel_s = float(item.get("s", 0.0))
        if rel_s < 0.0 or rel_s > duration_sec + 1.0:
            continue
        abs_start = start_sec + rel_s
        # Avoid duplicate cues when overlapping with the previous chunk
        if any(abs(existing.start - abs_start) < 0.8 for existing in session.cues):
            continue
        dur = max(1.0, float(item.get("d", 2.5)))
        emo = str(item.get("emotion", "neutral")).strip().lower()
        cue = CueItem(
            index=session.next_cue_index,
            start=abs_start,
            duration=dur,
            source_text=src,
            english_text=None if used_whisper else en,
            speaker_id=str(item.get("speaker", "S1")).strip() or "S1",
            gender=str(item.get("gender", "male")).strip().lower(),
            emotion=emo if emo in EMOTION_PROSODY else "neutral",
            audio_analyzed=True,
        )
        session.next_cue_index += 1
        session.cues.append(cue)
        new_cues.append(cue)
        added += 1

    # Translate whisper-transcribed lines via existing fallback chain (Ollama / Google Translate)
    if used_whisper and new_cues:
        translated = await asyncio.to_thread(
            _fallback_translate_sync, [c.source_text for c in new_cues], session.target_lang
        )
        for cue, tr in zip(new_cues, translated):
            cue.english_text = (tr or "").strip() or None

    # Refine gender/emotion locally with ONNX right away so we never need a 2nd Gemini audio call
    if new_cues:
        try:
            await asyncio.to_thread(
                _refine_gender_and_emotion_from_audio, audio_bytes, start_sec, new_cues
            )
        except Exception as exc:
            logger.debug("Inline ONNX gender refinement skipped: %s", exc)
    else:
        logger.info("Audio chunk %.1f+%.1fs returned 0 spoken cues", start_sec, duration_sec)

    # Sort chronologically for playback without ever mutating existing cue.index values
    session.cues.sort(key=lambda c: c.start)
    # Leave a small overlap so lines crossing chunk boundaries are not clipped
    covered_end = start_sec + max(1.0, duration_sec - (AUDIO_CHUNK_OVERLAP_SECONDS if duration_sec >= 15.0 else 0.0))
    session.transcribed_ranges.append((start_sec, covered_end))
    session.transcribed_until = max(session.transcribed_until, start_sec + duration_sec)
    return added


def _is_time_transcribed(session: VideoSession, sec: float) -> bool:
    return any(s <= sec <= e for (s, e) in session.transcribed_ranges)


def _next_untranscribed_time(session: VideoSession, from_sec: float, limit_sec: float) -> Optional[float]:
    t = max(0.0, from_sec)
    while t < limit_sec:
        hit = next(((s, e) for (s, e) in session.transcribed_ranges if s <= t < e), None)
        if hit is None:
            return t
        t = hit[1]
    return None


def _session_cache_path(video_id: str, target_lang: str = "en") -> Path:
    fname = "session_si.json" if target_lang == "si" else "session.json"
    return CACHE_DIR / video_id / fname


def save_session_to_disk(session: VideoSession):
    try:
        path = _session_cache_path(session.video_id, session.target_lang)
        path.parent.mkdir(parents=True, exist_ok=True)
        data = {
            "video_id": session.video_id,
            "language_code": session.language_code,
            "language_name": session.language_name,
            "available_languages": session.available_languages,
            "is_audio_fallback": session.is_audio_fallback,
            "transcribed_until": session.transcribed_until,
            "transcribed_ranges": session.transcribed_ranges,
            "cues": [
                {
                    "i": c.index,
                    "s": c.start,
                    "d": c.duration,
                    "src": c.source_text,
                    "en": c.english_text,
                    "sp": c.speaker_id,
                    "g": c.gender,
                    "em": c.emotion,
                    "aa": c.audio_analyzed,
                }
                for c in session.cues
            ],
        }
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
        tmp.replace(path)
    except Exception as exc:
        logger.warning("Failed to save session cache for %s: %s", session.video_id, exc)


def load_session_from_disk(
    video_id: str, preferred_lang: Optional[str], target_lang: str = "en"
) -> Optional[VideoSession]:
    path = _session_cache_path(video_id, target_lang)
    if not path.exists():
        return None
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        lang_code = data.get("language_code", "")
        if preferred_lang and preferred_lang.lower() != lang_code.lower():
            return None
        cues = []
        for item in data.get("cues", []):
            en_val = item.get("en")
            if target_lang == "si" and isinstance(en_val, str) and en_val.strip():
                if not _has_sinhala(en_val) and any(ch.isalpha() for ch in en_val):
                    en_val = None
            cues.append(
                CueItem(
                    index=int(item["i"]),
                    start=float(item["s"]),
                    duration=float(item["d"]),
                    source_text=str(item.get("src", "")),
                    english_text=en_val,
                    speaker_id=str(item.get("sp", "S1")),
                    gender=str(item.get("g", "male")),
                    emotion=str(item.get("em", "neutral")),
                    audio_analyzed=bool(item.get("aa", False)),
                )
            )
        if not cues:
            return None
        by_id = {c.index: c for c in cues}
        video_dir = CACHE_DIR / video_id
        for voice_dir in video_dir.iterdir():
            if not voice_dir.is_dir():
                continue
            v_name = voice_dir.name
            for mp3 in voice_dir.glob("*.mp3"):
                if mp3.stem.isdigit() and mp3.stat().st_size > 0:
                    cid = int(mp3.stem)
                    if cid in by_id:
                        by_id[cid].rendered_voices.add(v_name)
        logger.info("Restored %d cached cues from disk for %s", len(cues), video_id)
        return VideoSession(
            video_id=video_id,
            language_code=lang_code,
            language_name=data.get("language_name", lang_code),
            available_languages=data.get("available_languages", []),
            cues=cues,
            target_lang=target_lang,
            is_audio_fallback=bool(data.get("is_audio_fallback", False)),
            transcribed_until=float(data.get("transcribed_until", 0.0)),
            transcribed_ranges=[
                (float(r[0]), float(r[1]))
                for r in data.get("transcribed_ranges", [])
                if isinstance(r, list) and len(r) == 2
            ],
            next_cue_index=max(by_id.keys(), default=-1) + 1,
        )
    except Exception as exc:
        logger.warning("Failed to load session cache for %s: %s", video_id, exc)
        return None


def load_youtube_cues(
    video_id: str, preferred_lang: Optional[str] = None, target_lang: str = "en"
) -> VideoSession:
    target_lang = _normalize_target_lang(target_lang)
    cached = load_session_from_disk(video_id, preferred_lang, target_lang)
    if cached is not None:
        return cached

    all_tracks = []
    caption_err = None
    try:
        transcript_list = _list_transcripts_compat(video_id)
        all_tracks = list(transcript_list)
    except Exception as exc:
        caption_err = exc
        logger.info("No YouTube captions via API for %s (%s), trying yt-dlp audio fallback", video_id, exc)

    if not all_tracks:
        # Captionless fallback session (transcribed in 120s chunks via yt-dlp + Gemini)
        try:
            stream_url = _get_ytdlp_audio_url(video_id)
        except Exception as exc:
            detail = (
                f"No captions found and audio fallback failed ({type(exc).__name__}): {exc}"
                if caption_err
                else f"No captions found ({exc})"
            )
            raise HTTPException(status_code=404, detail=detail)

        return VideoSession(
            video_id=video_id,
            language_code="audio",
            language_name="Audio AI",
            available_languages=[{"code": "audio", "name": "Audio AI", "generated": True}],
            cues=[],
            target_lang=target_lang,
            is_audio_fallback=True,
            audio_stream_url=stream_url,
        )

    available = [
        {
            "code": t.language_code,
            "name": t.language,
            "generated": bool(getattr(t, "is_generated", False)),
        }
        for t in all_tracks
    ]

    chosen = None
    if preferred_lang:
        for t in all_tracks:
            if t.language_code.lower() == preferred_lang.lower():
                chosen = t
                break

    if chosen is None:
        manual_en = [
            t for t in all_tracks
            if not getattr(t, "is_generated", False) and t.language_code.lower().startswith("en")
        ]
        manual_non_en = [
            t for t in all_tracks
            if not getattr(t, "is_generated", False) and not t.language_code.lower().startswith("en")
        ]
        gen_non_en = [
            t for t in all_tracks
            if getattr(t, "is_generated", False) and not t.language_code.lower().startswith("en")
        ]
        if manual_en:
            chosen = manual_en[0]
        elif manual_non_en:
            chosen = manual_non_en[0]
        elif gen_non_en:
            chosen = gen_non_en[0]
        else:
            chosen = all_tracks[0]

    try:
        raw_entries = _fetch_transcript_entries(chosen)
    except Exception as exc:
        logger.error("Failed to fetch caption track for %s: %s", video_id, exc)
        raise HTTPException(
            status_code=502,
            detail=f"Caption track download failed ({type(exc).__name__}): {exc}",
        )
    if not raw_entries:
        raise HTTPException(status_code=404, detail="Caption track is empty")

    is_already_target = chosen.language_code.lower().startswith(target_lang)
    cues = [
        CueItem(
            index=i,
            start=entry["start"],
            duration=entry["duration"],
            source_text=entry["text"],
            english_text=_clean_censored_text(entry["text"]) if is_already_target else None,
        )
        for i, entry in enumerate(raw_entries)
    ]

    return VideoSession(
        video_id=video_id,
        language_code=chosen.language_code,
        language_name=chosen.language,
        available_languages=available,
        cues=cues,
        target_lang=target_lang,
    )


def compute_window_end_index(cues: List[CueItem], focus_idx: int) -> int:
    if not cues or focus_idx >= len(cues):
        return len(cues)
    target_time = cues[focus_idx].start + LOOKAHEAD_SECONDS
    idx = focus_idx
    while idx < len(cues) and (idx - focus_idx) < MAX_LOOKAHEAD_CUES:
        if (idx - focus_idx) >= MIN_LOOKAHEAD_CUES and cues[idx].start > target_time:
            break
        idx += 1
    return idx


def _gemini_in_cooldown() -> bool:
    if not GEMINI_API_KEYS or not GEMINI_MODELS:
        return True
    now = time.time()
    return all(
        _GEMINI_KEY_COOLDOWNS.get((k, m), 0.0) > now
        for m in GEMINI_MODELS
        for k in GEMINI_API_KEYS
    )


def _get_gemini_client(api_key: str) -> genai.Client:
    client = _GEMINI_CLIENTS.get(api_key)
    if client is None:
        client = genai.Client(api_key=api_key)
        _GEMINI_CLIENTS[api_key] = client
    return client


async def _call_gemini_with_retry(fn):
    now = time.time()
    pairs = [
        (api_key, model_name)
        for model_name in GEMINI_MODELS
        for api_key in GEMINI_API_KEYS
        if _GEMINI_KEY_COOLDOWNS.get((api_key, model_name), 0.0) <= now
    ]
    if not pairs:
        raise RuntimeError("All Gemini API keys and models are in quota cooldown")

    last_exc = None
    skip_model_503 = set()
    for api_key, model_name in pairs:
        if model_name in skip_model_503:
            continue
        client = _get_gemini_client(api_key)
        for attempt in range(3):
            try:
                return await asyncio.to_thread(fn, client, model_name)
            except Exception as exc:
                last_exc = exc
                msg = str(exc)
                if "RESOURCE_EXHAUSTED" in msg or "PerDay" in msg or "PERMISSION_DENIED" in msg or "403" in msg:
                    _GEMINI_KEY_COOLDOWNS[(api_key, model_name)] = time.time() + 600
                    logger.warning(
                        "Gemini (%s, key ...%s) quota/permission error, trying next: %s",
                        model_name,
                        api_key[-6:],
                        msg[:120],
                    )
                    break
                if "429" in msg:
                    if attempt < 1:
                        await asyncio.sleep(1.5)
                        continue
                    _GEMINI_KEY_COOLDOWNS[(api_key, model_name)] = time.time() + 65
                    logger.warning(
                        "Gemini (%s, key ...%s) rate-limited (429), trying next",
                        model_name,
                        api_key[-6:],
                    )
                    break
                if "503" in msg or "UNAVAILABLE" in msg:
                    if attempt < 2:
                        await asyncio.sleep(1.5 * (attempt + 1))
                        continue
                    logger.warning(
                        "Gemini model %s unavailable (503), trying fallback model",
                        model_name,
                    )
                    skip_model_503.add(model_name)
                    break
                raise
    raise last_exc


def _gtx_translate(text: str, target_lang: str = "en") -> str:
    params = urllib.parse.urlencode(
        {"client": "gtx", "sl": "auto", "tl": target_lang, "dt": "t", "q": text}
    )
    url = f"https://translate.googleapis.com/translate_a/single?{params}"
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=15) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    parts = [seg[0] for seg in (data[0] or []) if seg and seg[0]]
    return "".join(parts).strip()


def _ollama_translate_list(texts: List[str], target_lang: str = "en") -> List[str]:
    target_desc = _spoken_target_instruction(target_lang)
    payload = {
        "model": OLLAMA_MODEL,
        "stream": False,
        "think": False,
        "format": "json",
        "messages": [
            {
                "role": "user",
                "content": (
                    f"Translate each string in the 'lines' array into {target_desc}. "
                    "Return ONLY a JSON object with key 'en' containing an array of the exact same length, "
                    "with NO numbering or prefixes:\n"
                    + json.dumps({"lines": texts}, ensure_ascii=False)
                ),
            }
        ],
    }
    req = urllib.request.Request(
        OLLAMA_URL,
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=60) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    content = (data.get("message", {}).get("content", "") or "{}").strip()
    parsed = json.loads(content)
    en_list = parsed.get("en", [])
    while isinstance(en_list, list) and len(en_list) == 1 and isinstance(en_list[0], list):
        en_list = en_list[0]
    if not isinstance(en_list, list) or not en_list:
        raise RuntimeError("Ollama returned empty 'en' array")
    cleaned = []
    for i, orig in enumerate(texts):
        val = str(en_list[i]).strip() if i < len(en_list) else ""
        # Strip any accidental leading numbering like "1. " or "1, 2, 3: "
        val = re.sub(r"^(?:\[\d+\]\s*|(?:\d+[,\s]*)+[.):\-]+\s*)", "", val).strip()
        cleaned.append(val or orig)
    return cleaned


def _try_ollama_chunk(chunk: List[str], target_lang: str) -> List[str]:
    out = []
    for sub_start in range(0, len(chunk), 5):
        sub_chunk = chunk[sub_start:sub_start + 5]
        out.extend(_ollama_translate_list(sub_chunk, target_lang))
    return out


def _try_google_translate_chunk(joined: str, target_lang: str) -> str:
    try:
        return _gtx_translate(joined, target_lang)
    except Exception as exc:
        logger.warning("gtx fallback error (%s), trying GoogleTranslator", exc)
        return GoogleTranslator(source="auto", target=target_lang).translate(joined) or ""


def _fallback_translate_sync(texts: List[str], target_lang: str = "en") -> List[str]:
    if not texts:
        return []
    results = list(texts)
    any_translated = False
    for start in range(0, len(texts), 10):
        chunk = [t.replace("\n", " ").strip() for t in texts[start:start + 10]]
        joined = "\n".join(chunk)
        translated = ""
        used_ollama = False

        if target_lang != "si":
            # Prefer local translategemma:4b for English (more natural drama phrasing)
            try:
                ollama_res = _try_ollama_chunk(chunk, target_lang)
                for idx, val in enumerate(ollama_res):
                    results[start + idx] = val
                any_translated = True
                used_ollama = True
            except Exception as exc:
                logger.warning("Ollama (%s) fallback error (%s), trying Google Translate", OLLAMA_MODEL, exc)
                try:
                    translated = _try_google_translate_chunk(joined, target_lang)
                except Exception as exc2:
                    logger.warning("Google Translate fallback error: %s", exc2)
        else:
            # Prefer Google Translate for Sinhala, with Ollama as last resort
            try:
                translated = _try_google_translate_chunk(joined, target_lang)
            except Exception as exc:
                logger.warning("Google Translate fallback error (%s), trying Ollama (%s)", exc, OLLAMA_MODEL)
                try:
                    ollama_res = _try_ollama_chunk(chunk, target_lang)
                    for idx, val in enumerate(ollama_res):
                        results[start + idx] = val
                    any_translated = True
                    used_ollama = True
                except Exception as exc2:
                    logger.warning("Ollama fallback error: %s", exc2)

        if not used_ollama and translated:
            plain_lines = [ln.strip() for ln in translated.splitlines() if ln.strip()]
            for idx in range(min(len(chunk), len(plain_lines))):
                results[start + idx] = plain_lines[idx]
                any_translated = True
        if not used_ollama and start + 10 < len(texts):
            time.sleep(0.35)

    if not any_translated:
        raise RuntimeError("Both Gemini and fallback translator failed")
    return results


def _parse_gemini_json_list(raw_text: str) -> list:
    raw = raw_text.strip()
    if raw.startswith("```"):
        raw = raw.strip("`")
        if raw.startswith("json"):
            raw = raw[4:].strip()
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError:
        sanitized = re.sub(r'\\u(?![0-9a-fA-F]{4})', r'\\\\u', raw)
        parsed = json.loads(sanitized)
    if isinstance(parsed, dict):
        for val in parsed.values():
            if isinstance(val, list):
                return val
        return []
    return parsed if isinstance(parsed, list) else []


async def translate_batch_with_gemini(
    cues_batch: List[CueItem], source_language: str, target_lang: str = "en"
) -> List[str]:
    if not GEMINI_API_KEYS:
        raise HTTPException(status_code=500, detail="GEMINI_API_KEY not configured")

    payload = [
        {
            "i": c.index,
            "sec": round(c.duration, 1),
            "text": c.source_text,
        }
        for c in cues_batch
    ]

    target_desc = _spoken_target_instruction(target_lang)
    out_key = "si" if target_lang == "si" else "en"
    prompt = (
        f"Translate these {source_language} video subtitle lines into {target_desc} "
        "for voiceover dubbing. Keep each translated line short enough to be spoken comfortably within "
        "its 'sec' duration. Preserve names and context across lines.\n"
        f"Return ONLY a JSON array of objects with keys 'i' (integer) and '{out_key}' (string).\n\n"
        f"Lines:\n{json.dumps(payload, ensure_ascii=False)}"
    )

    def _call(client, model_name):
        return client.models.generate_content(
            model=model_name,
            contents=prompt,
            config=types.GenerateContentConfig(
                response_mime_type="application/json",
                temperature=0.15,
            ),
        )

    try:
        response = await _call_gemini_with_retry(_call)
        parsed = _parse_gemini_json_list(response.text or "[]")
        mapping = {}
        for item in parsed:
            if isinstance(item, dict) and "i" in item:
                val = str(item.get(out_key) or item.get("en") or item.get("text") or "").strip()
                if val:
                    mapping[int(item["i"])] = val
        if len(mapping) < len(cues_batch):
            logger.warning(
                "Gemini translate returned %d/%d items (sample=%r)",
                len(mapping),
                len(cues_batch),
                (response.text or "")[:160],
            )
        out = [mapping.get(c.index, "") for c in cues_batch]
        if target_lang == "si":
            # Fix any missed or untranslated Latin-only lines via gtx Sinhala fallback
            for idx, c in enumerate(cues_batch):
                if not out[idx] or (not _has_sinhala(out[idx]) and any(ch.isalpha() for ch in out[idx])):
                    try:
                        out[idx] = await asyncio.to_thread(_gtx_translate, c.source_text, "si")
                    except Exception:
                        out[idx] = out[idx] or c.source_text
        elif target_lang == "en":
            # Fix any missed or still-non-Latin lines (Chinese, Hindi, Arabic, etc.)
            for idx, c in enumerate(cues_batch):
                if not out[idx] or (_has_non_latin(c.source_text) and _has_non_latin(out[idx])):
                    try:
                        fixed = await asyncio.to_thread(_gtx_translate, c.source_text, "en")
                        out[idx] = fixed.strip() or out[idx] or c.source_text
                    except Exception as gtx_exc:
                        logger.warning("gtx en fallback failed for cue %d: %s", c.index, gtx_exc)
                        out[idx] = out[idx] or c.source_text
        else:
            out = [out[idx] or c.source_text for idx, c in enumerate(cues_batch)]
        return out
    except Exception as exc:
        logger.warning("Gemini unavailable (%s), using free GoogleTranslator fallback", exc)
        return await asyncio.to_thread(
            _fallback_translate_sync, [c.source_text for c in cues_batch], target_lang
        )


async def render_tts_mp3(text: str, voice: str, out_path: Path, emotion: str = "neutral"):
    text = _clean_censored_text(text)
    if not text:
        return
    if out_path.exists() and out_path.stat().st_size > 0:
        return
    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = out_path.with_suffix(".tmp")
    rate, pitch, volume = EMOTION_PROSODY.get(emotion.lower(), ("+0%", "+0Hz", "+0%"))
    async with TTS_SEMAPHORE:
        for attempt in range(2):
            try:
                communicate = edge_tts.Communicate(
                    text=text, voice=voice, rate=rate, pitch=pitch, volume=volume
                )
                await communicate.save(str(tmp_path))
                tmp_path.replace(out_path)
                return
            except Exception as exc:
                if "NoAudioReceived" in type(exc).__name__ or "NoAudioReceived" in str(exc):
                    raise
                if attempt == 0:
                    await asyncio.sleep(0.5)
                    continue
                raise


def _decode_mp3_to_pcm16(audio_bytes: bytes, sample_rate: int = 16000):
    import array
    proc = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", "pipe:0", "-f", "s16le", "-ac", "1", "-ar", str(sample_rate), "pipe:1"],
        input=audio_bytes,
        capture_output=True,
        timeout=20,
    )
    if proc.returncode != 0 or not proc.stdout:
        return None
    samples = array.array("h")
    usable = len(proc.stdout) - (len(proc.stdout) % 2)
    samples.frombytes(proc.stdout[:usable])
    return samples


def _estimate_pitch_and_rms(samples, sr: int, start_sec: float, end_sec: float) -> tuple:
    import math
    import statistics

    s0 = max(0, int(start_sec * sr))
    s1 = min(len(samples), int(end_sec * sr))
    frame_len = int(0.030 * sr)  # 30ms
    hop = int(0.015 * sr)        # 15ms
    min_lag = sr // 280          # 280 Hz max F0
    max_lag = sr // 80           # 80 Hz min F0
    if s1 - s0 < frame_len + max_lag:
        return (None, 0.0)

    f0_vals = []
    rms_vals = []
    # Cap frames per cue so very long cues stay fast (<5ms)
    step = max(hop, (s1 - s0) // 45)
    pos = s0
    while pos + frame_len + max_lag <= s1:
        energy = 0.0
        for i in range(pos, pos + frame_len, 2):
            v = samples[i] / 32768.0
            energy += v * v
        n = frame_len // 2
        rms = math.sqrt(energy / n)
        if rms >= 0.015:
            rms_vals.append(rms)
            # Autocorrelation on downsampled step=2 for speed
            best_lag = 0
            best_corr = 0.0
            for lag in range(min_lag, max_lag + 1, 2):
                num = 0.0
                den_a = 0.0
                den_b = 0.0
                for i in range(pos, pos + frame_len, 4):
                    a = samples[i]
                    b = samples[i + lag]
                    num += a * b
                    den_a += a * a
                    den_b += b * b
                if den_a > 0.0 and den_b > 0.0:
                    corr = num / math.sqrt(den_a * den_b)
                    if corr > best_corr:
                        best_corr = corr
                        best_lag = lag
            if best_lag > 0 and best_corr >= 0.45:
                f0_vals.append(sr / float(best_lag))
        pos += step

    med_f0 = statistics.median(f0_vals) if len(f0_vals) >= 3 else None
    med_rms = statistics.median(rms_vals) if rms_vals else 0.0
    return (med_f0, med_rms)


_GENDER_ONNX_MODEL_URL = os.getenv(
    "GENDER_ONNX_URL",
    "https://huggingface.co/prithivMLmods/Common-Voice-Gender-Detection-ONNX/resolve/main/onnx/model_quantized.onnx",
)
_GENDER_ONNX_PATH = CACHE_DIR / "_models" / "gender_model_q8.onnx"
_GENDER_ONNX_SESSION = None
_GENDER_ONNX_INPUT_NAME = "input_values"
_GENDER_ONNX_FAILED = False


def _get_gender_onnx_session():
    global _GENDER_ONNX_SESSION, _GENDER_ONNX_INPUT_NAME, _GENDER_ONNX_FAILED
    if _GENDER_ONNX_SESSION is not None:
        return _GENDER_ONNX_SESSION
    if _GENDER_ONNX_FAILED:
        return None
    try:
        import onnxruntime as ort
        if not _GENDER_ONNX_PATH.exists() or _GENDER_ONNX_PATH.stat().st_size < 1_000_000:
            _GENDER_ONNX_PATH.parent.mkdir(parents=True, exist_ok=True)
            tmp_path = _GENDER_ONNX_PATH.with_suffix(".tmp")
            logger.info("Downloading quantized ONNX voice-gender model (~95 MB)...")
            req = urllib.request.Request(
                _GENDER_ONNX_MODEL_URL, headers={"User-Agent": "Mozilla/5.0"}
            )
            with urllib.request.urlopen(req, timeout=180) as resp, open(tmp_path, "wb") as fh:
                while True:
                    chunk = resp.read(1024 * 1024)
                    if not chunk:
                        break
                    fh.write(chunk)
            tmp_path.replace(_GENDER_ONNX_PATH)
            logger.info("Voice-gender ONNX model cached at %s", _GENDER_ONNX_PATH)
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 4
        opts.inter_op_num_threads = 1
        sess = ort.InferenceSession(
            str(_GENDER_ONNX_PATH), sess_options=opts, providers=["CPUExecutionProvider"]
        )
        _GENDER_ONNX_INPUT_NAME = sess.get_inputs()[0].name
        _GENDER_ONNX_SESSION = sess
        return sess
    except Exception as exc:
        logger.warning("ONNX gender classifier unavailable (%s); using F0 pitch fallback", exc)
        _GENDER_ONNX_FAILED = True
        return None


GENDER_FEMALE_MARGIN = float(os.getenv("GENDER_FEMALE_MARGIN", "0.0"))


def _predict_gender_onnx(samples, sr: int, start_sec: float, end_sec: float) -> tuple:
    sess = _get_gender_onnx_session()
    if sess is None:
        return (None, None)
    try:
        import numpy as np
        s0 = max(0, int(start_sec * sr))
        s1 = min(len(samples), int(end_sec * sr))
        # Need at least 0.35s of audio; cap at 2s for fast CPU inference
        if s1 - s0 < int(0.35 * sr):
            return (None, None)
        max_len = 2 * sr
        if s1 - s0 > max_len:
            mid = (s0 + s1) // 2
            s0 = mid - max_len // 2
            s1 = mid + max_len // 2
        wav = np.asarray(samples[s0:s1], dtype=np.float32) / 32768.0
        std = float(np.std(wav))
        if std < 0.01:
            return (None, None)
        # Wav2Vec2 zero-mean, unit-variance input normalization
        wav = (wav - float(np.mean(wav))) / (std + 1e-7)
        inp = wav[None, :]
        outputs = sess.run(None, {_GENDER_ONNX_INPUT_NAME: inp})
        logits = outputs[0][0]
        # prithivMLmods/Common-Voice-Gender-Detection-ONNX id2label: 0=female, 1=male
        # Require a clear margin before switching to female (Chinese AI male voices run bright)
        diff = float(logits[0]) - float(logits[1])
        gender = "female" if diff >= GENDER_FEMALE_MARGIN else "male"
        return (gender, round(diff, 2))
    except Exception as exc:
        logger.debug("ONNX gender prediction failed: %s", exc)
        return (None, None)


def _refine_gender_and_emotion_from_audio(
    audio_bytes: bytes, chunk_start: float, cues_batch: List[CueItem]
):
    import statistics

    samples = _decode_mp3_to_pcm16(audio_bytes, 16000)
    if not samples:
        return
    measurements = []
    all_rms = []
    for c in cues_batch:
        rs = max(0.0, c.start - chunk_start)
        re_s = max(rs + 0.1, (c.start + c.duration) - chunk_start)
        onnx_gender, onnx_diff = _predict_gender_onnx(samples, 16000, rs, re_s)
        f0, rms = _estimate_pitch_and_rms(samples, 16000, rs, re_s)
        measurements.append((c, onnx_gender, onnx_diff, f0, rms))
        if rms > 0.0:
            all_rms.append(rms)

    base_rms = statistics.median(all_rms) if all_rms else 0.0
    speaker_f0s: Dict[str, List[float]] = {}
    for c, og, _, f0, _ in measurements:
        if f0 is not None and c.speaker_id:
            speaker_f0s.setdefault(c.speaker_id, []).append(f0)

    for c, og, odiff, f0, rms in measurements:
        if og is not None:
            # Trust the neural ONNX model directly on each cue's own audio window
            # (Gemini speaker_id grouping can merge male+female lines under one ID)
            c.gender = og
        else:
            eff_f0 = f0
            spk_list = speaker_f0s.get(c.speaker_id) if c.speaker_id else None
            if spk_list and len(spk_list) >= 2:
                eff_f0 = statistics.median(spk_list)
            if eff_f0 is not None:
                c.gender = "female" if eff_f0 >= 180.0 else "male"
        if base_rms > 0.0 and rms > 0.0 and c.emotion == "neutral":
            if rms >= base_rms * 1.45:
                c.emotion = "angry"
            elif rms <= base_rms * 0.55:
                c.emotion = "whisper"


def _assign_voice_for_speaker(
    session: VideoSession, speaker_id: str, gender: str, multi_same_gender: bool
) -> str:
    is_female = gender.lower().startswith("f")
    if session.target_lang == "si":
        return "si-LK-ThiliniNeural" if is_female else "si-LK-SameeraNeural"
    pool = FEMALE_POOL if is_female else MALE_POOL
    if not multi_same_gender:
        # Keep 1 consistent male voice (Andrew) and 1 consistent female voice (Ava) across batches
        return pool[0]
    key = f"{speaker_id}:{gender.lower()}"
    if key in session.speaker_voice_map:
        return session.speaker_voice_map[key]
    used_in_pool = [v for v in session.speaker_voice_map.values() if v in pool]
    chosen = pool[len(used_in_pool) % len(pool)]
    session.speaker_voice_map[key] = chosen
    return chosen


AUDIO_WINDOW_SECONDS = float(os.getenv("AUDIO_WINDOW_SECONDS", "60.0"))


def _slice_local_mp3(src_path: Path, offset_sec: float, duration_sec: float, out_path: Path):
    cmd = [
        "ffmpeg", "-y", "-v", "error",
        "-ss", f"{max(0.0, offset_sec):.2f}",
        "-t", f"{duration_sec:.2f}",
        "-i", str(src_path),
        "-c", "copy",
        str(out_path),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=30)
    if proc.returncode != 0 or not out_path.exists() or out_path.stat().st_size == 0:
        raise RuntimeError("local audio window slice failed")


def _extract_audio_bytes_cached(
    session: VideoSession, chunk_start: float, chunk_dur: float
) -> bytes:
    chunk_end = chunk_start + chunk_dur
    video_dir = CACHE_DIR / session.video_id
    video_dir.mkdir(parents=True, exist_ok=True)
    slice_path = video_dir / f"_mv_{int(chunk_start)}.mp3"

    # Reuse a cached 3-minute local audio window if it covers this chunk
    win_info = getattr(session, "_audio_win", None)
    if win_info is not None:
        win_start, win_end, win_path = win_info
        if win_path.exists() and chunk_start >= win_start and chunk_end <= win_end:
            try:
                t0 = time.monotonic()
                _slice_local_mp3(win_path, chunk_start - win_start, chunk_dur, slice_path)
                data = slice_path.read_bytes()
                slice_path.unlink(missing_ok=True)
                logger.info("Audio slice %.1f+%.1fs from local window cache (%.2fs)", chunk_start, chunk_dur, time.monotonic() - t0)
                return data
            except Exception:
                slice_path.unlink(missing_ok=True)

    # Fetch a new 3-minute window from the remote stream in one seek
    win_dur = max(chunk_dur, AUDIO_WINDOW_SECONDS)
    win_path = video_dir / f"_win_{int(chunk_start)}.mp3"
    t0 = time.monotonic()
    if not session.audio_stream_url:
        session.audio_stream_url = _get_ytdlp_audio_url(session.video_id, session.source_url)
    try:
        _extract_audio_slice_mp3(
            session.audio_stream_url, chunk_start, win_dur, win_path, session.source_url
        )
    except subprocess.TimeoutExpired:
        win_path.unlink(missing_ok=True)
        raise
    except Exception:
        session.audio_stream_url = _get_ytdlp_audio_url(session.video_id, session.source_url)
        _extract_audio_slice_mp3(
            session.audio_stream_url, chunk_start, win_dur, win_path, session.source_url
        )
    elapsed = time.monotonic() - t0
    logger.info("Fetched %.0fs audio window at %.1fs in %.1fs", win_dur, chunk_start, elapsed)

    # Validate the window by slicing the first chunk BEFORE caching it
    try:
        _slice_local_mp3(win_path, 0.0, chunk_dur, slice_path)
    except Exception:
        win_path.unlink(missing_ok=True)
        slice_path.unlink(missing_ok=True)
        raise

    # Keep only the latest valid window file on disk per video
    old = getattr(session, "_audio_win", None)
    if old is not None and old[2] != win_path:
        old[2].unlink(missing_ok=True)
    session._audio_win = (chunk_start, chunk_start + win_dur, win_path)

    data = slice_path.read_bytes()
    slice_path.unlink(missing_ok=True)
    return data


async def analyze_and_translate_with_audio(
    session: VideoSession, cues_batch: List[CueItem]
):
    if not GEMINI_API_KEYS:
        raise HTTPException(status_code=500, detail="GEMINI_API_KEY not configured")

    chunk_start = max(0.0, cues_batch[0].start - 0.5)
    chunk_end = cues_batch[-1].start + cues_batch[-1].duration + 0.5
    chunk_dur = max(8.0, min(120.0, chunk_end - chunk_start))

    audio_bytes = await asyncio.to_thread(
        _extract_audio_bytes_cached, session, chunk_start, chunk_dur
    )

    payload = [
        {
            "i": c.index,
            "s": round(c.start - chunk_start, 2),
            "e": round((c.start + c.duration) - chunk_start, 2),
            "sec": round(c.duration, 1),
            "text": c.source_text,
        }
        for c in cues_batch
    ]

    target_desc = _spoken_target_instruction(session.target_lang)
    out_key = "si" if session.target_lang == "si" else "en"
    prompt = (
        f"Listen carefully to this audio clip. Each {session.language_name} subtitle line is spoken between "
        "'s' and 'e' seconds.\n"
        "For each item, identify the ACTUAL voice speaking during [s, e] and return:\n"
        "- 'i': integer cue index\n"
        "- 'speaker': consistent speaker ID within this clip ('S1', 'S2', ...)\n"
        "- 'gender': strictly 'male' (masculine/lower voice) or 'female' (feminine/higher voice) based on the voice you hear\n"
        "- 'emotion': one of 'neutral', 'angry', 'happy', 'sad', 'whisper'\n"
        f"- '{out_key}': {target_desc} translation fitting within 'sec' seconds\n"
        "Return ONLY a JSON array.\n\n"
        f"Lines:\n{json.dumps(payload, ensure_ascii=False)}"
    )

    def _call(client, model_name):
        return client.models.generate_content(
            model=model_name,
            contents=[
                types.Part.from_bytes(data=audio_bytes, mime_type="audio/mp3"),
                prompt,
            ],
            config=types.GenerateContentConfig(
                response_mime_type="application/json",
                temperature=0.2,
            ),
        )

    response = await _call_gemini_with_retry(_call)
    parsed = _parse_gemini_json_list(response.text or "[]")
    by_idx = {
        int(item["i"]): item
        for item in parsed
        if isinstance(item, dict) and "i" in item
    }
    for c in cues_batch:
        info = by_idx.get(c.index)
        if info:
            val = str(info.get(out_key) or info.get("en") or "").strip()
            if session.target_lang == "si" and (not val or (not _has_sinhala(val) and any(ch.isalpha() for ch in val))):
                try:
                    val = await asyncio.to_thread(_gtx_translate, c.source_text, "si")
                except Exception:
                    pass
            elif session.target_lang == "en" and (not val or (_has_non_latin(c.source_text) and _has_non_latin(val))):
                try:
                    fixed = await asyncio.to_thread(_gtx_translate, c.source_text, "en")
                    val = fixed.strip() or val
                except Exception:
                    pass
            c.english_text = val or c.source_text
            c.speaker_id = str(info.get("speaker", "S1")).strip() or "S1"
            c.gender = str(info.get("gender", "male")).strip().lower()
            emo = str(info.get("emotion", "neutral")).strip().lower()
            c.emotion = emo if emo in EMOTION_PROSODY else "neutral"

    try:
        await asyncio.to_thread(
            _refine_gender_and_emotion_from_audio, audio_bytes, chunk_start, cues_batch
        )
    except Exception as exc:
        logger.debug("Acoustic gender/emotion refinement skipped: %s", exc)


def _needs_translation(cue: CueItem, target_lang: str) -> bool:
    txt = cue.english_text
    if txt is None or not txt.strip():
        return True
    if target_lang == "en" and _has_non_latin(cue.source_text) and _has_non_latin(txt):
        return True
    return False


async def process_cue_range(
    session: VideoSession,
    start_idx: int,
    count: int,
    voice: str,
    fast_only: bool = False,
):
    end_idx = min(start_idx + count, len(session.cues))
    slice_cues = session.cues[start_idx:end_idx]
    if not slice_cues:
        return

    rerender_indices: set = set()
    if voice in ("auto", "auto_pair") and not fast_only:
        needs_analysis = [
            c for c in slice_cues
            if _needs_translation(c, session.target_lang)
            or (not c.audio_analyzed and voice not in c.rendered_voices)
        ]
        if needs_analysis:
            prev_meta = {
                c.index: (c.gender, c.emotion, c.speaker_id)
                for c in needs_analysis
            }
            try:
                await analyze_and_translate_with_audio(session, needs_analysis)
                rerender_indices = {
                    c.index
                    for c in needs_analysis
                    if (c.gender, c.emotion, c.speaker_id) != prev_meta.get(c.index)
                }
            except Exception as exc:
                logger.warning("Auto multi-voice audio analysis failed, falling back to text: %s", exc)
                to_translate = [c for c in slice_cues if _needs_translation(c, session.target_lang)]
                if to_translate:
                    translations = await translate_batch_with_gemini(
                        to_translate, session.language_name, session.target_lang
                    )
                    for cue, en_text in zip(to_translate, translations):
                        cue.english_text = en_text
    else:
        to_translate = [c for c in slice_cues if _needs_translation(c, session.target_lang)]
        if to_translate:
            try:
                translations = await translate_batch_with_gemini(
                    to_translate, session.language_name, session.target_lang
                )
                for cue, en_text in zip(to_translate, translations):
                    cue.english_text = en_text
            except HTTPException:
                raise
            except Exception as exc:
                logger.error("Gemini translation failed: %s", exc)
                raise HTTPException(
                    status_code=502,
                    detail=f"Gemini translate error ({type(exc).__name__}): {exc}",
                )

    if fast_only and voice in ("auto", "auto_pair"):
        # Don't pre-render default-male MP3s before ONNX gender analysis completes
        # (otherwise the phone caches the wrong voice and rolling_worker skips it)
        return

    male_speakers = {c.speaker_id for c in slice_cues if not c.gender.startswith("f")}
    female_speakers = {c.speaker_id for c in slice_cues if c.gender.startswith("f")}
    multi_male = len(male_speakers) > 1
    multi_female = len(female_speakers) > 1

    voice_key = _voice_cache_key(voice, session.target_lang)

    async def _render_one(cue: CueItem):
        if voice_key in cue.rendered_voices and cue.index not in rerender_indices:
            return
        text_en = (cue.english_text or "").strip()
        if not text_en or not any(ch.isalnum() for ch in text_en):
            cue.rendered_voices.add(voice_key)
            return
        # Never send untranslated non-Latin text (Chinese, Hindi, etc.) to an English TTS voice
        if session.target_lang == "en" and _has_non_latin(cue.source_text) and _has_non_latin(text_en):
            return
        is_f = cue.gender.startswith("f")
        if voice == "auto_pair":
            actual_voice = (
                ("si-LK-ThiliniNeural" if is_f else "si-LK-SameeraNeural")
                if session.target_lang == "si"
                else ("en-US-AvaNeural" if is_f else "en-US-AndrewNeural")
            )
            emotion = cue.emotion
        elif voice == "auto":
            actual_voice = _assign_voice_for_speaker(
                session, cue.speaker_id, cue.gender, multi_female if is_f else multi_male
            )
            emotion = cue.emotion
        else:
            actual_voice = _resolve_tts_voice(voice, session.target_lang)
            emotion = "neutral"
        mp3_path = CACHE_DIR / session.video_id / voice_key / f"{cue.index}.mp3"
        try:
            await render_tts_mp3(text_en, actual_voice, mp3_path, emotion=emotion)
            cue.rendered_voices.add(voice_key)
        except Exception as exc:
            if "NoAudioReceived" in type(exc).__name__ or "NoAudioReceived" in str(exc):
                logger.warning("Skipping TTS for cue %s (%r), keeping subtitle", cue.index, text_en)
                cue.rendered_voices.add(voice_key)
            else:
                raise

    try:
        await asyncio.gather(*[_render_one(c) for c in slice_cues])
        now = time.time()
        if rerender_indices or (now - session.last_saved_at) >= 45.0:
            session.last_saved_at = now
            await asyncio.to_thread(save_session_to_disk, session)
    except Exception as exc:
        logger.error("TTS render failed: %s", exc)
        raise HTTPException(
            status_code=502,
            detail=f"TTS error ({type(exc).__name__}): {exc}",
        )


GAP_FILL_ENABLED = os.getenv("GAP_FILL_ENABLED", "true").lower() in ("1", "true", "yes")
GAP_FILL_MIN_SECONDS = float(os.getenv("GAP_FILL_MIN_SECONDS", "5.0"))
GAP_FILL_MAX_SECONDS = float(os.getenv("GAP_FILL_MAX_SECONDS", "30.0"))


def _find_next_subtitle_gap(session: VideoSession, focus: int, limit: int) -> Optional[tuple]:
    filled = getattr(session, "_filled_gaps", None)
    if filled is None:
        filled = set()
        session._filled_gaps = filled
    cues = session.cues
    for i in range(focus, max(focus, limit - 1)):
        gap_start = cues[i].start + cues[i].duration
        gap_end = cues[i + 1].start
        if (gap_end - gap_start) < GAP_FILL_MIN_SECONDS:
            continue
        key = (int(round(gap_start)), int(round(gap_end)))
        if key in filled:
            continue
        return (gap_start, gap_end, key)
    return None


async def rolling_worker(session: VideoSession):
    try:
        while True:
            voice = session.target_voice
            focus = session.focus_index

            voice_key = _voice_cache_key(voice, session.target_lang)

            limit = compute_window_end_index(session.cues, focus)
            near_limit = limit
            if session.cues and focus < len(session.cues):
                near_t = session.cues[focus].start + 120.0
                for idx in range(focus, limit):
                    if session.cues[idx].start > near_t:
                        near_limit = idx
                        break

            next_start = None
            for idx in range(focus, limit):
                if voice_key not in session.cues[idx].rendered_voices:
                    next_start = idx
                    break

            near_gap = None
            gap_fill_allowed = (
                GAP_FILL_ENABLED
                and not session.is_audio_fallback
                and not session.language_code.lower().startswith("en")
            )
            if gap_fill_allowed:
                # Only prioritize near-term gaps once the immediate next cues are already rendered
                immediate_ready = all(
                    voice_key in session.cues[i].rendered_voices
                    for i in range(focus, min(focus + 3, len(session.cues)))
                )
                if immediate_ready:
                    near_gap = _find_next_subtitle_gap(session, focus, near_limit)

            if near_gap is not None:
                gap_start, gap_end, gap_key = near_gap
                session._filled_gaps.add(gap_key)
                slice_start = max(0.0, gap_start - 0.3)
                slice_dur = min(GAP_FILL_MAX_SECONDS, (gap_end - gap_start) + 0.6)
                try:
                    added = await transcribe_audio_chunk_with_gemini(
                        session, slice_start, slice_dur, is_gap_fill=True
                    )
                    logger.info(
                        "Gap-fill %.1f-%.1fs (%.1fs): added %d cue(s)",
                        gap_start,
                        gap_end,
                        gap_end - gap_start,
                        added,
                    )
                except Exception as exc:
                    logger.warning("Gap-fill %.1f-%.1fs failed: %s", gap_start, gap_end, exc)
                    await asyncio.sleep(2.0)
            elif next_start is not None:
                try:
                    batch_n = 10 if voice in ("auto", "auto_pair") else TTS_WAVE_SIZE
                    if voice not in ("auto", "auto_pair"):
                        translate_span = TTS_WAVE_SIZE if _gemini_in_cooldown() else BATCH_SIZE
                        untranslated = [
                            c for c in session.cues[next_start:min(next_start + translate_span, len(session.cues))]
                            if _needs_translation(c, session.target_lang)
                        ]
                        if untranslated:
                            translations = await translate_batch_with_gemini(
                                untranslated, session.language_name, session.target_lang
                            )
                            for cue, en_text in zip(untranslated, translations):
                                cue.english_text = en_text
                    await process_cue_range(session, next_start, batch_n, voice)
                except Exception as exc:
                    logger.warning("Rolling worker batch error: %s", exc)
                    await asyncio.sleep(2.0)
            elif session.is_audio_fallback:
                # Only transcribe the next audio chunk once existing cues already have TTS rendered
                current_t = (
                    session.cues[min(focus, len(session.cues) - 1)].start
                    if session.cues
                    else 0.0
                )
                gap_t = _next_untranscribed_time(
                    session, current_t, current_t + LOOKAHEAD_SECONDS
                )
                if gap_t is not None:
                    if _gemini_in_cooldown():
                        await asyncio.sleep(10.0)
                        continue
                    try:
                        await transcribe_audio_chunk_with_gemini(
                            session, gap_t, AUDIO_CHUNK_SECONDS
                        )
                    except Exception as exc:
                        logger.warning("Audio fallback chunk error: %s", exc)
                        await asyncio.sleep(10.0 if _gemini_in_cooldown() else 3.0)
                else:
                    await asyncio.sleep(1.0)
            elif gap_fill_allowed:
                gap = _find_next_subtitle_gap(session, focus, limit)
                if gap is not None:
                    gap_start, gap_end, gap_key = gap
                    session._filled_gaps.add(gap_key)
                    slice_start = max(0.0, gap_start - 0.3)
                    slice_dur = min(GAP_FILL_MAX_SECONDS, (gap_end - gap_start) + 0.6)
                    try:
                        added = await transcribe_audio_chunk_with_gemini(
                            session, slice_start, slice_dur, is_gap_fill=True
                        )
                        logger.info(
                            "Gap-fill %.1f-%.1fs (%.1fs): added %d cue(s)",
                            gap_start,
                            gap_end,
                            gap_end - gap_start,
                            added,
                        )
                    except Exception as exc:
                        logger.warning("Gap-fill %.1f-%.1fs failed: %s", gap_start, gap_end, exc)
                        await asyncio.sleep(2.0)
                else:
                    await asyncio.sleep(1.0)
            else:
                await asyncio.sleep(1.0)
    except asyncio.CancelledError:
        pass


def find_index_for_time(cues: List[CueItem], seconds: float) -> int:
    for i, c in enumerate(cues):
        if c.start + c.duration >= seconds:
            return max(0, i - 1)
    return max(0, len(cues) - 1)


@asynccontextmanager
async def lifespan(app: FastAPI):
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    if not GEMINI_API_KEY:
        logger.warning("GEMINI_API_KEY is not set!")
    cleanup_task = asyncio.create_task(periodic_cache_cleanup())
    yield
    cleanup_task.cancel()
    for sess in SESSIONS.values():
        if sess.worker_task:
            sess.worker_task.cancel()


app = FastAPI(title="LiveDub Caption Sync", lifespan=lifespan)


class PrepareRequest(BaseModel):
    video_id: str
    start_seconds: float = 0.0
    voice: str = "en-US-AndrewNeural"
    lang: Optional[str] = None
    target_lang: str = "en"
    source_url: Optional[str] = None


class PrepareCuesRequest(BaseModel):
    video_id: str
    vtt_text: str
    lang: str = "auto"
    start_seconds: float = 0.0
    voice: str = "en-US-AndrewNeural"
    target_lang: str = "en"
    source_url: Optional[str] = None


@app.get("/health")
async def health():
    return {
        "status": "ok",
        "mode": "caption-sync-v3",
        "translate_model": GEMINI_TRANSLATE_MODEL,
        "api_key_configured": bool(GEMINI_API_KEY),
    }


@app.get("/api/status")
async def api_status(
    token: Optional[str] = Query(default=None),
    x_dub_token: Optional[str] = Header(default=None),
):
    check_auth(token, x_dub_token)
    in_cd = _gemini_in_cooldown()
    whisper_ready = WHISPER_ENABLED and not _WHISPER_FAILED
    if GEMINI_API_KEYS and not in_cd:
        active_engine = "Gemini AI"
    elif whisper_ready:
        active_engine = f"Whisper ({WHISPER_MODEL}) + Ollama/Google"
    else:
        active_engine = "Ollama / Google Translate"
    return {
        "active_engine": active_engine,
        "gemini_keys": len(GEMINI_API_KEYS),
        "gemini_in_cooldown": in_cd,
        "whisper_enabled": WHISPER_ENABLED,
        "whisper_model": WHISPER_MODEL,
        "whisper_loaded": _WHISPER_INSTANCE is not None,
        "whisper_failed": _WHISPER_FAILED,
        "onnx_loaded": _GENDER_ONNX_SESSION is not None,
        "onnx_cached": _GENDER_ONNX_PATH.is_file(),
        "ollama_model": OLLAMA_MODEL,
        "cookies_present": bool(YTDLP_COOKIES_FILE and Path(YTDLP_COOKIES_FILE).is_file()),
    }


@app.get("/voices")
async def get_voices(
    token: Optional[str] = Query(default=None),
    x_dub_token: Optional[str] = Header(default=None),
):
    check_auth(token, x_dub_token)
    return {"voices": VOICES}


_RESOLVE_CACHE: Dict[str, dict] = {}


def _parse_duration_text(text: str) -> float:
    parts = [p for p in text.strip().split(":") if p.isdigit()]
    if not parts:
        return 0.0
    total = 0.0
    for p in parts:
        total = total * 60.0 + float(int(p))
    return total


def _walk_video_renderers(node, out: list):
    if isinstance(node, dict):
        vr = node.get("videoRenderer")
        if isinstance(vr, dict) and vr.get("videoId"):
            out.append(vr)
            return
        for v in node.values():
            _walk_video_renderers(v, out)
    elif isinstance(node, list):
        for item in node:
            _walk_video_renderers(item, out)


def _title_tokens(text: str) -> set:
    cleaned = re.sub(r"[^\w\s\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af]", " ", text.lower())
    tokens = set()
    for part in cleaned.split():
        if _has_cjk(part):
            # Split CJK runs into bigrams (or single char) since CJK has no spaces
            cjk_runs = re.findall(r"[\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af]+", part)
            for run in cjk_runs:
                if len(run) == 1:
                    tokens.add(run)
                else:
                    for i in range(len(run) - 1):
                        tokens.add(run[i : i + 2])
            for non_cjk in re.findall(r"[a-z0-9]+", part):
                if len(non_cjk) > 1:
                    tokens.add(non_cjk)
        elif len(part) > 1:
            tokens.add(part)
    return tokens


def _score_youtube_candidate(
    cand_title: str,
    cand_channel: str,
    cand_dur: float,
    target_title: str,
    target_channel: str,
    target_dur: float,
    idx: int,
) -> float:
    t_tokens = _title_tokens(target_title)
    c_tokens = _title_tokens(cand_title)
    if t_tokens:
        overlap = len(t_tokens & c_tokens) / len(t_tokens)
    else:
        overlap = 1.0

    # Penalize unrelated titles heavily so duration coincidence can't pick a wrong movie
    title_penalty = (1.0 - overlap) * 120.0
    if overlap < 0.3:
        title_penalty += 5000.0

    chan_penalty = 0.0
    tc = re.sub(r"\s+", "", target_channel.lower())
    cc = re.sub(r"\s+", "", cand_channel.lower())
    if tc and cc:
        chan_penalty = -30.0 if (tc in cc or cc in tc) else 40.0

    if target_dur > 0 and cand_dur > 0:
        diff = abs(cand_dur - target_dur)
        if diff <= 3.0:
            dur_penalty = -40.0
        elif diff <= 15.0:
            dur_penalty = diff * 1.5
        elif diff <= 120.0:
            dur_penalty = 200.0 + diff
        else:
            dur_penalty = 800.0 + min(diff, 600.0)
    elif target_dur > 0:
        dur_penalty = 250.0
    else:
        dur_penalty = 0.0

    return title_penalty + chan_penalty + dur_penalty + idx * 0.5


def _search_youtube_html(
    query: str, duration: float, target_title: str = "", target_channel: str = ""
) -> Optional[dict]:
    url = "https://www.youtube.com/results?search_query=" + urllib.parse.quote_plus(query)
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36",
            "Accept-Language": "en-US,en;q=0.9",
        },
    )
    with urllib.request.urlopen(req, timeout=10) as resp:
        html = resp.read().decode("utf-8", errors="ignore")

    m = re.search(r"var\s+ytInitialData\s*=\s*(\{.*?\});</script>", html, flags=re.DOTALL)
    renderers = []
    if m:
        try:
            _walk_video_renderers(json.loads(m.group(1)), renderers)
        except Exception:
            renderers = []

    if renderers:
        best = None
        best_score = float("inf")
        seen = set()
        for idx, vr in enumerate(renderers[:10]):
            vid = str(vr.get("videoId", "")).strip()
            if not vid or vid in seen:
                continue
            seen.add(vid)
            len_txt = ((vr.get("lengthText") or {}).get("simpleText") or "").strip()
            edur = _parse_duration_text(len_txt) if len_txt else 0.0
            runs = ((vr.get("title") or {}).get("runs") or [])
            vtitle = "".join(str(r.get("text", "")) for r in runs).strip() or query
            chan_runs = ((vr.get("ownerText") or {}).get("runs") or [])
            vchan = "".join(str(r.get("text", "")) for r in chan_runs).strip()
            score = _score_youtube_candidate(
                vtitle, vchan, edur, target_title or query, target_channel, duration, idx
            )
            if score < best_score:
                best_score = score
                best = {"video_id": vid, "title": vtitle, "_score": best_score}
        if best:
            return best

    vid_only = re.findall(r'"videoRenderer":\{"videoId":"([A-Za-z0-9_-]{11})"', html)
    if not vid_only:
        return None
    return {"video_id": vid_only[0], "title": query, "_score": 9999.0}


def _search_youtube_ytdlp(
    query: str, duration: float, target_title: str = "", target_channel: str = ""
) -> Optional[dict]:
    cmd = [
        "yt-dlp",
        "--flat-playlist",
        "--dump-single-json",
        "--no-warnings",
        f"ytsearch5:{query}",
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=15)
    if proc.returncode != 0 or not proc.stdout.strip():
        return None
    data = json.loads(proc.stdout)
    entries = data.get("entries") or []
    if not entries:
        return None

    best = None
    best_score = float("inf")
    for idx, entry in enumerate(entries):
        vid = (entry.get("id") or "").strip()
        if not vid:
            continue
        edur = entry.get("duration")
        cand_dur = float(edur) if isinstance(edur, (int, float)) and edur > 0 else 0.0
        vtitle = str(entry.get("title") or query)
        vchan = str(entry.get("channel") or entry.get("uploader") or "")
        score = _score_youtube_candidate(
            vtitle, vchan, cand_dur, target_title or query, target_channel, duration, idx
        )
        if score < best_score:
            best_score = score
            best = {"video_id": vid, "title": vtitle, "_score": best_score}
    return best


def _resolve_youtube_sync(title: str, channel: str, duration: float) -> Optional[dict]:
    clean_title = re.sub(r"[^\w\s\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af-]", " ", title)
    clean_title = re.sub(r"\s+", " ", clean_title).strip() or title.strip()
    clean_chan = re.sub(r"[^\w\s\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af-]", " ", channel)
    clean_chan = re.sub(r"\s+", " ", clean_chan).strip()

    queries = []
    if clean_chan:
        queries.append(f"{clean_title} {clean_chan}".strip())
    queries.append(clean_title)
    if len(clean_title) > 36:
        queries.append(clean_title[:36].strip())

    best = None
    best_score = float("inf")

    for q in queries:
        if not q:
            continue
        try:
            hit = _search_youtube_html(q, duration, title, channel)
            if hit:
                s = float(hit.get("_score", 9999.0))
                if s < best_score:
                    best = hit
                    best_score = s
                if best_score < 20.0:
                    break
        except Exception as exc:
            logger.debug("HTML search failed for %r: %s", q, exc)

    if best_score >= 100.0:
        for q in queries[:2]:
            try:
                hit = _search_youtube_ytdlp(q, duration, title, channel)
                if hit:
                    s = float(hit.get("_score", 9999.0))
                    if s < best_score:
                        best = hit
                        best_score = s
                    if best_score < 100.0:
                        break
            except Exception as exc:
                logger.debug("yt-dlp search failed for %r: %s", q, exc)

    if not best:
        return None
    if best_score >= 200.0:
        logger.warning(
            "No confident match for %r (best was %s %r score=%.1f)",
            title,
            best["video_id"],
            best["title"],
            best_score,
        )
        return None
    logger.info(
        "Resolved %r (dur=%.0fs, chan=%r) -> %s %r (score=%.1f)",
        title,
        duration,
        channel,
        best["video_id"],
        best["title"],
        best_score,
    )
    return {"video_id": best["video_id"], "title": best["title"]}


@app.get("/api/resolve")
async def resolve_video(
    title: str = Query(..., min_length=1),
    channel: str = Query(default=""),
    duration: float = Query(default=0.0),
    token: Optional[str] = Query(default=None),
    x_dub_token: Optional[str] = Header(default=None),
):
    check_auth(token, x_dub_token)
    cache_key = f"{title.strip().lower()}|{channel.strip().lower()}|{int(round(duration))}"
    cached = _RESOLVE_CACHE.get(cache_key)
    if cached:
        return cached
    try:
        result = await asyncio.to_thread(_resolve_youtube_sync, title, channel, duration)
    except Exception as exc:
        logger.warning("Resolve failed for %r: %s", title, exc)
        raise HTTPException(status_code=502, detail="Could not resolve video")
    if not result:
        raise HTTPException(status_code=404, detail="Video not found")
    if len(_RESOLVE_CACHE) > 200:
        _RESOLVE_CACHE.clear()
    _RESOLVE_CACHE[cache_key] = result
    return result


@app.post("/api/prepare")
async def prepare_video(
    req: PrepareRequest,
    token: Optional[str] = Query(default=None),
    x_dub_token: Optional[str] = Header(default=None),
):
    check_auth(token, x_dub_token)
    logger.info(
        "POST /api/prepare video_id=%s start=%.1f target=%s source_url=%s",
        req.video_id,
        req.start_seconds,
        req.target_lang,
        req.source_url,
    )
    voice = req.voice if req.voice in VALID_VOICE_IDS else "en-US-AndrewNeural"
    target_lang = _normalize_target_lang(req.target_lang)
    session_key = req.video_id if target_lang == "en" else f"{req.video_id}:{target_lang}"

    session = SESSIONS.get(session_key)
    if session is None or (req.lang and req.lang.lower() != session.language_code.lower()):
        if session and session.worker_task:
            session.worker_task.cancel()
        if req.source_url and req.source_url.strip():
            clean_url = _normalize_source_url(req.source_url.strip()) or req.source_url.strip()
            session = await asyncio.to_thread(
                load_external_url_cues,
                req.video_id,
                clean_url,
                req.lang,
                target_lang,
            )
        else:
            session = await asyncio.to_thread(load_youtube_cues, req.video_id, req.lang, target_lang)
        SESSIONS[session_key] = session

    session.target_voice = voice

    if session.is_audio_fallback:
        if not _is_time_transcribed(session, req.start_seconds):
            async with session.lock:
                try:
                    await transcribe_audio_chunk_with_gemini(
                        session, req.start_seconds, INITIAL_AUDIO_CHUNK_SECONDS
                    )
                except HTTPException:
                    raise
                except Exception as exc:
                    logger.warning(
                        "Audio transcription failed for %s at %.1fs: %s",
                        session.video_id,
                        from_seconds,
                        exc,
                    )
                    raise HTTPException(
                        status_code=502,
                        detail=f"Audio transcription failed ({type(exc).__name__}): {exc}",
                    )

    start_idx = find_index_for_time(session.cues, req.start_seconds)
    session.focus_index = start_idx

    # Fast initial batch (5 cues) without blocking on yt-dlp audio extraction
    await process_cue_range(session, start_idx, INITIAL_BATCH_SIZE, voice, fast_only=True)

    if session.worker_task is None or session.worker_task.done():
        session.worker_task = asyncio.create_task(rolling_worker(session))

    return {
        "video_id": session.video_id,
        "language_code": session.language_code,
        "language_name": session.language_name,
        "available_languages": session.available_languages,
        "total_cues": len(session.cues),
        "voice": voice,
        "target_lang": target_lang,
    }


@app.post("/api/prepare_cues")
async def prepare_cues(
    req: PrepareCuesRequest,
    token: Optional[str] = Query(default=None),
    x_dub_token: Optional[str] = Header(default=None),
):
    check_auth(token, x_dub_token)
    logger.info(
        "POST /api/prepare video_id=%s start=%.1f target=%s source_url=%s",
        req.video_id,
        req.start_seconds,
        req.target_lang,
        req.source_url,
    )
    voice = req.voice if req.voice in VALID_VOICE_IDS else "en-US-AndrewNeural"
    target_lang = _normalize_target_lang(req.target_lang)
    session_key = req.video_id if target_lang == "en" else f"{req.video_id}:{target_lang}"

    entries = _parse_vtt_cues(req.vtt_text or "")
    if not entries:
        raise HTTPException(status_code=400, detail="No valid subtitle cues found in VTT")

    lang_code = (req.lang or "auto").strip()
    is_en_src = lang_code.lower().startswith("en") and all(not _has_cjk(e["text"]) for e in entries[:5])
    cues = [
        CueItem(
            index=i,
            start=float(e["start"]),
            duration=float(e["duration"]),
            source_text=e["text"],
            english_text=e["text"] if (target_lang == "en" and is_en_src) else None,
        )
        for i, e in enumerate(entries)
    ]

    old = SESSIONS.get(session_key)
    if old and old.worker_task:
        old.worker_task.cancel()

    session = VideoSession(
        video_id=req.video_id,
        language_code=lang_code,
        language_name=f"Web ({lang_code})",
        available_languages=[{"code": lang_code, "name": f"Web ({lang_code})", "generated": False}],
        cues=cues,
        target_lang=target_lang,
        target_voice=voice,
        source_url=req.source_url,
        is_audio_fallback=False,
        next_cue_index=len(cues),
    )
    SESSIONS[session_key] = session

    start_idx = find_index_for_time(session.cues, req.start_seconds)
    session.focus_index = start_idx
    await process_cue_range(session, start_idx, INITIAL_BATCH_SIZE, voice, fast_only=True)

    if session.worker_task is None or session.worker_task.done():
        session.worker_task = asyncio.create_task(rolling_worker(session))

    return {
        "video_id": session.video_id,
        "language_code": session.language_code,
        "language_name": session.language_name,
        "available_languages": session.available_languages,
        "total_cues": len(session.cues),
        "voice": voice,
        "target_lang": target_lang,
    }


@app.get("/api/cues")
async def get_cues(
    video_id: str,
    from_seconds: float = 0.0,
    voice: str = "en-US-AndrewNeural",
    target_lang: str = "en",
    token: Optional[str] = Query(default=None),
    x_dub_token: Optional[str] = Header(default=None),
):
    check_auth(token, x_dub_token)
    norm_target = _normalize_target_lang(target_lang)
    session_key = video_id if norm_target == "en" else f"{video_id}:{norm_target}"
    session = SESSIONS.get(session_key)
    if session is None:
        raise HTTPException(status_code=404, detail="Session not prepared")

    voice = voice if voice in VALID_VOICE_IDS else session.target_voice
    session.target_voice = voice
    voice_key = _voice_cache_key(voice, session.target_lang)

    if session.is_audio_fallback:
        if not _is_time_transcribed(session, from_seconds):
            async with session.lock:
                try:
                    await transcribe_audio_chunk_with_gemini(
                        session, from_seconds, INITIAL_AUDIO_CHUNK_SECONDS
                    )
                except HTTPException:
                    raise
                except Exception as exc:
                    logger.warning(
                        "Audio transcription failed for %s at %.1fs: %s",
                        session.video_id,
                        from_seconds,
                        exc,
                    )
                    raise HTTPException(
                        status_code=502,
                        detail=f"Audio transcription failed ({type(exc).__name__}): {exc}",
                    )

    focus_idx = find_index_for_time(session.cues, from_seconds)
    session.focus_index = focus_idx

    preview_slice = session.cues[focus_idx:min(focus_idx + 5, len(session.cues))]
    if any(voice_key not in c.rendered_voices for c in preview_slice):
        await process_cue_range(session, focus_idx, INITIAL_BATCH_SIZE, voice, fast_only=True)

    end_idx = compute_window_end_index(session.cues, focus_idx)
    ready = []
    for offset, c in enumerate(session.cues[focus_idx:end_idx]):
        if not c.english_text:
            continue
        tts_done = voice_key in c.rendered_voices
        if not tts_done and offset >= 3:
            # Wait for rolling_worker to finish TTS for future cues so we don't return empty audio_url prematurely
            continue
        mp3_path = CACHE_DIR / video_id / voice_key / f"{c.index}.mp3"
        mp3_exists = tts_done and mp3_path.exists()
        audio_url = ""
        if mp3_exists:
            ver = int(mp3_path.stat().st_mtime)
            audio_url = f"/api/audio/{video_id}/{voice_key}/{c.index}.mp3?v={ver}"
        ready.append(
            {
                "index": c.index,
                "start": c.start,
                "duration": c.duration,
                "text_src": c.source_text,
                "text_en": c.english_text,
                "audio_url": audio_url,
            }
        )
    status_hint = "quota_cooldown" if (_gemini_in_cooldown() and session.is_audio_fallback and not (WHISPER_ENABLED and not _WHISPER_FAILED)) else ""
    return {"cues": ready, "total_cues": len(session.cues), "status_hint": status_hint}


@app.get("/api/audio/{video_id}/{voice}/{index}.mp3")
async def get_audio(
    video_id: str,
    voice: str,
    index: int,
    token: Optional[str] = Query(default=None),
    x_dub_token: Optional[str] = Header(default=None),
):
    check_auth(token, x_dub_token)
    mp3_path = CACHE_DIR / video_id / voice / f"{index}.mp3"
    if not mp3_path.exists():
        raise HTTPException(status_code=404, detail="Audio not ready")
    return FileResponse(mp3_path, media_type="audio/mpeg")


if __name__ == "__main__":
    import uvicorn

    host = os.getenv("HOST", "0.0.0.0")
    port = int(os.getenv("PORT", "7878"))
    uvicorn.run("server:app", host=host, port=port, reload=False)
