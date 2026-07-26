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

## Recognising songs by ear

rAIdio does not trust what a station says it is playing — most stations
publish nothing, and plenty publish their own advertising. Instead it
**captures a few seconds of the live stream and fingerprints the actual
audio** through [audd.io](https://audd.io), getting back artist, title and
genre. That is how it names songs on stations that broadcast no metadata
at all, which is the majority of Greek FM.

- ICY text is still used when it looks like a real song credit
  ("Artist - Title") — it is instant and free. A bare line of text is
  treated as station promo and the ear settles it instead.
- Recognition takes about 2–3 seconds end to end and is fast enough to
  run inside the greedy scan; the scanner waits for the fingerprint
  before judging a station.
- Genres from the match feed straight into the taste model, weighted
  double, so it learns *what kind of music* you like rather than just
  which stations.
- Tap **"name this song by ear"** to force a match at any time.

**What leaves the phone:** a ~7 second clip of the radio stream, sent to
audd.io to be matched. Nothing else — no location, no identifiers, no
listening history. It can be switched off entirely in settings, in which
case the app falls back to station text only.

### Keeping it free

No key is needed: the app uses audd.io's shared demo token. That pool is
capped globally, so under load some requests come back with error 901
(measured: 14 of 16 succeeded in a burst). Signing up gives you 300 free
requests, then it is paid — so the tuner is built to ask as rarely as it
can:

- **Remembers each station for 3 minutes.** A song lasts that long, so
  re-tuning or re-scanning reuses the answer for free.
- **Budget of 12 fingerprints per scan pass**, not one per station. A
  60-station sweep can no longer burn 60 requests.
- **Skips hopeless stations.** Once it has learned your taste, a station
  the weights already rule out is passed over without spending a match.
- **ICY text wins when it's a real credit** — free and instant.

In practice a cold scan spends one or two requests, because it locks onto
the first thing it can name and asks you to teach it.

## What it does

- **Greedy scan** — press *scan* and it tries stations in order of your
  predicted taste (best guess first). It listens to each one just long
  enough to catch the "now playing" metadata, scores it, and **stops at the
  first station that clears your pickiness threshold** — good enough beats
  perfect, which keeps the scan fast. If nothing clears the bar on a full
  pass, it settles for the best thing it heard.
- **Learns from feedback** — ♥ / ✕ move per-feature weights along the
  logistic gradient in a tiny on-device model. Telling it a pick was wrong
  (✕) makes it learn *and* immediately resume scanning, skipping that
  station.
- **Moves on by itself.** When the song ends and the next one isn't to
  your taste, the tuner leaves and hunts again — but only once it has
  been taught enough to have an opinion (3 verdicts), only on a clear
  miss, and at most once a minute so the dial isn't twitchy. Tune by hand
  or hold a station and it stays: that choice was yours, not its.

### Why it doesn't get stuck on one station

A station and its blurb tags describe *everything* it ever plays, so they
are treated as a **prior** — a hunch before the music starts. The song's
own genre and artist are the **evidence**. Once the song is known the
prior is scaled down to a quarter, which is what stops two likes on one
station from pinning the tuner there and scoring its adverts as
favourites.

Tuned against that exact failure. After 30 likes on one station:

| situation | score | behaviour |
|---|---|---|
| the loved song again | 0.98 | stays |
| an advert on that same station | 0.52 | leaves |
| a genre you never endorsed, same station | 0.52 | leaves |
| your loved genre on a **different** station | 0.98 | finds it |
| an unknown news station | 0.50 | leaves |

Learning rates and caps differ per evidence kind — station and tag weights
are held to ±0.6 and learn slowly, artist and genre reach ±4. Because
updates follow the gradient, a verdict the model already agrees with
barely moves anything, so nothing runs away.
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
