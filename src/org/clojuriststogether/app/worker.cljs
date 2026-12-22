(ns org.clojuriststogether.app.worker
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.cashflow-sync :as cashflow-sync]
            [org.clojuriststogether.app.http :as http]
            [org.clojuriststogether.app.routes :as routes]
            [org.clojuriststogether.app.slack :as slack]))

(defn- setting [^js env k]
  (let [v (unchecked-get env k)]
    (when-not (str/blank? v) v)))

(defn system
  "Everything a request or scheduled run needs, read from the Worker's bindings."
  [^js env ^js ctx]
  (let [profile (keyword (or (setting env "APP_ENV") "dev"))
        resend-key (setting env "RESEND_API_KEY")]
    {:db (unchecked-get env "DB")
     :profile profile
     :secure? (contains? #{:staging :prod} profile)
     :app-url (setting env "APP_URL")
     :stripe {:secret-key (setting env "STRIPE_SECRET_KEY")}
     :email-service (if (or resend-key (= :prod profile))
                      {:type :resend :api-key resend-key}
                      {:type :logging})
     :session-secret (setting env "SESSION_COOKIE_KEY")
     :webhook-secrets (filterv some? [(setting env "STRIPE_WEBHOOK_SECRET")
                                      (setting env "STRIPE_WEBHOOK_SECONDARY_SECRET")])
     :cloudflare-access {:issuer (setting env "CLOUDFLARE_ACCESS_ISSUER")
                         :audience (setting env "CLOUDFLARE_ACCESS_AUDIENCE")}
     :slack-webhook-url (setting env "STRIPE_SLACK_WEBHOOK_URL")
     :cashflow-sync? (= "true" (setting env "CASHFLOW_SYNC"))
     :sentry-dsn (setting env "SENTRY_DSN")
     :release (some-> (unchecked-get env "CF_VERSION_METADATA") .-id)
     :wait-until (if ctx #(.waitUntil ctx %) identity)}))

(defn- deliver-slack!
  "Queued notifications wait while the URL is unset or invalid."
  [sys]
  (let [url (:slack-webhook-url sys)]
    (cond (nil? url) (p/resolved nil)
          (not (slack/valid-webhook-url? url)) (p/resolved (js/console.error "Invalid Slack incoming webhook URL"))
          :else (-> (slack/deliver-once! sys url)
                    (p/catch #(js/console.warn "Slack worker could not reach database" (str %)))))))

(defn- sync-cashflow! [sys]
  (if (:cashflow-sync? sys)
    (-> (cashflow-sync/sync-once! sys)
        (p/catch #(js/console.warn "Cashflow sync worker could not reach database" (str %))))
    (p/resolved nil)))

(defn fetch [^js request env ctx]
  (let [sys (system env ctx)
        sys (assoc sys :after-webhook #((:wait-until sys) (deliver-slack! sys)))]
    (p/let [req (http/request request)
            response (routes/handle (update sys :app-url #(or % (.-origin (:url req)))) req)]
      (http/response response))))

(defn scheduled [_controller env ^js ctx]
  (let [sys (system env ctx)]
    (.waitUntil ctx (p/all [(deliver-slack! sys) (sync-cashflow! sys)]))))

(def handlers #js {:fetch fetch :scheduled scheduled})
