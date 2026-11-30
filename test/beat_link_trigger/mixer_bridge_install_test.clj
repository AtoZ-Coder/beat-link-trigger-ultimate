(ns beat-link-trigger.mixer-bridge-install-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [beat-link-trigger.mixer-bridge-install :as install]))

(deftest config-uses-broadcast-and-port
  (let [text (install/config-text 9123)]
    (is (str/includes? text "option targets 'auto'"))
    (is (str/includes? text "option port '9123'"))))

(deftest upload-script-writes-each-file
  (let [script (#'install/upload-script [["/tmp/a" "one\n"] ["/tmp/b" "two"]])]
    (is (str/includes? script "cat > /tmp/a <<'DJM_BRIDGE_EOF'\none\nDJM_BRIDGE_EOF\n"))
    (is (str/includes? script "two\nDJM_BRIDGE_EOF\n"))))
