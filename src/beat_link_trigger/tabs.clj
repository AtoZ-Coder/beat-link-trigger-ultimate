(ns beat-link-trigger.tabs
  "The main window's tabs. Each former window's content lives in a tab;
  menu items that used to open a window select its tab instead.
  Ctrl+Tab and Ctrl+Shift+Tab cycle tabs, and the menu shortcut key
  (Cmd on Mac, Ctrl elsewhere) with 1 to 8 picks one."
  (:require [beat-link-trigger.connection :as connection]
            [beat-link-trigger.mtc :as mtc]
            [beat-link-trigger.osc-out :as osc-out]
            [beat-link-trigger.palette :as palette]
            [clojure.string :as str]
            [seesaw.core :as seesaw])
  (:import [java.awt Component KeyboardFocusManager KeyEventDispatcher Toolkit]
           [java.awt.event InputEvent KeyEvent]
           [java.text SimpleDateFormat]
           [java.util Date]
           [javax.swing BorderFactory JFrame JPanel JTabbedPane SwingUtilities]
           [org.deepsymmetry.beatlink DeviceAnnouncement DeviceFinder VirtualCdj]))

(def order
  "Tab titles, in the order they appear."
  ["Waveforms" "Triggers" "Tempo Out" "Mixer" "Timecode" "Rule Log" "Network" "Settings"])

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

(defn add!
  "Adds `content` as the tab named `title`, in its place in [[order]]."
  [title ^Component content]
  (let [^JTabbedPane p @pane
        rank          #(.indexOf ^java.util.List order %)
        index         (count (filter #(< (rank (.getTitleAt p (int %))) (rank title)) (range (.getTabCount p))))]
    (.insertTab p title nil content nil (int index))
    ;; The title stays plain so indexOfTab works; the shown label adds the shortcut hint.
    (.setTabComponentAt p (int index)
                        (seesaw/label :text (str "<html>" title "&nbsp;&nbsp;<font color='#566070' size='-2'>"
                                                 key-prefix (inc (rank title)) "</font></html>")))))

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

(defonce ^{:private true :doc "Player numbers seen since launch, so a lost one shows as offline."}
  seen
  (atom (sorted-set)))

(defn- html-color [^java.awt.Color c] (format "#%06x" (bit-and (.getRGB c) 0xffffff)))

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
        dot     (fn [c text] (str "<font color='" (html-color c) "'>\u25cf</font> " text "&nbsp;&nbsp;&nbsp;"))]
    (str "<html>"
         (str/join (for [n all]
                     (if (present n)
                       (dot palette/green (str "P" n))
                       (dot palette/amber (str "<font color='" (html-color palette/amber) "'>P" n
                                               " offline \u00b7 reconnecting</font>")))))
         (case @connection/state
           :online       (when (empty? all) (dot palette/amber "Online, no players seen"))
           :reconnecting (when (empty? all) (dot palette/amber "Players offline \u00b7 reconnecting"))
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

(defn- right-text
  "MTC position and master tempo, when there are any."
  []
  (let [{:keys [source timecode]} @mtc/status
        vcdj (VirtualCdj/getInstance)
        master (when (.isRunning vcdj) (.getTempoMaster vcdj))]
    (str (when (and source timecode)
           (let [{:keys [hours minutes seconds frames]} timecode]
             (format "MTC %02d:%02d:%02d:%02d     " hours minutes seconds frames)))
         (when master
           (format "Master P%d \u00b7 %.2f BPM" (.getDeviceNumber master) (.getMasterTempo vcdj))))))

(defn- status-bar
  "A one-line bar at the bottom: players, the newest OSC message, then
  timecode and master tempo."
  []
  (let [mono    "Monospaced-PLAIN-12"
        pad     #(BorderFactory/createEmptyBorder 0 10 0 10)
        players (seesaw/label :border (pad))
        osc     (seesaw/label :border (pad) :font mono :foreground (java.awt.Color. 0x9aa3af))
        right   (seesaw/label :border (pad) :font mono :foreground (java.awt.Color. 0x9aa3af))
        online  (seesaw/label)
        fmt     (SimpleDateFormat. "HH:mm:ss")
        bar     (doto ^JPanel (seesaw/border-panel :west players :center osc :east right
                                           :background (java.awt.Color. 0x13161a))
                  (.setBorder (BorderFactory/createMatteBorder 1 0 0 0 (java.awt.Color. 0x2a2f37)))
                  (.setPreferredSize (java.awt.Dimension. 100 30)))]
    (.add ^JPanel @tools ^java.awt.Component online)
    (.start ^javax.swing.Timer (seesaw/timer (fn [_]
                                               (seesaw/config! players :text (players-html))
                                               (seesaw/config! osc :text (osc-text fmt))
                                               (seesaw/config! right :text (right-text))
                                               (let [[t c] (case @connection/state
                                                             :online       ["Online" palette/green]
                                                             :reconnecting ["Reconnecting" palette/amber]
                                                             ["Offline" palette/red])]
                                                 (seesaw/config! online :text (str "<html><font color='" (html-color c)
                                                                                   "'>\u25cf</font> " t "</html>")))
                                               nil)
                                             :delay 250))
    bar))

(defn install!
  "Makes `frame` the main window: tabs in the center, status bar at the
  bottom. Call on the Swing thread before adding tabs."
  [^JFrame frame]
  (.putClientProperty ^JTabbedPane @pane "JTabbedPane.trailingComponent" @tools)
  (seesaw/config! frame :content (seesaw/border-panel :center @pane :south (status-bar)))
  (install-keys! frame))
