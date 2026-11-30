(ns beat-link-trigger.problems-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [beat-link-trigger.log-limit :as log-limit]
            [beat-link-trigger.problems :as problems]))

(use-fixtures :each (fn [f] (problems/clear!) (log-limit/reset-all!) (f) (problems/clear!)))

(deftest records-and-counts
  (problems/record! "first")
  (problems/record! "second" (RuntimeException. "boom"))
  (let [{:keys [count recent]} (problems/current)]
    (is (= 2 count))
    (is (= ["first" "second"] (map :summary recent)))
    (is (nil? (:detail (first recent))))
    (is (re-find #"boom" (:detail (second recent))))))

(deftest history-is-bounded
  (dotimes [i (+ problems/max-kept 10)]
    (problems/record! (str "problem " i)))
  (let [state (problems/current)]
    (is (= (+ problems/max-kept 10) (:count state)) "The count keeps growing")
    (is (= problems/max-kept (count (:recent state))) "Only the newest are kept")
    (is (= (str "problem " (+ problems/max-kept 9)) (:summary (peek (:recent state)))))))

(deftest listeners-are-notified-and-isolated
  (let [seen   (atom [])
        good   (fn [state] (swap! seen conj (:count state)))
        broken (fn [_] (throw (RuntimeException. "listener bug")))]
    (problems/add-listener! broken)
    (problems/add-listener! good)
    (try
      (testing "A throwing listener does not stop others or escape record!"
        (is (nil? (problems/record! "x")))
        (is (= [1] @seen)))
      (finally
        (problems/remove-listener! broken)
        (problems/remove-listener! good)))))

(deftest clear-resets
  (problems/record! "x")
  (problems/clear!)
  (is (= {:count 0 :recent []} (problems/current))))

(deftest repeats-are-counted-but-not-repeated
  (dotimes [_ 100]
    (problems/record! "same problem"))
  (let [{:keys [count recent]} (problems/current)]
    (is (= 100 count) "Every occurrence is counted")
    (is (= ["same problem"] (map :summary recent)) "Only the first is shown within the window")))
