(ns beat-link-trigger.mixer-window
  "The Mixer window: live channel strips for a DJM-A9 when its MIDI data
  is available, and the Pro DJ Link on-air flags in every case. When no
  MIDI source is found it says so in one line and keeps showing what
  the network gives us."
  (:require [beat-link-trigger.ui-scale :as ui-scale]
            [beat-link-trigger.mixer :as mixer]
            [beat-link-trigger.mixer-bridge-install :as install]
            [beat-link-trigger.palette :as palette]
            [beat-link-trigger.util :as util]
            [clojure.string :as str]
            [beat-link-trigger.tabs :as tabs]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre])
  (:import [java.awt BasicStroke Color Font Graphics2D RenderingHints]
           [java.awt.geom RoundRectangle2D$Double]
           [javax.swing JFrame JPanel]))

(defonce ^{:private true :doc "The window, once created."} window (atom nil))

(def ^:private knob-rows
  "The knobs drawn as bars in each strip, top to bottom. Centered knobs
  draw from the middle, since 12 o'clock is their neutral spot."
  [[:trim "TRIM" false]
   [:high "HI" true]
   [:mid "MID" true]
   [:low "LOW" true]
   [:color "COLOR" true]])

(defn- fill-round
  [^Graphics2D g ^Color color x y w h]
  (.setColor g color)
  (.fill g (RoundRectangle2D$Double. x y w h 6 6)))

(defn- draw-round
  [^Graphics2D g ^Color color x y w h]
  (.setColor g color)
  (.draw g (RoundRectangle2D$Double. x y w h 6 6)))

(defn- draw-bar
  "Draws a horizontal knob bar. `value` is 0 to 1 or `nil` (not seen yet)."
  [^Graphics2D g x y w h value centered? live?]
  (fill-round g palette/surface x y w h)
  (when value
    (let [color (if live? palette/blue palette/outline)]
      (if centered?
        (let [mid (+ x (/ w 2.0))
              end (+ x (* w value))]
          (fill-round g color (min mid end) y (max 2.0 (Math/abs (- end mid))) h))
        (fill-round g color x y (max 2.0 (* w value)) h))))
  (when centered?
    (.setColor g palette/muted)
    (.fillRect g (int (+ x (/ w 2.0))) (int y) 1 (int h))))

(defn- draw-string
  [^Graphics2D g ^String s ^Color color x y]
  (.setColor g color)
  (.drawString g s (int x) (int y)))

