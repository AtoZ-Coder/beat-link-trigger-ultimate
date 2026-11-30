(ns beat-link-trigger.djm-codec-test
  (:require [clojure.test :refer [deftest is testing]]
            [beat-link-trigger.djm-codec :as codec]))

(deftest parses-channel-messages
  (is (= {:type :cc :channel 1 :number 17 :value 127} (codec/parse-short-message 0xb0 17 127)))
  (is (= {:type :cc :channel 16 :number 11 :value 64} (codec/parse-short-message 0xbf 11 64)))
  (is (= {:type :note :channel 2 :number 10 :value 0} (codec/parse-short-message 0x81 10 99)))
  (is (nil? (codec/parse-short-message 0xf8 0 0)) "clock is ignored"))

(deftest applies-control-changes
  (let [s (-> codec/empty-state
              (codec/apply-cc nil 1 17 127)
              (codec/apply-cc nil 1 92 0)
              (codec/apply-cc nil 1 11 127)
              (codec/apply-cc nil 1 66 127)
              (codec/apply-cc nil 1 127 5))]
    (is (= 1.0 (get-in s [:channels 1 :fader])))
    (is (= 0.0 (get-in s [:channels 4 :mid])))
    (is (= 1.0 (get-in s [:global :crossfader])))
    (is (= :b (get-in s [:channels 2 :assign])))
    (is (= s (codec/apply-cc s nil 1 127 9)) "unknown controls change nothing"))
  (testing "listening on one MIDI channel ignores the others"
    (is (= codec/empty-state (codec/apply-cc codec/empty-state 3 1 17 127)))
    (is (= 1.0 (get-in (codec/apply-cc codec/empty-state 3 3 17 127) [:channels 1 :fader])))))

(deftest estimates-audible-level
  (is (= 0.0 (codec/audible-level {:fader 1.0} 0.5 false)) "mixer says off air")
  (is (= 1.0 (codec/audible-level {} nil true)) "on air with no MIDI")
  (is (nil? (codec/audible-level {} nil nil)))
  (is (= 0.5 (codec/audible-level {:fader 0.5} nil nil)))
  (is (= 0.0 (codec/audible-level {:fader 1.0 :assign :a} 1.0 nil)) "A side with crossfader hard B")
  (is (= 1.0 (codec/audible-level {:fader 1.0 :assign :b} 1.0 nil)))
  (is (= 1.0 (codec/audible-level {:fader 1.0 :assign :thru} 0.0 nil))))

(deftest applies-buttons-and-effects
  (let [s (-> codec/empty-state
              (codec/apply-note nil 1 11 127)
              (codec/apply-note nil 1 3 127)
              (codec/apply-note nil 1 87 127)
              (codec/apply-cc nil 1 55 127)
              (codec/apply-cc nil 1 114 127)
              (codec/apply-cc nil 1 26 127))]
    (is (true? (get-in s [:channels 2 :cue-a])))
    (is (= 3 (get-in s [:global :beat-fx :assign])))
    (is (= :filter (get-in s [:global :color-fx :selected])))
    (is (= "ECHO" (get-in s [:global :beat-fx :effect])))
    (is (true? (get-in s [:global :beat-fx :on])))
    (is (= 1.0 (get-in s [:global :phones-a :level])))
    (is (false? (get-in (codec/apply-note s nil 1 11 0) [:channels 2 :cue-a])))
    (is (nil? (get-in (codec/apply-note s nil 1 87 0) [:global :color-fx :selected])))))
