(ns org.clojuriststogether.app.time
  (:require [clojure.string :as str]))

(defn now-ms [] (js/Date.now))

(defn iso
  "ISO-8601 UTC with milliseconds, the format the database stores."
  [ms]
  (.toISOString (js/Date. ms)))

(defn parse-ms
  "Epoch milliseconds for an ISO-8601 instant, accepting any number of fraction digits."
  [s]
  (when-not (str/blank? s)
    (let [[_ base fraction zone] (re-matches #"(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:\d{2})" s)]
      (when-not base (throw (ex-info (str "Invalid instant " s) {})))
      (js/Date.parse (str base "." (subs (str fraction "000") 0 3) zone)))))

(defn epoch-seconds [ms] (js/Math.floor (/ ms 1000)))
