(ns org.clojuriststogether.app.sentry
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.json :as json]))

(def private-headers #{"cf-access-jwt-assertion" "cookie" "authorization"})

(defn event [^js error req release]
  {:event_id (str/replace (js/crypto.randomUUID) "-" "")
   :timestamp (/ (js/Date.now) 1000)
   :platform "javascript"
   :level "error"
   :release release
   :exception {:values [{:type (or (some-> error .-name) "Error")
                         :value (str (or (some-> error .-message) error))
                         :stacktrace {:frames [{:function (str (some-> error .-stack))}]}}]}
   :request (when req
              {:url (str (:url req))
               :method (str/upper-case (name (:method req)))
               :data (:form-params req)
               :query_string (or (:query-string req) "")
               :headers (apply dissoc (:headers req) private-headers)
               :env {:session (pr-str (dissoc (:session req) :csrf))
                     "REMOTE_ADDR" (:remote-addr req)}})
   :user {:ip_address (:remote-addr req)}})

(defn send-event!
  "Posts an event to the project in dsn. Reporting failures are logged, never thrown."
  [dsn event]
  (-> (p/let [url (js/URL. dsn)
              project (last (str/split (.-pathname url) #"/"))
              prefix (str/join "/" (butlast (str/split (.-pathname url) #"/")))
              envelope (str (json/stringify {:event_id (:event_id event) :dsn dsn}) "\n"
                            (json/stringify {:type "event"}) "\n"
                            (json/stringify event))
              ^js response (js/fetch (str (.-protocol url) "//" (.-host url) prefix "/api/" project "/envelope/")
                                     #js {:method "POST"
                                          :headers #js {"Content-Type" "application/x-sentry-envelope"
                                                        "X-Sentry-Auth" (str "Sentry sentry_version=7, sentry_client=clojurists-together/1.0, sentry_key=" (.-username url))}
                                          :body envelope})]
        (when-not (.-ok response)
          (js/console.warn "Sentry rejected an event" (.-status response))))
      (p/catch (fn [e] (js/console.warn "Could not report to Sentry" (str e))))))
