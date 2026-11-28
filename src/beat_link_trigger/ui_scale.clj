(ns beat-link-trigger.ui-scale
  "Interface zoom and window sizing support, so the whole user
  interface can be scaled up for large or distant screens, and
  resizable windows can be maximized from the keyboard."
  (:require [beat-link-trigger.prefs :as prefs]
            [clojure.string]
            [seesaw.core :as seesaw]
            [taoensso.timbre :as timbre])
  (:import [com.formdev.flatlaf FlatLaf]
           [com.formdev.flatlaf.util UIScale]
           [java.awt Component Dialog Frame KeyboardFocusManager KeyEventDispatcher Toolkit Window]
           [java.awt.event InputEvent KeyEvent]
           [javax.swing RootPaneContainer SwingUtilities]))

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
          (prefs/put-preferences (assoc (prefs/get-preferences) :ui-zoom z))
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

(def ^:private maximize-key
  "The keystroke that toggles window maximization: the standard full
  screen shortcut on the Mac, and F11 elsewhere."
  (if (on-mac?) "ctrl meta F" "F11"))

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
                                      :key maximize-key)]))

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
          max-code  (if (on-mac?) KeyEvent/VK_F KeyEvent/VK_F11)]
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

                 :else false)
               false))))))))
