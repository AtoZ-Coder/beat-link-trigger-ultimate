(ns beat-link-trigger.ui-scale
  "Interface zoom and window sizing support, so the whole user
  interface can be scaled up for large or distant screens, and
  resizable windows can be maximized from the keyboard."
  (:require [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.util :as util]
            [clojure.string]
            [seesaw.core :as seesaw]
            [taoensso.timbre :as timbre])
  (:import [com.formdev.flatlaf FlatLaf]
           [com.formdev.flatlaf.util UIScale]
           [java.awt Component Dialog Frame GraphicsDevice GraphicsEnvironment KeyboardFocusManager
            KeyEventDispatcher Rectangle Toolkit Window]
           [java.awt.event InputEvent KeyEvent]
           [java.awt BorderLayout Dimension]
           [javax.swing JComponent JPanel JScrollPane JTextArea RootPaneContainer Scrollable SwingConstants
            SwingUtilities]
           [javax.swing.border EmptyBorder]))

(def zoom-steps
  "The zoom factors that Zoom In and Zoom Out step through."
  [0.75 0.9 1.0 1.1 1.25 1.5 1.75 2.0 2.5 3.0])

(def ^:private min-zoom (first zoom-steps))

(def ^:private max-zoom (last zoom-steps))

(defn- on-mac?
  "Do we seem to be running on a Mac?"
  []
  (-> (System/getProperty "os.name")
      clojure.string/lower-case
      (clojure.string/includes? "mac")))

(defn zoom-factor
  "Returns the current interface zoom factor, where 1.0 means actual
  size."
  ^double []
  (double (UIScale/getZoomFactor)))

