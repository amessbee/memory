# Memory

An Android app that records all the time and keeps only the last 30–60 minutes, so you can save a moment **after** it happens.

## How it works

- **Always recording.** Tap **Start** once. A foreground service keeps the microphone on in the background, even while music or videos play, and shows a notification. The status bar icon can be turned off in Settings.
- **Rolling blocks.** Audio is stored in clock-aligned blocks (default 30 min: 7:00–7:30, 7:30–8:00, …). The block being recorded and the previous one are on the Record tab. When the 8:00 block starts, the 7:00–7:30 block moves to the **Trash**. Block length can be 15, 30 or 60 min.
- **Trash.** Nothing is deleted until you empty the trash. The Trash tab lists older blocks by day. Tap one to listen and clip from it in the same editor (moments that cross into the next block are included). **Empty trash** deletes it all after you confirm.
  - **Reminders:** a notification at most once a day when the trash is bigger than your limit (Settings: 500 MB, 1 GB, 2 GB or 5 GB; default 1 GB, about a day of audio) or the phone has less than 2 GB free. The Trash tab also shows a dot.
  - **Safety net:** if the phone gets down to 1 GB free, Memory deletes the oldest trash first (and tells you) so the phone keeps working and recording doesn't fail.
- **Saving.** Saved clips are `.m4a` files in `Recordings/Memory/` on the phone (`Music/Memory/` on Android 10–11). They stay there if the app is uninstalled. Ways to save:
  - **Notification:** *Save last 1 min* or *Save last 5 min*, without opening the app.
  - **Quick Settings tile** "Save moment": saves the last 2 min. Add it from Settings → *Add Quick Settings tile*, or from the Quick Settings edit screen.
  - **Record tab:** *Save the last 30 s / 1 / 2 / 5 min*.
  - **Find & clip editor** for any sub-range:
    - The top strip shows the whole buffer. Tap it to jump.
    - The large waveform is zoomed in. Pinch or use the zoom buttons, and drag to scroll.
    - **Tap** the waveform to listen from that point.
    - **Drag the round handles** to set start and end. Fine-tune with ±1 s, or press **Here** during playback to set an edge at the playhead.
    - Chips select the last 1 or 5 min, or a whole block, for example the full previous block or the current one so far.
    - **Play** and **Save** stay pinned at the bottom of the screen. Save asks for a name. Saved ranges are marked in green, and you can save as many sub-ranges as you like.
    - Time when nothing was recorded (recording off, app stopped) is hatched and labelled *Not recording*.
- **Saved tab:** play and pause, drag the bar to jump anywhere, share (WhatsApp, etc.), rename, edit, delete.
- **Editor** (Saved → ⋮ → Edit, ✂ on a Trash block, or the edit button next to Play/Save on the Record tab):
  - Play, pause, ±5 s, tap the waveform to move the playhead, pinch to zoom down to half a second, and listen at 0.5×–2× without changing the audio.
  - Select with the round handles. **Delete**, **Keep only this**, **Copy** and **Paste at playhead**, **Silence**, **Reverse**.
  - Sound: **Volume** (±20 dB, peaks kept from distorting), **Normalize**, **Even out loudness** (brings quiet speech up), **Reduce noise** (learns steady hiss or hum from the quietest moments), **Fade in/out**, **Speed** (0.5×–2×, voices keep their pitch) and **Pitch** (±12 semitones, length unchanged).
  - Undo and redo (100 steps). Save as a new clip, or replace the original.
  - Long audio is fine: it's decoded once into a scratch file and edits only rearrange pieces of it, so a 30-minute block doesn't sit in memory. Effects run in chunks.
- **Speaker colours** (Settings, on by default): the waveform is a simple line graph of loudness, coloured by who is speaking. Music and background noise are faint grey; speech that isn't attributed yet is neutral; each voice gets its own colour, at most 12 at a time (adjustable 2–12). When a new voice needs a colour and all are taken, it gets the one unused the longest. A "Telling voices apart" slider trades merging similar voices against splitting one voice into two colours, and **Forget voices** starts afresh. Colours appear when someone pauses, or after 5 s of non-stop talking. They can pause while Battery Saver is on, if you choose (recording carries on).
  - **Fully on the phone.** Two small speech models are built into the app: Silero VAD finds speech, and 3D-Speaker CAM++ turns each 1.5 s of speech into a voiceprint. Consecutive voiceprints that sound alike are averaged into one per stretch of talking, which tells voices apart far better than 1.5 s alone, and each stretch is matched to the voices heard before. The app has **no INTERNET permission**, so it can't send audio anywhere.
  - On a Galaxy A07 it analyses audio about 15× faster than real time (about 95 ms per voiceprint), on one low-priority thread. If it ever falls behind, it skips audio rather than slowing the recording.
- **Trash tab:** older blocks, by day. Open one to listen and clip, delete one block, or empty the whole trash.
- **Settings → Share a bug report:** the app's recent log and any crashes as a text file, shared through an app you choose. Memory itself sends nothing anywhere.

Blocks don't move to the trash while the app is open on screen, so audio you're looking at won't jump around while you clip it. Anything that should have moved meanwhile moves the next time you open the app.

