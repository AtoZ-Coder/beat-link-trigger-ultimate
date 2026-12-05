(ns beat-link-trigger.tempo-out-test
  (:require [clojure.test :refer [deftest is]]
            [beat-link-trigger.tempo-out :as tempo-out]))

(deftest rounds-bpm
  (is (= 128.0 (tempo-out/round-bpm 127.96)))
  (is (= 127.9 (tempo-out/round-bpm 127.94)))
  (is (= 174.0 (tempo-out/round-bpm 174.0))))

(deftest resolume-scale
  (is (= 0.0 (tempo-out/resolume-value 20.0)))
  (is (= 1.0 (tempo-out/resolume-value 500.0)))
  (is (< (Math/abs (- 0.2083333 (tempo-out/resolume-value 120.0))) 1e-6))
  (is (= 0.0 (tempo-out/resolume-value 5.0)))
  (is (= 1.0 (tempo-out/resolume-value 900.0))))

(deftest tempo-messages-per-kind
  (let [[[address value]] (tempo-out/tempo-messages (tempo-out/new-target :resolume "R") 128.0)]
    (is (= "/composition/tempocontroller/tempo" address))
    (is (instance? Float value)))
  (is (= [["/gma3/cmd" "Master 3.1 At BPM 128.0"]]
         (tempo-out/tempo-messages (tempo-out/new-target :ma3 "MA") 128.0)))
  (is (= [["/cmd" "Master 2.4 At BPM 99.5"]]
         (tempo-out/tempo-messages (assoc (tempo-out/new-target :ma3 "MA") :address "/cmd" :master "2.4") 99.5)))
  (is (nil? (tempo-out/tempo-messages (assoc (tempo-out/new-target :ma3 "MA") :master "x; Off") 128.0)))
  (is (= [["/blt/bpm" (float 128.0)]] (tempo-out/tempo-messages (tempo-out/new-target :osc "TD") 128.0)))
  (is (= [["/td/bpm" (float 128.0)]]
         (tempo-out/tempo-messages (assoc (tempo-out/new-target :osc "TD") :address "/td/") 128.0))))

(deftest beat-messages-per-kind
  (let [res (tempo-out/new-target :resolume "R")]
    (is (empty? (tempo-out/beat-messages res 1)))
    (is (empty? (tempo-out/beat-messages res 2)))
    (is (empty? (tempo-out/beat-messages (assoc res :resync? true) 1 0)) "old always-on flag is ignored")
    (is (empty? (tempo-out/beat-messages res 1 0)) "resync is off by default")
    (let [on (assoc res :resync-on? true)]
      (is (= 4 (tempo-out/resync-bars on)))
      (is (= [["/composition/tempocontroller/resync" (int 1)]] (tempo-out/beat-messages on 1 0)))
      (is (empty? (tempo-out/beat-messages on 1 1)))
      (is (empty? (tempo-out/beat-messages on 1 3)))
      (is (= [["/composition/tempocontroller/resync" (int 1)]] (tempo-out/beat-messages on 1 8)))
      (is (empty? (tempo-out/beat-messages on 2 8)) "only on the downbeat")
      (is (empty? (tempo-out/beat-messages on 1 nil)) "no bar, no resync")
      (is (seq (tempo-out/beat-messages (assoc on :resync-bars 1) 1 5)))
      (is (= 4 (tempo-out/resync-bars (assoc on :resync-bars 0))))))
  (is (= 0 (tempo-out/bar-from-status 1 1)))
  (is (= 1 (tempo-out/bar-from-status 5 1)))
  (is (= 1 (tempo-out/bar-from-status 4 4)) "status lagging one beat behind the downbeat")
  (is (nil? (tempo-out/bar-from-status -1 1)))
  (let [td (assoc (tempo-out/new-target :osc "TD") :downbeat? true)]
    (is (= [["/blt/beat" (int 1)] ["/blt/downbeat" (int 1)]] (tempo-out/beat-messages td 1)))
    (is (= [["/blt/beat" (int 3)]] (tempo-out/beat-messages td 3))))
  (is (empty? (tempo-out/beat-messages (tempo-out/new-target :ma3 "MA") 1))))

(deftest titan-urls
  (let [t (tempo-out/new-target :titan "Avo")]
    (is (= "127.0.0.1:4430" (:host-port t)))
    (is (= "http://10.0.0.5:4430/titan/script/2/Masters/SetSpeed?handle_titanId=1612&value=128.0"
           (tempo-out/titan-url "10.0.0.5:4430" (:address t) 128.04)))
    (is (nil? (tempo-out/titan-url "10.0.0.5" (:address t) 128.0)))
    (is (nil? (tempo-out/titan-url "10.0.0.5:4430" "/titan/no-placeholder" 128.0)))
    (is (nil? (tempo-out/tempo-messages t 128.0)) "Titan is not sent over OSC")))

(deftest keep-alive-timing
  (is (= 1000 (tempo-out/keep-alive-ms {:kind :resolume})))
  (is (= 5000 (tempo-out/keep-alive-ms {:kind :ma3})))
  (is (= 5000 (tempo-out/keep-alive-ms {:kind :titan}))))
