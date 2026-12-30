# Playback lifecycle integration tests

Shared by `app/gstreamer`, `app/ffmpeg`, and `app/mse` (`*PlaybackTest` + `PlaybackLifecycleHarness`).
Each case drives the **production** `Playback` implementation (same code as the release fat jar).

Wall-clock delays below are intentional — they mimic a user who watches for a bit,
then changes mode — not “as fast as the JVM can push buffers”.

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant Phone as Phone / sender
    participant App as Playback (GST or FFmpeg)

    Note over User,App: Case A — Mirror smoke (~2s video)
    User->>Phone: Start screen mirroring
    Phone->>App: onVideoFormat + H264 AUs (~60 frames @ 33ms)
    App-->>User: Fullscreen / sink playing
    Phone->>App: onVideoSrcDisconnect
    App-->>User: Pipeline / ffplay stopped

    Note over User,App: Case B — Reconnect (drop + mirror again)
    Phone->>App: onVideoFormat + ~1s video
    Phone->>App: disconnect
    Phone->>App: onVideoFormat + ~1s video again
    App-->>User: Second session still alive

    Note over User,App: Case C — Mirror + audio + volume
    Phone->>App: onVideoFormat (picture)
    Phone->>App: onAudioFormat(AAC-LC) + AUs (~0.8s)
    Phone->>App: onVolume(0.35→0→1)
    Note right of App: Video thread and audio feed overlap
    Phone->>App: disconnect audio + video

    Note over User,App: Case D — Hybrid YouTube-style round-trip
    Phone->>App: Mirror ~0.7s then disconnect
    Phone->>App: onPlaylist(local mediadata.m3u8)
    App-->>Phone: onPresented (first picture)
    Note right of App: Watch until position ≥ 0.3s
    Phone->>App: onPause (~0.7s hold)
    Note right of App: Position must stay put
    Phone->>App: onResume (position advances)
    Phone->>App: onSeek(+~1.5s)
    Phone->>App: onPlaylistRemoved
    Phone->>App: Mirror again ~0.7s
    App-->>User: Back on mirror sink

    Note over User,App: Case E — Audio-only (Music)
    Phone->>App: onAudioFormat(AAC-LC) + AUs + volume
    Phone->>App: onAudioSrcDisconnect

    Note over User,App: Case F — Audio reconnect while mirroring
    Phone->>App: Mirror + audio
    Phone->>App: onAudioSrcDisconnect (picture stays)
    Phone->>App: onAudioFormat + AUs again

    Note over User,App: Case G/H — Volume clamp + idempotent disconnect
    Phone->>App: onVolume(-0.5→1.5→0.25)
    Phone->>App: disconnect ×2 (no throw)

    Note over User,App: Case I — HLS volume + mid-play stop → mirror
    Phone->>App: onPlaylist + volume while clock moves
    Phone->>App: onPlaylistRemoved (hold last frame, then idle)
    Phone->>App: Mirror again

    Note over User,App: Case J — Mirror tears active HLS
    Phone->>App: onPlaylist (playing)
    Phone->>App: onVideoFormat (HLS stops after the mirror grace)

    Note over User,App: Case L — YouTube app closes, then remirror
    Phone->>App: Mirror, then onPlaylist (playing)
    Phone->>App: onHlsClientDisconnected (hold last frame)
    Phone->>App: onVideoFormat + GOP during hold, then P-frames
    App-->>User: Decoded mirror picture after the hold grace

    Note over User,App: Case M — In-app YouTube close, then remirror
    Phone->>App: onPlaylistRemoved / /stop
    Phone->>App: onVideoFormat + GOP, then P-frames
    App-->>User: Decoded mirror picture

    Note over User,App: Case N — Ad → content item change
    Phone->>App: playlistRemove, brief mirror flash, next playlist
    App-->>User: Next HLS picture; brief mirror does not stick

    Note over User,App: Case O — Rapid next/prev
    Phone->>App: item A → remove → B → remove → C
    App-->>User: Each item presents

    Note over User,App: Case P — YouTube closes, no remirror
    Phone->>App: onHlsClientDisconnected
    App-->>User: Hold clears; no stuck last frame

    Note over User,App: Case Q — Open/close YouTube twice
    Phone->>App: HLS → remirror → HLS → remirror
    App-->>User: Second remirror still paints

    Note over User,App: Case R — Mirror → Music → mirror
    Phone->>App: video disconnect, ALAC/AAC, then mirror again

    Note over User,App: Case S — YouTube → Music → mirror
    Phone->>App: playlistRemove, Music, then mirror

    Note over User,App: Case T — Pause/seek, close, remirror
    Phone->>App: onPause, onSeek, playlistRemove, remirror

    Note over User,App: Case K — Multi-segment VOD HLS
    Phone->>App: onPlaylist(segmented mediadata.m3u8)
    App-->>Phone: duration matches EXTINF sum
    Note right of App: Position tracks wall clock for ~4s
```

## Timing cheat-sheet

| Step | Approx. real time | How the test does it |
|------|-------------------|----------------------|
| Mirror watch | ~4 s | `WATCH_FRAMES` whole NALs @ 33 ms, fixture looped |
| AAC / ALAC / AAC-ELD | ~4 s | complete AUs from a ~5 s 440 Hz fixture |
| Pause hold | ~2 s | `Thread.sleep` after `onPause` |
| HLS hold | ~3 s | last frame stays up after `onPlaylistRemoved` |
| Remirror after hold | ~3.5 s GOP + P-frames | commit must decode; P-frames alone are not a picture |
| HLS watch | up to ~25 s | wait until `position ≥ 3` |
| Segmented HLS | ~4 s wall | multi-segment m3u8; clock must advance with wall time |

CI-only knobs (not release `application.properties`): `airplay.*.hls.headless`,
`airplay.gst.appsink`, xvfb / Pulse null sink on the runner.
