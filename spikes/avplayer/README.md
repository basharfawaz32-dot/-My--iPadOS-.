# Trying the experimental Android AVC decoder

The phone app can start a hardware decoder for H.264 samples submitted to the
guest's VideoToolbox service. An application continues to use AVPlayer. The
guest still opens the file, parses the container, runs the playback clock and
presents the pictures. Only compressed access units and decoded pixels cross
the link. No new Android permissions or network listeners are needed.

## Enable for one test boot

Build the APK from this branch. On an Android 10+ device with a hardware AVC
decoder, use the iPhone14,7 guest (24B156). Add `--avc-decoder` on its own line
in [files/ikernel.args](../../docs/development.md#configuring-and-inspecting-the-apps-boot)
and start a fresh boot. Remove that line and reboot the guest to turn it off.
The default is off. A command-line kernel on its own has no Android listener.

Look for `registered Android AVC decoder` in the kernel log. This only proves
registration. Confirm a hardware component and frame counts with
`adb logcat -s iDroidVideo:I` or the test app's records in
`adb shell dumpsys media.metrics`. A short initial session can decode one
preview picture before the main playback session starts.

For a client that waits for each picture before sending the next sample,
run the [AVC decode-order test](order.md). On API 31+ the bridge asks for
decode order only if the AVC component advertises the corresponding
parameter. The guest retains the presentation clock. Components without
that parameter can still buffer pictures until another sample arrives.

## Check Photos import

In a disposable guest, save a short local movie with a recognizable first
frame to Photos. Check the grid **before** opening the movie. Expect an
image and the duration, a hardware output for the preview, and no new
`videocodecd` faults in the kernel log. Then open the tile and check that
playback advances. Reopen Photos after a restart to check persistence.
Use a fresh import for each run. A missing thumbnail from a previous
failed import can stay blank even when playback works.

## Exercise AVPlayer

Use a disposable test system with the normal media daemons and the app's
`VideoDecoderLink`. On a Mac with the iOS SDK, build the guest program and
generate an unprotected test movie with FFmpeg and libx264:

```sh
mkdir -p build/avc
xcrun --sdk iphoneos clang -arch arm64e -miphoneos-version-min=17.0 -O2 -fno-objc-arc \
  spikes/avplayer/player.m -framework Foundation -framework CoreFoundation -framework AVFoundation \
  -framework CoreVideo -framework CoreMedia -o build/avc/player
codesign -s - -f build/avc/player
ffmpeg -f lavfi -i testsrc2=size=1280x720:rate=30:duration=6 -an -c:v libx264 \
  -profile:v high -pix_fmt yuv420p -bf 3 -g 90 -sc_threshold 0 -movflags +faststart build/avc/film.mp4
```

Place the executable at `/usr/local/bin/player` and the movie at
`/usr/local/film.mp4` in the test guest. Use a one-boot launchd job as in
[scripts/test-audio.sh](../../scripts/test-audio.sh), with `UserName` set to
`mobile`, `RunAtLoad` true, `ProgramArguments` containing only
`/usr/local/bin/player` and stdout redirected to `/private/var/tmp/player.log`.
Restore the original job cache after the test. Keep the Android listener and
the guest under the same app UID. A standalone `scripts/run.sh` process lacks
the booted media services.

The program attaches AVPlayerItemVideoOutput, starts playback, checks the
first and last timestamps, and requires changing pictures and a stopped clock
near the duration. For each observed frame it prints the display PTS and the
32-bit FNV-1a hash of the visible Y plane. The player polls, so a delayed
reader can miss frames. Check coverage separately. For this 180-frame clip,
compare a complete run against the reference in display order:

```sh
ffmpeg -v error -i build/avc/film.mp4 -vf extractplanes=y -fps_mode passthrough \
  -f rawvideo - | python3 -c '
import sys
for i in range(180):
    y = sys.stdin.buffer.read(1280 * 720)
    assert len(y) == 1280 * 720
    h = 2166136261
    for b in y:
        h = ((h ^ b) * 16777619) & 0xffffffff
    print("pts=%.4f y=%08x" % (i / 30, h))
' > build/avc/reference
grep '^frame=' build/avc/player.log | cut -d' ' -f3,4 | tr -d '\r' | diff -u build/avc/reference -
```

### Range and reconnection checks

For a full-range source, generate a clip with black and white patches plus
a moving edge. Replace the movie in the disposable guest and repeat the test:

```sh
ffmpeg -f lavfi -i "nullsrc=s=320x192:r=24:d=6,geq=lum='if(between(Y,80,110),if(lt(X,N*2+16),180,70),if(lt(X,160),0,255))':cb='128':cr='128',setrange=full" \
  -an -c:v libx264 -bf 0 -g 48 -pix_fmt yuv420p -color_range pc -crf 14 -movflags +faststart build/avc/full.mp4
```

For this clip use 144 frames at 24 fps, 320×192. Map each reference Y sample
`b` to `round(16 + b * 219 / 255)` before hashing. The source spans 0–255.
The guest requests video range (16–235). The link also maps full-range
chroma to 16–240. Limited or unspecified decoder output passes through.

When the Android app process exits while the guest stays up, the next app
process reads the running boot's `avc.enabled` marker and reopens the listener.
Check with a new playback session after reattaching to that panel. Editing
`ikernel.args` should only affect the next boot. Starting a guest with the
flag removed clears the marker. An in-flight decode cannot survive losing
its Android codec.

## How it works and where it stops

* The existing process-local probe observes decoder registration in
  `videocodecd`. It substitutes the factory only for the matching `avc1`
  registration and then retires. The cache fingerprint, executable mappings
  and expected factory address guard the version-specific ABI. The registration
  point and resolver are guest exports. The factory argument was observed at
  registration. No on-disk firmware changes are made. Explicit debugger probes
  and pokes take priority.
* The factory uses the guest's CoreMedia object and VideoToolbox decoder
  interfaces (see [WebKit r268805](https://www.mail-archive.com/webkit-changes@lists.webkit.org/msg163548.html)).
  Missing symbols, an absent listener or a busy slot at creation leave the
  original factory in charge. A configuration or decoding failure after that
  point is returned to VideoToolbox. There is no seamless mid-stream fallback.
* One same-UID client at a time. The listener sends a one-byte admission
  acknowledgement. The IAV1 stream uses big-endian 32-bit words. The header
  gives magic, width, height and two length-prefixed parameter sets. After a
  zero status, each request sends size, tag and Annex B bytes. Zero size drains
  the decoder. Each reply has zero or more tagged NV12 pictures and a zero
  terminator. Tags tie reordered output to the correct guest frame tokens.
* Intended for fixed-size, even, 8-bit 4:2:0 AVC with a single SPS/PPS pair and
  four-byte NAL lengths. The path copies pixels to the guest's 420v pool.
  It supports an initial preview drain and a fresh IDR after a seek. It does
  not retain an arbitrary GOP across drains. A pause over five minutes can
  end the connection. HEVC, HDR, protected content, audio sync and compositor
  behavior are outside this test.
