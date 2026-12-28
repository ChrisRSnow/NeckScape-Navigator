<img src="icons/neckscape.png" width="160" align="right" alt="NeckScape-Navigator logo: a ship's wheel with guitar necks for spokes">

# NeckScape-Navigator

A landscape of the guitar neck, and a way to navigate it (yes, the name is a nod to Netscape Navigator).

Maps scales, arpeggios and chords onto a guitar fretboard, and shows them as
standard notation or tab — Android app plus Windows, macOS and Linux desktop
apps built from the same code.

- **Level** — Beginner (major and minor scales, chords and arpeggios, plus the
  two pentatonics), Intermediate (adds extended chords — 6ths, 7ths, 9ths,
  11ths, 13ths, sus, dim, aug — and the modes, blues, harmonic and melodic
  minor) or Advanced (everything). The pickers only offer what the level
  allows; switching level swaps in the nearest thing it does offer. The app
  always opens at Beginner.

- **Scale view** — pick a root and a scale family, then any mode of it (101
  scales). Notes are coloured by degree and numbered in playing order; the
  diatonic triads/sevenths sit underneath (tap one to jump to it — the scale
  follows, so Dm from C Ionian becomes D Dorian).
- **CAGED** (Intermediate and Advanced, standard tuning) — the five shapes marked
  up the neck for any scale, arpeggio or chord, major or minor; pick one to see that
  position, with its chord shape ringed (or played, in Chord view, with ‹ › stepping
  C → A → G → E → D up the neck). Score, tab, PDF and playback follow the position.
  Each chord shape has a cloud drawn round it in its shape's colour; tap a shape's band
  above the neck to hear it strummed. At Advanced,
  tapping a chord of the key (ii Dm, vii B° …) shows that chord's CAGED shapes over
  the scale; diminished and augmented shapes move the fifths of the minor and major ones.
- **Arpeggio view** — the chord's tones across the neck, numbered and played
  up and down like a scale (shares the chord with Chord view).
- **Chord view** — 106 chord types. Every chord tone on the neck, then step
  through playable shapes (‹ ›) generated for the current tuning.
- **Note view** — pick a note and see every place it falls on the neck, in any
  tuning, each labelled with its octave (C3, C4 …). Opens on the whole neck; ▶
  plays one of each octave up and back down.
- Switching views keeps them related: C Ionian ⇄ C, C Dorian ⇄ Cm, Cm7 → C Aeolian.
- **Fret range** and **string range** sliders limit what's shown (and which
  chord shapes are offered) — e.g. frets 5–8 shows one box pattern.