(defn- draw-strip
  [^Graphics2D g ch {:keys [fader on-air player? audible assign] :as controls} x y w h live?]
  (let [pad     (* w 0.08)
        inner-x (+ x pad)
        inner-w (- w (* 2 pad))
        font-h  (max 11 (min 18 (int (/ w 9))))]
    (draw-round g palette/outline x y w h)
    (.setFont g (Font. Font/SANS_SERIF Font/BOLD font-h))
    (draw-string g (str "CH " ch) palette/text inner-x (+ y (* font-h 1.6)))
    ;; On-air badge from Pro DJ Link, text centered in it.
    (let [bw (* font-h 4.2) bh (* font-h 1.4) bx (- (+ x w) pad bw) by (+ y (* font-h 0.5))
          centered (fn [^String s ^Color color]
                     (let [fm (.getFontMetrics g)]
                       (draw-string g s color (+ bx (/ (- bw (.stringWidth fm s)) 2.0))
                                    (+ by (/ (+ bh (.getAscent fm) (- (.getDescent fm))) 2.0)))))]
      (case on-air
        true  (do (fill-round g palette/green bx by bw bh) (centered "ON AIR" Color/BLACK))
        false (do (draw-round g palette/outline bx by bw bh) (centered "OFF" palette/muted))
        (do (.setFont g (Font. Font/SANS_SERIF Font/PLAIN (max 10 (int (* font-h 0.75)))))
            (centered (if player? "no link" "no player") palette/muted))))
    (.setFont g (Font. Font/SANS_SERIF Font/PLAIN (max 10 (int (* font-h 0.75)))))
    (if-not live?
      ;; No MIDI: only the on-air state, as one wide bar.
      (let [top (+ y (* font-h 2.8))
            bh  (- (+ y h) top (* font-h 2.2))]
        (fill-round g palette/surface inner-x top inner-w bh)
        (when on-air (fill-round g palette/green inner-x top inner-w bh))
        (draw-string g "ON AIR" palette/muted inner-x (+ y h (* font-h -1.0))))
    (let [top      (+ y (* font-h 2.6))
          row-h    (* font-h 1.7)
          label-w  (* font-h 3.2)
          bar-x    (+ inner-x label-w)
          bar-w    (- inner-w label-w)]
      (doseq [[i [k label centered?]] (map-indexed vector knob-rows)]
        (let [ry (+ top (* i row-h))]
          (draw-string g label palette/muted inner-x (+ ry (* row-h 0.55)))
          (draw-bar g bar-x (+ ry (* row-h 0.15)) bar-w (* row-h 0.5) (get controls k) centered? live?)))
      ;; Fader and audible level, side by side, filling the rest.
      (let [ftop  (+ top (* (count knob-rows) row-h) (* font-h 0.6))
            fbot  (- (+ y h) (* font-h 2.2))
            fh    (max 10.0 (- fbot ftop))
            col-w (/ (- inner-w pad) 2.0)
            ax    (+ inner-x col-w pad)]
        (fill-round g palette/surface inner-x ftop col-w fh)
        (when fader
          (let [fill (* fh fader)]
            (fill-round g (if live? palette/light-blue palette/outline) inner-x (- (+ ftop fh) fill) col-w fill)))
        (fill-round g palette/surface ax ftop col-w fh)
        (when audible
          (let [fill (* fh audible)]
            (fill-round g (if (pos? audible) palette/green palette/outline) ax (- (+ ftop fh) fill) col-w fill)))
        (draw-string g "FADER" palette/muted inner-x (+ fbot (* font-h 1.0)))
        (draw-string g "AUDIBLE" palette/muted ax (+ fbot (* font-h 1.0)))
        (when assign
          (draw-string g (str "XF " ({:a "A" :thru "THRU" :b "B"} assign)) palette/muted
                       inner-x (+ fbot (* font-h 1.9)))))))))

(defn- draw-crossfader
  [^Graphics2D g {:keys [crossfader master]} x y w h live?]
  (let [font-h (max 11 (min 16 (int (/ h 2.2))))
        label-w (* font-h 7)
        bar-x  (+ x label-w)
        bar-w  (- w label-w (* font-h 9))
        bar-h  (* h 0.35)
        bar-y  (+ y (/ (- h bar-h) 2))]
    (.setFont g (Font. Font/SANS_SERIF Font/PLAIN font-h))
    (draw-string g "CROSSFADER" palette/muted x (+ y (* h 0.62)))
    (fill-round g palette/surface bar-x bar-y bar-w bar-h)
    (.setColor g palette/muted)
    (.fillRect g (int (+ bar-x (/ bar-w 2))) (int bar-y) 1 (int bar-h))
    (when crossfader
      (let [kx (+ bar-x (* (- bar-w 10) crossfader))]
        (fill-round g (if live? palette/light-blue palette/outline) kx (- bar-y 3) 10 (+ bar-h 6))))
    (let [mx (+ bar-x bar-w (* font-h 1.2))
          lw (.stringWidth (.getFontMetrics g) "MASTER")]
      (draw-string g "MASTER" palette/muted mx (+ y (* h 0.62)))
      (draw-bar g (+ mx lw (* font-h 0.6)) bar-y (- (+ x w) mx lw (* font-h 0.6)) bar-h master false live?))))

