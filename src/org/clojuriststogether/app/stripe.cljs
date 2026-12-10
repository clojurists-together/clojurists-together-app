(ns org.clojuriststogether.app.stripe
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.json :as json]))

(def api-version
  "The version the membership and Slack integrations were built against."
  "2026-11-18.endive")

(def forecast-api-version "2020-08-27")

(defn- encode-pairs [prefix value]
  (cond
    (map? value) (mapcat (fn [[k v]] (encode-pairs (str prefix "[" (name k) "]") v)) value)
    (sequential? value) (if (str/ends-with? prefix "[]")
                          (mapcat #(encode-pairs prefix %) value)
                          (apply concat (map-indexed (fn [i v] (encode-pairs (str prefix "[" i "]") v)) value)))
    (nil? value) []
    :else [[prefix (str value)]]))

(defn form-encode
  "Stripe's bracketed form encoding. Keys ending in [] repeat for each value."
  [params]
  (let [search (js/URLSearchParams.)]
    (doseq [[k v] params
            [key value] (encode-pairs (name k) v)]
      (.append search key value))
    (str search)))

(defn- stripe-error [status body]
  (let [error (try (:error (json/parse body)) (catch :default _ nil))]
    (ex-info (or (:message error) (str "Stripe returned HTTP " status))
             {:type ::error :status status :error-type (:type error) :code (:code error)})))

(defn request
  "Calls the Stripe API with the given key and returns the parsed body."
  [{:keys [secret-key]} method path params & {:keys [version timeout-ms]}]
  (let [query (when (and (= :get method) (seq params)) (str "?" (form-encode params)))
        init (cond-> {:method (str/upper-case (name method))
                      :headers (cond-> {"Authorization" (str "Bearer " secret-key)
                                        "Stripe-Version" (or version api-version)}
                                 (not= :get method) (assoc "Content-Type" "application/x-www-form-urlencoded"))}
               (not= :get method) (assoc :body (form-encode params))
               timeout-ms (assoc :signal (js/AbortSignal.timeout timeout-ms)))]
    (p/let [^js response (js/fetch (str "https://api.stripe.com/v1/" path query) (clj->js init))
            body (.text response)]
      (if (.-ok response)
        (json/parse body)
        (throw (stripe-error (.-status response) body))))))

(defn invalid-request? [e]
  (= "invalid_request_error" (:error-type (ex-data e))))

(defn list-all
  "Every item of a list endpoint, following Stripe's pagination."
  [stripe path params & options]
  (p/loop [params (assoc params "limit" 100) result []]
    (p/let [{:keys [data has_more]} (apply request stripe :get path params options)]
      (if (and has_more (seq data))
        (p/recur (assoc params "starting_after" (:id (last data))) (into result data))
        (into result data)))))

(defn customer-id [customer]
  (if (map? customer) (:id customer) customer))

(defn customer-name [customer]
  (when (map? customer) (or (not-empty (:name customer)) (not-empty (:email customer)))))

(defn forecast-request [stripe path params]
  (-> (request stripe :get path params :version forecast-api-version :timeout-ms 30000)
      (p/catch (fn [_]
                 (throw (ex-info "Stripe could not be loaded. Please retry." {:type ::unavailable}))))))

(defn forecast-list [stripe path params]
  (p/loop [params (assoc params "limit" 100) result []]
    (p/let [{:keys [data has_more]} (forecast-request stripe path params)]
      (if (and has_more (seq data))
        (p/recur (assoc params "starting_after" (:id (last data))) (into result data))
        (into result data)))))

(defn subscriptions [stripe]
  (p/let [subscriptions (forecast-list stripe "subscriptions"
                                       {"status" "all"
                                        "expand[]" ["data.customer" "data.latest_invoice" "data.schedule"]})]
    (p/all
     (for [s subscriptions]
       (p/let [items (if (get-in s [:items :has_more])
                       (forecast-list stripe "subscription_items" {"subscription" (:id s)})
                       (get-in s [:items :data]))]
         (-> s
             (assoc :customer (customer-id (:customer s))
                    :customer-name (customer-name (:customer s)))
             (assoc-in [:items :data] items)))))))

(defn charge-receipt
  "Receipts include subscriptions that have since been cancelled, and manual invoices
  actually paid through Stripe. Historical fees are never estimated."
  [charge]
  (when (and (:paid charge) (= "succeeded" (:status charge)) (get-in charge [:invoice :subscription]))
    (let [balance (:balance_transaction charge)]
      (when-not (and (map? balance) (number? (:net balance)))
        (throw (ex-info "A subscription payment has no recorded Stripe fee yet. Please retry later."
                        {:type ::actuals-unavailable})))
      {:customer (customer-id (:customer charge))
       :customer-name (customer-name (:customer charge))
       :subscription (get-in charge [:invoice :subscription])
       :created (:created charge) :currency (:currency balance) :net (:net balance)
       :gross (:amount balance) :fee (:fee balance) :charge-currency (:currency charge)})))

(defn customers
  "Every customer's id and email, using the given key rather than the app's own."
  [api-key]
  (p/let [customers (list-all {:secret-key api-key} "customers" {})]
    (mapv #(select-keys % [:id :email]) customers)))

(defn set-customer-email! [api-key customer-id email]
  (request {:secret-key api-key} :post (str "customers/" customer-id) {"email" email}))

(defn notification-object [stripe kind id]
  (request stripe :get (str (case kind :customer "customers/" :price "prices/" :product "products/") id) {} :timeout-ms 10000))

(def ^:private encoder (js/TextEncoder.))

(defn- hex [^js buffer]
  (apply str (map #(.padStart (.toString % 16) 2 "0") (js/Uint8Array. buffer))))

(defn- constant-time= [a b]
  (and (= (count a) (count b))
       (zero? (reduce bit-or 0 (map #(bit-xor (.charCodeAt a %) (.charCodeAt b %)) (range (count a)))))))

(def signature-tolerance-seconds 300)

(defn valid-signature?
  "Whether a Stripe-Signature header signs body with secret, matching the Stripe SDK's check."
  [body header secret now-seconds]
  (let [pairs (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v])) (str/split (str header) #","))
        timestamp (some (fn [[k v]] (when (= "t" k) (js/parseInt v 10))) pairs)
        signatures (keep (fn [[k v]] (when (= "v1" k) v)) pairs)]
    (if (or (js/isNaN timestamp) (nil? timestamp) (empty? signatures)
            (< timestamp (- now-seconds signature-tolerance-seconds)))
      (p/resolved false)
      (p/let [key (js/crypto.subtle.importKey "raw" (.encode encoder secret)
                                              #js {:name "HMAC" :hash "SHA-256"} false #js ["sign"])
              signed (js/crypto.subtle.sign "HMAC" key (.encode encoder (str timestamp "." body)))]
        (let [expected (hex signed)]
          (boolean (some #(constant-time= expected %) signatures)))))))
