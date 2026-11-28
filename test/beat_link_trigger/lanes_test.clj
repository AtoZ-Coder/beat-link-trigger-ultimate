(ns beat-link-trigger.lanes-test
  (:require [clojure.test :refer [deftest is testing]]
            [beat-link-trigger.lanes :as lanes])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defn- await-lane
  "Waits until the lane has no pending jobs, up to a second."
  [lane]
  (loop [tries 200]
    (when (and (pos? (lanes/pending lane)) (pos? tries))
      (Thread/sleep 5)
      (recur (dec tries)))))

(deftest runs-jobs-in-order
  (let [lane (lanes/make-lane 100)
        seen (atom [])]
    (doseq [i (range 20)]
      (is (true? (lanes/submit! lane #(swap! seen conj i)))))
    (await-lane lane)
    (is (= (range 20) @seen))))

(deftest a-throwing-job-does-not-stop-the-lane
  (let [lane (lanes/make-lane)
        seen (atom [])]
    (lanes/submit! lane #(throw (RuntimeException. "bad expression")))
    (lanes/submit! lane #(swap! seen conj :after))
    (await-lane lane)
    (is (= [:after] @seen))
    (is (zero? (lanes/pending lane)))))

(deftest submit-never-blocks-and-drops-when-backed-up
  (let [lane    (lanes/make-lane 3)
        release (CountDownLatch. 1)
        ran     (atom 0)
        job     #(do (.await release 2 TimeUnit/SECONDS) (swap! ran inc))
        started (System/nanoTime)
        results (doall (for [_ (range 6)] (lanes/submit! lane job)))
        elapsed (/ (- (System/nanoTime) started) 1e6)]
    (testing "The caller is not held up by a stuck job"
      (is (< elapsed 500)))
    (is (= [true true true false false false] results))
    (is (= 3 (lanes/dropped lane)))
    (.countDown release)
    (await-lane lane)
    (is (= 3 @ran))))

(deftest a-stuck-lane-does-not-delay-another
  (let [stuck   (lanes/make-lane)
        healthy (lanes/make-lane)
        release (CountDownLatch. 1)
        done    (CountDownLatch. 1)]
    (lanes/submit! stuck #(.await release 2 TimeUnit/SECONDS))
    (lanes/submit! healthy #(.countDown done))
    (is (.await done 1 TimeUnit/SECONDS) "The healthy lane ran while the other was stuck")
    (.countDown release)))

(deftest lane-for-reuses-lanes
  (let [owner (Object.)]
    (is (identical? (lanes/lane-for owner) (lanes/lane-for owner)))
    (is (not (identical? (lanes/lane-for owner) (lanes/lane-for (Object.)))))))

(deftest coalescing-updater-keeps-only-the-latest
  (let [scheduled (atom [])
        update!   (lanes/coalescing-updater #(swap! scheduled conj %))
        drawn     (atom [])]
    (doseq [i (range 100)]
      (update! :trigger-1 #(swap! drawn conj [:trigger-1 i])))
    (update! :trigger-2 #(swap! drawn conj [:trigger-2 0]))
    (is (= 2 (count @scheduled)) "One scheduled job per key, however many updates arrive")
    (doseq [job @scheduled] (job))
    (is (= [[:trigger-1 99] [:trigger-2 0]] @drawn) "Only the latest update for each key is drawn")
    (testing "After a job runs, the next update schedules again"
      (update! :trigger-1 #(swap! drawn conj [:trigger-1 100]))
      (is (= 3 (count @scheduled)))
      ((last @scheduled))
      (is (= [:trigger-1 100] (last @drawn))))))
