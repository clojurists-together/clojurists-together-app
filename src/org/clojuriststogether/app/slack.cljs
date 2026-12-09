(ns org.clojuriststogether.app.slack
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.json :as json]
            [org.clojuriststogether.app.stripe :as stripe]
            [org.clojuriststogether.app.subscription-events :as subscription-events]))

(def event-types
  #{"customer.created" "customer.subscription.created" "customer.subscription.updated" "customer.subscription.deleted"})

(defn notification-kind [{:keys [type] :as event}]
  (case type
    "customer.created" :customer-created
    "customer.subscription.created" :created
    "customer.subscription.deleted" :cancelled
    "customer.subscription.updated" (:kind (subscription-events/update-details event))
    nil))

(defn enqueue-statement [event]
  (when (notification-kind event)
    (when-not (and (string? (:id event)) (re-matches #"evt_[A-Za-z0-9]+" (:id event)))
      (throw (ex-info "Invalid Stripe notification event ID" {})))
    ["INSERT INTO stripe_slack_notifications (event_id,payload) VALUES (?,?) ON CONFLICT (event_id) DO NOTHING"
     (:id event) (json/stringify (select-keys event [:id :type :created :livemode :data]))]))

(defn- object-id [object]
  (if (map? object) (:id object) object))

(defn- escape-text [value]
  (-> (str value) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))

(def zero-decimal-currencies
  #{"bif" "clp" "djf" "gnf" "jpy" "kmf" "krw" "mga" "pyg" "rwf" "ugx" "vnd" "vuv" "xaf" "xof" "xpf"})

(defn- decimal [value]
  (let [[_ sign whole fraction exponent] (re-matches #"([+-]?)(\d*)(?:\.(\d*))?(?:[eE]([+-]?\d+))?" (str value))]
    (when (or (nil? sign) (and (empty? whole) (empty? fraction)))
      (throw (ex-info "Invalid decimal amount" {})))
    {:unscaled (js/BigInt (str sign whole fraction))
     :scale (- (count fraction) (if exponent (js/parseInt exponent 10) 0))}))

(defn- multiply [a b]
  {:unscaled (* (:unscaled a) (:unscaled b)) :scale (+ (:scale a) (:scale b))})

(defn- move-point-left [{:keys [unscaled scale]} n]
  (let [scale (+ scale n)]
    (if (neg? scale)
      {:unscaled (* unscaled (js/BigInt (apply str "1" (repeat (- scale) "0")))) :scale 0}
      {:unscaled unscaled :scale scale})))

(defn- plain-parts [{:keys [unscaled scale]}]
  (let [s (str unscaled)
        negative? (str/starts-with? s "-")
        digits (.padStart (if negative? (subs s 1) s) (inc scale) "0")
        point (- (count digits) scale)]
    [negative? (subs digits 0 point) (str/replace (subs digits point) #"0+$" "")]))

(defn- format-number [d min-fraction-digits]
  (let [[negative? whole fraction] (plain-parts d)
        fraction (.padEnd fraction min-fraction-digits "0")]
    (str (when negative? "-") (str/replace whole #"\B(?=(\d{3})+(?!\d))" ",")
         (when (seq fraction) (str "." fraction)))))

(defn- plain-string [d]
  (let [[negative? whole fraction] (plain-parts d)]
    (str (when negative? "-") whole (when (seq fraction) (str "." fraction)))))

(defn- amount-label [price quantity]
  (let [currency (:currency price)
        amount (or (:unit_amount_decimal price) (:unit_amount price) (:amount price))
        digits (cond (zero-decimal-currencies currency) 0
                     (#{"bhd" "jod" "kwd" "omr" "tnd"} currency) 3
                     :else 2)
        recurring (:recurring price)
        interval (or (:interval recurring) (:interval price))
        n (or (:interval_count recurring) (:interval_count price) 1)]
    (let [major (when amount (move-point-left (multiply (decimal amount) (decimal quantity)) digits))
          period (when interval (if (= n 1) (str "per " interval) (str "every " n " " interval "s")))
          quantity-label (when (not= quantity 1) (str " (quantity " quantity ")"))]
      {:amount (if major (str (str/upper-case currency) " " (format-number major digits)) "Usage-based or tiered")
       :period (str (when period (str/capitalize period)) quantity-label)
       :summary (str (if major (str (str/upper-case currency) " " (plain-string major)) "Usage-based or tiered amount")
                     (when period (str " " period)) quantity-label)})))

(defn- cached-lookup [stripe]
  (let [cache (atom {})]
    (fn [kind id]
      (or (get @cache [kind id])
          (let [result (stripe/notification-object stripe kind id)]
            (swap! cache assoc [kind id] result)
            result)))))

(defn- item-details [lookup item]
  (p/let [snapshot (or (:price item) (:plan item))
          price (if (map? snapshot) snapshot (lookup :price snapshot))
          product (:product price)
          product (if (map? product) product (when product (lookup :product product)))]
    (let [plan (or (not-empty (:nickname price)) (not-empty (:lookup_key price)) (:id price))]
      (merge {:product (or (:name product) "Unknown product") :plan plan}
             (amount-label price (or (:quantity item) 1))))))

(defn- bounded [value limit]
  (let [s (str value)]
    (if (> (count s) limit) (str (subs s 0 (- limit 1)) "…") s)))

(defn- pad [n width]
  (.padStart (str n) width "0"))

(defn- format-instant [seconds]
  (let [d (js/Date. (* 1000 (js/Math.trunc seconds)))]
    (when (js/isNaN (.getTime d))
      (throw (ex-info "Invalid instant" {})))
    (let [year (.getUTCFullYear d)
          year-of-era (if (< year 1) (- 1 year) year)]
      (str (if (> year-of-era 9999) (str "+" year-of-era) (pad year-of-era 4))
           "-" (pad (inc (.getUTCMonth d)) 2) "-" (pad (.getUTCDate d) 2)
           " " (pad (.getUTCHours d) 2) ":" (pad (.getUTCMinutes d) 2) " UTC"))))

(defn- date-label [value]
  (if (number? value)
    (try (format-instant value)
         (catch :default _ "Unknown date"))
    "None"))

(defn- item-change [{:keys [product plan summary]} item]
  (str product " — " plan
       (when-let [id (get-in item [:price :id])] (when (not= id plan) (str " (" id ")")))
       " — " summary
       (when-let [settings (not-empty (dissoc item :price :quantity :current_trial))]
         (str " — " (pr-str settings)))
       (when-let [trial (:current_trial item)]
         (str " — Trial: " (date-label (:start_date trial)) " to " (date-label (:end_date trial))
              (when-let [offer (:trial_offer trial)] (str " (offer " offer ")"))))))

(defn- change-value [lookup format value]
  (p/let [text (case format
                 :items (if (seq value)
                          (p/let [items (take 4 value)
                                  details (p/all (map #(item-details lookup %) items))]
                            (str/join "; " (map item-change details items)))
                          "None")
                 :status (str/capitalize (str/replace (or value "None") "_" " "))
                 :date (date-label value)
                 :boolean (case value true "Yes" false "No" "None")
                 :withheld "Details withheld"
                 (cond (nil? value) "None"
                       (map? value) (str/join ", " (map (fn [[k v]] (str (name k) "=" v)) value))
                       (sequential? value) (if (seq value) (str/join ", " value) "None")
                       :else (str value)))]
    (bounded text 400)))

(defn- change-lines [lookup changes]
  (p/let [shown (take 12 changes)
          lines (p/all (map (fn [{:keys [label before after format]}]
                              (p/let [before-text (change-value lookup format before)
                                      after-text (change-value lookup format after)]
                                (str (bounded label 80) ": "
                                     (if (or (= format :withheld) (= before-text after-text)) "Changed (details withheld)"
                                         (str before-text " → " after-text)))))
                            shown))]
    (cond-> (vec lines)
      (> (count changes) 12) (conj "More changes available in Stripe."))))

(defn message
  "Formats the event snapshot, enriching names without reading current subscription state."
  [sys event]
  (p/let [lookup (cached-lookup (:stripe sys))
          subscription (get-in event [:data :object])
          new-customer? (= "customer.created" (:type event))
          customer (if new-customer? subscription (:customer subscription))
          customer-id (object-id customer)
          customer (if (map? customer) customer (lookup :customer customer-id))
          member (db/query-one (:db sys) ["SELECT person_name,organization_name,email FROM members WHERE stripe_customer_id=? ORDER BY id LIMIT 1" customer-id])
          kind (notification-kind event)
          update-details (subscription-events/update-details event)
          title (case kind
                  :customer-created "New customer"
                  :created "New subscription"
                  :updated (:title update-details)
                  :cancelled "Subscription cancelled"
                  :cancellation-scheduled (:title update-details)
                  :cancellation-reversed "Subscription cancellation reversed")
          items (or (seq (get-in subscription [:items :data]))
                    (when (:plan subscription) [{:plan (:plan subscription) :quantity (:quantity subscription)}]))
          _ (when (get-in subscription [:items :has_more])
              (throw (ex-info "Subscription notification has truncated items" {})))
          details (p/all (map #(item-details lookup %) (take 6 items)))
          changes (change-lines lookup (:changes update-details))]
    (let [name (or (not-empty (:name customer)) (not-empty (:organization_name member))
                   (not-empty (:person_name member)) (:email customer) (:email member) customer-id)
          name (bounded name 300)
          email (some-> (or (:email customer) (:email member)) (bounded 300))
          end (or (:cancel_at subscription) (:current_period_end subscription)
                  (when-let [ends (seq (keep :current_period_end items))] (apply max ends)))
          cancellation (case kind
                         :cancellation-scheduled (str "Cancellation requested; remains active until "
                                                      (if end (format-instant end) "the end of the billing period") ".")
                         :cancellation-reversed "Scheduled cancellation removed; subscription will continue."
                         :cancelled "Subscription has ended."
                         nil)
          customer-label (str name (when (and email (not= name email)) (str " (" email ")")))
          text (str title "\n" customer-label "\n" (str/join "\n" (map #(str (:product %) " — " (:plan %) " — " (:summary %)) details))
                    (when cancellation (str "\n" cancellation))
                    (when (seq changes) (str "\n" (str/join "\n" changes))))
          text (bounded text 8000)
          dashboard (str "https://dashboard.stripe.com/" (when (false? (:livemode event)) "test/") (if new-customer? "customers/" "subscriptions/") (:id subscription))]
      {:mrkdwn false
       :unfurl_links false
       :unfurl_media false
       :attachments
       [{:fallback text
         :color (or (:color update-details) (case kind
                                              (:created :customer-created :cancellation-reversed) "#2E9E5B"
                                              :cancellation-scheduled "#E59D23"
                                              :cancelled "#D14343"
                                              "#3B82F6"))
         :blocks
         (vec
          (concat
           [{:type "section" :text {:type "mrkdwn" :text (str "*" title "*")}}
            {:type "rich_text"
             :elements [{:type "rich_text_section"
                         :elements (cond-> [{:type "link"
                                             :url (str "https://dashboard.stripe.com/" (when (false? (:livemode event)) "test/") "customers/" customer-id)
                                             :text name :style {:bold true}}]
                                     (and email (not= name email))
                                     (conj {:type "text" :text (str "  ·  " email)}))}]}]
           (for [{:keys [product plan amount period]} details]
             {:type "section"
              :fields (mapv (fn [[label value]] {:type "mrkdwn" :verbatim true
                                                 :text (str "*" label "*\n" (bounded (escape-text (bounded value 600)) 1900))})
                            [["Membership" product] ["Plan" plan] ["Amount" amount] ["Billing period" period]])})
           (when cancellation
             [{:type "section"
               :text {:type "mrkdwn"
                      :text (if (and (= kind :cancellation-scheduled) end)
                              (str "*Access ends*\n<!date^" end "^{date_long_pretty} at {time}|"
                                   (format-instant end)
                                   ">\nMembership remains active until then.")
                              (escape-text cancellation))}}])
           (when (seq changes)
             [{:type "section" :text {:type "mrkdwn" :text "*What changed*"}}])
           (for [line changes]
             {:type "section" :text {:type "mrkdwn" :verbatim true :text (bounded (escape-text line) 2800)}})
           [{:type "context"
             :elements [{:type "mrkdwn"
                         :text (str "<" dashboard (if new-customer? "|View customer in Stripe>" "|View subscription in Stripe>"))}
                        {:type "mrkdwn" :text (str "<https://dashboard.stripe.com/"
                                                   (when (false? (:livemode event)) "test/")
                                                   "events/" (:id event) "|View event in Stripe>")}]}]))}]})))

(defn send-message! [url body]
  (p/let [^js response (js/fetch url #js {:method "POST"
                                          :headers #js {"Content-Type" "application/json"}
                                          :body (json/stringify body)
                                          :redirect "manual"
                                          :signal (js/AbortSignal.timeout 10000)})
          text (.text response)]
    (when-not (and (= 200 (.-status response)) (= "ok" (str/trim text)))
      (throw (ex-info "Slack rejected notification" {:status (.-status response)})))))

(def ^:private retry-at-sql "strftime('%Y-%m-%dT%H:%M:%fZ','now','+60 seconds')")

(defn- error-label [e]
  (str (if (instance? ExceptionInfo e) "ExceptionInfo" (or (some-> e .-name) "Error"))
       (when-let [status (:status (ex-data e))] (str " HTTP " status))))

(def ^:private lease-sql "strftime('%Y-%m-%dT%H:%M:%fZ','now','+300 seconds')")

(defn deliver-once! [sys url]
  (let [db (:db sys)]
    (p/let [rows (db/query db [(str "UPDATE stripe_slack_notifications SET retry_at=" lease-sql
                                    " WHERE event_id IN (SELECT event_id FROM stripe_slack_notifications"
                                    " WHERE delivered_at IS NULL AND retry_at<=" db/now-sql
                                    " ORDER BY received_at LIMIT 5)"
                                    " RETURNING event_id,payload,message,received_at")])]
      (p/doseq [{:keys [event_id payload] cached :message} (sort-by :received_at rows)]
        (-> (p/let [body (if cached (json/parse cached) (message sys (json/parse payload)))
                    _ (when-not cached
                        (db/execute! db ["UPDATE stripe_slack_notifications SET message=? WHERE event_id=?" (json/stringify body) event_id]))
                    _ (send-message! url body)]
              (db/execute! db [(str "UPDATE stripe_slack_notifications SET delivered_at=" db/now-sql ",attempts=attempts+1,last_error=NULL WHERE event_id=?") event_id]))
            (p/catch (fn [e]
                       (p/do
                         (db/execute! db [(str "UPDATE stripe_slack_notifications SET attempts=attempts+1,retry_at=" retry-at-sql ",last_error=? WHERE event_id=?")
                                          (error-label e) event_id])
                         (js/console.warn "Slack subscription notification will retry" (pr-str {:event-id event_id}))))))))))

(defn valid-webhook-url? [url]
  (boolean (and (string? url) (re-matches #"https://hooks\.slack\.com/services/[^/]+/[^/]+/[^/?#]+" url))))
