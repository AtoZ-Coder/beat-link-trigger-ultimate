(ns beat-link-trigger.a9-panel
  "Draws a DJM-A9 as a state display: every control sits where it sits
  on the real mixer, and only shows how far it is turned or whether it
  is on. Pure Java2D, so it can be drawn into any component or image.

  Layout is in panel units, 1000 wide by 1120 tall, scaled to fit the
  space given while keeping the mixer's shape. Columns, left to right:
  microphone, USB / Sound Color FX / headphones A, channels 1 to 4,
  master / booth / headphones B, and Beat FX.

  A value of `nil` means the control has not moved since we started
  listening, and is drawn dim with no indicator."
  (:require [beat-link-trigger.palette :as palette])
  (:import [java.awt BasicStroke Color Font Graphics2D RenderingHints]
           [java.awt.geom AffineTransform Arc2D Arc2D$Double Ellipse2D$Double Line2D$Double RoundRectangle2D$Double]))

(def width "Panel width in layout units." 1000.0)
(def height "Panel height in layout units." 1060.0)

(def ^:private body (Color. 0x0B 0x0D 0x14))
(def ^:private knob-face (Color. 0x16 0x1A 0x26))
(def ^:private cue-orange (Color. 0xFF 0x8A 0x1E))
(def ^:private dim (Color. 0x2A 0x30 0x44))

(defn- font [^Graphics2D g size bold?]
  (.setFont g (Font. Font/SANS_SERIF (if bold? Font/BOLD Font/PLAIN) (int size))))

(defn- label
  "Draws text centered on `cx`."
  [^Graphics2D g ^String s cx y ^Color color size]
  (font g size false)
  (.setColor g color)
  (let [w (.stringWidth (.getFontMetrics g) s)]
    (.drawString g s (float (- cx (/ w 2.0))) (float y))))

(defn- rrect [^Graphics2D g ^Color fill ^Color edge x y w h r]
  (let [shape (RoundRectangle2D$Double. x y w h r r)]
    (when fill (.setColor g fill) (.fill g shape))
    (when edge (.setColor g edge) (.draw g shape))))

(defn knob
  "Draws a knob at `cx`,`cy` with radius `r`. `value` is 0 to 1 or nil.
  Centered knobs draw their arc from 12 o'clock."
  [^Graphics2D g cx cy r value centered? ^String text]
  (let [sweep 270.0
        start 225.0                     ; 7 o'clock, measured counter-clockwise from 3 o'clock
        live? (some? value)]
    (.setColor g knob-face)
    (.fill g (Ellipse2D$Double. (- cx r) (- cy r) (* 2 r) (* 2 r)))
    (.setStroke g (BasicStroke. (float (* r 0.16)) BasicStroke/CAP_ROUND BasicStroke/JOIN_ROUND))
    (.setColor g dim)
    (.draw g (Arc2D$Double. (- cx r) (- cy r) (* 2 r) (* 2 r) start (- sweep) Arc2D/OPEN))
    (when live?
      (let [angle-at (fn [v] (- start (* sweep v)))
            from     (if centered? 90.0 start)
            to       (angle-at value)]
        (.setColor g palette/blue)
        (.draw g (Arc2D$Double. (- cx r) (- cy r) (* 2 r) (* 2 r) from (- to from) Arc2D/OPEN))
        (let [rad (Math/toRadians to)
              px  (+ cx (* r 0.78 (Math/cos rad)))
              py  (- cy (* r 0.78 (Math/sin rad)))]
          (.setColor g palette/text)
          (.setStroke g (BasicStroke. (float (* r 0.14)) BasicStroke/CAP_ROUND BasicStroke/JOIN_ROUND))
          (.draw g (Line2D$Double. cx cy px py)))))
    (.setStroke g (BasicStroke. 1.0))
    (when text (label g text cx (+ cy r 17) palette/muted 14))))

(defn button
  "Draws a button. `on?` true lights it in `color`, false shows it off,
  nil shows it unknown."
  [^Graphics2D g x y w h on? ^Color color ^String text]
  (if on?
    (rrect g color nil x y w h 6)
    (rrect g knob-face (if (false? on?) palette/outline dim) x y w h 6))
  (when text
    (label g text (+ x (/ w 2.0)) (+ y (/ h 2.0) 4) (if on? Color/BLACK palette/muted) 12)))

(defn- vfader
  "A vertical fader: track, fill up to the value, and a cap."
  [^Graphics2D g cx top len value]
  (rrect g knob-face palette/outline (- cx 5) top 10 len 5)
  (when value
    (let [y (+ top (* len (- 1.0 value)))]
      (rrect g palette/light-blue nil (- cx 5) y 10 (- (+ top len) y) 5)
      (rrect g palette/text nil (- cx 22) (- y 9) 44 18 4)
      (.setColor g Color/BLACK)
      (.fillRect g (int (- cx 18)) (int y) 36 2))))

