(ns beat-link-trigger.editors
  "Provides the user interface for editing expressions that customize
  application behavior."
  (:require [beat-link-trigger.expressions :as expressions]
            [beat-link-trigger.help :as help]
            [beat-link-trigger.menus :as menus]
            [beat-link-trigger.palette :as palette]
            [beat-link-trigger.prefs :as prefs]
            [beat-link-trigger.sim-data :as sim-data]
            [beat-link-trigger.util :as util]
            [clojure.java.browse]
            [clojure.java.io]
            [clojure.string :as str]
            [me.raynes.fs :as fs]
            [seesaw.chooser :as chooser]
            [seesaw.core :as seesaw]
            [seesaw.mig :as mig]
            [taoensso.timbre :as timbre])
  (:import [javax.swing JFrame JTextPane]
           [org.deepsymmetry.beatlink DeviceUpdate Beat CdjStatus]
           [org.fife.ui.rtextarea RTextArea SearchResult]
           [org.fife.ui.rsyntaxtextarea RSyntaxTextArea]))

#_{:clj-kondo/ignore [:unused-private-var]}
(defonce
  ^{:private true
    :doc "Protect protocols against namespace reloads"}
  _PROTOCOLS_
  (defprotocol IExpressionEditor
    "A window which allows the user to edit Clojure expressions which
  make up the body of a function that customizes application
  behavior."
    (show [this]
      "Make the window visible again if it had been closed or dropped
  behind others.")
    (retitle [this]
      "Update the window title to reflect a new index for its associated
  trigger.")
    (can-close? [this]
      "Check if the editor has no unsaved changes, or if the user is
  willing to abandon them. If so, return truthy. Otherwise return falsey,
  which should abort whatever operation was in process.")
    (dispose [this]
      "Permanently close the window and release its resources, without
  regard to whether there are unsaved changes.")))

(defn sort-setup-to-front
  "Given a sequence of expression keys and value tuples, makes sure that
  if `:shared` or `:setup` keys present, they and their expressions
  are first and second in the sequence, so they get evaluated first,
  in case they define any functions needed to evaluate the other
  expressions. The setup expression should no longer do that, now
  that shared functions are better supported, but this behavior is
  maintained for backwards compatibility with older files."
  [exprs]
  (concat (filter #(= :shared (first %)) exprs) (filter #(= :setup (first %)) exprs)
          (filter #(not (#{:shared :setup} (first %))) exprs)))

(def trigger-bindings
  "Identifies symbols which can be used inside any trigger expression,
  along with the expression that will be used to automatically bind
  that symbol if it is used in the expression, and the documentation
  to show the user what the binding is for."
  {'trigger-comment {:code '(get-in trigger-data [:value :comment])
                     :doc "The descriptive comment about the trigger."}

   'trigger-message {:code '(get-in trigger-data [:value :message])
                     :doc "The type of message the trigger is
  configured to send; one of <code>\"OSC\"</code>,
  <code>\"Link\"</code>, or <code>\"Custom\"</code>."}

   'trigger-osc-target {:code '(get-in trigger-data [:value :osc-target])
                        :doc "The <code>host:port</code> the trigger
  sends OSC to when its message type is OSC."}

   'trigger-osc-address {:code '(get-in trigger-data [:value :osc-address])
                         :doc "The OSC address the trigger sends to
  when its message type is OSC."}

   'trigger-enabled {:code '(get-in trigger-data [:value :enabled])
                     :doc "The conditions under which the trigger is
  enabled to send messages; one of <code>\"Never\"</code>,
  <code>\"On-Air\"</code>, <code>\"Custom\"</code>, or
  <code>\"Always\"</code>."}

   'trigger-active? {:code '(:tripped trigger-data)
                     :doc "Will be <code>true</code> when the trigger
  is enabled and any of the players it is watching are playing."}})

(defn- trigger-bindings-for-class
  "Collects the set of bindings for a trigger editor which is called
  with a particular class of status object. Merges the standard
  trigger convenience bindings with those associated with the
  specified class, which may be `nil`."
  [update-class]
  (merge trigger-bindings (when update-class (expressions/bindings-for-update-class update-class))))

(def global-trigger-editors
  "Specifies the kinds of editor which can be opened for the Trigger
  window overall, along with the details needed to describe and
  compile the expressions they edit. Created as an explicit array map
  to keep the keys in the order they are found here."
  (array-map
   :shared {:title       "Shared Functions"
            :tip         "The place to define functions used by expressions."
            :no-locals?  true
            :description "Compiled before any expressions are, so you
            can define any functions those expressions might find
            useful. This is just ordinary Clojure code that can be
            conveniently edited using an IDE if you turn on the
            embedded nREPL server."}
   :setup {:title      "Global Setup Expression"
           :fn-sym     'global-setup
           :tip        "Called once to set up any state your trigger expressions may need."
           :no-locals? true
           :description
           "Called once when the triggers are loaded, or when you update
  the expression. Set up any global state (such as counters, flags, or
  network connections) that your expressions within any trigger need.
  Use the Global Shutdown expression to clean up resources when the
  trigger window is shutting down."
           :bindings   nil}

   :online {:title      "Came Online Expression"
            :fn-sym     'came-online
            :tip        "Called when BLT has succesfully joined a Pro DJ Link network."
            :no-locals? true
            :description
            "Called after the Global Setup Expression when loading a
           Triggers file if Online, or by itself if you have taken BLT
           Online manually. Set up any global state (such as sync
           modes or showing the Player Status window) that can only be
           performed when online. Use the Going Offline expression to
           gracefully disconnect from anything you need to when going
           Offline or when the trigger window is shutting down."
            :bindings   {'device-number {:code '(.getDeviceNumber (VirtualCdj/getInstance))
                                         :doc  "The player number we are using when talking to DJ Link devices."}
                         'address       {:code '(.getLocalAddress (VirtualCdj/getInstance))
                                         :doc  "The IP address we are using to talk to DJ Link devices."}}}

   :offline {:title      "Going Offline Expression"
             :fn-sym     'going-offline
             :tip        "Called when BLT is disconnecting from a Pro DJ Link network."
             :no-locals? true
             :description
             "Called before the Global Shutdown Expression when the
  trigger window is closing or when a new trigger file is being
  loaded, or by itself when you are taking BLT Offline manually.
  Gracefully close and release any shared system resources (such as
  network connections) that you opened in the Came Online
  expression."
             :bindings   nil}

   :shutdown {:title      "Global Shutdown Expression"
              :fn-sym     'global-shutdown
              :tip        "Called once to release global resources."
              :no-locals? true
              :description
              "Called when when the trigger window is closing, or a
  new trigger file is being loaded. Close and release any shared
  system resources (such as network connections) that you opened in
  the Global Setup expression."
              :bindings   nil}))

(defn- simulate-trigger-event
  "Helper function for simulating events in trigger editors."
  [update-binding simulate-status trigger compiled]
  (binding [*ns*              (the-ns (expressions/expressions-namespace))
            util/*simulating* (util/data-for-simulation)]
    (binding [util/*simulating* (update-binding)]
      (compiled (simulate-status) @(seesaw/user-data trigger)))))

(def trigger-editors
  "Specifies the kinds of editor which can be opened for a trigger,
  along with the details needed to describe and compile the
  expressions they edit. Created as an explicit array map to keep the
  keys in the order they are found here."
  (array-map
   :setup {:title    "Setup Expression"
           :fn-sym   'setup
           :tip      "Called once to set up any state your other expressions may need."
           :description
           "Called once when the triggers are loaded, or when you update the
  expression. Set up any state (such as counters, flags, or network
  connections) that your other expressions for this trigger need. Use
  the Shutdown expression to clean up resources when the trigger is
  shutting down."
           :bindings (trigger-bindings-for-class nil)}

   :enabled {:title    "Enabled Filter Expression"
             :fn-sym   'enabled-filter
             :tip      "Called to see if the trigger should be enabled."
             :description
             "Called whenever a status update packet is received from
  the watched player(s) and the trigger's Enabled mode is set to
  Custom. Return a <code>true</code> value as the last expression to
  enable the trigger. The status update object, a beat-link <a
  href=\"http://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/CdjStatus.html\"><code>CdjStatus</code></a>
  object, is available as <code>status</code>, and you can use normal
  Clojure <a href=\"http://clojure.org/reference/java_interop\">Java
  interop syntax</a> to access its fields and methods, but it is
  generally easier to use the convenience variables described below."
             :bindings (trigger-bindings-for-class CdjStatus)}

   :activation {:title  "Activation Expression"
                :fn-sym 'activation
                :tip    "Called when the trigger becomes enabled and tripped."
                :description
                "Called when the trigger is enabled and the first device that it is
  watching starts playing. You can use this to trigger systems that do
  not respond to MIDI, or to send more detailed information than MIDI
  allows.<p>

  The status update object which caused the trigger to activate, a
  beat-link <a
  href=\"http://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/CdjStatus.html\"><code>CdjStatus</code></a>
  object, is available as <code>status</code>, and you can use normal
  Clojure <a href=\"http://clojure.org/reference/java_interop\">Java
  interop syntax</a> to access its fields and methods, but it is
  generally easier to use the convenience variables described below."
                :bindings (trigger-bindings-for-class CdjStatus)
                :simulate (fn [_kind trigger compiled]
                            (simulate-trigger-event util/time-for-simulation sim-data/random-cdj-status
                                                    trigger compiled))}

   :beat {:title  "Beat Expression"
          :fn-sym 'beat
          :tip    "Called on each beat from the watched devices."
          :description
          "Called whenever a beat packet is received from the watched
  player(s). You can use this for beat-driven integrations with other
  systems.<p>

  The beat object that was received, a beat-link <a
  href=\"http://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/Beat.html\"><code>Beat</code></a>
  object, is available as <code>status</code>, and you can use normal
  Clojure <a href=\"http://clojure.org/reference/java_interop\">Java
  interop syntax</a> to access its fields and methods, but it is
  generally easier to use the convenience variables described below."
          :bindings (trigger-bindings-for-class Beat)
          :simulate (fn [_kind trigger compiled]
                      (simulate-trigger-event util/beat-for-simulation sim-data/random-beat trigger compiled))}

   :tracked {:title    "Tracked Update Expression"
             :fn-sym   'tracked-update
             :tip      "Called for each update from the player a trigger is tracking."
             :description
             "Called whenever a status update packet is received from
  the player a trigger is tracking, after the Enabled Filter
  Expression, if any, has had a chance to decide if the trigger is
  enabled, and after the Activaction or Deactivation expression, if
  appropriate. The status update object, a beat-link <a
  href=\"http://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/CdjStatus.html\"><code>CdjStatus</code></a>
  object, is available as <code>status</code>, and you can use normal
  Clojure <a href=\"http://clojure.org/reference/java_interop\">Java
  interop syntax</a> to access its fields and methods, but it is
  generally easier to use the convenience variables described below.
  If you want to only relay updates when the trigger is active (is
  enabled, and the watched player is playing), wrap your code inside a
  <code>when</code> expression conditioned on the
  <code>trigger-active?</code> convenience variable."
             :bindings (trigger-bindings-for-class CdjStatus)
             :simulate (fn [_kind trigger compiled]
                         (simulate-trigger-event util/time-for-simulation sim-data/random-cdj-status
                                                 trigger compiled))}

   :deactivation {:title  "Deactivation Expression"
                  :fn-sym 'deactivation
                  :tip    "Called when the trigger becomes disabled or idle."
                  :description
                  "Called when the trigger becomes disabled or when the last device it
  is watching stops playing, if it had been active. You can use this
  to trigger systems that do not respond to MIDI, or to send more
  detailed information than MIDI allows.<p>

  The status update object (if any) that caused the trigger to
  deactivate, a beat-link <a
  href=\"http://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/CdjStatus.html\"><code>CdjStatus</code></a>
  object, is available as <code>status</code>, and you can use normal
  Clojure <a href=\"http://clojure.org/reference/java_interop\">Java
  interop syntax</a> to access its fields and methods, but it is
  generally easier to use the convenience variables described
  below.<p>

  Note that sometimes
  <code>status</code> will be <code>nil</code>, such as when a device
  has disappeared or the trigger settings have been changed, so your
  expression must be able to cope with <code>nil</code> values for all
  the convenience variables that it uses."
                  :bindings    (trigger-bindings-for-class CdjStatus)
                  :nil-status? true
                  :simulate    (fn [_kind trigger compiled]
                                 (simulate-trigger-event util/time-for-simulation sim-data/random-cdj-status
                                                         trigger compiled))}

   :shutdown {:title    "Shutdown Expression"
              :fn-sym   'shutdown
              :tip      "Called once to release resources your trigger had been using."
              :description
              "Called when when the trigger is shutting down, either because it
  was deleted, the window was closed, or a new trigger file is being
  loaded. Close and release any system resources (such as network
  connections) that you opened in the Setup expression."
              :bindings (trigger-bindings-for-class nil)}))

(def ^:private editor-themes
  "The color themes to use in the code editor, indexed by the dark mode
  flag, so it can match the overall application look."
  (delay (seesaw/invoke-now
           (let [light (with-open [s (clojure.java.io/input-stream
                                      (clojure.java.io/resource "org/fife/ui/rsyntaxtextarea/themes/vs.xml"))]
                         (org.fife.ui.rsyntaxtextarea.Theme/load s))
                 dark  (with-open [s (clojure.java.io/input-stream
                                      (clojure.java.io/resource "org/fife/ui/rsyntaxtextarea/themes/dark.xml"))]
                         (org.fife.ui.rsyntaxtextarea.Theme/load s))]
             ;; Match the true-black Ultimate theme, so OLED screens stay dark behind code too.
             (set! (.-bgColor dark) palette/black)
             (set! (.-gutterBackgroundColor dark) palette/black)
             (set! (.-currentLineHighlight dark) palette/surface)
             {false light
              true  dark}))))

(defn trigger-index
  "Returns the index number associated with the trigger, for use in
  numbering editor windows."
  [trigger]
  (let [index (:index (seesaw/value trigger))]
    (subs index 0 (dec (count index)))))

(defn triggers-editor-title
  "Determines the title for a triggers editor window. If it is from an
  individual trigger, identifies it as such."
  [kind trigger global?]
  (let [title (get-in (if global? global-trigger-editors trigger-editors) [kind :title])]
    (if global?
      title
      (str "Trigger " (trigger-index trigger) " " title))))

(defn triggers-editor-symbol
  "Determines the symbol to use when compiling a function for a triggers
  editor window. If it is from an individual trigger, identifies it as
  such."
  [kind trigger global?]
  (let [sym (get-in (if global? global-trigger-editors trigger-editors) [kind :fn-sym] 'unknown-function)]
    (if global?
      sym
      (symbol (str "trigger-" (seesaw/user-data (seesaw/select trigger [:#index])) "-" (name sym))))))

(defn update-triggers-expression
  "Called when a triggers window expression's editor is ending and the
  user has asked to update the expression with the value they have
  edited. If `update-fn` is not nil, it will be called with no
  arguments."
  [kind trigger global? text update-fn]
  (swap! (seesaw/user-data trigger) update-in [:expression-fns] dissoc kind) ; In case parse fails, leave nothing there
  (let [text        (str/trim text)  ; Remove whitespace on either end
        editor-info (get (if global? global-trigger-editors trigger-editors) kind)]
    (try
      (when (seq text) ; If we got a new expression, try to compile it
        (if (= kind :shared)
          (expressions/define-shared-functions text (triggers-editor-title kind trigger global?))
          (swap! (seesaw/user-data trigger) assoc-in [:expression-fns kind]
                 (expressions/build-user-expression text (:bindings editor-info)
                                                    (merge {:description (triggers-editor-title kind trigger global?)
                                                            :fn-sym      (triggers-editor-symbol kind trigger global?)
                                                            :no-locals?  global?}
                                                           (select-keys editor-info [:nil-status?]))))))
      (when-let [editor (get-in @(seesaw/user-data trigger) [:expression-editors kind])]
        (dispose editor)                ; Close the editor
        (swap! (seesaw/user-data trigger) update-in [:expression-editors] dissoc kind))
      (swap! (seesaw/user-data trigger) assoc-in [:expressions kind] text) ; Save the new text
      (catch Throwable e
        (timbre/error e "Problem parsing" (:title editor-info))
        (seesaw/alert (str "<html>Unable to use " (:title editor-info)
                           ".<br><br>" e
                           (when-let [cause (.getCause e)] (str "<br>Cause: " (.getMessage cause)))
                           "<br><br>You may wish to check the log file for the detailed stack trace.")
                      :title "Exception during Clojure evaluation" :type :error))))
  (when update-fn
    (try
      (update-fn)
      (catch Throwable t
        (timbre/error t "Problem running expression editor update function.")))))

(def ^:private help-header
  "The HTML header added to style the help text."
  "<html><head><style type=\"text/css\">
body {
  font-family: \"Roboto\", \"Helvetica Neue\", Helvetica, Arial, sans-serif;
  line-height: 1.42857143;
  font-size 16pt;
}
code {
  color: #bbccff;
  font-size: 14pt;
  font-weight: bold;
}
a {
  color: #9999ff;
}
</style></head>")

(defn- triggers-locals-globals
  "Describes trigger locals and globals bindings when available."
  [kind global?]
  (when-not (= kind :shared)
    (str/join (concat ["<p>The " (when-not global? "atom
  <code>locals</code> is available for use by all expressions on this
  trigger, and the ")
                       "atom <code>globals</code> is shared across all expressions in any trigger."]))))

(defn- build-triggers-help
  "Create the help information for a triggers window editor with the
  specified kind."
  [kind global? editors]
  (let [editor-info (get editors kind)]
    (str/join (concat [help-header "<h1>Description</h1>"
                       (:description editor-info)
                       (triggers-locals-globals kind global?)]
                      (when (seq (:bindings editor-info))
                        (concat ["

  <h1>Values Available</h1>

  The following values are available for you to use in writing your expression:<dl>"]
                                (for [[sym spec] (into (sorted-map) (:bindings editor-info))]
                                  (str "<dt><code>" (name sym) "</code></dt><dd>" (:doc spec) "</dd>"))))
                      ["</dl>"]))))

(defn- confirm-close-if-dirty
  "Checks if an editor window has unsaved changes (which will be
  reflected by the enabled state of the supplied save action). If it
  does, bring the frame to the front and show a modal confirmation
  dialog. Return truthy if the editor should be closed."
  [^JFrame frame save-action]
  (or (not (seesaw/config save-action :enabled?))
      (do
        (.toFront frame)
        (util/confirm frame "Closing will discard the changes you made. Proceed?" :title "Discard Changes?"))))

(defn- build-search-listener
  "Creates the search coordination object that manages find and replace
  capabilities for an editor window."
  ^org.fife.rsta.ui.search.SearchListener [^RSyntaxTextArea editor status-label]
  (proxy [org.fife.rsta.ui.search.SearchListener] []
    (getSelectedText []
      (.getSelectedText editor))
    (searchEvent [^org.fife.rsta.ui.search.SearchEvent e]
      (let [type                 (.getType e)
            context              (.getSearchContext e)
            ^SearchResult result (cond
                                   (= type org.fife.rsta.ui.search.SearchEvent$Type/MARK_ALL)
                                   (org.fife.ui.rtextarea.SearchEngine/markAll editor context)

                                   (= type org.fife.rsta.ui.search.SearchEvent$Type/FIND)
                                   (let [res (org.fife.ui.rtextarea.SearchEngine/find editor context)]
                                     (when-not (.wasFound res)
                                       (.provideErrorFeedback (javax.swing.UIManager/getLookAndFeel) editor))
                                     res)

                                   (= type org.fife.rsta.ui.search.SearchEvent$Type/REPLACE)
                                   (let [res (org.fife.ui.rtextarea.SearchEngine/replace editor context)]
                                     (when-not (.wasFound res)
                                       (.provideErrorFeedback (javax.swing.UIManager/getLookAndFeel) editor))
                                     res)

                                   (= type org.fife.rsta.ui.search.SearchEvent$Type/REPLACE_ALL)
                                   (let [res (org.fife.ui.rtextarea.SearchEngine/replaceAll editor context)]
                                     (seesaw/alert (str (.getCount res) " occurrences replaced.")
                                                   :title "Replace Results")
                                     res)

                                   :else
                                   (timbre/warn "Unrecognized search event type:" type))
            text (if (and result (.wasFound result))
                   (str "Text found; occurences marked: " (.getMarkedCount result) ".")
                   (if (= type org.fife.rsta.ui.search.SearchEvent$Type/MARK_ALL)
                     (if (pos? (.getMarkedCount result))
                       (str "Occurrences marked: " (.getMarkedCount result) ".")
                       "")
                     "Text not found."))]
        #_(timbre/info type context)
        (seesaw/value! status-label text)))))

(defn- build-search-tools
  "Creates the find and replace dialogs and toolbars to work with an
  editor window."
  [^JFrame frame ^RSyntaxTextArea editor status-label]
  (let [listener        (build-search-listener editor status-label)
        find-dialog     (org.fife.rsta.ui.search.FindDialog. frame listener)
        replace-dialog  (org.fife.rsta.ui.search.ReplaceDialog. frame listener)
        find-toolbar    (org.fife.rsta.ui.search.FindToolBar. listener)
        replace-toolbar (org.fife.rsta.ui.search.ReplaceToolBar. listener)
        context         (.getSearchContext find-dialog)]
    (.setSearchContext replace-dialog context)
    (.setSearchContext find-toolbar context)
    (.setSearchContext replace-toolbar context)
    {:find-dialog     find-dialog
     :replace-dialog  replace-dialog
     :find-toolbar    find-toolbar
     :replace-toolbar replace-toolbar}))

(defn- build-find-dialog-action
  "Creates a menu action to show the Find dialog for an editor window."
  [^java.awt.Component find-dialog ^java.awt.Component replace-dialog]
  (seesaw/action :handler (fn [_]
                            (when (.isVisible replace-dialog) (.setVisible replace-dialog false))
                            (.setVisible find-dialog true))
                 :name "Show Find Dialog…"
                 :key "shift menu F"))

(defn- build-replace-dialog-action
  "Creates a menu action to show the Replace dialog for an editor
  window."
  [^java.awt.Component find-dialog ^java.awt.Component replace-dialog]
  (seesaw/action :handler (fn [_]
                            (when (.isVisible find-dialog) (.setVisible find-dialog false))
                            (.setVisible replace-dialog true))
                 :name "Show Replace Dialog…"
                 :key "shift menu R"))

(defn- build-go-to-line-action
  "Creates a menu action to jump to a particular source line for an
  editor window."
  [^JFrame frame ^RSyntaxTextArea editor ^java.awt.Component find-dialog ^java.awt.Component replace-dialog]
  (seesaw/action :handler (fn [_]
                            (when (.isVisible find-dialog) (seesaw/hide! find-dialog))
                            (when (.isVisible replace-dialog) (seesaw/hide! replace-dialog))
                            (let [dialog (org.fife.rsta.ui.GoToDialog. frame)]
                              (.setMaxLineNumberAllowed dialog (.getLineCount editor))
                              (seesaw/show! dialog)
                              (let [line (.getLineNumber dialog)]
                                (when (pos? line)
                                  (try
                                    (.setCaretPosition editor (.getLineStartOffset editor (dec line)))
                                    (catch Exception e
                                      (.provideErrorFeedback (javax.swing.UIManager/getLookAndFeel) editor)
                                      (timbre/error e "Problem going to editor line number")))))))
                 :name "Go To Line…"
                 :key "menu G"))

(defn- build-find-toolbar-action
  "Creates a menu action to show the Find toolbar for an editor window."
  [^org.fife.rsta.ui.CollapsibleSectionPanel editor-panel find-toolbar]
  (let [menu      (.getMenuShortcutKeyMask (.getToolkit editor-panel))
        keystroke (javax.swing.KeyStroke/getKeyStroke java.awt.event.KeyEvent/VK_F menu)
        action (.addBottomComponent editor-panel keystroke find-toolbar)]
    (.putValue action javax.swing.Action/NAME "Find…")
    action))

(defn- build-replace-toolbar-action
  "Creates a menu action to show the Replace toolbar for an editor
  window."
  [^org.fife.rsta.ui.CollapsibleSectionPanel editor-panel replace-toolbar]
  (let [menu      (.getMenuShortcutKeyMask (.getToolkit editor-panel))
        keystroke (javax.swing.KeyStroke/getKeyStroke java.awt.event.KeyEvent/VK_R menu)
        action (.addBottomComponent editor-panel keystroke replace-toolbar)]
    (.putValue action javax.swing.Action/NAME "Replace…")
    action))

(defn- build-load-action
  "Creates a menu action to load an editor window from the contents of a
  file."
  [^JFrame frame ^RSyntaxTextArea editor]
  (seesaw/action :handler (fn [_]
                            (when-let [file (chooser/choose-file frame :all-files? true
                                                                 :filters [["Clojure files" ["clj"]]])]
                              (try
                                (.setText editor (slurp file))
                                (.setCaretPosition editor 0)
                                (catch Exception e
                                  (timbre/error e "Problem loading" file)
                                  (seesaw/alert (str "<html>Unable to Load.<br><br>" e)
                                                :title "Problem Reading File" :type :error)))))
                 :name "Load from File"
                 :key "menu L"))

(defn- build-insert-action
  "Creates a menu action to insert the contents of a file into an editor
  window."
  [^JFrame frame ^RSyntaxTextArea editor]
  (seesaw/action :handler (fn [_]
                            (when-let [file (chooser/choose-file frame :all-files? true
                                                                 :filters [["Clojure files" ["clj"]]])]
                              (try
                                (.insert editor (slurp file) (.getCaretPosition editor))
                                (catch Exception e
                                  (timbre/error e "Problem inserting" file)
                                  (seesaw/alert (str "<html>Unable to Insert File Contents.<br><br>" e)
                                                :title "Problem Reading File" :type :error)))))
                 :name "Insert File Contents"
                 :key "menu I"))

(defn- build-save-action
  "Creates a menu action to save the contents of an editor window to a
  file."
  [^JFrame frame ^RSyntaxTextArea editor]
  (seesaw/action :handler (fn [_]
                            (when-let [file (chooser/choose-file frame :type :save
                                                                 :all-files? false
                                                                 :filters [["Clojure files" ["clj"]]])]
                              (when-let [file (util/confirm-overwrite-file file "clj" frame)]
                                (try
                                  (spit file (.getText editor))
                                  (catch Exception e
                                    (timbre/error e "Problem saving" file)
                                    (seesaw/alert (str "<html>Unable to Save.<br><br>" e)
                                                  :title "Problem Saving File" :type :error))))))
                 :name "Save to File"
                 :key "menu S"))

(defn- build-update-action
  "Creates a menu action to update the expression associated with an
  editor window."
  [^RSyntaxTextArea editor save-fn]
  (seesaw/action :handler (fn [_] (save-fn (.getText editor)))
                 :name "Update"
                 :key "menu U"
                 :enabled? false))

(defn- build-close-action
  "Creates a menu action to close an editor window."
  [^JFrame frame]
  (seesaw/action :handler (fn [_]
                            (.dispatchEvent frame (java.awt.event.WindowEvent.
                                                   frame java.awt.event.WindowEvent/WINDOW_CLOSING)))
                 :name "Close"
                 :key "menu W"))

(defn- build-menubar
  "Creates the menu bar for an editor window."
  [frame editor editor-panel update-action simulate-action
   {:keys [find-dialog replace-dialog find-toolbar replace-toolbar report-action]}]
  (seesaw/menubar
   :items [#_(seesaw/menu :text "File" :items (concat [load-action save-action]))  ; TODO: Add save/load capabilities?
           (seesaw/menu :text "File"
                        :items (concat [(build-load-action frame editor)
                                        (build-insert-action frame editor)
                                        (build-save-action frame editor)
                                        (seesaw/separator)
                                        update-action]
                                       (when simulate-action [simulate-action])
                                       (when report-action [report-action])
                                       [(seesaw/separator)
                                        (build-close-action frame)]))
           (seesaw/menu :text "Edit"
                        :items [(RTextArea/getAction RTextArea/UNDO_ACTION)
                                (RTextArea/getAction RTextArea/REDO_ACTION)
                                (RTextArea/getAction RTextArea/CUT_ACTION)
                                (RTextArea/getAction RTextArea/COPY_ACTION)
                                (RTextArea/getAction RTextArea/PASTE_ACTION)
                                (RTextArea/getAction RTextArea/DELETE_ACTION)
                                (RTextArea/getAction RTextArea/SELECT_ALL_ACTION)])
           (seesaw/menu :text "Search"
                        :items [(build-find-toolbar-action editor-panel find-toolbar)
                                (build-replace-toolbar-action editor-panel replace-toolbar)
                                (seesaw/separator)
                                (build-go-to-line-action frame editor find-dialog replace-dialog)
                                (seesaw/separator)
                                (build-find-dialog-action find-dialog replace-dialog)
                                (build-replace-dialog-action find-dialog replace-dialog)])
           (menus/build-help-menu)]))

(defn- build-trigger-simulate-action
  "Creates a menu action to simulate the expression associated with a
  trigger, if that is appropriate for the kind of expression."
  [^RSyntaxTextArea editor editors-map kind trigger global?]
  (when-let [simulate-fn (get-in editors-map [kind :simulate])]
    (seesaw/action
     :handler
     (fn [_]
       (let [source      (.getText editor)
             editor-info (get editors-map kind)
             compiled    (when-not (str/blank? source)
                           (try
                             (expressions/build-user-expression
                              source (:bindings editor-info)
                              (merge {:description (triggers-editor-title kind trigger global?)
                                      :fn-sym      (triggers-editor-symbol kind trigger global?)
                                      :no-locals?  global?}
                                     (select-keys editor-info [:nil-status? :no-locals?])))
                             (catch Throwable e
                               (timbre/error e "Problem parsing" (:title editor-info))
                               (seesaw/alert editor
                                             (str "<html>Unable to use " (:title editor-info)
                                                  ".<br><br>" e
                                                  (when-let [cause (.getCause e)]
                                                    (str "<br>Cause: " (.getMessage cause)))
                                                  "<br><br>You may wish to check the log file for the detailed stack trace.")
                                             :title "Exception during Clojure evaluation"
                                             :type :error))))]
         (when compiled
           (try
             (binding [*ns* (expressions/expressions-namespace)]
               (simulate-fn kind trigger compiled))
             (catch Throwable t
               (timbre/error t (str "Problem simulating expression:\n" t))
               (seesaw/alert editor
                             (str "<html>Problem simulating expression.<br><br>" t
                                  (when-let [cause (.getCause t)]
                                    (str "<br>Cause: " (.getMessage cause)))
                                  "<br><br>You may wish to check the log file for the detailed stack trace.")
                             :title "Exception during Clojure evaluation"
                             :type :error))))))
     :name "Simulate"
     :key "menu shift S"
     :enabled? false)))

(defn- ui-theme-changed
  "Called whenever the user interface theme has been changed, or dark
  mode has been entered or exited. Updates the window's interface to
  match the new theme."
  [editor dark? _preferences]
  (.apply ^org.fife.ui.rsyntaxtextarea.Theme (@editor-themes dark?) editor))

(defn- create-triggers-editor-window
  "Create and show a window for editing the Clojure code of a particular
  kind of Triggers window expression, with an update function to be
  called when the editor successfully updates the expression."
  [kind trigger update-fn]
  (let [global?         (:global @(seesaw/user-data trigger))
        text            (get-in @(seesaw/user-data trigger) [:expressions kind])
        save-fn         (fn [text] (update-triggers-expression kind trigger global? text update-fn))
        editors-map     (if global? global-trigger-editors trigger-editors)
        ^JFrame root    (seesaw/frame :title (triggers-editor-title kind trigger global?) :on-close :nothing
                                      :size [800 :by 600])
        editor          (RSyntaxTextArea. 16 80)
        scroll-pane     (org.fife.ui.rtextarea.RTextScrollPane. editor)
        editor-panel    (org.fife.rsta.ui.CollapsibleSectionPanel.)
        status-label    (seesaw/label)
        tools           (build-search-tools root editor status-label)
        update-action   (build-update-action editor save-fn)
        simulate-action (build-trigger-simulate-action editor editors-map kind trigger global?)
        ^JTextPane help (seesaw/styled-text :id :help :wrap-lines? true)
        dark?           (prefs/dark-mode?)
        theme-changed   (partial ui-theme-changed editor)]
    (.add editor-panel scroll-pane)
    (seesaw/config! scroll-pane :user-data theme-changed)  ; Avoid garbage collection while window is open.
    (.setSyntaxEditingStyle editor org.fife.ui.rsyntaxtextarea.SyntaxConstants/SYNTAX_STYLE_CLOJURE)
    (.setCodeFoldingEnabled editor true)
    (.setMarkOccurrences editor true)
    (.apply ^org.fife.ui.rsyntaxtextarea.Theme (@editor-themes dark?) editor)
    (seesaw/config! help :editable? false)
    (seesaw/config! root :content (mig/mig-panel :items [[editor-panel
                                                          "push 2, span 3, grow 100 100, wrap, sizegroup a"]

                                                         [status-label "align left, sizegroup b"]
                                                         [(if simulate-action
                                                            (seesaw/horizontal-panel
                                                             :items [update-action (seesaw/label "    ")
                                                                     simulate-action])
                                                            update-action)
                                                          "align center, push"]
                                                         [(seesaw/label "") "align right, sizegroup b, wrap"]

                                                         [(seesaw/scrollable help :hscroll :never)
                                                          "span 3, sizegroup a, gapy unrelated, width 100%"]]))
    (seesaw/config! root :menubar (build-menubar root editor editor-panel update-action simulate-action tools))
    (seesaw/config! editor :id :source)
    (seesaw/listen editor #{:remove-update :insert-update :changed-update}
                   (fn [e]
                     (seesaw/config! update-action :enabled?
                                     (not= (util/remove-blanks (get-in @(seesaw/user-data trigger) [:expressions kind]))
                                           (util/remove-blanks (seesaw/text e))))
                     (when simulate-action
                       (seesaw/config! simulate-action :enabled? (not (str/blank? (.getText editor)))))))
    (seesaw/value! root {:source text})
    (.setCaretPosition editor 0)
    (.discardAllEdits editor)
    (.setContentType help "text/html")
    (.setText help (build-triggers-help kind global? editors-map))
    (seesaw/scroll! help :to :top)
    (seesaw/listen help :hyperlink-update
                   (fn [^javax.swing.event.HyperlinkEvent e]
                     (let [type (.getEventType e)
                           url  (.getURL e)]
                       (when (= type (javax.swing.event.HyperlinkEvent$EventType/ACTIVATED))
                         (clojure.java.browse/browse-url url)))))
    (seesaw/listen root :window-closing (fn [_] (when (confirm-close-if-dirty root update-action)
                                                  (swap! (seesaw/user-data trigger) update-in [:expression-editors]
                                                         dissoc kind)
                                                  (prefs/unregister-ui-change-callback theme-changed)
                                                  (.dispose root))))
    (prefs/register-ui-change-callback theme-changed)
    (let [result
          (reify IExpressionEditor
            (retitle [_]
              (seesaw/config! root :title (triggers-editor-title kind trigger global?)))
            (show [_]
              (.setLocationRelativeTo root trigger)
              (seesaw/show! root)
              (.toFront root))
            (can-close? [_]  (confirm-close-if-dirty root update-action))
            (dispose [_]
              (swap! (seesaw/user-data trigger) update-in [:expression-editors] dissoc kind)
              (seesaw/dispose! root)))]
      (swap! (seesaw/user-data trigger) assoc-in [:expression-editors kind] result)
      result)))

(defn show-trigger-editor
  "Find or create the editor for the specified kind of expression
  associated with the specified trigger, make it visible, and add it
  to the trigger's list of active editors. Register an update function
  to be invoked with no arguments when the user has successfully
  updated the expression. Also supports being passed the top-level
  trigger frame, rather than an individual trigger, for editing global
  expressions."
  [kind trigger update-fn]
  (try
    (let [editor (or (get-in @(seesaw/user-data trigger) [:expression-editors kind])
                     (create-triggers-editor-window kind trigger update-fn))]
      (show editor))
    (catch Exception e
      (timbre/error e "Problem showing trigger" kind "editor"))))

(defn close-editor?
  "Tries to close an editor window. If `force?` is true, simply closes
  it and returns truthy. Otherwise, checks if it has any unsaved
  changes and if the user is willing to discard them. Returns falsey
  if the user wants to keep it open."
  [force? editor]
  (when (or force? (can-close? editor))
    (dispose editor)
    true))
