(ns beat-link-trigger.djm-codec
  "Pure functions that turn Pioneer DJM-A9 MIDI messages into mixer
  state: per-channel fader, trim, EQ and color knob positions, plus the
  crossfader and master levels. Nothing here touches MIDI hardware,
  OSC or the network, so it can be tested on its own.

  The control change numbers come from the open-source Chromatik
  (heronarts LX) DJM-A9 surface, which reads the mixer's factory MIDI
  output. The A9 sends every knob and fader as a 7-bit control change
  (0 to 127) on the MIDI channel chosen in My Settings > MIDI.

  Positions are stored normalized to 0.0 to 1.0. A control that has
  not moved since we started listening is absent from the state, since
  the mixer only sends a value when it changes.")

(def channel-controls
  "Maps a control change number to `[channel control]` for the four
  channel strips."
  {1  [1 :trim]  2  [1 :high] 3  [1 :mid] 4  [1 :low] 5  [1 :color] 17 [1 :fader]
   6  [2 :trim]  7  [2 :high] 8  [2 :mid] 9  [2 :low] 10 [2 :color] 18 [2 :fader]
   12 [3 :trim]  14 [3 :high] 15 [3 :mid] 21 [3 :low] 22 [3 :color] 19 [3 :fader]
   80 [4 :trim]  81 [4 :high] 92 [4 :mid] 82 [4 :low] 83 [4 :color] 20 [4 :fader]})

(def crossfader-assign-controls
  "Maps a control change number to the channel whose crossfader assign
  switch it reports."
  {65 1, 66 2, 67 3, 68 4})

(def global-controls
  "Maps a control change number to a mixer-wide control. A keyword is a
  top-level key under `:global`, a vector is a path under it."
  {11  :crossfader
   24  :master
   25  :booth
   109 :booth-high
   110 :booth-low
   108 [:color-fx :parameter]
   26  [:phones-a :level]
   27  [:phones-a :mix]
   86  [:phones-b :level]
   85  [:phones-b :mix]
   30  [:mic :high]
   31  [:mic :low]
   100 [:mic :fx-param]
   101 [:mic :reverb]
   91  [:beat-fx :level]})

(def toggle-controls
  "Control changes that act as on/off switches (127 on, 0 off)."
  {104 [:beat-fx :frequency :low]
   103 [:beat-fx :frequency :mid]
   102 [:beat-fx :frequency :high]
   114 [:beat-fx :on]})

(def beat-fx-types
  "Control changes sent when a Beat FX type is selected, and its name."
  {42 "DELAY" 55 "ECHO" 51 "PING PONG" 43 "SPIRAL" 62 "HELIX" 54 "REVERB" 50 "FLANGER"
   57 "PHASER" 59 "FILTER" 58 "TRIPLET FILTER" 53 "TRANS" 46 "ROLL" 47 "TRIPLET ROLL" 61 "MOBIUS"})

(def note-toggles
  "Notes that report a button's on/off state, with Button Type set to
  Toggle on the mixer. Velocity above 0 is on."
  {10 [:channels 1 :cue-a] 11 [:channels 2 :cue-a] 12 [:channels 3 :cue-a] 13 [:channels 4 :cue-a]
   16 [:channels 1 :cue-b] 17 [:channels 2 :cue-b] 18 [:channels 3 :cue-b] 19 [:channels 4 :cue-b]
   14 [:global :cue-a]     20 [:global :cue-b]
   15 [:global :phones-a :cue-link]   21 [:global :phones-b :cue-link]
   33 [:global :phones-a :mono-split] 34 [:global :phones-b :mono-split]
   97 [:global :mic :talkover] 96 [:global :mic :reverb-on] 98 [:global :mic :on]})

(def beat-fx-assign-notes
  "Notes for the Beat FX channel select buttons."
  {1 1, 2 2, 3 3, 4 4, 5 :mic, 6 :xf-a, 7 :xf-b, 8 :master})

(def color-fx-notes
  "Notes for the Sound Color FX select buttons."
  {85 :space, 105 :dub-echo, 106 :crush, 107 :sweep, 86 :noise, 87 :filter})

(def channels
  "The channel strip numbers we track."
  [1 2 3 4])

(defn normalize
  "Turns a 7-bit MIDI value into a number from 0.0 to 1.0."
  [value]
  (/ (double (max 0 (min 127 value))) 127.0))

(defn assign-position
  "Turns a crossfader assign value into `:a`, `:thru` or `:b`. The
  switch sends 0, 64 or 127. Which end is A is our best reading of the
  surface code, not confirmed on hardware."
  [value]
  (cond
    (< value 32) :a
    (> value 96) :b
    :else        :thru))

(defn apply-cc
  "Returns `state` updated by one control change. `state` is a map with
  `:channels` (channel number to a map of control to position) and
  `:global` (control to position). `midi-channel` is 1 to 16, and only
  messages on `listen-channel` count, unless it is `nil` (any channel).
  Unknown control numbers leave the state unchanged."
  [state listen-channel midi-channel cc value]
  (if (and listen-channel (not= listen-channel midi-channel))
    state
    (if-let [[ch control] (channel-controls cc)]
      (assoc-in state [:channels ch control] (normalize value))
      (if-let [ch (crossfader-assign-controls cc)]
        (assoc-in state [:channels ch :assign] (assign-position value))
        (if-let [control (global-controls cc)]
          (assoc-in state (into [:global] (if (keyword? control) [control] control)) (normalize value))
          (if-let [path (toggle-controls cc)]
            (assoc-in state (into [:global] path) (pos? value))
            (if-let [effect (beat-fx-types cc)]
              (if (pos? value) (assoc-in state [:global :beat-fx :effect] effect) state)
              state)))))))

(defn apply-note
  "Returns `state` updated by one note (a button). `velocity` 0 means
  off. Unknown notes leave the state unchanged."
  [state listen-channel midi-channel note velocity]
  (if (and listen-channel (not= listen-channel midi-channel))
    state
    (let [on? (pos? velocity)]
      (if-let [path (note-toggles note)]
        (assoc-in state path on?)
        (if-let [target (beat-fx-assign-notes note)]
          (if on? (assoc-in state [:global :beat-fx :assign] target) state)
          (if-let [effect (color-fx-notes note)]
            (cond
              on?                                                  (assoc-in state [:global :color-fx :selected] effect)
              (= effect (get-in state [:global :color-fx :selected])) (assoc-in state [:global :color-fx :selected] nil)
              :else                                                state)
            state))))))

(defn parse-short-message
  "Reads the three bytes of a MIDI channel message. Returns
  `{:type :cc :channel c :number n :value v}` for a control change,
  `{:type :note ...}` for note on or off, or `nil` for anything else."
  [status data1 data2]
  (let [cmd     (bit-and status 0xf0)
        channel (inc (bit-and status 0x0f))]
    (case (int cmd)
      0xb0 {:type :cc :channel channel :number data1 :value data2}
      0x90 {:type :note :channel channel :number data1 :value data2}
      0x80 {:type :note :channel channel :number data1 :value 0}
      nil)))

(defn crossfader-gain
  "How much of a channel passes the crossfader, from 0.0 to 1.0, for a
  linear-ish curve: full until the middle, then fading to nothing at
  the far side. A channel set to THRU, or with an unknown assign, is
  not affected. An unknown crossfader position counts as the middle."
  [assign crossfader]
  (let [x (or crossfader 0.5)]
    (case assign
      :a (min 1.0 (* 2.0 (- 1.0 x)))
      :b (min 1.0 (* 2.0 x))
      1.0)))

(defn audible-level
  "Estimates how loud a channel is in the master mix, from 0.0 to 1.0,
  from the fader and crossfader positions alone. It ignores the music
  itself, trim and EQ, so it is a guide for showing which channel is
  up, not a meter. `on-air` is the mixer's own on-air flag from Pro DJ
  Link when known: `false` forces 0.0 since the mixer says the channel
  is silent. Returns `nil` when the fader has not been seen yet and the
  network gives no answer."
  [{:keys [fader assign]} crossfader on-air]
  (cond
    (false? on-air) 0.0
    fader           (* fader (crossfader-gain assign crossfader))
    (true? on-air)  1.0
    :else           nil))

(def empty-state
  "Mixer state before any message arrives."
  {:channels {} :global {}})
