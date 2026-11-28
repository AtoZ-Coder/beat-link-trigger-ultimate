# DJM-A9 mixer data: findings and setup

Beat Link Trigger Ultimate can show live channel faders, trim, EQ, color knobs and the crossfader from a Pioneer DJM-A9. This is optional. Without an A9, the app streams Pro DJ Link as before and the Mixer window (Network > Mixer) says "MIDI info not available".

## What the A9 sends, and where

| Data | Pro DJ Link (network) | USB MIDI | Status |
|---|---|---|---|
| Channels on air (yes/no per channel) | Yes, 4 or 6 flags | No | Verified (Deep Symmetry analysis) |
| Mixer BPM, tempo master | Yes, BPM only when a rekordbox-analyzed track plays | MIDI clock | Verified |
| Channel faders, crossfader | No | Yes, CC 0-127 | Verified (Chromatik DJM-A9 surface) |
| Trim, HI/MID/LOW, color knobs | No | Yes, CC 0-127 | Verified (same source) |
| Crossfader assign A/THRU/B | No | CC 65-68 | Numbers verified, which value means A is inferred |
| VU meters, audio level | No | No | Not found anywhere |
| Track title, what is playing | No (comes from the CDJs) | No | Verified |

Sources:
- Deep Symmetry DJ Link analysis, mixer packets: https://djl-analysis.deepsymmetry.org/djl-analysis/mixer_integration.html and https://djl-analysis.deepsymmetry.org/djl-analysis/vcdj.html
- Chromatik (heronarts LX) DJM-A9 surface, CC numbers: https://github.com/heronarts/LX/blob/master/src/main/java/heronarts/lx/midi/surface/DJMA9.java

CC map used by the app:

| | CH1 | CH2 | CH3 | CH4 |
|---|---|---|---|---|
| Trim | 1 | 6 | 12 | 80 |
| HI | 2 | 7 | 14 | 81 |
| MID | 3 | 8 | 15 | 92 |
| LOW | 4 | 9 | 21 | 82 |
| Color | 5 | 10 | 22 | 83 |
| Fader | 17 | 18 | 19 | 20 |
| XF assign | 65 | 66 | 67 | 68 |

Crossfader 11, master 24, booth 25, color parameter 108.

Limits:
- The mixer sends a value only when you move a control. After the app starts, a strip shows empty bars until each control moves once.
- "Audible" in the Mixer window is an estimate from fader and crossfader positions. When the network says a channel is off air, it shows zero. It ignores the music itself.
- Channel N on-air comes from the CDJ with player number N.

## Mixer settings

On the A9, under My Settings > MIDI:
- Button Type: Toggle.
- MIDI channel: any. Pick the same one in the Mixer window, or leave it on Any.

## Option 1: A9 plugged into the laptop

Plug the A9's USB port into the Mac. No driver needed on macOS. The app finds a MIDI input named DJM within two seconds and starts reading. Unplug it and the app goes back to "MIDI info not available".

## Option 2: A9 plugged into an OpenWrt router

Full step-by-step guide with autostart and troubleshooting: [Mixer Bridge on OpenWrt](../../doc/modules/ROOT/pages/MixerBridge.adoc). Short version below.

The router reads the A9's USB MIDI and sends OSC to the laptop. No USB cable to the laptop.

Needs:
- OpenWrt 22.03 or newer, a USB port, about 1 MB free flash.
- Packages: `kmod-usb-audio`, `lua`, `luaposix`. The router CPU load is tiny.

Install (on the router, over SSH):

```sh
opkg update
opkg install kmod-usb-audio lua luaposix
```

Plug in the A9 and check the router sees it:

```sh
cat /proc/asound/cards     # a line with DJM-A9
ls /dev/snd/               # midiC0D0 (number may differ)
```

If no `midiC*D0` appears, the A9's MIDI interface does not work with the router's kernel. This is the one step not yet confirmed on real hardware.

Copy the files (from this folder, on your laptop):

```sh
scp djm-osc-bridge.lua root@192.168.1.1:/usr/bin/
scp djm-osc-bridge.init root@192.168.1.1:/etc/init.d/djm-osc-bridge
scp djm-osc-bridge.config root@192.168.1.1:/etc/config/djm-osc-bridge
```

Test by hand, then move a fader. Each move prints a line:

```sh
lua /usr/bin/djm-osc-bridge.lua 192.168.1.255 9100 -v
```

Start it on boot:

```sh
chmod +x /etc/init.d/djm-osc-bridge
/etc/init.d/djm-osc-bridge enable
/etc/init.d/djm-osc-bridge start
logread -e djm-osc-bridge
```

Set `targets` in `/etc/config/djm-osc-bridge` to the LAN broadcast address (default `192.168.1.255`) so any laptop on the LAN receives it, or to the laptop's fixed IP. In the app, Network > Mixer, keep "Listen for network bridge on OSC port" on, port 9100.

## OSC messages from the bridge

All arguments are integers except the status strings.

- `/djm/cc` channel (1-16), controller (0-127), value (0-127)
- `/djm/note` channel, note, velocity (note off sends velocity 0)
- `/djm/status` `"ok"` or `"no-device"`, device name. Sent once a second. The app treats the bridge as gone after 3.5 s without one.

Other software on the LAN (TouchDesigner, lighting desks) can listen to the same broadcast.
