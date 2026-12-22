(ns org.clojuriststogether.app.json)

(defn parse [s]
  (js->clj (js/JSON.parse s) :keywordize-keys true))

(defn stringify
  ([value] (js/JSON.stringify (clj->js value)))
  ([value indent] (js/JSON.stringify (clj->js value) nil indent)))
