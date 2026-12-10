(ns org.clojuriststogether.app.routes
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.admin-auth :as admin]
            [org.clojuriststogether.app.cloudflare-access :as access]
            [org.clojuriststogether.app.http :as http]
            [org.clojuriststogether.app.pages.auth :as pages.auth]
            [org.clojuriststogether.app.pages.cashflow :as pages.cashflow]
            [org.clojuriststogether.app.pages.member-list :as pages.member-list]
            [org.clojuriststogether.app.sentry :as sentry]
            [org.clojuriststogether.app.session :as session]
            [org.clojuriststogether.app.spec :as spec]
            [org.clojuriststogether.app.webhooks :as webhooks]))

(defonce ^:private access-middleware (atom {}))

(defn- wrap-access
  "One middleware per configuration, so its signing-key cache outlives the request."
  [sys handler]
  (let [k [(:profile sys) (:cloudflare-access sys)]
        middleware (or (get @access-middleware k)
                       (get (swap! access-middleware assoc k (access/middleware (:profile sys) (:cloudflare-access sys))) k))]
    (fn [sys req] ((middleware #(handler sys %)) req))))

(defn- admin-route [export?]
  {:handler (fn [sys req]
              ((wrap-access sys (admin/wrap-admin #(pages.cashflow/handler %1 export? %2))) sys req))})

(def page-routes
  (concat [[:get "/" {:handler (fn [_ _] (http/found "/login"))}]]
          pages.auth/routes
          pages.member-list/routes
          [[:get "/admin/cashflow" (admin-route false)]
           [:get "/admin/cashflow.xlsx" (admin-route true)]]))

(defn- index [routes group]
  (reduce (fn [m [method path route]] (assoc-in m [path method] (assoc route :group group))) {} routes))

(def route-table
  (merge (index page-routes :pages)
         (index webhooks/routes :webhooks)))

(defn- coercion-error [where problems]
  (http/json-response 400 {:type "reitit.coercion/request-coercion"
                           :coercion "spec"
                           :in ["request" where]
                           :problems problems}))

(defn- validate [route req]
  (or (when-let [problems (not-empty (spec/problems (:query route {}) (:query-params req)))]
        (coercion-error "query-params" problems))
      (when-let [problems (not-empty (spec/problems (:form route {}) (:form-params req)))]
        (coercion-error "form-params" problems))))

(defn- absolute-location [response req]
  (if-let [location (get-in response [:headers "Location"])]
    (assoc-in response [:headers "Location"] (str (js/URL. location (str (:url req)))))
    response))

(defn- security-headers [response secure?]
  (update response :headers merge
          (cond-> {"X-XSS-Protection" "1; mode=block"
                   "X-Frame-Options" "SAMEORIGIN"
                   "X-Content-Type-Options" "nosniff"}
            secure? (assoc "Strict-Transport-Security" "max-age=31536000; includeSubDomains"))))

(defn- with-defaults
  "Ring's site defaults: HTTPS, security headers, sessions and anti-forgery."
  [sys handler req]
  (let [secure? (:secure? sys)]
    (cond
      (and secure? (= "http:" (.-protocol (:url req))))
      (let [url (js/URL. (str (:url req)))]
        (set! (.-protocol url) "https:")
        (http/redirect 301 (str url)))

      (and secure? (str/blank? (:session-secret sys)))
      (throw (ex-info "SESSION_COOKIE_KEY is not set" {}))

      :else
      (p/let [response ((session/wrap-session #(handler sys %) {:secret (:session-secret sys) :secure? secure?}) req)]
        (-> response
            (absolute-location req)
            (security-headers secure?))))))

(defn- report! [sys error req]
  (js/console.error (str (name (:method req)) " " (pr-str (:uri req))) error)
  (when-let [dsn (:sentry-dsn sys)]
    ((:wait-until sys) (sentry/send-event! dsn (sentry/event error req (:release sys))))))

(defn- exception-response [sys error req]
  (if-let [response (:response (ex-data error))]
    response
    (do (report! sys error req)
        (http/json-response 500 {:type "exception" :class (or (some-> error .-name) "Error")}))))

(defn handle
  "Routes a Ring-style request to a Ring-style response."
  [sys req]
  (let [method (if (= :head (:method req)) :get (:method req))
        methods (get route-table (:uri req))
        route (get methods method)]
    (cond
      (nil? methods) (p/resolved {:status 404 :body "Not Found"})
      (nil? route) (p/resolved {:status 405 :body ""})
      :else (-> (p/let [invalid (validate route req)
                        response (or invalid
                                     (if (= :pages (:group route))
                                       (with-defaults sys (:handler route) req)
                                       ((:handler route) sys req)))]
                  (cond-> response (= :head (:method req)) (assoc :body nil)))
                (p/catch #(exception-response sys % req))))))
