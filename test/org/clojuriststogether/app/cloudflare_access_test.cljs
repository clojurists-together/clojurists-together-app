(ns org.clojuriststogether.app.cloudflare-access-test
  (:require [cljs.test :refer [deftest is testing async]]
            [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.cloudflare-access :as access]
            [org.clojuriststogether.app.json :as json]
            [org.clojuriststogether.app.pages.cashflow :as cashflow]
            [org.clojuriststogether.app.routes :as routes]
            [org.clojuriststogether.app.sentry :as sentry]
            [org.clojuriststogether.app.session :as session]
            [org.clojuriststogether.app.test-db :as test-db]
            [org.clojuriststogether.app.test-util :as tu]))

(def issuer "https://test-team.cloudflareaccess.com")
(def config {:issuer issuer :audience "cashflow-audience"})

(defn- generate-key [kid]
  (p/let [^js pair (js/crypto.subtle.generateKey #js {:name "RSASSA-PKCS1-v1_5" :modulusLength 2048
                                                      :publicExponent (js/Uint8Array. #js [1 0 1]) :hash "SHA-256"}
                                                 true #js ["sign" "verify"])
          public (js/crypto.subtle.exportKey "jwk" (.-publicKey pair))]
    {:kid kid :private (.-privateKey pair) :jwk (assoc (js->clj public :keywordize-keys true) :kid kid)}))

(def rsa-keys (delay (p/all [(generate-key "first") (generate-key "second")])))

(defn- base64url [s]
  (-> (js/btoa s) (str/replace "+" "-") (str/replace "/" "_") (str/replace "=" "")))

(defn- bytes->string [^js buffer]
  (apply str (map #(js/String.fromCharCode %) (js/Uint8Array. buffer))))

(defn claims [overrides]
  (into {} (remove (comp nil? val))
        (merge {:iss issuer :aud [(:audience config)]
                :exp (+ (/ (js/Date.now) 1000) 60)
                :email "admin@example.org"}
               overrides)))

(defn token
  ([key] (token key {} "RS256"))
  ([key overrides] (token key overrides "RS256"))
  ([{:keys [kid private]} overrides alg]
   (p/let [signing-input (str (base64url (json/stringify {:alg alg :kid kid :typ "JWT"})) "."
                              (base64url (js/unescape (js/encodeURIComponent (json/stringify (claims overrides))))))
           signature (js/crypto.subtle.sign "RSASSA-PKCS1-v1_5" private (.encode (js/TextEncoder.) signing-input))]
     (str signing-input "." (base64url (bytes->string signature))))))

(defn request [token]
  {:headers (cond-> {} token (assoc "cf-access-jwt-assertion" token))})

(defn with-jwks
  "Serves the current key at the Access certs URL, recording each requested URL."
  [run]
  (p/let [[first-key] @rsa-keys
          state (atom {:key first-key :status 200})]
    (tu/with-fetch
      (fn [_]
        (let [{:keys [key status redirect]} @state]
          {:status status
           :headers (cond-> {} redirect (assoc "Location" redirect))
           :body (when (not= 302 status) {:keys [(:jwk key)]})}))
      (fn [requests] (run {:state state :requests requests})))))

(defn- ok [_] (p/resolved {:status 200}))

(defn- status-of [handler jwt]
  (p/let [jwt jwt
          response (handler (request jwt))]
    response))

(deftest signed-tokens-and-claim-validation
  (async done
         (tu/finish
          (p/let [[first-key second-key] @rsa-keys]
            (with-jwks
              (fn [{:keys [requests]}]
                (p/let [handler ((access/middleware :test config) ok)
                        valid (token first-key)
                        a (status-of handler valid)
                        b (status-of handler valid)]
                  (is (= 200 (:status a) (:status b)))
                  (is (= [(str issuer "/cdn-cgi/access/certs")] (mapv :url @requests)) "a cached key needs no HTTP call")
                  (is (= "manual" (:redirect (first @requests))))
                  (p/doseq [[description jwt]
                            [["missing" nil]
                             ["blank" " "]
                             ["malformed" "not-a-jwt"]
                             ["unsigned" (str (base64url (json/stringify {:alg "none"})) "." (base64url (json/stringify (claims {}))) ".")]
                             ["wrong signature" (token (assoc second-key :kid "first") {})]
                             ["wrong algorithm" (token first-key {} "RS512")]
                             ["wrong issuer" (token first-key {:iss "https://other.cloudflareaccess.com"})]
                             ["wrong audience" (token first-key {:aud ["other"]})]
                             ["missing audience" (token first-key {:aud nil})]
                             ["expired" (token first-key {:exp (- (/ (js/Date.now) 1000) 1)})]
                             ["missing expiry" (token first-key {:exp nil})]
                             ["invalid expiry" (token first-key {:exp "tomorrow"})]
                             ["not yet valid" (token first-key {:nbf (+ (/ (js/Date.now) 1000) 60)})]
                             ["no human email" (token first-key {:email nil})]
                             ["invalid email type" (token first-key {:email 123})]
                             ["blank email" (token first-key {:email " "})]]]
                    (p/let [result (status-of handler jwt)]
                      (testing description
                        (is (= 403 (:status result)))
                        (is (= "no-store" (get-in result [:headers "Cache-Control"]))))))))))
          done)))

(deftest rotated-keys-and-jwks-outages
  (async done
         (tu/finish
          (p/let [[_ second-key] @rsa-keys
                  [first-key] @rsa-keys]
            (p/do
              (with-jwks
                (fn [{:keys [requests state]}]
                  (p/let [handler ((access/middleware :test config) ok)
                          a (status-of handler (token first-key))
                          _ (swap! state assoc :key second-key)
                          b (status-of handler (token second-key))
                          calls (count @requests)
                          c (status-of handler (token second-key))]
                    (is (= [200 200 200] (map :status [a b c])))
                    (is (= 2 calls (count @requests))))))
              (with-jwks
                (fn [{:keys [state]}]
                  (swap! state assoc :status 503)
                  (p/let [handler ((access/middleware :test config) ok)]
                    (p/doseq [_ (range 3)]
                      (p/let [result (status-of handler (token first-key))]
                        (is (= 503 (:status result)))
                        (is (= "no-store" (get-in result [:headers "Cache-Control"]))))))))))
          done)))

(deftest unknown-keys-have-a-bounded-refresh-budget
  (async done
         (tu/finish
          (p/let [[first-key second-key] @rsa-keys]
            (with-jwks
              (fn [{:keys [requests]}]
                (p/let [handler ((access/middleware :test config) ok)
                        unknown (token second-key)
                        a (status-of handler (token first-key))
                        b (status-of handler unknown)
                        c (status-of handler unknown)
                        d (status-of handler (token first-key))]
                  (is (= [200 403 503 200] (map :status [a b c d])))
                  (is (= 2 (count @requests)))))))
          done)))

(deftest trusted-key-url-and-normalized-issuer
  (async done
         (tu/finish
          (p/let [[first-key] @rsa-keys]
            (p/do
              (with-jwks
                (fn [_]
                  (p/let [handler ((access/middleware :dev (update config :issuer str "/")) ok)
                          result (status-of handler (token first-key {:aud ["other" (:audience config)]}))]
                    (is (= 200 (:status result))))))
              (with-jwks
                (fn [{:keys [state requests]}]
                  (swap! state assoc :status 302 :redirect "/unexpected")
                  (p/let [handler ((access/middleware :test config) ok)
                          result (status-of handler (token first-key))]
                    (is (= 503 (:status result)))
                    (is (= 1 (count @requests)) "JWKS redirects are not followed"))))))
          done)))

(deftest configuration-fails-closed
  (async done
         (tu/finish
          (p/do
            (p/doseq [[profile cfg] (for [profile [:prod nil :unknown]
                                          cfg [nil {} {:issuer issuer} {:audience "aud"}]]
                                      [profile cfg])]
              (p/let [result (((access/middleware profile cfg) ok) {})]
                (is (= 503 (:status result)))))
            (p/doseq [profile [:dev :staging :test]]
              (p/let [result (((access/middleware profile nil) ok) {})]
                (is (= 200 (:status result)))))
            (doseq [bad ["http://test.cloudflareaccess.com" "https://evil.example"
                         "https://test.cloudflareaccess.com.evil.example" "https://cloudflareaccess.com"
                         "https://test.cloudflareaccess.com:443" "https://user@test.cloudflareaccess.com"
                         "https://test.cloudflareaccess.com/path" "https://test.cloudflareaccess.com?query=1"
                         "https://test.cloudflareaccess.com#fragment" "not a URL"]]
              (is (thrown? js/Error (access/middleware :prod (assoc config :issuer bad))) bad))
            (is (thrown? js/Error (access/middleware :dev {:issuer issuer})))
            nil)
          done)))

(defn- session-cookie [member-id]
  (p/let [value (session/encrypt nil {:member-id member-id :csrf "t"})]
    (str "ring-session=" value)))

(deftest both-routes-still-require-member-session-and-current-admin-role
  (async done
         (let [db (test-db/fresh-db)
               runs (atom 0)
               original cashflow/handler]
           (test-db/exec! db "INSERT INTO members (id, email, person_name, member_type, stripe_customer_id, is_admin) VALUES (1, 'admin@example.org', 'Admin', 'developer', 'cus_admin', 1)")
           (set! cashflow/handler (fn [_ _ _] (swap! runs inc) (p/resolved {:status 200 :body "report"})))
           (tu/finish
            (-> (p/let [[first-key] @rsa-keys
                        jwt (token first-key)
                        cookie (session-cookie 1)]
                  (with-jwks
                    (fn [_]
                      (let [sys {:db db :profile :test :cloudflare-access config}
                            respond (fn [path headers] (routes/handle sys (tu/request :get path :headers headers)))
                            headers {"cf-access-jwt-assertion" jwt "cookie" cookie}]
                        (p/doseq [path ["/admin/cashflow" "/admin/cashflow.xlsx"]]
                          (test-db/exec! db "UPDATE members SET is_admin = 1")
                          (p/let [no-jwt (respond path {"cookie" cookie "cf-access-authenticated-user-email" "admin@example.org"})
                                  forged (respond path (assoc headers "cf-access-jwt-assertion" "forged"))
                                  logged-out (respond path (dissoc headers "cookie"))
                                  admin (respond path headers)
                                  _ (test-db/exec! db "UPDATE members SET is_admin = 0")
                                  revoked (respond path headers)]
                            (is (= 403 (:status no-jwt)))
                            (is (= 403 (:status forged)))
                            (is (= 302 (:status logged-out)))
                            (is (re-find #"/login$" (get-in logged-out [:headers "Location"])))
                            (is (= 200 (:status admin)))
                            (is (= 403 (:status revoked)))
                            (is (= "no-store" (get-in revoked [:headers "Cache-Control"])))))))))
                (p/then (fn [_] (is (= 2 @runs))))
                (p/finally (fn [] (set! cashflow/handler original))))
            done))))

(deftest unconfigured-production-admin-does-not-disable-public-routes
  (async done
         (tu/finish
          (p/let [sys {:db (test-db/fresh-db) :profile :prod :secure? true :session-secret "AAAAAAAAAAAAAAAAAAAAAA=="}
                  home (routes/handle sys (tu/request :get "/"))
                  admin (p/all (for [path ["/admin/cashflow" "/admin/cashflow.xlsx"]]
                                 (routes/handle sys (tu/request :get path))))]
            (is (= 302 (:status home)))
            (doseq [result admin]
              (is (= 503 (:status result)))
              (is (= "no-store" (get-in result [:headers "Cache-Control"])))))
          done)))

(deftest access-token-is-not-sent-to-error-reporting
  (let [event (sentry/event (js/Error. "report failed")
                            (assoc (tu/request :get "/admin/cashflow"
                                               :headers {"cf-access-jwt-assertion" "private-token"
                                                         "cookie" "CF_Authorization=private-token"
                                                         "authorization" "Bearer private-token"
                                                         "accept" "text/html"})
                                   :remote-addr "127.0.0.1"
                                   :session {:member-id 1 :csrf "secret-token"})
                            nil)]
    (is (= {"accept" "text/html"} (get-in event [:request :headers])))
    (is (not (str/includes? (pr-str event) "secret-token")))))