- **Tuner** — the tuning-fork button listens through the microphone and tunes to
  whatever tuning is selected: the string is found automatically (or tap one to
  lock it and hear its note), a needle shows the cents, and each string is ticked
  once it holds in tune. On Android the screen stays on while it's open, and the
  tuner shows over the lock screen. It also tunes violin, cello and double bass, and the
  concert pitch can move from A = 440 Hz (415–466 in tenths of a hertz, with 415, 432,
  442 and 443 a tap away; in Settings too), which retunes playback to match. *Listen*,
  in the tuner, sets it from any note played on another instrument, such as a piano
  (`theory/PitchMatch.kt`). Pitch detection
  matches the harmonic series in a Hann-windowed FFT (a longer frame for the
  low instruments), places each partial by its phase change between two frames,
  and fits a stiff string's f0 and inharmonicity to up to 40 partials, so a weak
  or missing fundamental (a phone microphone on a low E or a bass string) still
  reads true, and a bright low string doesn't read sharp. The partials are
  followed up the series a harmonic at a time, so a very stiff string (a
  mandolin's fretted at the 12th, its 4th partial already 3 % sharp) reads true
  too; the reading is the first partial, the pitch heard. Fundamentals are also
  found from the spacing of the partials, so a pluck's bright start isn't read
  an octave up, and a partial off the string's curve (room rumble where the
  fundamental should be) is left out of the fit. A fundamental that only has
  partials on every 2nd, 3rd… harmonic (the rest a body resonance or a string
  ringing along) is the note that many times higher, and a frame the pluck has
  only just reached is skipped rather than read an octave down. Its gate follows the
  room's noise floor, measured a third of an octave at a time so that a phone's
  room rumble isn't taken for partials, and the quiet unprocessed microphone (the
  bottom one, on a phone with several) is heard; it listens no lower than a
  tritone under the lowest string. A sound no louder than the room can carry on
  the note shown but not start or change one, so the room's hum doesn't show
  between notes or as a note dies away (a tone already sounding when the tuner
  opens waits for a pluck). On the low instruments a shorter frame follows a
  note once the long one has found it, so a string being turned reads as quickly
  as a guitar's. How fast the pitch is moving is measured too, from how each partial's
  phase bends within a frame, so while a string is turned the needle shows where it is
  now, not where it was a tenth of a second ago (`theory/PitchSpeed.kt`,
  `theory/TurningString.kt`). Outlier rejection and a median keep the needle steady, a new
  pluck takes over as soon as two readings agree, and the reading is dimmed until it
  settles. A string still ringing doesn't get in the next one's way: two a fourth or a
  fifth apart share a harmonic series (a guitar's open B and E together can read as
  its low E), so what was sounding before each new note is kept, and left out unless
  that string is plucked again (`theory/RingingStrings.kt`). A string plucked an octave
  or a twelfth over one still ringing shares all its harmonics with it: it's told apart
  as only those get louder, where the ringing string's others fade. And as a note dies away its
  odd harmonics often go first, leaving what looks like the note an octave up: one read
  steadily is kept until a pluck, a louder sound or a stopped string says another was
  played (`theory/HeldNote.kt`). A second
  opinion comes from [SwiftF0](https://github.com/lars76/swift-f0), a small
  pitch network ported to plain Kotlin (`theory/SwiftF0.kt`, weights in
  `app/src/main/resources`, written by `tools/swiftf0_export.py`): too coarse to
  tune by, but where it's sure of a different note the reading is held back,
  which removes up to a third of the wrong readings. It's
  scored on about 3,000 recorded plucked notes (see *Tuner corpus* below).
  Under *Microphone* in the tuner, a sensitivity slider sets how far a sound
  must stand over the room's noise to count as a note (30 dB usually: lower
  hears quieter notes, higher ignores more of a noisy room), beside how far the
  loudest sound stands right now. Between notes the tuner always measures the
  room's steady tones (mains hum, a fan, a light's buzz: peaks that hold their
  pitch and level for about a second) and lists them; *Ignore the room's steady
  tones*, on unless switched off, leaves them out of what it reads, unless a
  string is 6 dB louder at the same pitch. In the debug build, *Record the
  microphone* saves what the tuner hears as a WAV file (32-bit float, up to 10
  minutes) when it's switched off, for testing the tuner on a room's own noise.
  Under the needle is a true phase strobe: the sound's phase against a
  reference at the target note, standing still when in tune and drifting right when
  sharp, left when flat, as fast for a cent on every string. The note band follows the
  first partial when it's heard clearly, and otherwise fits the first eight partials
  where the string's stiffness puts them; thinner bands show the 2nd and 4th partials
  against exact octaves. Bands fade and blur as they're heard less clearly.
  *Sweeter tuning offsets* move each string's target by tenths of a cent, per
  instrument type (guitar, bass, or the bowed instrument picked from the *Instrument*
  menu), for the needle and the strobe; *Save as…* keeps a set under a name, and the
  presets menu switches between them. Under *Microphone*, a calibration file (frequency and dB
  pairs, as REW or a measurement microphone's maker gives it) can be loaded: the
  tuner lifts what the microphone hears weakly, up to 20 dB, so partials at different
  pitches compare as they sound, without moving the pitch it reads
  (`theory/MicResponse.kt`). On a phone held upright the strobe's bands are deeper.
- **Sound** — tap any fret to hear it; ▶ Play runs the scale up and down in the
  numbered order (tempo slider, 40–240 BPM), or strums the chord. A ring shows
  the note(s) sounding. Stepping to a shape strums it.
- **Fretboard / Score / Tab** — the same notes as a neck diagram, in standard
  notation (treble clef 8vb for guitar, bass clef for bass, at pitch for
  ukulele; accidentals rather than a key signature, so every scale works) or as
  tab. Score and tab light up the note that's sounding; in Chord view they show
  every shape, with the selected one highlighted.
- **Ask your AI** — Claude Code, Codex or any MCP client can push chords,
  progressions, scales and tabs into the running app (desktop, or a phone over
  adb), read back what's showing, and find tabs in your own library. Pushed
  content is labelled ("AI-generated — check by ear") and every push can be
  undone. See [docs/ai-integration-spec.md](docs/ai-integration-spec.md) and
  [mcp/README.md](mcp/README.md).
- **Open** Guitar Pro (.gp3/.gp4/.gp5/.gp), MusicXML (.musicxml/.mxl), MIDI,
  plain-text tab or ChordPro files (chords kept, lyrics dropped) into the Song
  view: bars or measures to step through, score, tab and playback.
- **MIDI** export of whatever's showing — scale, arpeggio, chord shapes,
  progression or tab — from the Save menu.
- **PDF** — saves the current view, or the neck, chord boxes, score and tab on
  one handout. Vector output from a small built-in PDF writer, identical on
  every platform; Android saves through the system document picker.
- **Sounds** — acoustic, finger-picked classical (nylon), overdriven electric and piano,
  all synthesised in plain Kotlin (no samples); pick one beside the
  tempo slider (or ask your AI: `playback` takes a `sound`).
- 11 preset tunings (guitar, 7-string, bass, ukulele) plus per-string custom
  tuning; notes or interval labels; 12–24 frets; left-handed mode.

## Build

```sh
# Android (Android Studio's bundled JDK is enough)
export JAVA_HOME=/snap/android-studio/current/jbr
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Desktop — needs a JDK with jpackage (Temurin 21 in ~/.jdks)
export JAVA_HOME=~/.jdks/jdk-21.0.13+9
./gradlew :desktop:run              # run it
./gradlew :desktop:test             # renders the screen to desktop/build/snapshots/*.png
tools/package_desktop.sh            # → desktop/build/dist/ (.deb, Linux tar.gz, Windows zip, macOS .app zips; TARGETS="linux windows" for some)
tools/make_video.sh                 # → desktop/build/neckscape-features.mp4 (feature tour)
tools/install_mcp.sh                # MCP server for AI assistants (see mcp/README.md)
```

The feature-tour video is scripted in `desktop/src/test/.../FeatureVideo.kt`:
it drives the real screen through each scene, renders frames headlessly, and
builds the soundtrack with the app's own synth — edit the script and re-run to
update it after UI changes. The voice-over text is `tools/narration.txt`
(one line per scene; scenes wait for their line), voiced offline by
[Piper](https://github.com/OHF-Voice/piper1-gpl) with the `en_GB-cori-high`
voice (trained on public-domain LibriVox recordings). Piper lives in
`~/.local/share/piper` (`python3 -m venv venv && venv/bin/pip install piper-tts`,
voice from `huggingface.co/rhasspy/piper-voices`).

The Windows zip is assembled on Linux (jpackage can only make Windows
installers on Windows): app jar with Windows natives + Temurin JRE + `NeckScape.bat`.
To build a real `.msi`, run `gradlew :desktop:packageMsi` on a Windows machine.
The macOS zips (Apple silicon and Intel) hold an unsigned `NeckScape.app` built
the same way — jar with macOS natives + Temurin macOS JRE + a launcher script.
First launch needs right-click → Open (see the README.txt inside). For a signed
`.dmg`, run `gradlew :desktop:packageDmg` on a Mac with a Developer ID.

AGP 9.4 (built-in Kotlin, so no `kotlin.android` plugin) · Kotlin 2.4 ·
Compose BOM 2026.09 (Android) / Compose Multiplatform 1.12 (desktop) ·
compileSdk 37 · minSdk 26.

### Tuner corpus

`CorpusTest` scores the tuner on real plucked notes from public recordings,
each note's pitch measured offline. The recordings aren't in the repo (a few GB,
each set under its own licence: IDMT's are non-commercial), so it's opt-in:

```sh
CORPUS=~/projects/android/neckscape-corpus     # anywhere outside the repo
python3 -m venv $CORPUS/.venv && $CORPUS/.venv/bin/pip install numpy scipy
# Downloads into $CORPUS/raw: iowa/ from theremin.music.uiowa.edu/MIS.html
# (guitar, and double bass, cello, viola and violin pizzicato, mono files) and
# idmt/ from Zenodo (IDMT-SMT-BASS.zip, record 7188892; IDMT-SMT-GUITAR_V2.zip,
# record 7544110). Room noise from a phone's microphone, as float32 little-endian
# mono at 44.1 kHz, goes in $CORPUS/noise-8pro.f32.
$CORPUS/.venv/bin/python -I tools/tuner_corpus.py $CORPUS     # → $CORPUS/prepared (needs ffmpeg)
./gradlew :app:testDebugUnitTest --tests '*CorpusTest*' --rerun -Pneckscape.corpus=$CORPUS
```

`tools/tuner_corpus.py` splits the recordings into single notes and measures
each one two independent ways (the phase slope of each partial, and a long
zero-padded FFT), dropping notes where they disagree by more than 3 cents.
Every note is labelled from its measured pitch: the recordings' own labels are
only note names, the players aren't exactly in tune, and some are wrong. A
note's pitch is a band: from its upper partials' stiff-string series to where its
two lowest partials put it, which a guitar's or cello's body pulls a few cents
off. A band wider than 10 cents marks a note as ambiguous. The test runs every
note through a fresh `PitchTracker` as recorded, then as a phone hears it (bass
rolled off below 100 Hz, over the phone's own room noise, at −35 and −50 dBFS).
It reports, per instrument, the readings within 3 and 10 cents, the wrong notes,
blanks, wrong readings in the first moments of a pluck, and the time to settle.
Results go in `$CORPUS/results/`. Notes are split 70/30 into `dev` and
`check`: tune on `dev`, and check that `check` agrees. `-Pneckscape.corpus.noise=<file>`
puts the phone conditions in another room (a WAV saved by the debug build's
*Record the microphone*, or float32 like `noise-8pro.f32`),
`-Pneckscape.corpus.sensitivity=<dB>` scores another sensitivity,
`-Pneckscape.corpus.lead=<s>` gives each note that many seconds of its room
first (time to learn the room's steady tones), and
`-Pneckscape.corpus.roomtones=ignore` switches on ignoring them.
`-Pneckscape.corpus.strobe=<cents>` scores the strobe instead (`results/strobe.txt`):
over half-second windows, the pitch the note band's drift says against the pitch
measured there, beside the 1st partial's band and the needle.
`-Pneckscape.corpus.repluck=<s>` scores what's played while a note still rings
(`results/repluck.txt`), that long after its pluck: the next string, the first one
again over it, an octave up or down on the same string, an octave or a twelfth over it,
an octave under it, the same string again, a retuned string, a peg being turned and more (`-Pneckscape.corpus.kinds=<name,…>` picks among
them), with a list of the notes that read wrong.
`-Pneckscape.corpus.every=<n>` takes every nth note only, and `.notes=<text,…>`
those with any of these in their name, for a quick look.

### Testing on a phone

`tools/phone_run.py` plays corpus notes over the computer's speakers to the
debug build on a phone connected over adb, then scores both what the app showed
and what its microphone heard:

```sh
$CORPUS/.venv/bin/python -I tools/phone_run.py make $CORPUS run1 --per-group 30   # → $CORPUS/runs/run1/play.wav
# open the tuner in the debug build (com.crsnow.neckscape.debug), the phone by the speakers
$CORPUS/.venv/bin/python -I tools/phone_run.py play $CORPUS run1 --system-volume 1.0
./gradlew :app:testDebugUnitTest --tests '*CorpusTest*' --rerun -Pneckscape.corpus=$CORPUS/runs/run1
```

The debug build logs every analysis to logcat (tag `NeckScapeTuner`) and, while
a file `files/record-mic` exists, saves what the microphone hears
(`AndroidTunerLog`). A chirp at each end lines the recording up with what was
played. The test then scores `live`, the app's own readings (for the instrument
the tuner was set to), and `as-heard`, each recorded note replayed through the
tracker set for its own instrument: one recording scores every later change to
the detector. Laptop speakers play little below 150 Hz, so the low notes arrive
without their fundamental. In the debug build, `files/mic-source` (unprocessed,
voice_recognition, mic or camcorder) and `files/mic-device` (bottom, back) pick
the microphone, for comparing them.

## Layout

| Path | What |
|---|---|
| `app/.../theory/` | Plain Kotlin, no Android — all unit-tested in `TheoryTest` |
| `theory/Note.kt`, `Interval.kt` | Spelled notes (D♭ major's third is F, not E♯) and intervals |
| `theory/Scales.kt`, `Chords.kt` | Curated lists (modes generated by rotation) + tonal extras |
| `theory/TonalData.kt` | **Generated** — tonal's chord/scale dictionaries |
| `theory/Voicings.kt` | Brute-force shape finder (4-fret window, ≤4 fingers, root in bass) |
| `theory/PlayingOrder.kt` | Note numbering: up the strings, handing over as soon as the next string can |
| `theory/Harmony.kt` | Diatonic chords, home chord of a scale, best scale for a chord |
| `theory/PluckSynth.kt` | Karplus–Strong plucked-string synth (pure Kotlin) |
| `theory/Levels.kt` | Beginner / Intermediate / Advanced: what each level offers |
| `app/.../notation/` | Plain Kotlin: engraver (score, tab, neck, chord boxes), drawing model, PDF writer — **shared with desktop** |
| `notation/Glyphs.kt` | **Generated** by `tools/gen_glyphs.py` — Bravura music symbols + DejaVu Sans letters as vector outlines |
| `app/.../ui/` | Compose screen, fretboard canvas, ViewModel — **shared with desktop** |
| `ui/TunerEngine.kt` | The tuner's orchestration: microphone → tracker and strobe on the mic's thread, readings published as state; `Tuner.kt` only draws them |
| `ui/TunerSettings.kt` | `TunerSettingsRepository`: the tuner's saved settings (concert pitch, sensitivity, room tones, sweeter tuning offsets and their presets, the microphone response file) over the platform's `SettingsStore`; the ViewModel loads and saves through it |
| `app/.../` (root) | Android-only: `MainActivity`, theme, `AndroidAudioOutput` |
| `desktop/` | Compiles `theory/`, `notation/` and `ui/` directly; adds `Main.kt`, `JvmAudioInput` and `JvmAudioOutput` |

Keep `ui/` free of `android.*` imports — the desktop build compiles it too.

## Design

One brand look everywhere (`ui/Theme.kt`): the logo's teal and cyan with lime
accents, light and dark schemes, Inter type, soft rounded shapes. The layout
adapts to the window: a fixed controls sidebar beside the neck/score on desktops,
tablets and phones in landscape (slimmer bars and a compact neck when the screen
is short); one column on phones, the neck in the first screenful. A transport bar
(Play/Stop, tempo, sound) runs along the bottom. Desktop builds add scroll bars
where content overflows.

## Notation and PDFs

Score, tab and PDFs are drawn from one vector model (`notation/Sheet.kt`): lines,
circles and filled outlines, with text and music symbols as glyph outlines, so
the screen and the PDF match exactly and the PDF needs no fonts. To change the
glyph set, edit `tools/gen_glyphs.py` and run it with fontTools against
`Bravura.otf` and the DejaVu Sans TTFs (usage in the script).

## Logo

`tools/make_icons.py` draws it (a ship's wheel whose spokes are guitar necks, six-in-line
and three-a-side headstocks alternating) and writes every platform's icon: Android
adaptive layers (with a monochrome layer for themed icons), `.ico`, `.icns` and `.png`.

## Licences

NeckScape-Navigator is MIT licensed ([LICENSE](LICENSE)). Third-party material — see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md): tonal (MIT), Bravura (SIL
OFL 1.1), DejaVu Sans (Bitstream Vera licence), SwiftF0 model weights (MIT), Compose/Kotlin (Apache 2.0),
bundled Temurin runtime (GPLv2 + Classpath Exception).

Guitar Pro (Arobas Music), MusicXML (MakeMusic, Inc.) and MIDI (AMEI and the MIDI
Manufacturers Association) are trademarks of their owners, named here only to
describe the file formats NeckScape-Navigator reads and writes. NeckScape-Navigator
isn't affiliated with or endorsed by them.

## Extending the dictionaries

Add to the curated lists in `Scales.kt` / `Chords.kt` by hand. Anything in
[tonal](https://github.com/tonaljs/tonal) (MIT, © 2015 danigb) that the curated
lists don't already cover appears under **More (tonal dictionary)**; refresh it
with `tools/import_tonal.py`. Curated entries always win on duplicates.

## Ideas / next steps

- Persist settings (DataStore / desktop prefs) — currently reset on restart.
- Key signatures and rhythms in the score; MusicXML export; tap a note in the score to hear it.
- Scale "position"/CAGED presets for the fret range; inversions toggle for shapes.
- Better voicing ranking (voice-leading, drop-2/3 shapes); compare
  [pcorey/chord](https://github.com/pcorey/chord) and [nschweitz/cg](https://github.com/nschweitz/cg).
- Richer sound: SoundFont playback as in [ScaleInKey](https://github.com/roge-rm/ScaleInKey) (MIT).
