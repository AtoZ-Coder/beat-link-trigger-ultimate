(ns beat-link-trigger.sim-data
  "Creates random beat and status objects for simulating expression
  calls, consistent with the simulated track when there is one."
  (:require [beat-link-trigger.util :as util])
  (:import [org.deepsymmetry.beatlink Beat Util]
           [org.deepsymmetry.beatlink.data BeatGrid TrackPositionUpdate]))

(defn- bpm-at-beat
  "Finds the actual track tempo at the specified beat, for use when
  simulating with actual track data."
  [beat]
  (let [from-grid (.getBpm ^BeatGrid (:grid util/*simulating*) beat)]
    (if (zero? from-grid)
      (long (* (get-in util/*simulating* [:metadata :starting-tempo] 120) 100))
      from-grid)))

(defn random-beat
  "Creates a [`Beat`
  object](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/Beat.html)
  with random attributes for simulating expression calls. If a
  simulation context has been set up, makes it consistent with that
  data. If provided, the supplied options are used to further
  configure the object."
  ([]
   (random-beat {}))
  ([options]
   (let [chosen-beat (:beat util/*simulating*)
         beat        (if chosen-beat
                       (.getBeatWithinBar ^BeatGrid (:grid util/*simulating*) chosen-beat)
                       (inc (rand-int 4)))
         bpm         (if chosen-beat
                       (bpm-at-beat chosen-beat)
                       (+ 4000 (rand-int 12000)))]
     (util/simulate-beat (merge {:beat          beat
                                 :device-number (inc (rand-int 6))
                                 :bpm           bpm}
                                ;; TODO: Add next beats/bars information.
                                options)))))

(defn position-from-random-beat
  "When simulating a beat-TPU tuple, creates the `TrackPositionUpdate`
  consistent with the simulation context and chosen `Beat`."
  [^Beat beat-object]
  (let [{:keys [beat grid time]} util/*simulating*]
    (TrackPositionUpdate. (System/nanoTime) time beat true true (Util/pitchToMultiplier (.getPitch beat-object))
                          false grid)))

(defn random-cdj-status
  "Creates a [`CdjStatus`
  object](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/CdjStatus.html)
  with random attributes for simulating expression calls. If a
  simulation context has been set up, makes it consistent with that
  data. If provided, the supplied options are used to further
  configure the object."
  ([]
   (random-cdj-status {}))
  ([options]
   (let [device         (inc (rand-int 6))
         chosen-time    (:time util/*simulating*)
         ^BeatGrid grid (:grid util/*simulating*)
         chosen-beat    (when chosen-time (.findBeatAtTime grid chosen-time))]
     (util/simulate-player-status (merge {:bb            (if chosen-beat
                                                           (.getBeatWithinBar grid chosen-beat)
                                                           (inc (rand-int 4)))
                                          :beat          (or chosen-beat (rand-int 2000))
                                          :device-number device
                                          :bpm           (if chosen-beat
                                                           (bpm-at-beat chosen-beat)
                                                           (+ 4000 (rand-int 12000)))
                                          :d-r           device
                                          :s-r           2
                                          :t-r           1
                                          :rekordbox     (inc (rand-int 1000))
                                          :f             0x40}
                                         options)))))

(defn random-beat-or-status
  "Creates either a [`Beat`
  object](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/Beat.html)
  or a [`CdjStatus`
  object](https://deepsymmetry.org/beatlink/apidocs/org/deepsymmetry/beatlink/CdjStatus.html)
  with random attributes for simulating expression calls. If provided,
  the supplied options are used to further configure the `CdjStatus`
  object when one is being created."
  ([]
   (random-beat-or-status {}))
  ([options]
   (if (zero? (rand-int 2))
     (random-beat options)
     (random-cdj-status options))))

