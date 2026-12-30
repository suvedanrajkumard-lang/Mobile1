# SUV Tech Solutions — WT Taekwondo ESS Pro Dual-APK Suite (v10)

Both apps are native **Android APKs** in a single Gradle project — run an entire WT Taekwondo tournament offline using an Android tablet or phone as the **Host Control Server** (no laptop or internet required!) and Android phones as **Referee Clients**.

## The Two APKs
1. **`SUV_Tech_Solutions_Host_Control.apk`** (`com.suvtech.tkdhost`, app label: **SUV Tech Control**)
   - Runs a native Kotlin **HTTP/1.1 + Zero-Lag Async WebSocket (`/ws`) + UDP Auto-Discovery (`8089`) + ZXing Offline QR Generator** inside an Android Foreground Service (`HostServerService`).
   - Includes the complete v9/v10 ESS suite: **Kyorugi** (WT 2026 presets, Test Mode, Doctor Call, Lock-on-Pause, Void Hit Log, IVR, Kye-shi, 10-Count, 11 WT victory codes, Printable Record Paper via Android PrintManager), **Recognized Poomsae** (1/2/3 forms, Pee-Wee, Punches/Basic 1/Basic 2, Reverse Countdown, R1-only → R2/R3 avg, Setup & CSV Bulk Queue, Prev/Next Athlete, Reset Match clears leaderboard, Poomsae TV Suite & Dual-Bronze Podium), **Freestyle Poomsae** (3/5/7 judges, internal MP3/WAV upload & playback via Android file picker, WT 2026 deductions), **Court 1–12**, **Break / 5-Min & Lunch Countdowns**, and **Offline QR Connect**.
   - **HDMI / Wireless TV Mode:** Connect a Smart TV, projector, tablet, or laptop on the same Wi-Fi to `http://<HOST-IP>:8080/tv` (or tap **TV** inside the Host app when using USB-C HDMI / Screen Cast).
2. **`SUV_Tech_Solutions_Referee_Client.apk`** (`com.suvtech.tkdreferee`, app label: **SUV Tech Solutions**)
   - Auto-discovers the Host APK via UDP + 32-thread active TCP `/24` subnet scan, auto-assigns **Judge 1, Judge 2, Judge 3...**, features the Total TKD+ Kyorugi swipe pad (`1` top; `2`/`3` bottom; swipe up `2→4` and `3→6`) and smooth Poomsae sliders.

## How to Build BOTH APKs Automatically on GitHub Actions
1. Extract `SUV_Tech_Solutions_TKD_Dual_APK_v10.zip` on your computer.
2. Create a new repository on GitHub (or clear an existing one) and upload the **inner files and folders** (`host-control`, `referee-client`, `.github`, `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `README.md`) to the repository root.
   - *Tip:* If Windows hides `.github`, click **Add file → Create new file** on GitHub, name it `.github/workflows/build-apks.yml`, and paste `GITHUB_WORKFLOW_COPY_build-apks.yml`.
3. Open **Actions** → **Build Both SUV Tech Solutions APKs (Host Control + Referee Client)** → **Run workflow**.
4. After ~2 minutes, download **`SUV-Tech-Solutions-Both-APKs`** from **Artifacts** containing:
   - `SUV_Tech_Solutions_Host_Control.apk`
   - `SUV_Tech_Solutions_Referee_Client.apk`

## Tournament-Day Offline Setup (Zero Router Needed!)
1. On your **Host Android tablet/phone**, turn ON **Mobile Hotspot** (or connect all devices to the same offline Wi-Fi router).
2. Open **SUV Tech Control** on the Host device — the top bar shows `● HOST 192.168.43.1:8080` (or your Wi-Fi IP).
3. Connect each referee phone to that hotspot/Wi-Fi and open **SUV Tech Solutions** (or scan the **▦ QR CONNECT** code with the phone camera). Referees auto-connect and receive **Judge 1, Judge 2, Judge 3...** automatically.
