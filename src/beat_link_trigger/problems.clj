(ns beat-link-trigger.problems
  "Collects problems that happen while the app is running, so they can
  be shown without modal dialogs. A modal dialog blocks the thread that
  opens it until someone clicks OK, which during a show can stall beat
  delivery or a network reconnect. Problems recorded here are logged,
  kept in a short history, and announced to listeners (such as the
  status bar in the Triggers window)."
  (:require [beat-link-trigger.log-limit :as log-limit]
            [taoensso.timbre :as timbre]))

(def max-kept
  "How many recent problems we keep in memory for display."
  50)

(defonce ^{:private true
           :doc "The total count of problems seen since the last clear,
  and the most recent ones, newest last."}
  state
  (atom {:count 0 :recent []}))

(defonce ^{:private true
           :doc "Functions called with the new state whenever a problem
  is recorded or the problems are cleared."}
  listeners
  (atom #{}))

(defn- notify-listeners
  [new-state]
  (doseq [f @listeners]
    (try
      (f new-state)
      (catch Throwable t
        (timbre/error t "Problem notifying problem listener")))))

(defn add-problem
  "Pure function that adds a problem entry to a state map, trimming the
  history to `max-kept` entries."
  [current entry]
  (let [recent (conj (:recent current) entry)]
    (assoc current
           :count (inc (:count current))
           :recent (if (> (count recent) max-kept)
                     (subvec recent (- (count recent) max-kept))
                     recent))))

(defn record!
  "Logs a problem and records it for non-blocking display. `summary` is
  a short human-readable description. `throwable` is optional. Never
  throws, and never blocks on the user, so it is safe to call from any
  thread, including the ones that deliver beats and status packets."
  ([summary]
   (record! summary nil))
  ([summary throwable]
   (try
     ;; The same problem repeating (for example on every status packet) is
     ;; logged and shown at most once every few seconds, but still counted.
     (if-let [skipped (log-limit/report? [::problem (str summary)])]
       (let [summary   (str summary (log-limit/skipped-note skipped))
             _         (if throwable
                         (timbre/error throwable summary)
                         (timbre/error summary))
             entry     {:summary   summary
                        :detail    (when throwable (str throwable))
                        :timestamp (System/currentTimeMillis)}
             new-state (swap! state add-problem entry)]
         (notify-listeners new-state))
       (swap! state update :count inc))
     (catch Throwable t
       (timbre/error t "Problem recording problem" summary)))
   nil))

(defn current
  "Returns the current problem state: a map with `:count` and `:recent`."
  []
  @state)

(defn clear!
  "Forgets all recorded problems."
  []
  (notify-listeners (reset! state {:count 0 :recent []})))

(defn add-listener!
  "Registers a function to be called with the new state whenever it
  changes."
  [f]
  (swap! listeners conj f))

(defn remove-listener!
  "Stops calling a function registered with `add-listener!`."
  [f]
  (swap! listeners disj f))
