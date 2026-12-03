(ns beat-link-trigger.rules-test
  (:require [clojure.test :refer [deftest is testing]]
            [beat-link-trigger.rules :as rules]))

(def targets {"Resolume" :resolume "Avo" :titan})

(def song-rule
  (assoc (rules/new-rule)
         :name "Strobe Anthem"
         :conditions [{:field :title :op :is :text "Strobe Anthem"} {:field :on-air :yes? true}
                      {:field :playing :yes? true}]
         :then [{:type :osc :target "Resolume" :address "/composition/layers/1/clips/3/connect"
                 :value-type :number :value "1"}
                {:type :titan-fire :target "Avo" :playback 5 :level 50}]))

(defn snap [n & {:as m}]
  (merge {:n n :playing? true :on-air? true :title "Strobe Anthem" :track [1 "USB_SLOT" 7] :beat 1 :time 0
          :hot-cues {} :memory-cues []}
         m))

(deftest validates
  (is (= [] (rules/problems song-rule targets)))
  (is (some #(re-find #"name" %) (rules/problems (assoc song-rule :name "") targets)))
  (is (some #(re-find #"start with /" %)
            (rules/problems (assoc-in song-rule [:then 0 :address] "blt/x") targets)))
  (is (some #(re-find #"doesn't exist" %)
            (rules/problems (assoc-in song-rule [:then 0 :target] "Gone") targets)))
  (is (some #(re-find #"can't take OSC" %)
            (rules/problems (assoc-in song-rule [:then 0 :target] "Avo") targets)))
  (is (= ["This rule is damaged. Edit it or delete it."] (rules/problems {:conditions 5 :name "x"} targets))))

(deftest parses-what-people-type
  (is (= 128 (rules/parse-number " 128 ")))
  (is (= 0.5 (rules/parse-number ".5")))
  (is (nil? (rules/parse-number "NaN")))
  (is (= 84000 (rules/parse-time "1:24")))
  (is (= 84000 (rules/parse-time "84")))
  (is (nil? (rules/parse-time "1:75")))
  (is (= "1:24" (rules/format-time 84500))))

(deftest while-true-waits-out-flicker
  (let [snaps {2 (snap 2)}
        [st e] (rules/step-while song-rule {} snaps 1000)]
    (is (nil? e) "not before the flicker guard")
    (let [[st e s] (rules/step-while song-rule st snaps 1200)]
      (is (= :start e))
      (is (= 2 (:n s)))
      (testing "a fader bump shorter than the guard doesn't end it"
        (let [[st e] (rules/step-while song-rule st {2 (snap 2 :on-air? false)} 1300)
              [st e2] (rules/step-while song-rule st snaps 1350)]
          (is (nil? e))
          (is (nil? e2))
          (testing "player gone ends it"
            (let [[st _] (rules/step-while song-rule st {} 2000)
                  [_ e] (rules/step-while song-rule st {} 2200)]
              (is (= :end e)))))))))

(deftest quiet-load-waits-for-a-change
  (let [snaps {1 (snap 1)}
        [st e] (rules/step-while song-rule {:raw true :since 0 :quiet? true} snaps 5000)]
    (is (nil? e))
    (let [[st _] (rules/step-while song-rule st {} 5100)]
      (is (not (:quiet? st))))))

(deftest hot-cue-fires-once-per-pass
  (let [rule  (assoc song-rule :fires :moment :event {:type :hot-cue :n 3})
        cues  {3 10000}
        at    (fn [t] {1 (snap 1 :time t :hot-cues cues)})
        [st f1] (rules/step-moment rule {} (at 9000) (at 9980))
        [st f2] (rules/step-moment rule st (at 9980) (at 10020))
        [st f3] (rules/step-moment rule st (at 10020) (at 10500))
        [st f4] (rules/step-moment rule st (at 10500) (at 12000))
        [_ f5]  (rules/step-moment rule st (at 12000) (at 10005))]
    (is (= 1 (count f1)) "near the cue counts")
    (is (empty? f2))
    (is (empty? f3))
    (is (empty? f4))
    (is (= 1 (count f5)) "jumping back onto the cue fires again")))

(deftest bar-moment
  (let [rule (assoc song-rule :fires :moment :event {:type :bar :n 2})
        [_ f] (rules/step-moment rule {} {1 (snap 1 :beat 4)} {1 (snap 1 :beat 5)})]
    (is (= 1 (count f)))))

(deftest values-and-undo
  (is (= (int 1) (rules/action-value {:value-type :number :value "1"} nil)))
  (is (= (float 128.0) (rules/action-value {:value-type :bpm} {:bpm 128.0})))
  (is (= 3 (rules/action-value {:value-type :beat} {:beat 7})))
  (is (= [{:type :osc :target "Resolume" :address "/composition/layers/1/clips/3/connect"
           :value-type :number :value "0"}
          {:type :titan-release :target "Avo" :playback 5 :level 50}]
         (rules/end-actions song-rule))))

(deftest titan-paths
  (is (= "/titan/script/Playbacks/FirePlaybackAtLevel?userNumber=5&level=0.50&bool=false"
         (rules/titan-path "/titan/script/Masters/SetSpeed?x={bpm}" {:type :titan-fire :playback 5 :level 50})))
  (is (= "/titan/script/2/Playbacks/KillPlayback?handle_userNumber=5"
         (rules/titan-path "/titan/script/2/Masters/SetSpeed?x={bpm}" {:type :titan-release :playback 5}))))

(deftest summarizes
  (is (clojure.string/starts-with?
       (clojure.string/join " " (map second (rules/summary (assoc song-rule :fires :moment
                                                                   :event {:type :hot-cue :n 3}))))
       "AT hot cue C WHEN Any player, Track title is \"Strobe Anthem\", On-Air, Playing THEN Resolume")))

(deftest typed-targets
  (is (rules/direct-target? "192.168.1.50:7000"))
  (is (rules/direct-target? "localhost:9000"))
  (is (not (rules/direct-target? "192.168.1.300:7000")))
  (is (not (rules/direct-target? "192.168.1.50")))
  (is (not (rules/direct-target? "Resolume"))))
