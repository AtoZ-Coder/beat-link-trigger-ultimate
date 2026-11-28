(ns beat-link-trigger.lanes
  "Lanes run user expression code off the threads that deliver beats
  and status packets. Each lane runs its jobs one at a time, in order,
  on its own background thread, so a slow or stuck expression delays
  only its own lane, never other triggers or packet delivery. A lane
  that falls too far behind drops new jobs instead of queueing them
  without limit."
  (:require [taoensso.timbre :as timbre]))

(def default-max-pending
  "How many jobs a lane can have waiting before it starts dropping new
  ones."
  8)

(defn make-lane
  "Creates a lane that holds at most `max-pending` waiting jobs."
  ([]
   (make-lane default-max-pending))
  ([max-pending]
   {:agent       (agent nil :error-mode :continue
                        :error-handler (fn [_ t] (timbre/error t "Problem running job in lane")))
    :pending     (atom 0)
    :dropped     (atom 0)
    :max-pending max-pending}))

(defn submit!
  "Queues the no-argument function `f` to run on the lane. Returns
  `true` if it was queued, `false` if it was dropped because the lane
  is backed up. Never blocks the caller, and exceptions thrown by `f`
  are logged without affecting later jobs."
  [{:keys [agent pending dropped max-pending]} f]
  (if (> (swap! pending inc) max-pending)
    (do (swap! pending dec)
        (swap! dropped inc)
        false)
    (do (send-off agent (fn [_]
                          (try
                            (f)
                            (catch Throwable t
                              (timbre/error t "Problem running job in lane"))
                            (finally
                              (swap! pending dec)))
                          nil))
        true)))

(defn pending
  "How many jobs are waiting or running on the lane."
  [lane]
  @(:pending lane))

(defn dropped
  "How many jobs the lane has dropped because it was backed up."
  [lane]
  @(:dropped lane))

(defonce ^{:private true
           :doc "Lanes keyed by owner. Weak keys, so a lane goes away
  when its owner (such as a deleted trigger row) is garbage collected."}
  lanes
  (java.util.Collections/synchronizedMap (java.util.WeakHashMap.)))

(defn lane-for
  "Returns the lane belonging to `owner`, creating it if needed."
  [owner]
  (locking lanes
    (or (.get ^java.util.Map lanes owner)
        (let [lane (make-lane)]
          (.put ^java.util.Map lanes owner lane)
          lane))))

(defn coalescing-updater
  "Returns a function `(update! k f)` for user interface updates that
  can arrive faster than they can be drawn, such as one per status
  packet. It hands at most one job per key `k` to `schedule!` at a
  time. If more updates for the same key arrive before that job runs,
  only the latest `f` runs. `schedule!` is called with a no-argument
  function, usually `seesaw/invoke-later`'s functional form."
  [schedule!]
  (let [pending (java.util.concurrent.ConcurrentHashMap.)]
    (fn [k f]
      (when (nil? (.put pending k f))
        (schedule! (fn []
                     (when-let [g (.remove pending k)]
                       (g))))))))
