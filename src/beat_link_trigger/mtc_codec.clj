(ns beat-link-trigger.mtc-codec
  "Pure functions that build MIDI Time Code (MTC) messages and decide
  what to send on each quarter-frame tick. Kept free of MIDI and
  network classes so they can be tested anywhere.")

(def frame-rates
  "The frame rates we support, mapped to the MTC rate code. 29.97
  drop-frame is left out on purpose: show timecode is almost always
  24, 25 or 30 non-drop."
  {24 0
   25 1
   30 3})

(defn format-timecode
  "Writes a timecode map as HH:MM:SS:FF."
  [{:keys [hours minutes seconds frames]}]
  (format "%02d:%02d:%02d:%02d" hours minutes seconds frames))

(defn ms->timecode
  "Converts a time in milliseconds to a timecode map with `:hours`,
  `:minutes`, `:seconds` and `:frames` at `fps` frames per second.
  Negative times are treated as zero, and hours wrap at 24."
  [ms fps]
  (let [total-frames (long (Math/floor (/ (* (max 0 ms) fps) 1000.0)))
        frames       (mod total-frames fps)
        total-secs   (quot total-frames fps)]
    {:hours   (mod (quot total-secs 3600) 24)
     :minutes (mod (quot total-secs 60) 60)
     :seconds (mod total-secs 60)
     :frames  frames}))

(defn quarter-frame
  "Returns the two bytes of the MTC quarter-frame message for `piece`
  (0 to 7) of timecode `tc` at frame rate `fps`."
  [piece {:keys [hours minutes seconds frames]} fps]
  (let [rate   (get frame-rates fps 1)
        nibble (case (int piece)
                 0 (bit-and frames 0x0f)
                 1 (bit-and (bit-shift-right frames 4) 0x01)
                 2 (bit-and seconds 0x0f)
                 3 (bit-and (bit-shift-right seconds 4) 0x03)
                 4 (bit-and minutes 0x0f)
                 5 (bit-and (bit-shift-right minutes 4) 0x03)
                 6 (bit-and hours 0x0f)
                 7 (bit-or (bit-and (bit-shift-right hours 4) 0x01) (bit-shift-left rate 1)))]
    [0xf1 (bit-or (bit-shift-left piece 4) nibble)]))

(defn full-frame
  "Returns the bytes of the MTC full-frame SysEx message for timecode
  `tc` at frame rate `fps`."
  [{:keys [hours minutes seconds frames]} fps]
  (let [rate (get frame-rates fps 1)]
    [0xf0 0x7f 0x7f 0x01 0x01 (bit-or (bit-shift-left rate 5) hours) minutes seconds frames 0xf7]))

(defn frame-ms
  "How many milliseconds one frame lasts at `fps`."
  ^double [fps]
  (/ 1000.0 fps))

(def initial-state
  "The sender state before anything has been sent."
  {:piece 0 :latched nil :last-pos nil :playing? false :last-full nil})

(defn step
  "Pure core of the MTC sender, called once per quarter-frame tick.
  Given the previous sender `state` and an observation of the source
  player, `{:playing? bool :pos-ms number-or-nil}`, plus the frame rate
  and an offset in milliseconds added to the track position, returns
  `[new-state messages]` where `messages` is a vector of byte vectors
  to send, in order."
  [state {:keys [playing? pos-ms]} fps offset-ms]
  (if (nil? pos-ms)
    ;; No source: send nothing, and start fresh when one appears.
    [initial-state []]
    (let [pos       (+ pos-ms offset-ms)
          tc        (ms->timecode pos fps)
          last-pos  (:last-pos state)
          jump-ms   (* 4 (frame-ms fps))
          jumped?   (or (nil? last-pos) (> (Math/abs (double (- pos last-pos))) jump-ms))
          started?  (and playing? (not (:playing? state)))]
      (if playing?
        (let [relocate? (or started? jumped?)
              piece     (if relocate? 0 (:piece state))
              latched   (if (or relocate? (zero? piece)) tc (:latched state))
              messages  (cond-> []
                          relocate? (conj (full-frame tc fps))
                          true      (conj (quarter-frame piece latched fps)))]
          [{:piece    (mod (inc piece) 8)
            :latched  latched
            :last-pos pos
            :playing? true
            :last-full (if relocate? tc (:last-full state))}
           messages])
        ;; Paused or stopped: only announce a new position.
        (let [moved? (not= tc (:last-full state))]
          [{:piece    0
            :latched  nil
            :last-pos pos
            :playing? false
            :last-full tc}
           (if moved? [(full-frame tc fps)] [])])))))

(defn active-player
  "Picks the active player from a map of player number to
  `{:playing? bool}`, preferring `master` (the tempo master player
  number, or `nil`) when it is playing, otherwise the lowest-numbered
  playing player. Returns `nil` when nothing is playing."
  [players master]
  (let [playing (sort (keep (fn [[n {:keys [playing?]}]] (when playing? n)) players))]
    (cond
      (and master (some #{master} playing)) master
      :else                                 (first playing))))
