# Beat Link Trigger Ultimate

<img align="right" width="200" height="200" alt="Beat Link Trigger Ultimate icon"
     src="doc/modules/ROOT/images/BLTU-icon.png">

Show monitoring for Pioneer DJ Link players. Beat Link Trigger Ultimate watches CDJs and XDJs on the show network and sends OSC and MIDI timecode to lighting, video, and show software.

It is a fork of [Beat Link Trigger](https://github.com/Deep-Symmetry/beat-link-trigger) by [Deep Symmetry](https://deepsymmetry.org), cut down and hardened for live shows.

## What it does

- **Monitors players.** The Player Status window opens at launch and shows one full-width row per player, stacked top to bottom. Each row has the full track title and artist across the top, a big tempo display with pitch and MASTER/SYNC badges, time played and remaining, and a CDJ-3000 style waveform with a fixed center needle, beat and bar lines, and smooth 60 fps scrolling. The mouse wheel zooms the waveform. Rows share the window height, so 2, 4 or 6 players fill the screen.
- **Clear waveforms.** Three-band CDJ-3000 waveforms by default. RGB waveforms use blue, teal and white, so nothing competes with the red playhead.
- **Works on a second screen.** **View > Move to Display** sends any window to an external display. Zoom, resize and maximize every window.
- **Sends OSC from triggers.** Each trigger watches a player and sends `1` to an OSC `host:port` and `/address` when the player starts, and `0` when it stops. Clojure expressions can send anything else.
- **Sends MIDI timecode.** MTC follows the active player or a chosen player, at 24, 25, or 30 fps, with a start hour.
- **Shows DJM-A9 mixer data (optional).** **Network > Mixer** shows faders, trim, EQ, color, crossfader and master from an A9, over USB or through an OpenWrt router that bridges the mixer's USB MIDI to OSC. While A9 data arrives, a mixer-shaped panel also appears on the right of Player Status. **Set Up Router...** in the Mixer window installs the bridge on the router for you over SSH. Without an A9 it says "MIDI info not available" and everything else keeps working. See [The Mixer Window](doc/modules/ROOT/pages/Mixer.adoc) and the **[OpenWrt A9 bridge guide](doc/modules/ROOT/pages/MixerBridge.adoc)**.
- **Diagnoses the network.** **Network > Network Activity** (Cmd+Shift+L) shows a live log of what the app sees on the DJ Link network, and checks player IP addresses you enter by hand.
- **Syncs Ableton Link** through Carabiner, following the players.
- **Feeds OBS overlays** and writes playlists of what played.

## Built for the show

- **Fully offline.** Needs no Internet connection at runtime. The user guide is built in. **Help > Check for Updates** is the only thing that goes online, and only when you pick it.
- **OLED black.** The default "Ultimate (OLED black)" theme uses pure black backgrounds, so OLED screens switch those pixels off: no glow in a dark booth, no burn-in. Colors carry meaning only: green playing, amber master or reconnecting, red problems.
- **Watch only.** Never sends commands to the players. It cannot load tracks, change settings, or take over sync or tempo master.
- **Never disappears.** When every player drops off, all windows stay open, the status bar shows "Players offline," and the app reconnects by itself when a player appears.
- **No pop-ups mid-show.** Errors go to a problem counter in the status bar and the log, never to a dialog that blocks the app.
- **One slow expression can't stall the rest.** Each trigger's expressions run in their own lane.

## Removed from the original

Show files, cues, and phrase triggers. MIDI Note, CC, and Clock trigger output (MIDI timecode is the only MIDI output left). Loading tracks or settings onto players, Fader Start, and Carabiner Full sync mode. Web and email help items.

Triggers saved by the original app with MIDI messages load as OSC triggers. Set their target and address.

## Install (macOS, Apple Silicon)

1. Open the [mac-test-build release](https://github.com/AtoZ-Coder/beat-link-trigger-ultimate/releases/tag/mac-test-build) and download `Beat-Link-Trigger-Ultimate-<commit>-Apple-Silicon.pkg`.
2. Double-click it. macOS blocks it the first time, because it is not signed.
3. Open **System Settings > Privacy & Security**, scroll down to the message about the installer, and click **Open Anyway**. Confirm, then run the installer.
   Terminal alternative: `xattr -d com.apple.quarantine ~/Downloads/Beat-Link-Trigger-Ultimate-*.pkg`
4. Launch **Beat Link Trigger Ultimate** from Applications. Allow **Local Network** access when macOS asks, or the app cannot see your players.
5. Later builds: **Help > Check for Updates** checks GitHub (only when you pick it), downloads the newest installer, verifies it, and opens it. **About** shows which build you have.

To run from source instead, install Java 17 or newer and [Leiningen](https://leiningen.org), then run `lein run`.

> [!CAUTION]
> Don't run rekordbox on the same computer. Both compete for the same network ports.

## DJM-A9 over OpenWrt

To get A9 mixer data onto the show network without a computer next to the mixer, plug the A9's USB into an OpenWrt router. The app installs and updates the bridge on the router for you. Full steps, autostart and troubleshooting: **[Mixer Bridge on OpenWrt](doc/modules/ROOT/pages/MixerBridge.adoc)**.

## Network setup

- Put the players and the computer on one wired switch. Do not use Wi-Fi for any part of the DJ Link network.
- Use a second network adapter on the computer for the DJ gear if you also need Internet.
- Players older than the CDJ-900 nexus, the XDJ-RX, and the XDJ-RX2 do not support the full protocol. CDJ-3000s give the most precise position and timecode.
- Players can use any subnet (for example 169.254.x.x, 10.x.x.x or 192.168.x.x), as long as the computer has an address on the same one. If players don't appear, open **Network > Network Activity**.

## User guide

The full guide is built into the app: **Help > User Guide (local)**. Its source is in [`doc/`](doc/modules/ROOT/pages/README.adoc).

## Reporting problems

Open an [issue](https://github.com/AtoZ-Coder/beat-link-trigger-ultimate/issues) with the app version, operating system, player models, and logs (**Help > Open Logs Folder**). Report problems with this fork here, not to Deep Symmetry.

## Credits

Beat Link Trigger was created by James Elliott and [Deep Symmetry, LLC](https://deepsymmetry.org), and is built on their [Beat Link](https://github.com/Deep-Symmetry/beat-link) library and the protocol research in [dysentery](https://github.com/Deep-Symmetry/dysentery). Nearly everything in this app is their work. If it helps your shows, consider supporting the original project via [Liberapay](https://liberapay.com/deep-symmetry/donate).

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
