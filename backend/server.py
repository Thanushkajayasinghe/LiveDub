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

BATCH_SIZE = 40
TTS_WAVE_SIZE = 10
INITIAL_BATCH_SIZE = 8
LOOKAHEAD_SECONDS = 180.0
MIN_LOOKAHEAD_CUES = 15
MAX_LOOKAHEAD_CUES = 100
AUDIO_CHUNK_SECONDS = 30.0
INITIAL_AUDIO_CHUNK_SECONDS = 30.0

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
    "en-US-EmmaNeural",
    "en-US-JennyNeural",
    "en-GB-SoniaNeural",
]

VOICES = [
    {"id": "auto", "name": "Auto Multi-Voice (Male/Female + Emotion)", "gender": "Auto"},
    {"id": "en-US-AndrewNeural", "name": "Andrew (US Male)", "gender": "Male"},
    {"id": "en-US-BrianNeural", "name": "Brian (US Male)", "gender": "Male"},
    {"id": "en-US-GuyNeural", "name": "Guy (US Male)", "gender": "Male"},
    {"id": "en-GB-RyanNeural", "name": "Ryan (UK Male)", "gender": "Male"},
    {"id": "en-US-AvaNeural", "name": "Ava (US Female)", "gender": "Female"},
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
    if target_lang == "si" and voice != "auto" and not voice.startswith("si-"):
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

EMOTION_PROSODY = {
    "angry": ("+10%", "+5Hz", "+15%"),
    "happy": ("+6%", "+8Hz", "+0%"),
    "sad": ("-10%", "-8Hz", "-15%"),
    "whisper": ("-8%", "+0Hz", "-40%"),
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
        if not child.is_dir():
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


def _get_ytdlp_audio_url(video_id: str) -> str:
    url = f"https://www.youtube.com/watch?v={video_id}"
    cmd = ["yt-dlp", "-g", "-f", "bestaudio/best", "--no-playlist", url]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=30)
    if proc.returncode != 0 or not proc.stdout.strip():
        err = (proc.stderr or "yt-dlp failed").strip().splitlines()[-1]
        raise RuntimeError(err)
    return proc.stdout.strip().splitlines()[0]


def _extract_audio_slice_mp3(stream_url: str, start_sec: float, duration_sec: float, out_path: Path):
    out_path.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        "ffmpeg", "-y",
        "-reconnect", "1",
        "-reconnect_streamed", "1",
        "-reconnect_delay_max", "2",
        "-ss", f"{max(0.0, start_sec):.2f}",
        "-t", f"{duration_sec:.2f}",
        "-i", stream_url,
        "-vn", "-ar", "16000", "-ac", "1", "-b:a", "24k",
        str(out_path),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=90)
    if proc.returncode != 0 or not out_path.exists() or out_path.stat().st_size == 0:
        raise RuntimeError("ffmpeg audio extraction failed")