## Install on your phone

Requires Android 10 or newer.

1. On the phone, enable **Developer options → USB debugging** and connect it by USB.
2. From this folder:

   ```sh
   export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"   # Android Studio's bundled JDK, or any JDK 17+
   ./gradlew installRelease    # small, optimised build (signed with the debug key)
   # or: ./gradlew installDebug
   ```

   Or open the folder in Android Studio and press Run.

   The first build (or Android Studio sync) downloads about 70 MB once into `ml/`: the sherpa-onnx Android library and the two speech models, from the official sherpa-onnx GitHub releases, each checked against a pinned SHA-256. Only the 64-bit ARM (`arm64-v8a`) native code is packaged.
3. Open **Memory**, tap **Start**, and allow microphone and notifications.
4. Recommended: Settings → **Allow running in background**. Some phones (Samsung, Xiaomi, OnePlus…) kill background apps aggressively. On those phones also look for the app's battery setting, "Unrestricted" or "No restrictions".

## Things Android doesn't allow

- **The green microphone dot** (Android 12+) always appears while any app uses the mic. It can't be hidden.
- **After a reboot**, Android 14+ won't let an app turn the microphone on by itself. Memory posts a "tap to resume" notification instead, and opening the app also resumes recording. Android 10–13 resumes automatically.
- **Phone calls and other recorders** take the mic. Memory records silence until they finish and shows "Microphone is busy" on the Record tab.

## Storage and format

AAC-LC, 44.1 kHz mono, 96 kbps (about 43 MB per hour, roughly 1 GB per day in the trash). With 30-min blocks the recent buffer stays under about 45 MB. Clips are cut directly from the recorded AAC frames without re-encoding, so saving is fast and lossless.

## Code map

| Path | What |
|---|---|
| `audio/RecorderEngine.kt` | `AudioRecord` → `AacEncoder` → `SegmentWriter`. Rolls files at block boundaries and runs cleanup |
| `audio/SegmentStore.kt` | Buffer files (`seg_<startMs>_<rate>.aac` + `.lvl` loudness), the move-to-`trash/` rule, emptying, `RetentionHold` |
| `data/TrashPolicy.kt`, `service/StorageWatch.kt` | When to remind about the trash; low-storage safety net |
| `audio/Adts.kt`, `FrameExtractor.kt` | ADTS framing; extracting a time range across files |
| `audio/Timeline.kt` | Loudness, speaker labels and gaps for the waveforms; `TimelineLoader` re-reads only files that changed |
| `data/ClipExporter.kt`, `SavedClips.kt` | Range → `.m4a` (MediaMuxer) → MediaStore |
| `data/BugReport.kt` | Crash log, and the shareable bug report (log + crashes, no audio) |
| `service/` | Foreground service, notification actions, boot receiver, Quick Settings tile |
| `edit/` | The editor: `PcmSource` (scratch audio files, memory-mapped), `AudioDoc` (the edited audio as pieces of those), `Effects` (volume, loudness, fades, WSOLA speed and pitch, spectral noise reduction), `Renderer`, `AudioCodec` (decode to PCM, encode to .m4a), `EditorPlayer` (AudioTrack) |
| `ml/` | Speaker colours: `SpeakerTagger` (VAD → voiceprints → speakers, background thread), `SpeakerClusterer` + `ColorSlots` (grouping, colour reuse), `Resampler` (44.1 → 16 kHz), `LabelWriter` (`.spk` files, one byte per frame) |
| `ui/` | Compose screens; `Waveforms.kt` has the editor gestures and the speaker-coloured curves |
| `tools/speaker-eval/` | Python prototype used to choose the models; `score_fixtures.py` runs the app's exact steps to tune the threshold |

Unit tests (`./gradlew testDebugUnitTest`) cover ADTS framing, block alignment, moving to, deleting from and emptying the trash, the reminder rules, range extraction, gaps and incremental loading, the resampler, grouping voiceprints into runs and speakers, forgetting voices, colour reuse and label files, and the editor: cutting and pasting pieces, waveform peaks, and every effect (length, pitch and level checks).

`app/src/androidTest/.../SpeakerTaggerDeviceTest.kt` runs the real models on a phone (or an arm64 emulator) and scores them on a test conversation and a room recording. `AudioCodecDeviceTest` checks the editor's save and open path on the real codecs and logs how fast they are. The test audio isn't in git (see `tools/speaker-eval/`), and the test skips without it. Install with `adb install -r` and run with `adb shell am instrument -w com.mudassir.memory.test/androidx.test.runner.AndroidJUnitRunner`. Don't use `connectedAndroidTest`: it uninstalls the app afterwards, which deletes the recorded buffer.

## Third-party components

- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx), Apache-2.0, with [ONNX Runtime](https://github.com/microsoft/onnxruntime), MIT
- [Silero VAD](https://github.com/snakers4/silero-vad), MIT
- [3D-Speaker](https://github.com/modelscope/3D-Speaker) CAM++ speaker model (`campplus_sv_zh_en_16k-common_advanced`), Apache-2.0