(defn- hfader
  "A horizontal fader, for the crossfader."
  [^Graphics2D g left cy len value]
  (rrect g knob-face palette/outline left (- cy 5) len 10 5)
  (.setColor g palette/muted)
  (.fillRect g (int (+ left (/ len 2.0))) (int (- cy 9)) 1 18)
  (when value
    (let [x (+ left (* len value))]
      (rrect g palette/text nil (- x 9) (- cy 20) 18 40 4)
      (.setColor g Color/BLACK)
      (.fillRect g (int x) (int (- cy 16)) 2 32))))

(defn- three-way
  "A three-position switch such as the crossfader assign (A THRU B)."
  [^Graphics2D g cx cy position labels]
  (let [xs [(- cx 26) cx (+ cx 26)]]
    (doseq [[i x] (map-indexed vector xs)]
      (label g (nth labels i) x (- cy 12) palette/muted 12)
      (let [on? (= i ({:a 0 :thru 1 :b 2} position))]
        (.setColor g (if on? palette/light-blue dim))
        (.fill g (Ellipse2D$Double. (- x 6) (- cy 6) 12 12))))))

(defn- meter
  "A segmented vertical meter showing `value` 0 to 1, or nothing."
  [^Graphics2D g x top h value]
  (let [n 15 seg (/ h n)]
    (dotimes [i n]
      (let [lit?  (and value (< i (Math/round (* n (double value)))))
            color (cond (>= i 13) palette/red (>= i 10) palette/amber :else palette/green)
            y     (+ top (* (- n 1 i) seg))]
        (.setColor g (if lit? color (Color. 0x14 0x18 0x22)))
        (.fillRect g (int x) (int (+ y 1)) 6 (int (- seg 2)))))))

(defn- section-label [g text cx y] (label g text cx y palette/text 14))

(defn- mic-column [^Graphics2D g {:keys [mic]}]
  (let [cx 60]
    (section-label g "MIC" cx 40)
    (knob g cx 95 24 (:level mic) false "LEVEL")
    (knob g cx 180 20 (:high mic) true "HI")
    (knob g cx 255 20 (:low mic) true "LOW")
    (button g 22 310 76 26 (:talkover mic) palette/red "TALKOVER")
    (section-label g "MIC FX" cx 380)
    (doseq [[i [k t]] (map-indexed vector [[:echo "ECHO"] [:pitch "PITCH"] [:megaphone "MEGA"]])]
      (button g 22 (+ 392 (* i 34)) 76 26 (get-in mic [:fx k]) palette/blue t))
    (knob g cx 530 22 (:fx-param mic) false "PARAM")
    (knob g cx 630 22 (:reverb mic) false "REVERB")
    (button g 22 720 76 26 (:beat-fx mic) palette/blue "BEAT FX")
    (button g 22 800 76 34 (:on mic) palette/blue "MIC ON")))

(defn- left-center-column [^Graphics2D g {:keys [color-fx phones-a usb]}]
  (let [cx 190]
    (button g 128 20 58 34 (= :a usb) palette/blue "USB A")
    (button g 194 20 58 34 (= :b usb) palette/blue "USB B")
    (section-label g "SOUND COLOR FX" cx 300)
    (doseq [[i [k t]] (map-indexed vector [[:space "SPACE"] [:dub-echo "DUB ECHO"] [:sweep "SWEEP"]
                                           [:noise "NOISE"] [:crush "CRUSH"] [:filter "FILTER"]])]
      (button g (+ 132 (* (mod i 2) 62)) (+ 315 (* (quot i 2) 36)) 56 28
              (when (:selected color-fx) (= k (:selected color-fx))) palette/blue t))
    (knob g cx 470 24 (:parameter color-fx) true "PARAMETER")
    (section-label g "HEADPHONES A" cx 580)
    (button g 132 595 56 26 (:cue-link phones-a) cue-orange "LINK")
    (button g 194 595 56 26 (:mono-split phones-a) palette/blue "SPLIT")
    (knob g cx 680 22 (:mix phones-a) true "MIX")
    (knob g cx 780 22 (:level phones-a) false "LEVEL")))

(defn- channel-strip [^Graphics2D g ch {:keys [trim high mid low color fader cue-a cue-b beat-fx assign on-air audible]}]
  (let [left (+ 260 (* (dec ch) 100))
        cx   (+ left 42)]
    ;; Channel number lights green when the mixer says the channel is on air.
    (font g 26 true)
    (.setColor g (case on-air true palette/green false palette/muted palette/outline))
    (.drawString g (str ch) (float (- cx 7)) (float 46))
    (knob g cx 100 22 trim false "TRIM")
    (knob g cx 180 20 high true "HI")
    (knob g cx 255 20 mid true "MID")
    (knob g cx 330 20 low true "LOW")
    (meter g (+ left 82) 70 300 audible)
    (knob g cx 440 28 color true "COLOR")
    (button g (- cx 38) 520 36 26 cue-a cue-orange "CUE")
    (button g (+ cx 2) 520 36 26 cue-b cue-orange "CUE")
    (label g "A" (- cx 20) 512 palette/muted 10)
    (label g "B" (+ cx 20) 512 palette/muted 10)
    (.setColor g (if beat-fx palette/blue dim))
    (.fill g (Ellipse2D$Double. (- cx 5) 556 10 10))
    (vfader g cx 600 220 fader)
    (three-way g cx 880 assign ["A" "THRU" "B"])))

