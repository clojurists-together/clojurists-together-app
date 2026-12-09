(ns org.clojuriststogether.app.test-util
  (:require [cljs.test :refer [is]]
            [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.json :as json]))

(defn finish
  "Ends an async test once the promise settles, failing it on rejection."
  [promise done]
  (-> promise
      (p/catch (fn [e] (is (nil? e) (str "Unexpected error: " e (some-> e .-stack)))))
      (p/finally (fn [] (done)))))

(defn with-fetch
  "Stubs globalThis.fetch with (respond request) → {:status :body :headers} for the duration
  of (run requests). Each request is {:url :method :headers :body}."
  [respond run]
  (let [original js/globalThis.fetch
        requests (atom [])]
    (set! js/globalThis.fetch
          (fn [url ^js init]
            (let [init (or init #js {})
                  request {:url (str url)
                           :method (or (.-method init) "GET")
                           :headers (js->clj (.-headers init))
                           :body (.-body init)
                           :redirect (.-redirect init)}]
              (swap! requests conj request)
              (p/let [{:keys [status body headers]} (respond request)]
                (js/Response. (if (or (string? body) (nil? body)) body (json/stringify body))
                              (clj->js {:status (or status 200) :headers (or headers {})}))))))
    (-> (p/do (run requests))
        (p/finally (fn [] (set! js/globalThis.fetch original))))))

(defn decode-form [s]
  (into {} (for [pair (str/split (str s) #"&")
                 :when (seq pair)
                 :let [[k v] (str/split pair #"=" 2)]]
             [(js/decodeURIComponent (str/replace k "+" " "))
              (js/decodeURIComponent (str/replace (or v "") "+" " "))])))

(defn request
  "A Ring-style request as http/request would build it."
  [method uri & {:keys [headers form body query]}]
  (let [url (js/URL. (str "https://members.example.test" uri (when query (str "?" query))))]
    {:method method
     :url url
     :uri (.-pathname url)
     :query-string (or query "")
     :query-params (into {} (map vec) (js/Array.from (.entries (.-searchParams url))))
     :form-params (or form {})
     :headers (or headers {})
     :body body}))
