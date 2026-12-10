(ns org.clojuriststogether.app.http
  (:require [clojure.string :as str]
            [promesa.core :as p]))

(defn- entries->map [^js iterable]
  (reduce (fn [m ^js entry] (assoc m (aget entry 0) (aget entry 1))) {} (js/Array.from iterable)))

(defn- form-body? [headers]
  (str/starts-with? (str (get headers "content-type")) "application/x-www-form-urlencoded"))

(defn request
  "A Ring-style map for a Fetch API Request. Header names are lower case."
  [^js req]
  (let [url (js/URL. (.-url req))
        method (keyword (str/lower-case (.-method req)))
        headers (entries->map (.entries (.-headers req)))]
    (p/let [body (when-not (#{:get :head} method) (.text req))]
      {:method method
       :url url
       :uri (.-pathname url)
       :query-string (subs (.-search url) 1)
       :query-params (entries->map (.entries (.-searchParams url)))
       :form-params (if (form-body? headers) (entries->map (.entries (js/URLSearchParams. body))) {})
       :headers headers
       :body body
       :remote-addr (get headers "cf-connecting-ip")})))

(defn response
  "A Fetch API Response for a Ring-style response map. A sequential header value repeats the header."
  [{:keys [status headers body]}]
  (let [h (js/Headers.)]
    (doseq [[k v] headers]
      (if (sequential? v)
        (doseq [x v] (.append h k x))
        (.set h k (str v))))
    (js/Response. body #js {:status (or status 200) :headers h})))

(defn html [status body]
  {:status status :headers {"Content-Type" "text/html; charset=utf-8"} :body body})

(defn ok-html [body] (html 200 body))

(defn redirect [status location]
  {:status status :headers {"Location" location} :body ""})

(defn found [location] (redirect 302 location))

(defn see-other [location] (redirect 303 location))

(defn json-response [status body]
  {:status status
   :headers {"Content-Type" "application/json; charset=utf-8"}
   :body (js/JSON.stringify (clj->js body))})

(defn throw-response!
  "Abandons the handler and answers with response instead."
  [response]
  (throw (ex-info (str "HTTP " (:status response)) {:type ::response :response response})))
