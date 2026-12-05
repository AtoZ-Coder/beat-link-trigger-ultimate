<p align="center">
  <img width="160" height="160" alt="Beat Link Trigger Ultimate icon" src="doc/modules/ROOT/images/BLTU-icon.png">
</p>

<h1 align="center">Beat Link Trigger Ultimate</h1>

<p align="center">
  <b>Show monitoring and live OSC for Pioneer DJ Link players.</b><br>
  Watch every CDJ on the network. Drive lights, video and visuals from what the DJ plays.
</p>

<p align="center">
  <a href="https://github.com/AtoZ-Coder/beat-link-trigger-ultimate/releases/tag/mac-test-build"><b>Download for Mac (Apple Silicon)</b></a>
  &nbsp;·&nbsp; <a href="#quick-start">Quick start</a>
  &nbsp;·&nbsp; <a href="#features">Features</a>
  &nbsp;·&nbsp; <a href="#troubleshooting">Troubleshooting</a>
  &nbsp;·&nbsp; <a href="doc/modules/ROOT/pages/README.adoc">User guide</a>
</p>

---

A show-performance fork of [Beat Link Trigger](https://github.com/Deep-Symmetry/beat-link-trigger) by [Deep Symmetry](https://deepsymmetry.org). It watches the players, never controls them, and runs fully offline on the local show network.

The Beat Link computer is the hub. The players feed it, and it sends triggers, commands, tempo and timecode to the rest of the rig.

```
  CDJ / XDJ players ──┐                      ┌──> grandMA3        (OSC)
  DJM-A9 (optional) ──┼──> Beat Link PC ─────┼──> Resolume        (OSC)
                      │   rules · tempo · MTC├──> Avolites Titan  (Web API)
  DJ phones (chat) <──┘                      ├──> TouchDesigner / any OSC
                                             └──> MTC to desks and DAWs
```

<p align="center">
  <img alt="Waveforms tab with two players in Test Mode" src="doc/modules/ROOT/images/readme/waveforms.png" width="900">
</p>

## Install

macOS on Apple Silicon.

1. Open the [mac-test-build release](https://github.com/AtoZ-Coder/beat-link-trigger-ultimate/releases/tag/mac-test-build) and download `Beat-Link-Trigger-Ultimate-<commit>-Apple-Silicon.pkg`.
2. Double-click it. macOS blocks it the first time, because the installer is not signed.
3. Open **System Settings > Privacy & Security**, scroll to the message about the installer, click **Open Anyway**, and run it.
   Terminal alternative: `xattr -d com.apple.quarantine ~/Downloads/Beat-Link-Trigger-Ultimate-*.pkg`
4. Launch **Beat Link Trigger Ultimate** from Applications. Allow **Local Network** access when macOS asks, or the app can't see your players.

Later builds: **Help > Check for Updates**. **About** shows the build you run.

> [!CAUTION]
> Don't run rekordbox on the same computer. Both compete for the same network ports.

## Quick start

1. **Cable it.** Players and the computer on one wired switch. No Wi-Fi on the DJ Link network.
2. **Launch.** The main window opens on **Waveforms**. Players appear within seconds. If not, see [Troubleshooting](#troubleshooting).
3. **Add targets.** Open **Tempo Out** (⌘3) and add your Resolume, grandMA3, Titan or OSC receiver. Press **Test**.
4. **Make rules.** Open **Triggers** (⌘2), press **+ House rule**, pick conditions and what to send.
5. **Rehearse.** No players at hand? Turn on **Test Mode** in **Settings** (⌘7) and run the whole show against simulated CDJs.
6. **Record.** Tick **Network > Record Session Log** before doors open.

## Features

### One tabbed window

Everything lives in one window, with a status bar for player state, master BPM, loaded rule set, MTC and the last OSC message sent.

| Tab | Shortcut | What it does |
|---|---|---|
| Waveforms | ⌘1 | One full-width row per player: title, artist, BPM, pitch, MASTER/SYNC, time played and remaining, scrolling waveform |
| Triggers | ⌘2 | No-code rules, plus classic OSC triggers |
| Tempo Out | ⌘3 | Master tempo to lighting and video software |
| Mixer | ⌘4 | DJM-A9 faders, trim, EQ and crossfader |
| Timecode | ⌘5 | MIDI timecode output |
| Log | ⌘6 | Live DJ Link network activity |
| Settings | ⌘7 | Theme, scaling, Test Mode |

Ctrl+Tab cycles tabs. **View > Move to Display** puts the window on a second screen. Every view zooms, resizes and maximizes.

### Waveforms and A9 mixer panel

- CDJ-3000 style three-band waveforms with a fixed center needle, beat and bar lines, 60 fps scrolling. Mouse wheel zooms.
- Rows share the height, so 2, 4 or 6 players fill the screen.
- The **A9** toggle shows a mixer-shaped panel beside the decks while DJM-A9 data arrives, over USB or through an [OpenWrt router bridge](doc/modules/ROOT/pages/MixerBridge.adoc).
- No A9? It says "MIDI info not available" and everything else keeps working. If the A9 is found but the knobs don't move, the panel tells you to check the mixer's **MIDI ON/OFF** button.

### Rules (no code)

<img alt="Rules in the Triggers tab" src="doc/modules/ROOT/images/readme/rules.png" width="900">

Each rule reads like a sentence: **WHEN** these conditions hold, **THEN** send this, **AT END** send that.

- Conditions: player (Any, Master, 1 to 4), title, artist, track ID, Playing, On-Air, tempo master, BPM range, time or bar position.
- **Hot cue triggers**: fire when a hot cue (A to H) or memory cue is reached or jumped onto.
- Also fire on a time, a bar, every N bars, track start or stop.
- Send OSC (numbers, text, or live BPM, title, artist, beat in bar), or fire and release Avolites playbacks.
- **House rules** always run. **DJ sets** load on top, per DJ. Export and import `.bltrules` files between computers.
- **Lock rules** for the show. Live ticks show which conditions hold right now. **Rule Log** lists the last 50 sends.

<img alt="Rule editor with a hot cue rule" src="doc/modules/ROOT/images/readme/rule-editor.png" width="480">

Guide: [Rules](doc/modules/ROOT/pages/Rules.adoc)

### Tempo Out

<img alt="Tempo Out tab with four targets" src="doc/modules/ROOT/images/readme/tempo-out.png" width="900">

Sends the master BPM to every target on each change.

| Target | Transport | Default port |
|---|---|---|
| Resolume | OSC | 7000 |
| grandMA3 | OSC command | 8000 |
| Avolites Titan | Web API | 4430 |
| TouchDesigner / any OSC | OSC, with beat messages | 7000 |

**Resync every N bars** sends Resolume's Resync on the downbeat, so the clip clock stays locked to the track. Guide: [Tempo Out](doc/modules/ROOT/pages/TempoOut.adoc)

### MIDI timecode out

MTC follows the master or a chosen player, at 24, 25 or 30 fps, with a start hour. Lighting desks, media servers and DAWs lock to the player's track position. Guide: [MIDI Timecode](doc/modules/ROOT/pages/MidiTimecode.adoc)

### Test Mode

<img alt="Test Mode in the Settings tab" src="doc/modules/ROOT/images/readme/test-mode.png" width="900">

**Settings > Test Mode** simulates CDJs when no real players are online. An amber bar marks the window while it runs. Triggers, rules and Tempo Out really send, so you can program and check the rig before the DJs arrive.

### Session Log

**Network > Record Session Log** writes a timestamped record of tracks, tempo, rule sends and connection health to `~/Documents/BLT Ultimate Logs`. Use it to find out what happened after a show.

### DJ Chat

<img align="right" alt="DJ Chat panel with QR code and room code" src="doc/modules/ROOT/images/readme/dj-chat.png" width="300">

**Network > DJ Chat** opens a chat between the booth and the DJs over the local network. DJs scan a QR code, or open the address and enter the 4-digit room code, on a phone or laptop. Messages show Delivered and Seen. Tick **Urgent** to flag a message. Quick replies are editable. **New code** makes a new room and disconnects old pages. A **Chat** button sits in the tab bar.

<br clear="right">

### Check for Updates

**Help > Check for Updates** is the only thing that goes online, and only when you pick it. It downloads the newest installer with progress, verifies it, and opens it.

### Built for the show

- **Fully offline.** No Internet needed at runtime. The user guide is built in.
- **Watch only.** Never sends commands to players. It can't load tracks or take tempo master.
- **Never disappears.** When all players drop off, windows stay open, the status bar shows "Players offline · reconnecting", and the app reconnects by itself.
- **No pop-ups mid-show.** Errors go to a problem counter in the status bar and the log.
- **OLED black theme.** Pure black backgrounds for dark booths. Green means playing, amber master or reconnecting, red a problem.
- **Track info guard.** Retries stalled track info loads and tells you why they stall.

## Troubleshooting

| Problem | Fix |
|---|---|
| No players appear | Check the switch and cables. Give the computer an address on the players' subnet (169.254.x.x, 10.x.x.x or 192.168.x.x). Open the **Log** tab (⌘⇧L) to see what arrives, and enter a player IP by hand to test it. Check macOS **Local Network** permission. |
| Players show, but no title, artist or waveform | Turn on **Network > Use Real Player Number?**, then go offline and online. With 4 players on the network, free one number from 1 to 4 for the app. Non-rekordbox tracks need this too. |
| Track info stops loading mid-show | The app retries by itself and posts the reason in the status bar. Check the cable to the named player. |
| A9 found, knobs and faders don't move | Press **MIDI ON/OFF** on the A9 so it lights, then move a fader. Over a router, check the bridge in **Network > Mixer**. |
| A target gets nothing | Press **Test** in Tempo Out or the rule editor. Check IP, port and the receiver's OSC input setting. A firewall on the receiving computer blocks OSC too. |
| Installer blocked | See [Install](#install) step 3. |

Older players (before CDJ-900 nexus, XDJ-RX, XDJ-RX2) don't support the full protocol. CDJ-3000s give the most precise position and timecode.

## Removed from the original

Show files, cues, phrase triggers, MIDI Note/CC/Clock output, loading tracks onto players, Fader Start, Ableton Link, the OBS overlay server, the playlist writer, Opus Quad metadata archives and the nREPL connection. Triggers saved by the original app with MIDI or Link messages load as OSC triggers.

## Run from source

Install Java 17 or newer and [Leiningen](https://leiningen.org), then run `lein run`.

## Reporting problems

Open an [issue](https://github.com/AtoZ-Coder/beat-link-trigger-ultimate/issues) with the build (from **About**), macOS version, player models, and logs (**Help > Open Logs Folder**, plus a session log if you have one). Report problems with this fork here, not to Deep Symmetry.

## Credits

Beat Link Trigger was created by James Elliott and [Deep Symmetry, LLC](https://deepsymmetry.org), and is built on their [Beat Link](https://github.com/Deep-Symmetry/beat-link) library and the protocol research in [dysentery](https://github.com/Deep-Symmetry/dysentery). Nearly everything in this app is their work. If it helps your shows, support the original project via [Liberapay](https://liberapay.com/deep-symmetry/donate).

This is not a sanctioned implementation of the Pioneer DJ Link protocol, and neither Deep Symmetry nor AlphaTheta endorses it. Use at your own risk.

## Licenses

<a href="http://deepsymmetry.org"><img align="right" alt="Deep Symmetry"
 src="doc/modules/ROOT/images/DS-logo-github.png" width="250" height="150"></a>

Copyright © 2016&ndash;2025 [Deep Symmetry, LLC](http://deepsymmetry.org)

Changes for Beat Link Trigger Ultimate © 2026 the Beat Link Trigger Ultimate contributors.

Distributed under the [Eclipse Public License
2.0](https://opensource.org/licenses/EPL-2.0). By using this software
in any fashion, you are agreeing to be bound by the terms of this
license. You must not remove this notice, or any other, from this
software.

### Library Licenses

#### [Remote Tea](https://sourceforge.net/projects/remotetea/)

Used for communicating with the NFSv2 servers on players, licensed
 under the [GNU Library General Public License, version
 2](https://opensource.org/licenses/LGPL-2.0).

#### The [Kaitai Struct](http://kaitai.io) Java runtime

Used for parsing rekordbox exports and media analysis files, licensed
under the [MIT License](https://opensource.org/licenses/MIT).

#### [RSyntaxtTextArea](https://github.com/bobbylight/RSyntaxTextArea)

Used for editing Clojure expression code.

Copyright © 2019, Robert Futrell.
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

* Redistributions of source code must retain the above copyright
  notice, this list of conditions and the following disclaimer.
* Redistributions in binary form must reproduce the above copyright
  notice, this list of conditions and the following disclaimer in the
  documentation and/or other materials provided with the distribution.
* Neither the name of the author nor the names of its contributors may
  be used to endorse or promote products derived from this software
  without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL <COPYRIGHT HOLDER> BE LIABLE FOR ANY
DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

#### [RSTAUI](https://github.com/bobbylight/RSTAUI)

Provides find/replace and other extended features to RSyntaxTextArea
when editing Clojure expression code.

Copyright © 2012, Robert Futrell.
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

* Redistributions of source code must retain the above copyright
  notice, this list of conditions and the following disclaimer.
* Redistributions in binary form must reproduce the above copyright
  notice, this list of conditions and the following disclaimer in the
  documentation and/or other materials provided with the distribution.
* Neither the name of the author nor the names of its contributors may
  be used to endorse or promote products derived from this software
  without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL <COPYRIGHT HOLDER> BE LIABLE FOR ANY
DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

#### [inspector-jay](https://github.com/timmolderez/inspector-jay)

Supports inspection of the atoms that store local and global values
for trigger and show expressions.

Copyright © 2013-2015 Tim Molderez
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:
    * Redistributions of source code must retain the above copyright
      notice, this list of conditions and the following disclaimer.
    * Redistributions in binary form must reproduce the above copyright
      notice, this list of conditions and the following disclaimer in the
      documentation and/or other materials provided with the distribution.
    * Neither the name of the inspector-jay developer team nor the
      names of its contributors may be used to endorse or promote products
      derived from this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE INSPECTOR-JAY DEVELOPER TEAM BE LIABLE FOR ANY
DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

#### [radiance](https://github.com/kirill-grouchnikov/radiance)

Provides the cool dark look-and-feel for the graphical user interface.

Copyright © 2005-2019, Kirill Grouchnikov.
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

* Redistributions of source code must retain the above copyright notice, this
  list of conditions and the following disclaimer.

* Redistributions in binary form must reproduce the above copyright notice,
  this list of conditions and the following disclaimer in the documentation
  and/or other materials provided with the distribution.

* Neither the name of the copyright holder nor the names of its
  contributors may be used to endorse or promote products derived from
  this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

#### [Carabiner](https://github.com/Deep-Symmetry/carabiner)

The included copies of Carabiner are distributed under the [GNU
General Public License, version
2](https://opensource.org/licenses/GPL-2.0). A copy of the license can be found in
[gpl-2.0.md](gpl-2.0.md)
within this project.

#### [Antora](https://antora.org)

Used to build the [user guide](https://blt-guide.deepsymmetry.org/),
for embedding inside the application, and hosting on
[deepsymmetry.org](https://deepsymmetry.org). Antora is licensed under
the [Mozilla Public License Version
2.0](https://www.mozilla.org/en-US/MPL/2.0/) (MPL-2.0).