async def transcribe_audio_chunk_with_gemini(
    session: VideoSession, start_sec: float, duration_sec: float = AUDIO_CHUNK_SECONDS
) -> int:
    if not GEMINI_API_KEYS:
        raise HTTPException(status_code=500, detail="GEMINI_API_KEY not configured")

    if not session.audio_stream_url:
        session.audio_stream_url = await asyncio.to_thread(_get_ytdlp_audio_url, session.video_id)

    slice_path = CACHE_DIR / session.video_id / f"_slice_{int(start_sec)}.mp3"
    try:
        await asyncio.to_thread(
            _extract_audio_slice_mp3, session.audio_stream_url, start_sec, duration_sec, slice_path
        )
    except Exception:
        # Refresh stream URL once in case it expired
        session.audio_stream_url = await asyncio.to_thread(_get_ytdlp_audio_url, session.video_id)
        await asyncio.to_thread(
            _extract_audio_slice_mp3, session.audio_stream_url, start_sec, duration_sec, slice_path
        )

    audio_bytes = slice_path.read_bytes()
    slice_path.unlink(missing_ok=True)

    target_desc = _spoken_target_instruction(session.target_lang)
    out_key = "si" if session.target_lang == "si" else "en"
    prompt = (
        "Listen to this audio clip and transcribe spoken dialogue into timed segments. "
        "Return ONLY a JSON array of objects with keys:\n"
        "- 's': start offset in seconds from the beginning of this clip (number)\n"
        "- 'd': duration in seconds (number)\n"
        "- 'src': original spoken language text (string)\n"
        f"- '{out_key}': concise, {target_desc} translation (string)\n"
        "If there is no speech (only music/silence), return []."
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

    added = 0
    for item in parsed:
        if not isinstance(item, dict):
            continue
        en = str(item.get(out_key) or item.get("en") or "").strip()
        src = str(item.get("src", "")).strip() or en
        if not en:
            continue
        rel_s = float(item.get("s", 0.0))
        if rel_s < 0.0 or rel_s > duration_sec + 1.0:
            continue
        abs_start = start_sec + rel_s
        # Avoid duplicate cues if overlapping with an already-transcribed region
        if any(abs(existing.start - abs_start) < 0.8 for existing in session.cues):
            continue
        dur = max(1.0, float(item.get("d", 2.5)))
        cue = CueItem(
            index=session.next_cue_index,
            start=abs_start,
            duration=dur,
            source_text=src,
            english_text=en,
        )
        session.next_cue_index += 1
        session.cues.append(cue)
        added += 1

    # Sort chronologically for playback without ever mutating existing cue.index values
    session.cues.sort(key=lambda c: c.start)
    session.transcribed_ranges.append((start_sec, start_sec + duration_sec))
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
    parsed = json.loads(raw)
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
                val = str(item.get(out_key) or item.get("en") or "").strip()
                if val:
                    mapping[int(item["i"])] = val
        out = [mapping.get(c.index, "") for c in cues_batch]
        if target_lang == "si":
            # Fix any missed or untranslated Latin-only lines via gtx Sinhala fallback
            for idx, c in enumerate(cues_batch):
                if not out[idx] or (not _has_sinhala(out[idx]) and any(ch.isalpha() for ch in out[idx])):
                    try:
                        out[idx] = await asyncio.to_thread(_gtx_translate, c.source_text, "si")
                    except Exception:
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


async def analyze_and_translate_with_audio(
    session: VideoSession, cues_batch: List[CueItem]
):
    if not GEMINI_API_KEYS:
        raise HTTPException(status_code=500, detail="GEMINI_API_KEY not configured")

    chunk_start = max(0.0, cues_batch[0].start - 0.5)
    chunk_end = cues_batch[-1].start + cues_batch[-1].duration + 0.5
    chunk_dur = max(8.0, min(120.0, chunk_end - chunk_start))

    if not session.audio_stream_url:
        session.audio_stream_url = await asyncio.to_thread(_get_ytdlp_audio_url, session.video_id)

    slice_path = CACHE_DIR / session.video_id / f"_mv_{int(chunk_start)}.mp3"
    try:
        await asyncio.to_thread(
            _extract_audio_slice_mp3, session.audio_stream_url, chunk_start, chunk_dur, slice_path
        )
    except Exception:
        session.audio_stream_url = await asyncio.to_thread(_get_ytdlp_audio_url, session.video_id)
        await asyncio.to_thread(
            _extract_audio_slice_mp3, session.audio_stream_url, chunk_start, chunk_dur, slice_path
        )

    audio_bytes = slice_path.read_bytes()
    slice_path.unlink(missing_ok=True)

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
            c.english_text = val or c.source_text
            c.speaker_id = str(info.get("speaker", "S1")).strip() or "S1"
            c.gender = str(info.get("gender", "male")).strip().lower()
            emo = str(info.get("emotion", "neutral")).strip().lower()
            c.emotion = emo if emo in EMOTION_PROSODY else "neutral"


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

    if voice == "auto" and not fast_only:
        needs_analysis = [
            c for c in slice_cues
            if c.english_text is None or "auto" not in c.rendered_voices
        ]
        if needs_analysis:
            try:
                await analyze_and_translate_with_audio(session, needs_analysis)
            except Exception as exc:
                logger.warning("Auto multi-voice audio analysis failed, falling back to text: %s", exc)
                to_translate = [c for c in slice_cues if c.english_text is None]
                if to_translate:
                    translations = await translate_batch_with_gemini(
                        to_translate, session.language_name, session.target_lang
                    )
                    for cue, en_text in zip(to_translate, translations):
                        cue.english_text = en_text
    else:
        to_translate = [c for c in slice_cues if c.english_text is None]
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

    male_speakers = {c.speaker_id for c in slice_cues if not c.gender.startswith("f")}
    female_speakers = {c.speaker_id for c in slice_cues if c.gender.startswith("f")}
    multi_male = len(male_speakers) > 1
    multi_female = len(female_speakers) > 1

    voice_key = _voice_cache_key(voice, session.target_lang)

    async def _render_one(cue: CueItem):
        if voice_key in cue.rendered_voices:
            return
        text_en = (cue.english_text or "").strip()
        if not text_en or not any(ch.isalnum() for ch in text_en):
            cue.rendered_voices.add(voice_key)
            return
        is_f = cue.gender.startswith("f")
        actual_voice = (
            _assign_voice_for_speaker(
                session, cue.speaker_id, cue.gender, multi_female if is_f else multi_male
            )
            if voice == "auto"
            else _resolve_tts_voice(voice, session.target_lang)
        )
        emotion = cue.emotion if voice == "auto" else "neutral"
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
        if (now - session.last_saved_at) >= 45.0:
            session.last_saved_at = now
            await asyncio.to_thread(save_session_to_disk, session)
    except Exception as exc:
        logger.error("TTS render failed: %s", exc)
        raise HTTPException(
            status_code=502,
            detail=f"TTS error ({type(exc).__name__}): {exc}",
        )


async def rolling_worker(session: VideoSession):
    try:
        while True:
            voice = session.target_voice
            focus = session.focus_index

            voice_key = _voice_cache_key(voice, session.target_lang)

            limit = compute_window_end_index(session.cues, focus)
            next_start = None
            for idx in range(focus, limit):
                if voice_key not in session.cues[idx].rendered_voices:
                    next_start = idx
                    break

            if next_start is not None:
                try:
                    batch_n = 20 if voice == "auto" else TTS_WAVE_SIZE
                    if voice != "auto":
                        translate_span = TTS_WAVE_SIZE if _gemini_in_cooldown() else BATCH_SIZE
                        untranslated = [
                            c for c in session.cues[next_start:min(next_start + translate_span, len(session.cues))]
                            if c.english_text is None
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
                    try:
                        await transcribe_audio_chunk_with_gemini(
                            session, gap_t, AUDIO_CHUNK_SECONDS
                        )
                    except Exception as exc:
                        logger.warning("Audio fallback chunk error: %s", exc)
                        await asyncio.sleep(3.0)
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


@app.get("/health")
async def health():
    return {
        "status": "ok",
        "mode": "caption-sync-v3",
        "translate_model": GEMINI_TRANSLATE_MODEL,
        "api_key_configured": bool(GEMINI_API_KEY),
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


def _search_youtube_html(query: str, duration: float) -> Optional[dict]:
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
            if duration > 0 and edur > 0:
                score = abs(edur - duration) + idx * 0.5
            elif duration > 0 and edur == 0:
                score = 10000.0 + idx
            else:
                score = float(idx)
            if score < best_score:
                best_score = score
                best = {"video_id": vid, "title": vtitle}
        if best:
            return best

    vid_only = re.findall(r'"videoRenderer":\{"videoId":"([A-Za-z0-9_-]{11})"', html)
    if not vid_only:
        return None
    return {"video_id": vid_only[0], "title": query}


def _search_youtube_ytdlp(query: str, duration: float) -> Optional[dict]:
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
        if duration > 0 and isinstance(edur, (int, float)) and edur > 0:
            score = abs(float(edur) - duration) + idx * 0.5
        else:
            score = float(idx)
        if score < best_score:
            best_score = score
            best = {"video_id": vid, "title": entry.get("title") or query}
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

    for q in queries:
        if not q:
            continue
        try:
            hit = _search_youtube_html(q, duration)
            if hit:
                return hit
        except Exception as exc:
            logger.debug("HTML search failed for %r: %s", q, exc)

    for q in queries[:2]:
        try:
            hit = _search_youtube_ytdlp(q, duration)
            if hit:
                return hit
        except Exception as exc:
            logger.debug("yt-dlp search failed for %r: %s", q, exc)
    return None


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
    voice = req.voice if req.voice in VALID_VOICE_IDS else "en-US-AndrewNeural"
    target_lang = _normalize_target_lang(req.target_lang)
    session_key = req.video_id if target_lang == "en" else f"{req.video_id}:{target_lang}"

    session = SESSIONS.get(session_key)
    if session is None or (req.lang and req.lang.lower() != session.language_code.lower()):
        if session and session.worker_task:
            session.worker_task.cancel()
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
        mp3_exists = (
            tts_done
            and (CACHE_DIR / video_id / voice_key / f"{c.index}.mp3").exists()
        )
        ready.append(
            {
                "index": c.index,
                "start": c.start,
                "duration": c.duration,
                "text_src": c.source_text,
                "text_en": c.english_text,
                "audio_url": f"/api/audio/{video_id}/{voice_key}/{c.index}.mp3" if mp3_exists else "",
            }
        )
    return {"cues": ready, "total_cues": len(session.cues)}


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
