# Audio fixtures for Playback integration tests

Committed binaries (do not generate on CI runners). Each clip is ~5 s of 440 Hz
stereo so a watch does not have to loop a 1 s file.

| File | Format | Use |
|------|--------|-----|
| `sine-44100-aac-lc.adts` | AAC-LC ADTS | Mirror + Music AAC path |
| `sine-44100-alac.lp` | `u32 BE` length + raw ALAC AU | Music ALAC |
| `sine-44100-aac-eld.lp` | `u32 BE` length + raw AAC-ELD AU | AAC-ELD; ASC must be `f8e85000` (480 samples) |
| `sine-44100-alac.caf` / `sine-44100-aac-eld.caf` | Source CAF (regen only) | Rebuild `.lp` |

`afconvert -d aace` writes ASC `f8e84000` (512-sample ELD). Production players
open `f8e85000`. Encode ELD with 480 frames/packet so the cookie matches.

## Regenerate (macOS)

```bash
TMP=$(mktemp -d)
DUR=5
ffmpeg -y -f lavfi -i "sine=frequency=440:duration=${DUR}:sample_rate=44100" -ac 2 \
  -c:a aac -ar 44100 -b:a 128k -f adts sine-44100-aac-lc.adts
ffmpeg -y -f lavfi -i "sine=frequency=440:duration=${DUR}:sample_rate=44100" -ac 2 \
  -c:a alac -ar 44100 sine-44100-alac.caf
ffmpeg -y -f lavfi -i "sine=frequency=440:duration=${DUR}:sample_rate=44100" -ac 2 sine.wav
# AAC-ELD, 480 samples/packet → ASC f8e85000 (see ExtAudioFile / kAudioFormatMPEG4AAC_ELD).
# Then split CAF packets → length-prefixed .lp (u32be + payload per AU).
```
