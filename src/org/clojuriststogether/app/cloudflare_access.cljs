(ns org.clojuriststogether.app.cloudflare-access
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.json :as json]))

(defn- issuer-origin [issuer]
  (if-let [[_ host] (re-matches #"https://([a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.cloudflareaccess\.com)/?" (str issuer))]
    (str "https://" host)
    (throw (ex-info "Cloudflare Access issuer must be an HTTPS team.cloudflareaccess.com origin" {}))))

(def cache-ms 300000)
(def refresh-window-ms 30000)
(def refreshes-per-window 2)
(def fetch-timeout-ms 2000)

(defn- unavailable []
  (ex-info "Cloudflare Access keys unavailable" {::status 503}))

(defn- import-key [jwk]
  (js/crypto.subtle.importKey "jwk" (clj->js jwk) #js {:name "RSASSA-PKCS1-v1_5" :hash "SHA-256"} false #js ["verify"]))

(defn- fetch-keys [url]
  (-> (p/let [^js response (js/fetch url #js {:redirect "manual" :signal (js/AbortSignal.timeout fetch-timeout-ms)})
              body (.text response)]
        (when-not (= 200 (.-status response)) (throw (unavailable)))
        (p/let [jwks (filter #(and (= "RSA" (:kty %)) (string? (:kid %))) (:keys (json/parse body)))
                imported (p/all (map import-key jwks))]
          (zipmap (map :kid jwks) imported)))
      (p/catch (fn [_] (throw (unavailable))))))

(defn- key-source
  "Signing keys by kid, cached for five minutes. An unknown kid triggers a refresh,
  at most twice in any 30 seconds."
  [url]
  (let [state (atom {:keys {} :fetched-at nil :refreshes []})]
    (fn [kid now]
      (let [{:keys [keys fetched-at refreshes]} @state
            fresh? (and fetched-at (< (- now fetched-at) cache-ms))
            recent (filterv #(< (- now %) refresh-window-ms) refreshes)]
        (cond
          (and fresh? (contains? keys kid)) (p/resolved (get keys kid))
          (>= (count recent) refreshes-per-window) (p/rejected (unavailable))
          :else (do (swap! state assoc :refreshes (conj recent now))
                    (p/let [keys (fetch-keys url)]
                      (swap! state assoc :keys keys :fetched-at now)
                      (get keys kid))))))))

(defn- base64url->bytes [s]
  (let [binary (js/atob (-> s (str/replace "-" "+") (str/replace "_" "/")))]
    (js/Uint8Array.from binary #(.charCodeAt % 0))))

(defn- decode-part [s]
  (json/parse (.decode (js/TextDecoder.) (base64url->bytes s))))

(defn- invalid [] (ex-info "Invalid Cloudflare Access token" {::status 403}))

(defn- valid-claims? [claims issuer audience now-seconds]
  (let [{:keys [iss aud exp nbf email]} claims
        audiences (if (string? aud) [aud] aud)]
    (and (= issuer iss)
         (sequential? audiences) (some #{audience} audiences)
         (number? exp) (< now-seconds exp)
         (or (nil? nbf) (and (number? nbf) (<= nbf now-seconds)))
         (string? email) (re-matches #"[^\s@]+@[^\s@]+" email))))

(defn- verify-token [keys issuer audience token]
  (-> (p/let [_ (when-not (and (string? token) (not (str/blank? token))) (throw (invalid)))
              [header-part claims-part signature-part :as parts] (str/split token #"\.")
              _ (when-not (= 3 (count parts)) (throw (invalid)))
              header (decode-part header-part)
              claims (decode-part claims-part)
              _ (when-not (and (= "RS256" (:alg header)) (string? (:kid header)) (map? claims)) (throw (invalid)))
              now (js/Date.now)
              key (keys (:kid header) now)
              _ (when-not key (throw (invalid)))
              verified? (js/crypto.subtle.verify "RSASSA-PKCS1-v1_5" key (base64url->bytes signature-part)
                                                 (.encode (js/TextEncoder.) (str header-part "." claims-part)))]
        (when-not (and verified? (valid-claims? claims issuer audience (/ now 1000)))
          (throw (invalid)))
        nil)
      (p/catch (fn [e] (or (::status (ex-data e)) 403)))))

(defn- denial [status]
  {:status status
   :headers {"Cache-Control" "no-store"}
   :body (if (= status 503) "Admin access temporarily unavailable" "Cloudflare Access required")})

(defn middleware
  "Build once per configuration. Access is an additional gate; it never creates or changes
  the application's member session."
  [profile {:keys [issuer audience]}]
  (let [issuer (when-not (str/blank? issuer) (issuer-origin issuer))
        audience (when-not (str/blank? audience) audience)]
    (cond
      (and issuer audience)
      (let [keys (key-source (str issuer "/cdn-cgi/access/certs"))]
        (fn [handler]
          (fn [req]
            (p/let [status (verify-token keys issuer audience (get-in req [:headers "cf-access-jwt-assertion"]))]
              (if status (denial status) (handler req))))))

      (not (#{:dev :staging :test} profile)) (fn [_handler] (constantly (p/resolved (denial 503))))
      (and (nil? issuer) (nil? audience)) identity
      :else (throw (ex-info "Set both Cloudflare Access issuer and audience" {})))))
