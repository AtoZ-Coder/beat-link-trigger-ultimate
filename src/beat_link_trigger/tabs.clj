(ns beat-link-trigger.tabs
  "The main window's tabs. Each former window's content lives in a tab;
  menu items that used to open a window select its tab instead.
  Ctrl+Tab and Ctrl+Shift+Tab cycle tabs, and the menu shortcut key
  (Cmd on Mac, Ctrl elsewhere) with 1 to 8 picks one."
  (:require [beat-link-trigger.connection :as connection]
            [beat-link-trigger.mtc :as mtc]
            [beat-link-trigger.osc-out :as osc-out]
            [beat-link-trigger.palette :as palette]
            [beat-link-trigger.rules-engine :as rules-engine]
            [beat-link-trigger.sim-feed :as sim-feed]
            [beat-link-trigger.tempo-out :as tempo-out]
            [beat-link-trigger.ui-scale :as ui-scale]
            [clojure.string :as str]
            [seesaw.core :as seesaw])
  (:import [java.awt Color Component Font KeyboardFocusManager KeyEventDispatcher Toolkit]
           [java.awt.event InputEvent KeyEvent]
           [java.text SimpleDateFormat]
           [java.util Date]
           [javax.swing BorderFactory JFrame JPanel JTabbedPane SwingUtilities]
           [org.deepsymmetry.beatlink DeviceAnnouncement DeviceFinder VirtualCdj]))

(def order
  "Tab titles, in the order they appear."
  ["Waveforms" "Triggers" "Tempo Out" "Mixer" "Timecode" "Log" "Settings"])

(defonce ^{:doc "The tabbed pane, created on first use on the Swing thread."}
  pane
  (delay (doto (JTabbedPane. JTabbedPane/TOP JTabbedPane/SCROLL_TAB_LAYOUT)
           ;; FlatLaf styles survive theme changes, unlike UIManager colors.
           (.putClientProperty "FlatLaf.style"
                               (str "tabType: card; tabHeight: 38; tabInsets: 0,14,0,14; tabAreaInsets: 4,8,0,8;"
                                    "background: #16191e; foreground: #8a93a0; selectedForeground: #ffffff;"
                                    "selectedBackground: #0d0f12; hoverColor: #1c2026; underlineColor: #2ec4b6;"
                                    "cardTabSelectionHeight: 2; contentAreaColor: #2a2f37; tabSeparatorsFullHeight: false")))))

(defonce ^{:doc "Buttons shown at the right end of the tab bar."}
  tools
  (delay (doto ^JPanel (seesaw/flow-panel :align :right :hgap 8 :vgap 0) (.setOpaque false))))

