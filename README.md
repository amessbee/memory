# Memory

An Android app that records all the time and keeps only the last 30–60 minutes, so you can save a moment **after** it happens.

## How it works

- **Always recording.** Tap **Start** once. A foreground service keeps the microphone on in the background, even while music or videos play, and shows a notification. The status bar icon can be turned off in Settings.
- **Rolling blocks.** Audio is stored in clock-aligned blocks (default 30 min: 7:00–7:30, 7:30–8:00, …). The app keeps the block being recorded plus the previous one. When the 8:00 block starts, the 7:00–7:30 block is deleted. Block length can be 15, 30 or 60 min.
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
    - **Save clip** asks for a name. Saved ranges are marked in green, and you can save as many sub-ranges as you like.
- **Saved tab:** play, share (WhatsApp, etc.), rename, delete.

Old blocks are never deleted while the app is open on screen, so audio you're looking at won't disappear while you clip it.

## Install on your phone

Requires Android 10 or newer.

1. On the phone, enable **Developer options → USB debugging** and connect it by USB.
2. From this folder:

   ```sh
   export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"   # any JDK 17–21
   ./gradlew installRelease    # small, optimised build (signed with the debug key)
   # or: ./gradlew installDebug
   ```

   Or open the folder in Android Studio and press Run.
3. Open **Memory**, tap **Start**, and allow microphone and notifications.
4. Recommended: Settings → **Allow running in background**. Some phones (Samsung, Xiaomi, OnePlus…) kill background apps aggressively. On those phones also look for the app's battery setting, "Unrestricted" or "No restrictions".

## Things Android doesn't allow

- **The green microphone dot** (Android 12+) always appears while any app uses the mic. It can't be hidden.
- **After a reboot**, Android 14+ won't let an app turn the microphone on by itself. Memory posts a "tap to resume" notification instead, and opening the app also resumes recording. Android 10–13 resumes automatically.
- **Phone calls and other recorders** take the mic. Memory records silence until they finish and shows "Microphone is busy" on the Record tab.

## Storage and format

AAC-LC, 44.1 kHz mono, 96 kbps (about 43 MB per hour). With 30-min blocks the buffer never goes over about 45 MB. Clips are cut directly from the recorded AAC frames without re-encoding, so saving is fast and lossless.

## Code map

| Path | What |
|---|---|
| `audio/RecorderEngine.kt` | `AudioRecord` → `AacEncoder` → `SegmentWriter`. Rolls files at block boundaries and runs cleanup |
| `audio/SegmentStore.kt` | Buffer files (`seg_<startMs>_<rate>.aac` + `.lvl` loudness), retention rule, `RetentionHold` |
| `audio/Adts.kt`, `FrameExtractor.kt` | ADTS framing; extracting a time range across files |
| `audio/Timeline.kt` | Loudness data for the waveforms |
| `data/ClipExporter.kt`, `SavedClips.kt` | Range → `.m4a` (MediaMuxer) → MediaStore |
| `service/` | Foreground service, notification actions, boot receiver, Quick Settings tile |
| `ui/` | Compose screens; `Waveforms.kt` has the editor gestures |

Unit tests (`./gradlew testDebugUnitTest`) cover ADTS framing, block alignment, the retention rule and range extraction.