(defn- paint-mixer
  [^JPanel panel ^Graphics2D g]
  (let [{:keys [availability network channels global]} (mixer/snapshot)
        live?  (:available? availability)
        w      (.getWidth panel)
        h      (.getHeight panel)
        margin 12
        line-h 22]
    (.setRenderingHint g RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
    (.setRenderingHint g RenderingHints/KEY_TEXT_ANTIALIASING RenderingHints/VALUE_TEXT_ANTIALIAS_ON)
    (.setColor g palette/black)
    (.fillRect g 0 0 w h)
    (.setStroke g (BasicStroke. 1.0))
    (.setFont g (Font. Font/SANS_SERIF Font/PLAIN 13))
    (draw-string g (:text availability) (if live? palette/green palette/muted) margin (+ margin 13))
    (draw-string g (if network
                     (str "Network: " (:name network)
                          (when-let [bpm (:bpm network)] (format "  %.1f BPM" bpm))
                          (when (:master? network) "  tempo master"))
                     "Network: no mixer status packets")
                 palette/muted margin (+ margin 13 line-h))
    (let [top     (+ margin (* 2 line-h) 8)
          xf-h    (if live? 40 0)
          strip-h (- h top margin xf-h (if live? 8 0))
          gap     10
          strip-w (/ (- w (* 2 margin) (* 3 gap)) 4.0)]
      (doseq [[i ch] (map-indexed vector (keys channels))]
        (draw-strip g ch (get channels ch) (+ margin (* i (+ strip-w gap))) top strip-w (max 120 strip-h) live?))
      (when live?
        (draw-crossfader g global margin (- h margin xf-h) (- w (* 2 margin)) xf-h live?)))))

(defn- router-dialog
  "The Set Up Router window: type the router's address and password once,
  press Install. The address and user are saved; the password is not,
  since the bridge then starts on its own at every boot."
  [^JFrame parent]
  (let [cfg      @mixer/config
        host     (seesaw/text :columns 16
                              :text (or (mixer/bridge-host) (:router-host cfg) "192.168.1.1"))
        user     (seesaw/text :columns 10 :text (or (:router-user cfg) "root"))
        password (seesaw/password :columns 16)
        log      (seesaw/text :multi-line? true :editable? false :rows 9 :columns 48 :wrap-lines? true)
        busy     (atom false)
        say      (fn [line] (seesaw/invoke-later (.append ^javax.swing.JTextArea log (str line "\n"))))
        run      (fn [action]
                   (when (compare-and-set! busy false true)
                     (seesaw/text! log "")
                     (let [settings {:host     (str/trim (seesaw/text host))
                                     :user     (str/trim (seesaw/text user))
                                     :password (String. (.getPassword ^javax.swing.JPasswordField password))
                                     :port     (:osc-port @mixer/config)}]
                       (mixer/configure! {:router-host (:host settings)
                                          :router-user (:user settings)
                                          :osc-enabled? true})
                       (future
                         (try
                           (let [result (action settings say)]
                             (when (and (:ok? result) (= action install/install!))
                               ;; Wait for the first heartbeat, which proves the laptop hears the router.
                               (loop [i 0]
                                 (cond
                                   (mixer/bridge-host) (say (str "The app hears the bridge at " (mixer/bridge-host) ". Setup is finished."))
                                   (< i 40)            (do (Thread/sleep 200) (recur (inc i)))
                                   :else               (say (str "The bridge runs, but no data reaches this computer yet. "
                                                             "Check that the laptop is on the router's network, and allow "
                                                             "the app in the macOS firewall."))))))
                           (finally (reset! busy false)))))))
        ^JFrame frame (seesaw/frame
                  :title "Set Up Router" :on-close :dispose
                  :content (mig/mig-panel
                            :constraints ["insets 16 20 16 20, fill" "[right]8[grow, fill]" "[][][][][]12[grow, fill]"]
                            :items [[(ui-scale/wrapping-text
                                      (str "Plug the A9 into the router's USB port. Type the router's address "
                                           "and its admin password, then press Install. You only do this once. "
                                           "The router needs the Internet the first time.")) "span, growx, wmin 0, wrap"]
                                    ["Router address:" "align right"] [host "wrap"]
                                    ["User:" "align right"] [user "wrap"]
                                    ["Password:" "align right"] [password "wrap"]
                                    [(seesaw/button :text "Install / Update"
                                                    :listen [:action (fn [_] (run install/install!))])
                                     "skip 1, split 2, growx 0, gaptop related"]
                                    [(seesaw/button :text "Remove from Router"
                                                    :listen [:action (fn [_] (run install/remove!))]) "wrap"]
                                    [(seesaw/scrollable log) "span, grow, push, hmin 80"]]))]
    (util/set-window-icon! frame)
    (ui-scale/fit-window! frame :router-setup {:min-w 420 :min-h 360 :default-w 560 :default-h 440 :parent parent})
    (seesaw/show! frame)))

(defn- create-window
  []
  (let [cfg     @mixer/config
        canvas  (proxy [JPanel] []
                  (paintComponent [g]
                    (try
                      (paint-mixer this g)
                      (catch Throwable t
                        (timbre/debug t "Problem drawing mixer")))))
        usb     (seesaw/checkbox :text "Read A9 over USB" :selected? (:usb-enabled? cfg)
                                 :tip "Looks for a MIDI input named DJM and opens it when it appears.")
        osc     (seesaw/checkbox :text "Listen for router bridge on OSC port" :selected? (:osc-enabled? cfg))
        port    (seesaw/spinner :model (seesaw/spinner-model (long (:osc-port cfg)) :from 1024 :to 65535))
        channel (seesaw/combobox :model (cons "Any" (range 1 17))
                                 :tip "Must match My Settings > MIDI > Channel on the mixer, or Any.")
        apply!  (fn [_]
                  (let [ch (seesaw/selection channel)]
                    (mixer/configure! {:usb-enabled? (seesaw/value usb)
                                       :osc-enabled? (seesaw/value osc)
                                       :osc-port     (long (seesaw/value port))
                                       :midi-channel (when (number? ch) ch)})))
        setup   (seesaw/button :text "Set Up Router...")
        ^JFrame root (seesaw/frame :title "Mixer" :on-close :hide
                                   :content (seesaw/border-panel
                                             :center canvas
                                             :south (mig/mig-panel
                                                     :constraints ["insets 8 16 12 16"]
                                                     :items [[usb "wrap"]
                                                             [osc "split 3"] [port] [setup "gapleft unrelated, wrap"]
                                                             ["MIDI channel:" "split 2"] [channel "wrap"]])))
        timer   (seesaw/timer (fn [_] (when (.isShowing canvas) (.repaint canvas)) nil) :delay 50)]
    (util/set-window-icon! root)
    (seesaw/selection! channel (or (:midi-channel cfg) "Any"))
    (doseq [w [usb osc]] (seesaw/listen w :item-state-changed apply!))
    (seesaw/listen channel :action-performed apply!)
    (seesaw/listen port :state-changed apply!)
    (seesaw/listen setup :action (fn [_] (router-dialog root)))
    (seesaw/listen root :window-closed (fn [_] (.stop ^javax.swing.Timer timer)))
    (ui-scale/fit-window! root :mixer-window {:min-w 520 :min-h 420 :default-w 820 :default-h 620})
    root))

(defn create-tab!
  "Builds the Mixer tab, once. Call on the Swing thread."
  []
  (or @window (reset! window (tabs/adopt! "Mixer" (create-window)))))

(defn show-window
  "Shows the Mixer tab, creating it the first time."
  []
  (seesaw/invoke-later
   (try
     (create-tab!)
     (tabs/select! "Mixer")
     (catch Throwable t
       (timbre/error t "Problem opening Mixer window")))))