(def ^:private key-prefix
  (if (re-find #"(?i)mac" (System/getProperty "os.name")) "\u2318" "Ctrl+"))

(defn- tab-label
  "The tab's title with its shortcut in a small outlined chip."
  [title n]
  (let [chip (doto ^javax.swing.JComponent (seesaw/label :text (str key-prefix n) :foreground (Color. 0x566070)
                                 :font (Font. Font/SANS_SERIF Font/PLAIN 10))
               (.setBorder (BorderFactory/createCompoundBorder
                            (BorderFactory/createLineBorder (Color. 0x333a44))
                            (BorderFactory/createEmptyBorder 0 4 0 4))))]
    (doto ^JPanel (seesaw/horizontal-panel
                   :items [(seesaw/label :id :tab-title :text title :font (Font. Font/SANS_SERIF Font/BOLD 13))
                           (javax.swing.Box/createHorizontalStrut 8) chip])
      (.setOpaque false))))

(defn- color-titles!
  "White title on the selected tab, grey on the others."
  [^JTabbedPane p]
  (dotimes [i (.getTabCount p)]
    (when-let [c (.getTabComponentAt p i)]
      (seesaw/config! (seesaw/select c [:#tab-title])
                      :foreground (if (= i (.getSelectedIndex p)) Color/WHITE (Color. 0x8a93a0))))))

(defn add!
  "Adds `content` as the tab named `title`, in its place in [[order]].
  When that tab already exists, the first keeps a strip at the top and the new
  content fills the rest."
  [title ^Component content]
  (let [^JTabbedPane p @pane
        rank          #(.indexOf ^java.util.List order %)
        existing      (.indexOfTab p ^String title)]
    (if (>= existing 0)
      (let [^javax.swing.JComponent old (.getComponentAt p existing)]
        (.setComponentAt p existing (JPanel.))  ; Frees old from the tab before it moves into the new panel.
        (.setPreferredSize old (java.awt.Dimension. 100 220))
        (.setVisible old true)  ; The tabbed pane hid it while it was an unselected tab.
        (.setComponentAt p existing (seesaw/border-panel :north old :center content)))
      (let [index (count (filter #(< (rank (.getTitleAt p (int %))) (rank title)) (range (.getTabCount p))))]
        (.insertTab p title nil content nil (int index))
        ;; The title stays plain so indexOfTab works; the tab shows the label with its shortcut.
        (.setTabComponentAt p (int index) (tab-label title (inc (rank title))))
        (color-titles! p)))))

(defn adopt!
  "Moves the content of a window built by older code into the tab named
  `title`. The frame is never shown, but its timers and listeners keep
  working. Returns the frame."
  [title ^JFrame frame]
  (let [content (.getContentPane frame)]
    (.setContentPane frame (JPanel.))
    (add! title content)
    frame))

(defn select!
  "Shows the tab named `title` and brings the main window to the front."
  [title]
  (let [^JTabbedPane p @pane
        i             (.indexOfTab p ^String title)]
    (when (>= i 0) (.setSelectedIndex p i))
    (when-let [w (SwingUtilities/getWindowAncestor p)]
      (.toFront w))))

(defn- install-keys!
  "Ctrl+Tab is a focus key in Swing, so tab switching is caught before
  focus handling sees it."
  [^JFrame frame]
  (let [menu-mask (.getMenuShortcutKeyMaskEx (Toolkit/getDefaultToolkit))]
    (.addKeyEventDispatcher
     (KeyboardFocusManager/getCurrentKeyboardFocusManager)
     (reify KeyEventDispatcher
       (dispatchKeyEvent [_this e]
         (let [^KeyEvent e e
               ^JTabbedPane p @pane
               mods (bit-and (.getModifiersEx e) (bit-or InputEvent/SHIFT_DOWN_MASK InputEvent/CTRL_DOWN_MASK
                                                         InputEvent/META_DOWN_MASK InputEvent/ALT_DOWN_MASK))
               code (.getKeyCode e)
               n    (.getTabCount p)]
           (if (and (pos? n)
                    (= frame (.getActiveWindow (KeyboardFocusManager/getCurrentKeyboardFocusManager))))
             (let [id       (.getID e)
                   pressed? (= id KeyEvent/KEY_PRESSED)
                   step     (when (= code KeyEvent/VK_TAB)
                              (condp = mods
                                InputEvent/CTRL_DOWN_MASK 1
                                (bit-or InputEvent/CTRL_DOWN_MASK InputEvent/SHIFT_DOWN_MASK) -1
                                nil))
                   pick     (when (and (= mods menu-mask) (<= KeyEvent/VK_1 code KeyEvent/VK_8))
                              (- code KeyEvent/VK_1))]
               (cond
                 step (do (when pressed? (.setSelectedIndex p (int (mod (+ (.getSelectedIndex p) step) n)))) true)
                 pick (do (when (and pressed? (< pick n)) (.setSelectedIndex p (int pick))) true)
                 ;; Keep the typed tab of Ctrl+Tab out of text areas.
                 (and (= id KeyEvent/KEY_TYPED) (= (.getKeyChar e) \tab)
                      (pos? (bit-and mods InputEvent/CTRL_DOWN_MASK))) true
                 :else false))
             false)))))))

(defonce ^{:doc "Player numbers seen since launch, so a lost one shows as offline."}
  seen
  (atom (sorted-set)))

(defn- html-color [^java.awt.Color c] (format "#%06x" (bit-and (.getRGB c) 0xffffff)))

(def test-color
  "The color that marks everything simulated by Test Mode."
  (Color. 0xffb000))

(defonce ^{:private true
           :doc "The bar across the top of the main window while Test Mode runs."}
  test-banner
  (delay
    (let [stop  (seesaw/button :text "Stop Test Mode"
                               :listen [:action-performed
                                        (fn [_] ((requiring-resolve 'beat-link-trigger.simulator/close-all-simulators)))])
          label (seesaw/label :foreground Color/BLACK :font "SansSerif-BOLD-14"
                              :text (str "TEST MODE \u00b7 simulated players, not a live show. "
                                         "Triggers, rules and Tempo Out really send."))]
      (doto ^JPanel (seesaw/border-panel :center label :east stop :background test-color :visible? false)
        (.setBorder (BorderFactory/createEmptyBorder 4 12 4 8))))))

(defn- players-html
  "Each player as a colored dot: green when present, amber when lost and
  reconnecting. Also the connection state when no player is around."
  []
  (let [finder  (DeviceFinder/getInstance)
        present (if (.isRunning finder)
                  (set (keep (fn [^DeviceAnnouncement a] (let [n (.getDeviceNumber a)] (when (< 0 n 17) n)))
                             (.getCurrentDevices finder)))
                  #{})
        all     (swap! seen into present)
        dot     (fn [c text] (str "<font color='" (html-color c) "'>\u25cf</font> " text "&nbsp;&nbsp;&nbsp;"))
        sims    (sort (keys @sim-feed/players))]
    (str "<html>"
         (str/join (for [n sims] (dot test-color (str "<font color='" (html-color test-color) "'>TEST P" n "</font>"))))
         (str/join (for [n all]
                     (if (present n)
                       (dot palette/green (str "P" n))
                       (dot palette/amber (str "<font color='" (html-color palette/amber) "'>P" n
                                               " offline \u00b7 reconnecting</font>")))))
         (case @connection/state
           :online       (when (empty? all) (dot palette/amber "Online, no players seen"))
           :reconnecting (when (and (empty? all) (empty? sims)) (dot palette/amber "Players offline \u00b7 reconnecting"))
           (dot palette/red "Offline"))
         "</html>")))

(defn- osc-text
  "The newest outgoing OSC message as one line."
  [^SimpleDateFormat fmt]
  (if-let [{:keys [at target address args ok?]} @osc-out/last-sent]
    (str "OSC  " (.format fmt (Date. (long at))) "  " target " " address
         (when (seq args) (str " " (str/join " " (map pr-str args))))
         (when-not ok? "  FAILED"))
    "OSC  nothing sent yet"))

(defn- sep [] "&nbsp;&nbsp;&nbsp;<font color='#566070'>|</font>&nbsp;&nbsp;&nbsp;")

(defn- targets-html
  "Each Tempo Out target that was sent to, by name: green when the last
  message went out, red with a cross when it failed."
  []
  (let [status @osc-out/target-ok
        named  (filter #(contains? status (:host-port %)) (:targets @tempo-out/config))]
    (when (seq named)
      (str (sep) "OSC: "
           (str/join " · " (for [{:keys [name host-port]} named]
                                  (if (status host-port)
                                    (str "<font color='" (html-color palette/green) "'>" name "</font>")
                                    (str "<font color='" (html-color palette/red) "'>" name " ✕</font>"))))))))

(defn- mtc-html
  "The MIDI timecode being sent, if any."
  []
  (let [{:keys [source timecode]} @mtc/status]
    (when (and source timecode)
      (let [{:keys [hours minutes seconds frames]} timecode]
        (str (sep) (format "<font face='Monospaced'>MTC %02d:%02d:%02d:%02d</font>" hours minutes seconds frames))))))

(defn- right-text
  "Master tempo and the loaded rule set, when there are any."
  []
  (let [vcdj   (VirtualCdj/getInstance)
        master (when (.isRunning vcdj) (.getTempoMaster vcdj))
        sim    (first (filter (comp :master val) @sim-feed/players))]
    (str (when master
           (format "Master P%d · %.2f BPM     " (.getDeviceNumber master) (.getMasterTempo vcdj)))
         (when-let [^org.deepsymmetry.beatlink.CdjStatus st (and (nil? master) sim (:status (val sim)))]
           (format "TEST Master P%d · %.2f BPM     " (key sim) (.getEffectiveTempo st)))
         (when-let [set-name (:set-name @rules-engine/config)] (str "Rule set: " set-name)))))

(defn- status-bar
  "A one-line bar at the bottom: players, OSC targets and timecode on
  the left, the newest OSC message in the middle, master tempo and rule
  set on the right."
  []
  (let [mono    "Monospaced-PLAIN-12"
        grey    (Color. 0x9aa3af)
        pad     #(BorderFactory/createEmptyBorder 0 12 0 12)
        left    (seesaw/label :border (pad) :foreground grey :font "SansSerif-PLAIN-12")
        osc     (seesaw/label :border (pad) :font mono :foreground grey)
        right   (seesaw/label :border (pad) :font mono :foreground grey)
        online  (seesaw/label :font "SansSerif-PLAIN-12")
        zoom    (doto ^javax.swing.JComponent (seesaw/button :font "SansSerif-PLAIN-12" :tip "Reset the zoom (View menu has more)")
                  (.putClientProperty "FlatLaf.style"
                                      "arc: 6; background: #1c2026; foreground: #c9d0da; borderColor: #333a44"))
        fmt     (SimpleDateFormat. "HH:mm:ss")
        bar     (doto ^JPanel (seesaw/border-panel :west left :center osc :east right
                                                   :background (Color. 0x13161a))
                  (.setBorder (BorderFactory/createMatteBorder 1 0 0 0 (Color. 0x2a2f37)))
                  (.setPreferredSize (java.awt.Dimension. 100 30)))]
    (seesaw/listen zoom :action (fn [_] (ui-scale/zoom-reset)))
    (.add ^JPanel @tools ^Component zoom)
    (.add ^JPanel @tools ^Component online)
    (.start ^javax.swing.Timer
            (seesaw/timer (fn [_]
                            (let [players (players-html)]
                              (seesaw/config! left :text (str (str/replace players "</html>" "")
                                                              (targets-html) (mtc-html) "</html>")))
                            (seesaw/config! osc :text (osc-text fmt))
                            (seesaw/config! right :text (right-text))
                            (seesaw/config! zoom :text (format "Zoom %d%%" (Math/round (* 100.0 (double (ui-scale/zoom-factor))))))
                            (let [testing? (sim-feed/active?)
                                  ^JPanel banner @test-banner]
                              (when (not= testing? (.isVisible banner))
                                (.setVisible banner testing?)
                                (some-> (.getParent banner) .revalidate)))
                            (let [[t c] (if (sim-feed/active?)
                                          ["TEST MODE" test-color]
                                          (case @connection/state
                                            :online       ["Online" palette/green]
                                            :reconnecting ["Reconnecting" palette/amber]
                                            ["Offline" palette/red]))]
                              (seesaw/config! online :text (str "<html><font color='" (html-color c)
                                                                "'>●</font> " t "</html>")))
                            nil)
                          :delay 250))
    bar))

(defn install!
  "Makes `frame` the main window: tabs in the center, status bar at the
  bottom. Call on the Swing thread before adding tabs."
  [^JFrame frame]
  (.putClientProperty ^JTabbedPane @pane "JTabbedPane.trailingComponent" @tools)
  (seesaw/config! frame :content (seesaw/border-panel :north @test-banner :center @pane :south (status-bar)))
  (.addChangeListener ^JTabbedPane @pane (reify javax.swing.event.ChangeListener
                                          (stateChanged [_this _] (color-titles! @pane))))
  (install-keys! frame))