(defn- master-column [^Graphics2D g {:keys [master booth booth-high booth-low cue-a cue-b phones-b]} channels]
  (let [cx 710]
    (section-label g "MASTER" cx 40)
    (knob g cx 95 24 master false nil)
    (let [loudest (reduce max 0.0 (keep :audible (vals channels)))]
      (meter g (- cx 12) 140 200 (when master (* loudest master)))
      (meter g (+ cx 6) 140 200 (when master (* loudest master))))
    (knob g (- cx 28) 395 16 booth-high true "HI")
    (knob g (+ cx 28) 395 16 booth-low true "LOW")
    (knob g cx 460 20 booth false "BOOTH")
    (button g (- cx 38) 520 36 26 cue-a cue-orange "CUE")
    (button g (+ cx 2) 520 36 26 cue-b cue-orange "CUE")
    (section-label g "HEADPHONES B" cx 580)
    (button g (- cx 54) 595 50 26 (:cue-link phones-b) cue-orange "LINK")
    (button g (+ cx 4) 595 50 26 (:mono-split phones-b) palette/blue "SPLIT")
    (knob g (- cx 28) 680 20 (:mix phones-b) true "MIX")
    (knob g (+ cx 28) 680 20 (:level phones-b) false "LEVEL")))

(defn- beat-fx-column [^Graphics2D g {:keys [beat-fx]}]
  (let [left 790 w 190 cx (+ left (/ w 2.0))
        {:keys [effect bpm assign on level frequency]} beat-fx]
    (section-label g "BEAT FX" cx 40)
    ;; The mixer's screen, drawn as a simple panel with the effect and tempo.
    (rrect g Color/BLACK palette/outline left 60 w 150 8)
    (when effect
      (font g 24 true) (.setColor g palette/text)
      (.drawString g ^String effect (float (+ left 12)) (float 130)))
    (when bpm (label g (format "%.1f BPM" (double bpm)) cx 170 palette/muted 13))
    (rrect g knob-face palette/outline left 225 w 30 6)
    (label g "X-PAD" cx 245 palette/muted 10)
    (section-label g "FX FREQUENCY" cx 300)
    (doseq [[i [k t]] (map-indexed vector [[:low "LOW"] [:mid "MID"] [:high "HI"]])]
      (button g (+ left (* i 66)) 312 58 26 (when frequency (get frequency k)) palette/blue t))
    (section-label g "CH SELECT" cx 400)
    (doseq [[i [k t]] (map-indexed vector [[1 "1"] [2 "2"] [3 "3"] [4 "4"]
                                           [:mic "MIC"] [:xf-a "XF A"] [:xf-b "XF B"] [:master "MST"]])]
      (button g (+ left (* (mod i 4) 48)) (+ 412 (* (quot i 4) 34)) 42 26
              (when assign (= k assign)) palette/blue t))
    (knob g cx 580 28 level false "LEVEL / DEPTH")
    (button g (- cx 50) 680 100 44 on palette/green "ON / OFF")))

(defn- crossfader-row [^Graphics2D g {:keys [crossfader]}]
  (label g "CROSSFADER" 460 950 palette/muted 12)
  (hfader g 310 1000 300 crossfader)
  (label g "A" 290 1005 palette/muted 12)
  (label g "B" 630 1005 palette/muted 12))

(defn paint
  "Draws the mixer into the rectangle `x`,`y`,`w`,`h` of `g`, scaled to fit
  and centered. `state` holds `:channels` (1 to 4, as in the codec, plus
  `:on-air` and `:audible`) and `:global`."
  [^Graphics2D g x y w h {:keys [channels global] :as state}]
  (let [scale (min (/ w width) (/ h height))
        ox    (+ x (/ (- w (* width scale)) 2.0))
        oy    (+ y (/ (- h (* height scale)) 2.0))
        saved (.getTransform g)]
    (.setRenderingHint g RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
    (.setRenderingHint g RenderingHints/KEY_TEXT_ANTIALIASING RenderingHints/VALUE_TEXT_ANTIALIAS_ON)
    (.translate g (double ox) (double oy))
    (.scale g (double scale) (double scale))
    (rrect g body palette/outline 0 0 width height 24)
    ;; Section dividers, as on the hardware.
    (.setColor g palette/outline)
    (doseq [dx [120 255 660 770]]
      (.drawLine g dx 20 dx 920))
    (mic-column g global)
    (left-center-column g global)
    (doseq [ch [1 2 3 4]]
      (channel-strip g ch (get channels ch)))
    (master-column g global channels)
    (beat-fx-column g global)
    (crossfader-row g global)
    (.setTransform g saved)))
