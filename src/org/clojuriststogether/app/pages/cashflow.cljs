(ns org.clojuriststogether.app.pages.cashflow
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.cashflow :as cf]
            [org.clojuriststogether.app.cashflow-sync :as sync]
            [org.clojuriststogether.app.cashflow-xlsx :as xlsx]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.html :as html]))

(defn invalid! [] (throw (ex-info "Use a valid year, 1–5 years, fees from 0–100%, and cancellation months within the forecast." {:type ::invalid})))

(defn- parse-int [s]
  (if (and (string? s) (re-matches #"[+-]?\d+" s))
    (js/parseInt s 10)
    (throw (ex-info "Invalid integer" {}))))

(defn- parse-month [s]
  (let [[_ year month] (re-matches #"(\d{4})-(\d{2})" (str s))]
    (if (and year (<= 1 (js/parseInt month 10) 12))
      s
      (throw (ex-info "Invalid month" {})))))

(defn- within? [x low high]
  (and (not (neg? (cf/decimal-compare x low))) (not (pos? (cf/decimal-compare x high)))))

(defn options [params now]
  (try
    (let [year (parse-int (get params "year" (str (cf/month-year (cf/current-month now)))))
          years (parse-int (get params "years" "2"))
          fee (cf/decimal (get params "fee" "5"))
          fixed (cf/decimal (get params "fixed" "0"))
          start (cf/month year 1)
          end (cf/plus-months start (* 12 years))
          cancellations (into {} (for [[k v] params :when (and (str/starts-with? k "cancel-") (not (str/blank? v)))]
                                   (let [month (parse-month v)]
                                     (when (or (neg? (compare month start)) (not (neg? (compare month end)))) (invalid!))
                                     [(parse-int (subs k 7)) month])))]
      (when-not (and (<= 2000 year 2100) (<= 1 years 5) (within? fee 0 100) (within? fixed 0 10000)) (invalid!))
      {:start start :horizon (* 12 years) :cancellations cancellations :fee-percent fee :fee-fixed fixed :as-of now
       :receipts-open (= "open" (get params "receipts"))})
    (catch :default _ (invalid!))))

(defn month-class [forecast month]
  (let [current (some-> (get-in forecast [:options :as-of]) cf/current-month)]
    (str (cond (= month current) "month-current"
               (= "Actual" (cf/month-kind forecast month)) "month-past"
               :else "month-future")
         (when (= 1 (cf/month-value month)) " year-start"))))

(defn mrr-label [currency amount]
  (if (nil? amount) "MRR unavailable"
      (str (if (= "usd" currency) "$" (str (str/upper-case currency) " "))
           (cf/format-monthly-whole currency amount)
           " MRR")))

(defn receipt-row [forecast currency [label values member]]
  [:tr [:th.row-label {:scope "row"}
        [:span.member-identity
         (if (:customer member)
           [:a {:href (str "https://dashboard.stripe.com/customers/" (:customer member))
                :target "_blank" :rel "noopener noreferrer"}
            label]
           label)
         (when member
           [:small.member-mrr.muted {:title "Current monthly recurring revenue, after recurring discounts and before Stripe fees. Cancellation scenarios do not change this reference amount."}
            (mrr-label currency (:mrr member))])]
        (when-let [state (:subscription-state member)]
          [:div [:small.member-status state]])
        (when (:cancel-month member)
          [:div [:small.muted (str "Simulated cancellation: " (:cancel-month member) " ")]
           [:button.receipt-action {:type "button" :data-input (str "cancel-" (:id member))
                                    :data-month ""
                                    :aria-label (str "Reset cancellation for " label)} "Reset"]])]
   (for [[month value] (map vector (:months forecast) values)]
     [:td {:class (month-class forecast month)}
      (let [amount (if (nil? value) "—" (cf/format-major currency value))]
        (if (and member (= "Forecast" (cf/month-kind forecast month)))
          [:button.receipt-action {:type "button" :data-input (str "cancel-" (:id member))
                                   :data-month month
                                   :title (str "Simulate cancellation from " month)
                                   :aria-label (str "Simulate cancellation for " label " from " month "; net receipts " amount " " currency)}
           amount]
          amount))])])

(def ^:private month-names ["Jan" "Feb" "Mar" "Apr" "May" "Jun" "Jul" "Aug" "Sep" "Oct" "Nov" "Dec"])

(defn table [forecast rows currency membership-rows]
  [:div.forecast-scroll {:tabindex 0 :role "region" :aria-label (str (str/upper-case currency) " cashflow forecast")}
   [:table
    [:thead
     [:tr [:th.row-label {:rowspan 2 :scope "col"} "Member"]
      (for [year-months (partition-by cf/month-year (:months forecast))]
        [:th.year-heading {:colspan (count year-months) :scope "colgroup"}
         (str (cf/month-year (first year-months)))])]
     [:tr (for [month (:months forecast)]
            [:th {:class (month-class forecast month) :scope "col"}
             (month-names (dec (cf/month-value month)))
             [:br] [:small (if (str/includes? (month-class forecast month) "month-current")
                             "Current forecast" (cf/month-kind forecast month))]])]]
    [:tbody
     (map #(receipt-row forecast currency %) rows)
     [:tr
      [:th.row-label
       [:button.membership-toggle
        {:type "button" :aria-expanded (str (boolean (get-in forecast [:options :receipts-open]))) :aria-controls (str "membership-" currency)}
        "Membership receipts"]]
      [:td {:colspan (count (:months forecast))}]]]
    [:tbody.membership-details {:id (str "membership-" currency) :hidden (not (get-in forecast [:options :receipts-open]))}
     (map #(receipt-row forecast currency %) membership-rows)]]])

(defn page [forecast opts now]
  (let [{:keys [months rows warnings]} forecast]
    (html/render
     [:html {:lang "en"}
      [:head [:meta {:charset "utf-8"}] [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
       [:title "Cashflow forecast · Clojurists Together"]
       [:script {:src "/js/cashflow.js?v=1" :defer true}]
       [:link {:rel "stylesheet" :href "/css/cashflow.css?v=3"}]]
      [:body
       [:nav [:a {:href "/manage"} "← Manage account"]]
       [:h1 "Cashflow forecast"]
       [:p "Net subscription receipts for grant planning"]
       [:p.muted cf/assumptions]
       [:p.muted cf/timing]
       [:details [:summary "How fees are estimated"] [:p.muted cf/fee-method]]
       [:p.muted (str "Stripe snapshot: " (cf/instant-str now) " (synced from Stripe in the background)")]
       (when (:refreshing? opts) [:p.muted "Stripe data is due for an update. These figures use the last complete sync."])
       (when (:refresh-failed? opts) [:p.muted "Stripe sync failed. Showing the last complete snapshot; the background sync will retry automatically."])
       [:form {:method "get" :id "forecast-controls"}
        [:input {:type "hidden" :name "receipts" :id "receipts-state" :value (if (:receipts-open opts) "open" "")}]
        [:label "Starting year " [:input {:type "number" :name "year" :min 2000 :max 2100 :value (cf/month-year (:start opts))}]]
        [:label "Years " [:input {:type "number" :name "years" :min 1 :max 5 :value (/ (:horizon opts) 12)}]]
        [:label "Fallback fee (%) " [:input {:type "number" :name "fee" :min 0 :max 100 :step "0.01" :value (:fee-percent opts)}]]
        [:label "Fallback fixed fee (in each currency) " [:input {:type "number" :name "fixed" :min 0 :max 10000 :step "0.01" :value (:fee-fixed opts)}]]
        [:details
         [:summary "Model company member cancellations"]
         [:p "Select the first month with no receipts. Leave blank to keep the Stripe subscription schedule. These scenarios do not change Stripe."]
         (for [member (->> rows
                           (filter #(= "company" (:type %)))
                           (map (juxt :id identity))
                           (into {})
                           vals
                           (sort-by :name))]
           [:div [:label (:name member) " "
                  [:input {:type "month" :name (str "cancel-" (:id member)) :id (str "cancel-" (:id member))
                           :aria-label (str "First month without receipts for " (:name member))
                           :min (last (sort [(first months) (cf/current-month now)]))
                           :max (last months)
                           :value (str (:cancel-month member))}]]])]
        [:button {:type "submit"} "Update forecast"]
        [:button {:type "submit" :formaction "/admin/cashflow.xlsx"} "Export Excel"]]
       (when (empty? rows) [:p "No supported subscriptions to forecast."])
       [:p.muted "Expand Membership receipts and click a company's current or future month amount to simulate cancellation from that month onward. Payments already received stay in actuals. Use Reset beside the company name to undo."]
       (for [[currency members] (sort-by key (group-by :currency rows))]
         [:section
          [:h2 (str/upper-case currency)]
          (table forecast [["Baseline net receipts" (cf/total members :baseline (count months))]
                           ["Scenario net receipts" (cf/total members :values (count months))]
                           ["Change" (mapv #(when (and %1 %2) (- %1 %2))
                                           (cf/total members :values (count months))
                                           (cf/total members :baseline (count months)))]] currency
                 (concat [["Developer members" (cf/total (filter #(= "developer" (:type %)) members) :values (count months))]]
                         (map (juxt :name :values identity) (filter #(= "company" (:type %)) members))
                         (when (some #(= "other" (:type %)) members)
                           [["Other subscription receipts" (cf/total (filter #(= "other" (:type %)) members) :values (count months))]])))])
       (when (seq warnings)
         [:section.warning [:h2 "Excluded subscriptions"]
          [:p "These subscriptions are excluded from forecast renewals. Their collected payments are included in actuals. Monthly equivalents include recurring discounts and are before fees."]
          [:div.horizontal-scroll
           [:table
            [:thead [:tr [:th.text-left "Customer"] [:th "Monthly equivalent"]
                     [:th "Billing amount"] [:th.text-left "Due date"]
                     [:th.text-left "Exclusion"]]]
            [:tbody (for [{:keys [name url monthly billing reason]} warnings]
                      [:tr [:td.text-left [:a {:href url :target "_blank" :rel "noopener noreferrer"} name]]
                       [:td (if monthly
                              (str (str/upper-case (:currency monthly)) " "
                                   (cf/format-monthly (:currency monthly) (:amount monthly)) "/month")
                              "Unavailable")]
                       [:td (if (some? (:amount billing))
                              (str (str/upper-case (:currency billing)) " "
                                   (cf/format-major (:currency billing) (:amount billing))) "Unavailable")
                        [:br] [:small.muted (:amount-label billing)]]
                       [:td.text-left
                        (if (:due billing) (str (:due-label billing) " " (:due billing))
                            (or (:due-note billing) "No due date set"))
                        (when (:invoice-date billing) [:div [:small.muted (str "Invoice issued " (:invoice-date billing))]])
                        (when (:next-attempt billing) [:div [:small.muted (str "Next payment attempt " (:next-attempt billing))]])]
                       [:td.text-left reason]])]]]])]])))

(defn- loading-response [export? e]
  {:status (if export? 503 202)
   :headers (cond-> {"Content-Type" "text/html; charset=utf-8" "Retry-After" "5" "Cache-Control" "no-store"}
              (not export?) (assoc "Refresh" "5"))
   :body (html/render [:html [:head [:title "Loading cashflow"]
                              [:link {:rel "stylesheet" :href "/css/cashflow.css?v=3"}]]
                       [:body [:h1 "Loading cashflow"] [:p (ex-message e)]
                        (when export? [:p "Return to the forecast and retry the export once loading finishes."])]])})

(defn handler [{:keys [db] :as sys} export? req]
  (-> (p/let [opts (options (:query-params req) (js/Date.now))
              snapshot (sync/snapshot sys (:start opts))
              now (:as-of snapshot)
              opts (assoc opts :as-of now :fee-models (cf/fee-models (:fee-history snapshot))
                          :refreshing? (:refreshing? snapshot) :refresh-failed? (:refresh-failed? snapshot))
              members (db/query db ["SELECT id, person_name, organization_name, member_type, stripe_customer_id FROM members"])
              forecast (-> (cf/forecast members (:subscriptions snapshot) (:start opts) (:horizon opts) (:cancellations opts) opts)
                           (cf/with-actuals members (:actuals snapshot)))]
        (if export?
          {:status 200 :headers {"Content-Type" "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                                 "Content-Disposition" "attachment; filename=clojurists-together-cashflow.xlsx"}
           :body (xlsx/workbook forecast now)}
          {:status 200 :headers {"Content-Type" "text/html; charset=utf-8"}
           :body (page forecast opts now)}))
      (p/catch (fn [e]
                 (case (:type (ex-data e))
                   :org.clojuriststogether.app.stripe/loading (loading-response export? e)
                   ::invalid {:status 400 :headers {} :body (ex-message e)}
                   :org.clojuriststogether.app.stripe/unavailable {:status 503 :headers {} :body (ex-message e)}
                   :org.clojuriststogether.app.stripe/actuals-unavailable {:status 503 :headers {} :body (ex-message e)}
                   (throw e))))))
