# LiveDub — Live AI Dubbing & Subtitles (Android)

LiveDub translates and dubs non-English videos into **English** or **Sinhala** in real time with synced AI voices and subtitles across **YouTube**, **Bilibili** (`bilibili.com`, `bilibili.tv`, `b23.tv`), and **IgniteDrama** (`ignitedrama.com`).

## Features
- **In-App Player (YouTube, Bilibili & IgniteDrama):** Browse or paste any supported URL (with a quick clear `✕` button and clickable Home shortcuts), or share directly from YouTube / Morphe YouTube. Includes YouTube **CC** toggle support, **draggable subtitles** (including fullscreen), video thumbnails in History/Home, opaque page backgrounds, and automatic playback stop when navigating back.
- **Floating Bubble Mode:** Watch inside the official YouTube or Morphe YouTube app with a draggable floating control bar (`Start`/`Pause`, `-0.5s`/`+0.5s` sync nudge, `CC`, `Dub`, `More`, `✕`) and full-width fullscreen subtitles. Automatically switches to a vertical sidebar in landscape/fullscreen.
- **Floating Quick Settings (`More`):** Switch **Caption Track**, **Language** (English / Sinhala), **Voice**, **Text Size** (`S / M / L / XL`), **Boost** (`0–12 dB` dubbed voice clarity over background audio), or tap **Paste URL** to load the exact video URL directly.
- **ONNX Voice-Gender Detection & Emotion Prosody:** Uses a quantized INT8 ONNX model (`Common-Voice-Gender-Detection-ONNX`, auto-cached in `cache/_models/`) with pitch (`F0`) fallback and emotion tuning (`neutral`, `angry`, `happy`, `sad`, `whisper`). Supports **`Auto` (Multi-Voice)**, **`Andrew & Ava (All Male/Female)`** (`auto_pair`), and individual voices including **`Aria (US Female)`**.
- **Smart Subtitle Gap-Filler:** Automatically detects missing `>= 5s` gaps in sparse/user-uploaded subtitle tracks and transcribes/dubs them ahead of playback (120s lookahead) using Gemini Audio AI — without adding extra calls on videos with complete subtitles.
- **Local Audio Window Cache:** Caches a 60s mono audio window locally per video so sequential batches and gap-fills slice in `~0.08s` instead of re-seeking remote streams every batch, plus a bounded HTTP Range proxy for Bilibili CDNs.
- **Multi-Key Gemini Rotation & Local AI Fallback:** Supports comma-separated Gemini API keys (`key1,key2,...`) with automatic `gemini-3.5-flash-lite` → `gemini-3.6-flash` → local Ollama (`translategemma:4b`) → Google Translate fallback.
- **Captionless Video Fallback:** Uses `yt-dlp` + `ffmpeg` + Gemini audio transcription when a video has no captions (including Bilibili), plus WebView VTT subtitle capture for IgniteDrama.
- **Watch History, Wishlist & Auto-Resume:** Saves playback position automatically and lets you bookmark videos for later.

---

## 1. Set Up the Backend Server (Docker — Recommended)

