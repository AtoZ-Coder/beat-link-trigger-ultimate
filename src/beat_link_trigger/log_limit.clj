(ns beat-link-trigger.log-limit
  "Keeps an error that repeats many times a second (a dead MIDI port,
  an unreachable OSC target, a broken expression run on every packet)
  from flooding the log. The first occurrence of each kind of problem
  is logged in full. Repeats within a window are counted but not
  logged, and the next report after the window says how many were
  skipped. The log rotates at a small size, so without this one noisy
  problem would push everything useful out of it within seconds."
  (:require [taoensso.timbre :as timbre]))

(def default-window-ms
  "How long to stay quiet about a problem after reporting it."
  10000)

(defn check
  "Pure function that decides whether a problem identified by `k`
  should be reported at time `now`. `state` maps keys to
  `{:until ms :skipped n}`. Returns `[new-state report? skipped]`,
  where `skipped` is how many repeats were held back since the last
  report (only meaningful when `report?` is true)."
  [state k now window-ms]
  (let [{:keys [until skipped] :or {skipped 0}} (get state k)]
    (if (and until (< now until))
      [(assoc state k {:until until :skipped (inc skipped)}) false 0]
      [(assoc state k {:until (+ now window-ms) :skipped 0}) true skipped])))

(defonce ^{:private true :doc "Rate-limit state, see `check`."}
  state
  (atom {}))

(defn reset-all!
  "Forgets every problem seen so far, so the next of each is reported."
  []
  (reset! state {}))

(defn report?
  "Records an occurrence of the problem identified by `k`. Returns `nil`
  when it should stay quiet, or the number of repeats skipped since the
  last report (often 0) when it should be reported. Never throws."
  ([k]
   (report? k default-window-ms))
  ([k window-ms]
   (try
     (let [now    (System/currentTimeMillis)
           result (volatile! nil)]
       (swap! state (fn [s]
                      (let [[s' report? skipped] (check s k now window-ms)]
                        (vreset! result (when report? skipped))
                        s')))
       @result)
     (catch Throwable _ 0))))

(defn skipped-note
  "Text to append to a message saying how many repeats were skipped."
  [skipped]
  (when (and skipped (pos? skipped))
    (str " (repeated " skipped " more times since the last report)")))

(defn error!
  "Logs `msg` and the optional `throwable` at error level, at most once
  per window for the key `k`. Never throws."
  ([k msg]
   (error! k nil msg))
  ([k throwable msg]
   (when-let [skipped (report? k)]
     (try
       (if throwable
         (timbre/error throwable (str msg (skipped-note skipped)))
         (timbre/error (str msg (skipped-note skipped))))
       (catch Throwable _)))
   nil))
