(ns beat-link-trigger.tabs
  "The main window's tabs. Each former window's content lives in a tab;
  menu items that used to open a window select its tab instead.
  Ctrl+Tab and Ctrl+Shift+Tab cycle tabs, and the menu shortcut key
  (Cmd on Mac, Ctrl elsewhere) with 1 to 8 picks one."
  (:require [beat-link-trigger.connection :as connection]
            [beat-link-trigger.osc-out :as osc-out]
            [beat-link-trigger.palette :as palette]
            [clojure.string :as str]
            [seesaw.core :as seesaw])
  (:import [java.awt Component KeyboardFocusManager KeyEventDispatcher Toolkit]
           [java.awt.event InputEvent KeyEvent]
           [java.text SimpleDateFormat]
           [java.util Date]
           [javax.swing BorderFactory JFrame JPanel JTabbedPane SwingUtilities]
           [org.deepsymmetry.beatlink DeviceAnnouncement DeviceFinder]))

(def order
  "Tab titles, in the order they appear."
  ["Waveforms" "Triggers" "Tempo Out" "Mixer" "Timecode" "Rule Log" "Network" "Settings"])

(defonce ^{:doc "The tabbed pane, created on first use on the Swing thread."}
  pane
  (delay (JTabbedPane. JTabbedPane/TOP JTabbedPane/SCROLL_TAB_LAYOUT)))

(defn add!
  "Adds `content` as the tab named `title`, in its place in [[order]]."
  [title ^Component content]
  (let [^JTabbedPane p @pane
        rank          #(.indexOf ^java.util.List order %)
        index         (count (filter #(< (rank (.getTitleAt p (int %))) (rank title)) (range (.getTabCount p))))]
    (.insertTab p title nil content nil (int index))))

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

(defn- players-text
  "Describes the connection and which players we see."
  []
  (let [players (when (.isRunning (DeviceFinder/getInstance))
                  (sort (keep (fn [^DeviceAnnouncement a] (let [n (.getDeviceNumber a)] (when (< 0 n 17) n)))
                              (.getCurrentDevices (DeviceFinder/getInstance)))))]
    (case @connection/state
      :online       [(if (seq players)
                       (str "Online  ·  players " (str/join ", " players))
                       "Online  ·  no players seen")
                     (if (seq players) palette/green palette/amber)]
      :reconnecting ["Players offline  ·  reconnecting automatically" palette/amber]
      ["Offline" palette/red])))

(defn- osc-text
  "The newest outgoing OSC message as one line."
  [^SimpleDateFormat fmt]
  (if-let [{:keys [at target address args ok?]} @osc-out/last-sent]
    (str "OSC out  " (.format fmt (Date. (long at))) "  " target " " address
         (when (seq args) (str " " (str/join " " (map pr-str args))))
         (when-not ok? "  FAILED"))
    "OSC out  nothing sent yet"))

(defn- status-bar
  "A one-line bar under the tabs: players on the left, the newest OSC
  message on the right."
  []
  (let [players (seesaw/label :border (BorderFactory/createEmptyBorder 4 10 4 10))
        osc     (seesaw/label :border (BorderFactory/createEmptyBorder 4 10 4 10) :font "Monospaced-PLAIN-12" :halign :right)
        fmt     (SimpleDateFormat. "HH:mm:ss")
        bar     (seesaw/border-panel :west players :center osc)]
    (.start ^javax.swing.Timer (seesaw/timer (fn [_]
                            (let [[text color] (players-text)]
                              (seesaw/config! players :text text :foreground color))
                            (seesaw/config! osc :text (osc-text fmt))
                            nil)
                          :delay 250))
    bar))

(defn install!
  "Makes `frame` the main window: tabs in the center, status bar at the
  bottom. Call on the Swing thread before adding tabs."
  [^JFrame frame]
  (seesaw/config! frame :content (seesaw/border-panel :center @pane :south (status-bar)))
  (install-keys! frame))