### Prerequisites
- A Linux server (or VPS / PC) with **Docker** installed
- A free or paid **Gemini API Key** from [Google AI Studio](https://aistudio.google.com/apikey)

### Steps

1. **Clone the repository and enter `backend`:**
   ```bash
   git clone https://github.com/Thanushkajayasinghe/LiveDub.git
   cd LiveDub/backend
   ```

2. **Create your `.env` file:**
   ```bash
   cp .env.example .env
   nano .env
   ```
   Fill in one or more Gemini API keys (comma-separated for automatic quota rotation) and optionally set a `DUB_AUTH_TOKEN` to protect your server:
   ```env
   GEMINI_API_KEY=your_gemini_api_key_1,your_gemini_api_key_2
   GEMINI_TRANSLATE_MODEL=gemini-3.5-flash-lite
   GEMINI_FALLBACK_MODEL=gemini-3.6-flash
   DUB_AUTH_TOKEN=
   HOST=0.0.0.0
   PORT=7878
   # Optional tuning (defaults shown):
   # GENDER_FEMALE_MARGIN=0.0
   # AUDIO_WINDOW_SECONDS=60.0
   # GAP_FILL_ENABLED=true
   # GAP_FILL_MIN_SECONDS=5.0
   # GAP_FILL_MAX_SECONDS=30.0
   ```

3. **Build and start the Docker container:**
   ```bash
   mkdir -p cache
   docker build -t livedub .
   docker run -d \
     --name livedub \
     --network host \
     --env-file "$(pwd)/.env" \
     -e PORT=7878 \
     -e TZ=Asia/Colombo \
     -v "$(pwd)/cache:/tmp/livedub_cache" \
     --restart unless-stopped \
     livedub
   ```
   *(The first time `auto` / `auto_pair` runs, the ~95 MB quantized ONNX gender model is downloaded automatically into `cache/_models/` and reused across restarts.)*

4. **Verify the server is running:**
   ```bash
   curl http://127.0.0.1:7878/health
   ```
   You should see `{"status":"ok", ...}`.

5. **Expose the server (if using remotely):**
   - **Local Wi-Fi:** Open port `7878` in your firewall and connect using `http://<YOUR_SERVER_IP>:7878`.
   - **Public / Mobile Data (Recommended):** Put Nginx, Caddy, or Cloudflare Tunnel in front of `http://127.0.0.1:7878` with HTTPS (e.g. `https://dub.yourdomain.com`).

> **Optional — Local Ollama Fallback:** If all Gemini keys hit rate limits, LiveDub can fall back to a local Ollama model such as `translategemma:4b`. Pass `-e OLLAMA_URL=http://127.0.0.1:11434/api/chat -e OLLAMA_MODEL=translategemma:4b` to `docker run` (or run `./start-livedub.sh`).

<details>
<summary>Alternative: Run without Docker (Python 3.11+ &amp; ffmpeg)</summary>

1. Install **Python 3.11+** and **`ffmpeg`** on your machine.
2. Run:
   ```bash
   cd LiveDub/backend
   python -m venv .venv
   source .venv/bin/activate   # Windows PowerShell: .\.venv\Scripts\Activate.ps1
   pip install -r requirements.txt
   cp .env.example .env        # Edit .env and add GEMINI_API_KEY
   python server.py
   ```
</details>

---

## 2. Build & Install the Android App

### Prerequisites
- **JDK 17** and **Android SDK** (or Android Studio)
- `adb` (Android Platform Tools) if installing via USB

### Build Debug APK
```bash
cd LiveDub/android
./gradlew assembleDebug        # Windows PowerShell: .\gradlew.bat assembleDebug
```
Install on your connected phone:
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

*(For a signed release APK, create a `.jks` keystore and set `LIVEDUB_STORE_PASS` / `LIVEDUB_KEY_PASS`, then run `./gradlew assembleRelease`.)*

---

## 3. Connect the App to Your Server

1. Open **LiveDub** on your phone.
2. Tap **Set** (Settings) in the top bar.
3. Enter your **Backend Server URL** (for example `https://dub.yourdomain.com` or `http://192.168.1.50:7878`).
4. If you set `DUB_AUTH_TOKEN` in `.env`, enter the same token in **Optional Auth Token**.
5. Tap **Save Server Settings**.

---

## 4. How to Use

- **In-App Mode:** Open or paste a YouTube, Bilibili, or IgniteDrama link in LiveDub and tap **Start Dubbing**. You can drag the in-app subtitle box anywhere on screen (including in fullscreen).
- **Floating Bubble Mode:**
  1. Tap **Bubble** in LiveDub (grant **Display over other apps** and **Notification Access → LiveDub Media Sync** when prompted).
  2. Open **YouTube** or **Morphe YouTube** and play any video.
  3. Tap **Start** on the floating bubble bar whenever you want dubbing and subtitles to begin.
  *(On Android 13+, if Notification Access is locked for sideloaded APKs, open **Settings → Apps → LiveDub → ⋮ → Allow restricted settings** first.)*
