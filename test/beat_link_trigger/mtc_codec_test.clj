(ns beat-link-trigger.mtc-codec-test
  (:require [clojure.test :refer [deftest is testing]]
            [beat-link-trigger.mtc-codec :as codec]))

(deftest converts-milliseconds-to-timecode
  (is (= {:hours 0 :minutes 0 :seconds 0 :frames 0} (codec/ms->timecode 0 25)))
  (is (= {:hours 0 :minutes 0 :seconds 1 :frames 12} (codec/ms->timecode 1499 25)))
  (is (= {:hours 1 :minutes 2 :seconds 3 :frames 4}
         (codec/ms->timecode (+ 3600000 120000 3000 (* 4 40)) 25)))
  (is (= {:hours 0 :minutes 0 :seconds 0 :frames 29} (codec/ms->timecode 999 30)))
  (testing "Negative positions clamp to zero and hours wrap at 24"
    (is (= {:hours 0 :minutes 0 :seconds 0 :frames 0} (codec/ms->timecode -500 25)))
    (is (= 1 (:hours (codec/ms->timecode (* 25 3600000) 25))))))

(def ^:private tc {:hours 1 :minutes 23 :seconds 45 :frames 22})

(deftest builds-quarter-frames
  (let [pieces (mapv #(codec/quarter-frame % tc 25) (range 8))]
    (is (every? #(= 0xf1 (first %)) pieces))
    (is (= [0x06 0x11 0x2d 0x32 0x47 0x51 0x61 0x72] (mapv second pieces))
        "Frames 22, seconds 45, minutes 23, hours 1 with rate code 1 (25 fps)")
    (testing "Rate code for 30 fps"
      (is (= 0x76 (second (codec/quarter-frame 7 {:hours 0 :minutes 0 :seconds 0 :frames 0} 30)))))))

(deftest builds-full-frames
  (is (= [0xf0 0x7f 0x7f 0x01 0x01 0x21 23 45 22 0xf7] (codec/full-frame tc 25)))
  (is (= 0x01 (nth (codec/full-frame tc 24) 5)) "Rate code 0 for 24 fps"))

(defn- run-steps
  "Feeds observations through `step`, returning the messages per tick."
  [observations fps]
  (second (reduce (fn [[state out] obs]
                    (let [[state msgs] (codec/step state obs fps 0)]
                      [state (conj out msgs)]))
                  [codec/initial-state []]
                  observations)))

(deftest playback-sends-full-frame-then-quarter-frames
  (let [ticks (run-steps (for [i (range 10)] {:playing? true :pos-ms (+ 10000 (* i 10))}) 25)]
    (is (= 2 (count (first ticks))) "Starting playback relocates with a full frame, then piece 0")
    (is (= 0xf0 (ffirst (first ticks))))
    (is (every? #(= 1 (count %)) (rest ticks)) "Then one quarter frame per tick")
    (is (= [0 1 2 3 4 5 6 7 0 1]
           (map #(bit-shift-right (second (peek %)) 4) ticks))
        "Pieces cycle 0 to 7")))

(deftest pieces-carry-the-timecode-latched-at-piece-zero
  (testing "Every piece of one cycle describes 00:00:01:00 even though time moves on"
    (let [ticks   (run-steps (for [i (range 8)] {:playing? true :pos-ms (+ 1000 (* i 10))}) 25)
          nibbles (mapv #(bit-and (second (peek %)) 0x0f) ticks)]
      (is (= [0 0 1 0 0 0 0 2] nibbles)))))

(deftest jumps-relocate-with-a-full-frame
  (let [ticks (run-steps [{:playing? true :pos-ms 1000}
                          {:playing? true :pos-ms 1010}
                          {:playing? true :pos-ms 60000}  ; A hot cue jump.
                          {:playing? true :pos-ms 60010}]
                         25)]
    (is (= 0xf0 (first (first (nth ticks 2)))))
    (is (= 0 (bit-shift-right (second (peek (nth ticks 2))) 4)) "Restarts at piece 0 after a jump")
    (is (= 1 (count (nth ticks 3))))))

(deftest paused-sends-full-frames-only-when-moved
  (let [ticks (run-steps [{:playing? false :pos-ms 5000}
                          {:playing? false :pos-ms 5000}
                          {:playing? false :pos-ms 5000}
                          {:playing? false :pos-ms 9000}]
                         25)]
    (is (= [1 0 0 1] (map count ticks)))
    (is (every? #(= 0xf0 (ffirst %)) (filter seq ticks)))))

(deftest no-source-sends-nothing
  (is (= [[] []] (run-steps [{:playing? false :pos-ms nil} {:playing? true :pos-ms nil}] 25))))

(deftest offset-is-added
  (let [[_ msgs] (codec/step codec/initial-state {:playing? false :pos-ms 0} 25 3600000)]
    (is (= [0xf0 0x7f 0x7f 0x01 0x01 0x21 0 0 0 0xf7] (first msgs)) "Starts at 01:00:00:00")))

(deftest picks-the-active-player
  (is (= 2 (codec/active-player {1 {:playing? true} 2 {:playing? true}} 2)) "Tempo master wins when playing")
  (is (= 1 (codec/active-player {1 {:playing? true} 2 {:playing? false}} 2)) "Otherwise lowest playing")
  (is (nil? (codec/active-player {1 {:playing? false}} 1)))
  (is (= 3 (codec/active-player {3 {:playing? true} 4 {:playing? true}} nil))))
