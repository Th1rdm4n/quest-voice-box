# Quest Voice Box

Real-time voice changer + soundboard for a **standalone Meta Quest 3**,
using a rooted spare Android phone as a USB audio gadget ("dongle").

There is no software-only way to do this on a standalone Quest: Horizon OS
takes external microphones over USB-C only, and a normal Android app can't
present the phone as a USB audio device. But a **rooted** phone with kernel
ConfigFS UAC2 gadget support can. Quest Voice Box reconfigures the phone's
USB gadget into a UAC2 headset, runs voice effects + a soundboard in the
mic path, and returns Quest game audio (mixed with a voice monitor) to
earbuds paired with the phone — necessary because the Quest mutes its
built-in speakers whenever USB audio is attached.

## Status

**Experimental — end-to-end streaming not yet confirmed on hardware.**

As of v0.5.0 (Dec 2026), on a rooted Pixel 7a (Android 13, kernel
5.10.107, `CONFIG_USB_CONFIGFS_F_UAC2=y`):

- The bridge starts, the UAC2 gadget binds, ALSA PCMs open, mic is live.
- The Quest 3 enumerates the phone as a USB audio device (its speakers
  mute on plug-in), but with earlier builds it never opened either audio
  stream. v0.3.1 fixed a swapped mono/stereo channel-mask bug (the Quest
  had never actually been offered the intended mono-mic descriptor), and
  v0.3.2 hardened the USB descriptors (device class EF/02/01, high-speed
  pinning, Microsoft OS-descriptor workaround). Confirmation that the
  Quest actually streams both directions is still pending.
- Local test mode (effects/soundboard on the phone only) works.
- v0.5.0 is a UI redesign: cyberpunk theme, a rotating dial for voice
  selection (drag to spin through 16 effects, tap center for Clean),
  big neon soundboard pads, and secondary controls (profiles, sliders,
  local mode, log) in a collapsible panel. Gadget/bridge code is
  unchanged from v0.3.2; the hardware streaming test is still pending.

Expect to debug. The app's exported bridge log ("Save / share log"
button) is the main diagnostic surface.

## Requirements

- A **rooted** Android phone (Magisk; pre-grant the app in Magisk's
  Superuser tab — current Magisk may not show a root prompt).
- Kernel with **`CONFIG_USB_CONFIGFS_F_UAC2=y`** (most GKI kernels; the
  app's built-in checker/preflight reports this). UAC1-only kernels are
  not supported.
- arm64-v8a (the native PCM library is built for arm64 only).
- A data-capable USB-C cable from phone to Quest.
- Earbuds/headphones paired to the phone for game audio + voice monitor.
  Built-in phone mic is the recommended mic source (earbuds stay A2DP
  stereo); Bluetooth earbud mic is selectable but forces SCO call-quality
  audio and extra delay.

Developed against a Pixel 7a; the gadget setup reconfigures the existing
`/config/usb_gadget/g1` in place (Pixel/AOSP style) and restores the
original USB state on stop.

## How it works

**Bridge mode (root required):** the phone presents as a USB UAC2 headset
at 48 kHz — stereo game audio down, mono mic up by default, with
selectable gadget profiles (stereo mic / mic-only / speaker-only) for
A/B testing against picky hosts.

- Mic → effects (clean, robot, alien, deep, chipmunk, echo, cave,
  megaphone, demon, helium, radio, telephone, underwater, dark lord,
  ghost, 8-bit; intensity + pitch-offset sliders) + soundboard
  (synthesized air horn, sad trombone, boing, laser, rimshot, siren,
  plus your own custom sounds) → Quest mic input.
- **Custom sounds:** "Add sound" picks any audio file
  (mp3/wav/ogg/m4a/…) via the system file picker; it's decoded,
  volume-normalized, trimmed to 30 s, and stored in the app as
  48 kHz PCM. Pads persist across restarts; long-press to rename or
  delete.
- Quest game audio → phone → mixed with processed-voice monitor
  (slider/mute) → earbuds.
- Gadget PCMs are accessed via TinyALSA (vendored, BSD-3) through JNI.
  No resampler for clock drift: bounded latency with occasional
  chunk-drops.
- Activity-only for now: screen on, leaving the app stops the bridge.

**Local test mode:** effects/soundboard on the phone only, plus the
kernel compatibility checker. Works unrooted on any phone.

## Build

No Gradle — a manual build-tools pipeline:

```sh
export ANDROID_HOME=/path/to/android-sdk      # build-tools 34.0.0, platform android-34
export ANDROID_NDK_HOME=/path/to/ndk          # developed against r27c
./build.sh
```

This builds the native library with the NDK clang, then runs
aapt → javac → d8 → zipalign → apksigner. Signing defaults to
`~/.android/debug.keystore` (password `android`); override with
`KEYSTORE` / `KEYSTORE_PASS`. Output: `QuestVoiceBox.apk`
(debug-signed, sideloadable).

## Source layout

- `MainActivity.java` — UI, local engine, bridge start/stop, on-screen log.
- `CyberUi.java` / `VoiceDialView.java` — cyberpunk theme helpers; rotating voice-selector dial (custom Canvas view).
- `GadgetManager.java` — ConfigFS UAC2 setup/teardown via root shell.
  Approach adapted from
  [Flopster101/usbaudiobridge](https://github.com/Flopster101/usbaudiobridge)
  (GPLv3); see `LICENSE-GPLv3-usbaudiobridge.txt`.
- `BridgeEngine.java` — full-duplex audio threads, monitor mix, drift
  handling.
- `VoiceDsp.java` — effects + synthesized soundboard (sample-rate aware).
- `CustomSounds.java` — custom sound import/decode/storage.
- `RootShell.java`, `GadgetPcm.java` — su helper; JNI PCM wrapper.
- `app/src/main/cpp/gadget_pcm.c` — JNI over TinyALSA (BSD-3, vendored
  under `cpp/tinyalsa/` with its LICENSE).

## License

GPL-3.0 — see `LICENSE`. The gadget approach is adapted from
Flopster101/usbaudiobridge (GPLv3, attribution in `GadgetManager.java`);
TinyALSA is BSD-3 under its own license file.