(defonce ^{:private true
           :doc "Functions to call, with the new zoom factor, after the
  interface zoom changes. Keyed by an identifier chosen by the
  registrant, so it can unregister itself."}
  zoom-listeners (atom {}))

(defn add-zoom-listener
  "Registers a function to be called with the new zoom factor, on the
  Swing event thread, whenever the interface zoom changes."
  [k f]
  (swap! zoom-listeners assoc k f))

(defn remove-zoom-listener
  "Unregisters a zoom listener added under the key `k`."
  [k]
  (swap! zoom-listeners dissoc k))

(defn- refresh-windows
  "Updates every open window after a zoom change. Windows that cannot
  be resized are packed so their contents fit at the new size; others
  keep their size and are laid out again."
  []
  (FlatLaf/updateUI)
  (doseq [^Window window (Window/getWindows)]
    (when (.isDisplayable window)
      (if (or (and (instance? Frame window) (not (.isResizable ^Frame window)))
              (and (instance? Dialog window) (not (.isResizable ^Dialog window))))
        (.pack window)
        (do
          (.invalidate window)
          (.validate window)
          (.repaint window))))))

(defn- clamp-zoom
  "Keeps a zoom factor within the supported range, rounded to two
  decimal places."
  ^double [z]
  (/ (Math/round (* 100.0 (max min-zoom (min max-zoom (double z))))) 100.0))

(defn set-zoom!
  "Changes the interface zoom factor, updates all open windows, and
  saves the choice so it is used the next time the program runs."
  [z]
  (let [z (clamp-zoom z)]
    (seesaw/invoke-later
      (try
        (when (not= z (zoom-factor))
          (UIScale/setZoomFactor (float z))
          (refresh-windows)
          (prefs/update-preferences assoc :ui-zoom z)
          (doseq [f (vals @zoom-listeners)]
            (try
              (f z)
              (catch Throwable t
                (timbre/error t "Problem in zoom listener")))))
        (catch Throwable t
          (timbre/error t "Unable to change interface zoom to" z))))))

(defn zoom-in
  "Moves to the next larger zoom step."
  []
  (let [current (zoom-factor)]
    (when-let [z (first (filter #(> % (+ current 0.001)) zoom-steps))]
      (set-zoom! z))))

(defn zoom-out
  "Moves to the next smaller zoom step."
  []
  (let [current (zoom-factor)]
    (when-let [z (last (filter #(< % (- current 0.001)) zoom-steps))]
      (set-zoom! z))))

(defn zoom-reset
  "Returns the interface to actual size."
  []
  (set-zoom! 1.0))

(defn apply-saved-zoom
  "Called at startup, before the look and feel is installed, to restore
  the zoom factor the user last chose."
  []
  (try
    (UIScale/setSupportedZoomFactors (float-array zoom-steps))
    (when-let [z (:ui-zoom (prefs/get-preferences))]
      (when (number? z)
        (UIScale/setZoomFactor (float (clamp-zoom z)))))
    (catch Throwable t
      (timbre/error t "Unable to restore saved interface zoom"))))

(defn- active-frame
  "Returns the frame that currently has focus, or owns the focused
  dialog, if any."
  ^Frame []
  (let [^Window window (.getActiveWindow (KeyboardFocusManager/getCurrentKeyboardFocusManager))]
    (cond
      (instance? Frame window) window
      window                   (let [owner (.getOwner window)] (when (instance? Frame owner) owner)))))

(defn maximized?
  "Checks whether a frame is currently maximized."
  [^Frame frame]
  (= Frame/MAXIMIZED_BOTH (bit-and (.getExtendedState frame) Frame/MAXIMIZED_BOTH)))

(defn toggle-maximized
  "Maximizes a resizable frame, or restores it to its previous size if
  it is already maximized. With no argument, acts on the frame that has
  focus."
  ([]
   (when-let [frame (active-frame)]
     (toggle-maximized frame)))
  ([^Frame frame]
   (when (.isResizable frame)
     (let [state (.getExtendedState frame)]
       (.setExtendedState frame (if (maximized? frame)
                                  (bit-and-not state Frame/MAXIMIZED_BOTH)
                                  (bit-or state Frame/MAXIMIZED_BOTH)))))))

;; Choosing which display a window is on, so that for example Player
;; Status can fill an external screen while the main display stays
;; free for other work.

(defn screens
  "Returns the displays currently connected, main display first, then
  left to right."
  []
  (let [env  (GraphicsEnvironment/getLocalGraphicsEnvironment)
        main (.getDefaultScreenDevice env)]
    (vec (sort-by (fn [^GraphicsDevice d]
                    [(if (= d main) 0 1) (.x (.getBounds (.getDefaultConfiguration d)))])
                  (.getScreenDevices env)))))

(defn- usable-bounds
  "Returns the part of a display not covered by the menu bar, dock or
  task bar."
  ^Rectangle [^GraphicsDevice device]
  (let [config (.getDefaultConfiguration device)
        bounds (.getBounds config)
        insets (.getScreenInsets (Toolkit/getDefaultToolkit) config)]
    (Rectangle. (+ (.x bounds) (.left insets))
                (+ (.y bounds) (.top insets))
                (- (.width bounds) (.left insets) (.right insets))
                (- (.height bounds) (.top insets) (.bottom insets)))))

(defn screen-label
  "Describes a display for a menu, given its position in `screens`."
  [index ^GraphicsDevice device]
  (let [bounds (.getBounds (.getDefaultConfiguration device))]
    (str (if (zero? index) "Main Display" (str "Display " (inc index)))
         " (" (.width bounds) " × " (.height bounds) ")")))

(defn screen-of
  "Returns the display that holds the center of a window."
  ^GraphicsDevice [^Window window]
  (let [cx (+ (.getX window) (quot (.getWidth window) 2))
        cy (+ (.getY window) (quot (.getHeight window) 2))]
    (or (first (filter (fn [^GraphicsDevice d] (.contains (.getBounds (.getDefaultConfiguration d)) (int cx) (int cy)))
                       (screens)))
        (first (screens)))))

(defn move-to-screen!
  "Moves a window to the center of a display, shrinking it if it is
  larger than that display. A maximized window is maximized again on
  its new display."
  [^Window window ^GraphicsDevice device]
  (let [was-max? (and (instance? Frame window) (maximized? window))
        area     (usable-bounds device)]
    (when was-max?
      (.setExtendedState ^Frame window (bit-and-not (.getExtendedState ^Frame window) Frame/MAXIMIZED_BOTH)))
    (let [w (min (.getWidth window) (.width area))
          h (min (.getHeight window) (.height area))]
      (.setBounds window
                  (int (+ (.x area) (quot (- (.width area) w) 2)))
                  (int (+ (.y area) (quot (- (.height area) h) 2)))
                  (int w) (int h)))
    (when was-max?
      (seesaw/invoke-later (toggle-maximized window)))
    (.toFront window)))

(defn move-to-next-screen!
  "Moves a window to the next connected display, wrapping around. With
  no argument, moves the window that has focus."
  ([]
   (when-let [window (.getActiveWindow (KeyboardFocusManager/getCurrentKeyboardFocusManager))]
     (move-to-next-screen! window)))
  ([^Window window]
   (let [all (screens)]
     (when (> (count all) 1)
       (let [index (.indexOf ^java.util.List all (screen-of window))]
         (move-to-screen! window (nth all (mod (inc index) (count all)))))))))

(defn- open-frames
  "Returns the visible frames that can be sent to another display, the
  one that has focus first."
  []
  (let [active (active-frame)
        frames (filter (fn [^Frame f] (and (.isVisible f) (not (clojure.string/blank? (.getTitle f)))))
                       (Frame/getFrames))]
    (distinct (concat (when (and active (.isVisible active)) [active]) frames))))

(defn- fill-display-menu
  "Rebuilds the Move to Display menu each time it is opened, so it
  lists the windows and displays connected right now."
  [^javax.swing.JMenu menu]
  (.removeAll menu)
  (let [all (screens)]
    (if (< (count all) 2)
      (.add menu (doto (javax.swing.JMenuItem. "Only one display is connected") (.setEnabled false)))
      (doseq [^Frame frame (open-frames)]
        (let [current (screen-of frame)
              sub     (javax.swing.JMenu. (.getTitle frame))]
          (doseq [[index ^GraphicsDevice device] (map-indexed vector all)]
            (.add sub ^javax.swing.JMenuItem (seesaw/checkbox-menu-item :text (screen-label index device)
                                                 :selected? (= device current)
                                                 :listen [:action-performed
                                                          (fn [_] (move-to-screen! frame device))])))
          (.add menu sub))))))

(defn build-display-menu
  "Creates the View menu's Move to Display submenu, listing every open
  window and the displays it can be sent to."
  []
  (let [menu (seesaw/menu :text "Move to Display")]
    ;; Seesaw has no :menu-selected event, so listen with Swing directly.
    (.addMenuListener ^javax.swing.JMenu menu
                      (reify javax.swing.event.MenuListener
                        (menuSelected [_ _] (fill-display-menu menu))
                        (menuDeselected [_ _])
                        (menuCanceled [_ _])))
    menu))

(defn remember-window
  "Arranges for a window's position, and whether it is maximized, to be
  saved under the key `k`, so it comes back on the same display next
  time. Only the location is saved unless `save-size?` is true."
  [^Frame frame k save-size?]
  (let [max-key (keyword (str (name k) "-maximized"))
        save    (fn [_]
                  (if (maximized? frame)
                    (swap! util/window-positions assoc max-key true)
                    (do
                      (swap! util/window-positions dissoc max-key)
                      (util/save-window-position frame k (not save-size?)))))]
    (seesaw/listen frame #{:component-moved :component-resized} save)
    (.addWindowStateListener frame (reify java.awt.event.WindowStateListener
                                     (windowStateChanged [_this e] (save e))))))

(defn restore-window
  "Puts a window back where `remember-window` last saved it, maximizing
  it again if it was maximized. If the display it was on is no longer
  connected, the window is centered on `parent` instead (or on the
  main display when `parent` is nil)."
  [^Frame frame k parent]
  (util/restore-window-position frame k parent)
  (when (and (get @util/window-positions (keyword (str (name k) "-maximized")))
             (.isResizable frame)
             (not (maximized? frame)))
    (seesaw/invoke-later (toggle-maximized frame))))

(def ^:private maximize-key
  "The keystroke that toggles window maximization: the standard full
  screen shortcut on the Mac, and F11 elsewhere."
  (if (on-mac?) "ctrl meta F" "F11"))

(def ^:private next-display-key
  "The keystroke that sends the focused window to the next display."
  (if (on-mac?) "ctrl meta RIGHT" "ctrl alt RIGHT"))

(defn build-view-menu
  "Creates the View menu offered in windows that have a menu bar,
  holding the zoom and maximize commands."
  []
  (seesaw/menu :text "View"
               :items [(seesaw/action :handler (fn [_] (zoom-in))
                                      :name "Zoom In"
                                      :tip "Make all text and controls larger."
                                      :key "menu EQUALS")
                       (seesaw/action :handler (fn [_] (zoom-out))
                                      :name "Zoom Out"
                                      :tip "Make all text and controls smaller."
                                      :key "menu MINUS")
                       (seesaw/action :handler (fn [_] (zoom-reset))
                                      :name "Actual Size"
                                      :tip "Return text and controls to their normal size."
                                      :key "menu 0")
                       (seesaw/separator)
                       (seesaw/action :handler (fn [_] (toggle-maximized))
                                      :name "Maximize / Restore Window"
                                      :tip "Fill the screen with this window, or return it to its previous size."
                                      :key maximize-key)
                       (seesaw/separator)
                       (build-display-menu)
                       (seesaw/action :handler (fn [_] (move-to-next-screen!))
                                      :name "Move to Next Display"
                                      :tip "Send this window to the next connected display."
                                      :key next-display-key)]))

(defn- has-menu-bar?
  "Checks whether the window containing a component has a menu bar,
  whose accelerators will already handle the View menu keys."
  [^Component c]
  (let [window (if (instance? Window c) c (SwingUtilities/getWindowAncestor c))]
    (and (instance? RootPaneContainer window)
         (some? (.getJMenuBar (.getRootPane ^RootPaneContainer window))))))

(defonce ^{:private true
           :doc "Tracks whether the keyboard dispatcher has been installed."}
  keys-installed (atom false))

(defn install-global-keys
  "Makes the zoom and maximize shortcuts work in windows that have no
  menu bar, such as Player Status. Safe to call more than once."
  []
  (when (compare-and-set! keys-installed false true)
    (let [menu-mask (.getMenuShortcutKeyMaskEx (Toolkit/getDefaultToolkit))
          max-mask  (if (on-mac?) (bit-or InputEvent/CTRL_DOWN_MASK InputEvent/META_DOWN_MASK) 0)
          max-code  (if (on-mac?) KeyEvent/VK_F KeyEvent/VK_F11)
          move-mask (bit-or InputEvent/CTRL_DOWN_MASK
                            (if (on-mac?) InputEvent/META_DOWN_MASK InputEvent/ALT_DOWN_MASK))]
      (.addKeyEventDispatcher
       (KeyboardFocusManager/getCurrentKeyboardFocusManager)
       (reify KeyEventDispatcher
         (dispatchKeyEvent [_this e]
           (let [^KeyEvent e e
                 mods        (bit-and (.getModifiersEx e)
                                      (bit-or InputEvent/SHIFT_DOWN_MASK InputEvent/CTRL_DOWN_MASK
                                              InputEvent/META_DOWN_MASK InputEvent/ALT_DOWN_MASK))
                 code        (.getKeyCode e)]
             (if (and (= (.getID e) KeyEvent/KEY_PRESSED)
                      (.getComponent e)
                      (not (has-menu-bar? (.getComponent e))))
               (cond
                 (and (= mods menu-mask) (#{KeyEvent/VK_EQUALS KeyEvent/VK_PLUS KeyEvent/VK_ADD} code))
                 (do (zoom-in) true)

                 (and (= mods menu-mask) (#{KeyEvent/VK_MINUS KeyEvent/VK_SUBTRACT} code))
                 (do (zoom-out) true)

                 (and (= mods menu-mask) (#{KeyEvent/VK_0 KeyEvent/VK_NUMPAD0} code))
                 (do (zoom-reset) true)

                 (and (= mods max-mask) (= code max-code))
                 (do (toggle-maximized) true)

                 (and (= mods move-mask) (= code KeyEvent/VK_RIGHT))
                 (do (move-to-next-screen!) true)

                 :else false)
               false))))))))

;; Shared window building blocks, so every window resizes the same way:
;; content reflows to the window width instead of scrolling sideways,
;; and the window comes back at the size and place it was left.

(defn reflow-scroll
  "Wraps `content` in a scroll pane that only scrolls up and down. The
  content is laid out at the width of the window, so rows grow and
  shrink with it. It only scrolls sideways when the window is narrower
  than the content's minimum width."
  ^JScrollPane [^JComponent content]
  (let [holder (proxy [JPanel Scrollable] [(BorderLayout.)]
                 (getPreferredScrollableViewportSize [] (.getPreferredSize ^JPanel this))
                 (getScrollableUnitIncrement [_ _ _] (int 16))
                 (getScrollableBlockIncrement [^Rectangle r orientation _]
                   (int (if (= orientation SwingConstants/VERTICAL) (.height r) (.width r))))
                 (getScrollableTracksViewportWidth []
                   (let [^Component parent (.getParent ^JPanel this)]
                     (boolean (and parent (>= (.getWidth parent) (.width (.getMinimumSize ^JPanel this)))))))
                 (getScrollableTracksViewportHeight [] false))]
    (.add ^JPanel holder content BorderLayout/NORTH)
    (doto (JScrollPane. holder JScrollPane/VERTICAL_SCROLLBAR_AS_NEEDED JScrollPane/HORIZONTAL_SCROLLBAR_AS_NEEDED)
      (.setBorder (EmptyBorder. 0 0 0 0))
      (-> .getVerticalScrollBar (.setUnitIncrement 16)))))

(defn wrapping-text
  "Read-only text that wraps to the width it is given, for hints and
  explanations that would otherwise force a window to be wide."
  ^JTextArea [text & {:keys [foreground]}]
  (doto (JTextArea. (str text))
    (.setLineWrap true)
    (.setWrapStyleWord true)
    (.setEditable false)
    (.setFocusable false)
    (.setOpaque false)
    (.setColumns 12)
    (.setBorder (EmptyBorder. 0 0 0 0))
    (.setFont (.getFont (javax.swing.UIManager/getDefaults) "Label.font"))
    (cond-> foreground (.setForeground foreground))))

(defn fit-window!
  "Makes `frame` resizable and maximizable, with a minimum size of
  `min-w` by `min-h`. It opens at the size and on the display it was
  last left (saved under the keyword `k`), or else packed to its
  content, at least `default-w` by `default-h`, no bigger than the
  screen, centered on `parent`."
  [^Frame frame k {:keys [min-w min-h default-w default-h parent] :or {min-w 360 min-h 240}}]
  (.setResizable frame true)
  (.setMinimumSize frame (Dimension. (int min-w) (int min-h)))
  (.pack frame)
  (let [^Rectangle screen (.getMaximumWindowBounds (GraphicsEnvironment/getLocalGraphicsEnvironment))]
    (.setSize frame
              (int (min (.width screen) (max (.getWidth frame) (or default-w 0) min-w)))
              (int (min (.height screen) (max (.getHeight frame) (or default-h 0) min-h)))))
  (.setLocationRelativeTo frame parent)
  (when (get @util/window-positions k)
    (restore-window frame k parent))
  (remember-window frame k true)
  frame)
