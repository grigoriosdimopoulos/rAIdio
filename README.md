# rAIdio

A handmade-looking Android radio set that hunts for music you like.

Phones don't let apps touch the FM tuner chip, so rAIdio maps live
internet streams onto a classic FM dial (87.5–108 MHz) and treats them
like stations on the band. There are two bands:

- **world** — 26 curated streams (SomaFM, Radio Paradise) shipped in
  `assets/stations.json`.
- **local** — the most-listened stations *around you*, fetched from the
  open [radio-browser.info](https://www.radio-browser.info) directory.
  The region comes from your SIM / network country automatically, or you
  can type a country code or city in settings. Stations that carry their
  real FM frequency in their name (e.g. "SKAI 100.3") are pinned to that
  exact spot on the dial; the rest get free slots. The list is cached
  on-device and can be refetched from settings.

## What it does

- **Greedy scan** — press *scan* and it tries stations in order of your
  predicted taste (best guess first). It listens to each one just long
  enough to catch the "now playing" metadata, scores it, and **stops at the
  first station that clears your pickiness threshold** — good enough beats
  perfect, which keeps the scan fast. If nothing clears the bar on a full
  pass, it settles for the best thing it heard.
- **Learns from feedback** — ♥ / ✕ nudge per-feature weights (station,
  genre tags, artist, title words) in a tiny online logistic model stored
  on-device. Telling it a pick was wrong (✕) makes it learn *and*
  immediately resume scanning, skipping that station.
- **Manual tuning** — drag the hand-inked dial needle (it snaps to the
  nearest station) or step with ◀ / ▶.
- **One main screen** — big frequency readout, dial, station, now-playing
  box, live match percentage, status line.
- **Logbook screen** — pickiness & patience sliders, "forget my taste",
  and the full history of heard / liked / disliked songs. Tap any row to
  re-teach the tuner.

No analytics, no accounts, no cloud — taste weights and the song log are
plain JSON files in the app's private storage.

## Build

```
./gradlew assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

Requires JDK 17+ and the Android SDK (platform 34). min SDK 24 (Android 7).

## Station list

`app/src/main/assets/stations.json` — edit it to put your own stations on
the dial. Any Icecast/Shoutcast MP3/AAC stream with ICY metadata works.
