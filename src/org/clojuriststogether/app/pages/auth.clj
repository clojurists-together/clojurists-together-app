(ns org.clojuriststogether.app.pages.auth
  (:require [org.clojuriststogether.app.template :as template]
            [ring.util.http-response :as response]
            [ring.util.anti-forgery :as anti-forgery]
            [org.clojuriststogether.app.utils :as utils]
            [org.clojuriststogether.app.spec :as specs]
            [org.clojuriststogether.app.email :as email]
            [honey.sql :as sql]
            [spec-tools.data-spec :as ds]
            [clojure.string :as str]
            [clojure.java.jdbc :as jdbc]
            [org.clojuriststogether.app.sessions :as sessions]
            [clojure.spec.alpha :as s])
  (:import (com.stripe.model Price Product Customer)
           com.stripe.model.checkout.Session
           (com.stripe.exception InvalidRequestException)
           (java.util UUID)
           (java.time Instant)
           (java.text NumberFormat)))

(def sample-email "john@clojurelover.com")
(def link-blue ["inline-block" "align-baseline" "font-bold" "text-blue-500" "hover:text-blue-800"])

(def developer-member [:a {:class link-blue
                           :href "https://www.clojuriststogether.org/developers/"} "Developer"])
(def company-member [:a {:class link-blue
                         :href "https://www.clojuriststogether.org/companies/"} "Company"])

(defn login-page [req]
  (template/template req
                     [:form.bg-white.shadow-md.rounded.px-8.pt-6.pb-8.mb-4
                      {:method "POST"}
                      [:div.mb-4
                       [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "email"} "Email"]
                       [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
                        {:type "email" :name "email" :placeholder sample-email :required true}]]
                      (anti-forgery/anti-forgery-field)
                      [:div.flex.items-center.justify-between
                       [:button.bg-blue-500.hover:bg-blue-700.text-white.font-bold.py-2.px-4.rounded.focus:outline-none.focus:shadow-outline "Sign In"]
                       #_[:a.inline-block.align-baseline.font-bold.text-sm.text-blue-500.hover:text-blue-800 {:href "#"} "Forgot Password?"]]
                      [:p.mt-4.text-sm "Not a member yet? Sign up as a " developer-member " or " company-member " member."]]))

(defn checkout-response [^Session session]
  (response/see-other (.getUrl session)))

(defn checkout-session
  ([customer-id plan-id]
   (checkout-session customer-id plan-id
                     ;; TODO: better URLs
                     "https://www.clojuriststogether.org/signup-success/"
                     "https://www.clojuriststogether.org/signup-success/"))
  ([customer-id plan-id success-url cancel-url]
   (com.stripe.model.checkout.Session/create {"customer" customer-id
                                              "mode" "subscription"
                                              "line_items" [{"price" plan-id "quantity" 1}]
                                              "subscription_data" {"billing_mode" {"type" "flexible"}}
                                              "success_url" success-url
                                              "cancel_url" cancel-url})))

(defn ^com.stripe.model.billingportal.Session self-serve-session [customer-id]
  (com.stripe.model.billingportal.Session/create
   {"customer" customer-id}))

(defn member-by-email [db email]
  (->> {:select [:*]
        :from [:members]
        :where [:= :email [:cast email :citext]]}
       (sql/format)
       (jdbc/query db)
       first))

(defn member-exists? [db email]
  (boolean (member-by-email db email)))

(defn get-member [db id]
  (->> {:select [:*]
        :from [:members]
        :where [:= :id id]}
       (sql/format)
       (jdbc/query db)
       first))

(defn- membership-price? [^Price price]
  (and (.getRecurring price)
       (= "licensed" (.getUsageType (.getRecurring price)))
       (= "per_unit" (.getBillingScheme price))
       (some? (.getUnitAmount price))))

(defn- plan-not-found []
  (ex-info "Plan not found" {:type :reitit.ring/response
                             :response {:status 422
                                        :body "<h1>Plan not found</h1>"}}))

(defn retrieve-price [price-id]
  (try
    (let [price (Price/retrieve price-id)]
      (if (membership-price? price)
        price
        (throw (plan-not-found))))
    (catch InvalidRequestException _
      (throw (plan-not-found)))))

(defn already-a-member-ex [email]
  (ex-info "Email is already a member" {:type :reitit.ring/response
                                        :response {:status 422
                                                   :body (format "<h1>Email %s is already a member. Try logging in.</h1>" email)}}))

(def retrieve-price-memo (memoize retrieve-price))

(defn retrieve-product [product-id]
  (try (Product/retrieve product-id)
       (catch InvalidRequestException e
         (throw (ex-info "Product not found" {:type :reitit.ring/response
                                              :response {:status 422
                                                         :body "<h1>Product not found</h1>"}})))))

(def retrieve-product-memo (memoize retrieve-product))

(defn unauthenticated!
  "This is an ugly hack until I have middleware to redirect logged in users to manage page."
  [req]
  (when (sessions/member-id req)
    (response/throw! {:status 302
                      :headers {"Location" (utils/route-name->path req :manage)}
                      :body ""})))

(defn preferred-name-input [value]
  [:div.mb-4
   [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "preferred-name"} "Preferred Name (first name)"]
   [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
    {:name "preferred-name" :type "text" :placeholder "John" :required true :autocomplete "name"
     :value value}]])

(defn full-name-input [value]
  [:div.mb-4
   [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "name"} "Full Name (first and last name)"]
   [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
    {:name "name" :type "text" :placeholder "John Smith" :required true :autocomplete "name"
     :value value}]])

(defn format-interval [interval-count interval]
  (if (= 1 interval-count)
    (str "every " interval)
    (str "every " interval-count " " interval "s")))

(defn key-by
  "Like group-by but assumes a single value for each map key"
  [f coll]
  (->> (group-by f coll)
       (reduce-kv (fn [m k v]
                    (assoc m k (first v)))
                  {})))

(def currency-formatter
  (doto (NumberFormat/getCurrencyInstance)
    (.setMinimumFractionDigits 0)))

(def section-heading-class "text-lg font-semibold text-gray-900 mt-8 mb-3")
(def eyebrow-class "text-xs font-semibold uppercase tracking-wide text-gray-600")
(def card-class "bg-white shadow-md rounded")
(def small-button-class "bg-blue-500 hover:bg-blue-700 text-white text-sm font-bold py-1 px-3 rounded focus:outline-none focus:shadow-outline")

(defn plan-price
  "Large price with a smaller currency and interval after it."
  [{:keys [amount currency interval interval-count]}]
  [:div
   [:span.text-2xl.font-bold.text-gray-900 (.format currency-formatter (/ amount 100.0))]
   [:span.ml-1.text-sm.text-gray-600 (str/upper-case currency) " " (format-interval interval-count interval)]])

(defn price->map [^Price plan]
  {:id (.getId plan)
   :interval (.getInterval (.getRecurring plan))
   :interval-count (.getIntervalCount (.getRecurring plan))
   :amount (.getUnitAmount plan)
   :currency (.getCurrency plan)
   :product (.getProduct plan)})

(defn monthly-price [{:keys [amount interval interval-count]}]
  (/ amount interval-count
     (case interval "year" 12 "month" 1 "week" 12/52 "day" 12/365)))

(defn display-plans [req]
  (let [products (.autoPagingIterable (Product/list {}))
        grouped-plans (->> (.autoPagingIterable (Price/list {"active" true "type" "recurring"}))
                           (filter membership-price?)
                           (remove #(= "false" (get (.getMetadata ^Price %) "public")))
                           (map price->map)
                           (group-by :product))
        memberships (for [^Product product products
                          :let [plans (sort-by (juxt monthly-price :amount :id)
                                               (get grouped-plans (.getId product)))
                                member-type (get (.getMetadata product) "member_type")]
                          :when (seq plans)]
                      {:name (.getName product)
                       :member-type (if (#{"developer" "company"} member-type) member-type "other")
                       :plans plans})
        groups (group-by :member-type memberships)]
    [:div.space-y-8
     (for [[member-type heading] [["developer" "Developer memberships"]
                                  ["company" "Company memberships"]
                                  ["other" "Other memberships"]]
           :let [memberships (get groups member-type)]
           :when (seq memberships)]
       [:section
        [:h2 {:class section-heading-class} heading]
        [:div.space-y-4
         (for [{:keys [name plans]} (sort-by (juxt #(monthly-price (first (:plans %))) :name) memberships)]
           [:div {:class card-class}
            [:h3.px-6.pt-4.font-semibold.text-gray-900 name]
            [:div.px-6.divide-y.divide-gray-200
             (for [plan plans]
               [:form.flex.items-center.justify-between.py-3
                {:method "POST" :action (utils/route-name->path req :manage-subscribe)}
                (plan-price plan)
                [:input {:type "hidden" :name "plan" :value (:id plan)}]
                (anti-forgery/anti-forgery-field)
                [:button {:class small-button-class} "Subscribe"]])]])]])]))

(defn selected-plan-summary
  "Shown on the sign-up forms so people can see what they're about to pay for."
  [^Price plan ^Product product]
  [:div.my-6.rounded.bg-gray-100.px-4.py-3
   [:p {:class eyebrow-class} "Your plan"]
   [:p.font-semibold.text-gray-900 (.getName product)
    (when-let [nickname (.getNickname plan)] [:span.font-normal.text-gray-700 " – " nickname])]
   (plan-price (price->map plan))
   [:p.text-sm.text-gray-600.mt-2 "You'll enter your card details on the next screen."]])

(defn form-section-heading [title description]
  [:div.mb-4
   [:h2.text-base.font-semibold.text-gray-900 title]
   (when description [:p.text-sm.text-gray-600 description])])

(defn current-plan [subscription-plan]
  (if subscription-plan
    (let [plan (retrieve-price-memo subscription-plan)
          product (retrieve-product-memo (.getProduct plan))]
      [:div
       [:p.font-semibold.text-gray-900 (.getName product)]
       (plan-price (price->map plan))])
    [:p.text-gray-700 "You don't have a plan yet. Choose one below."]))

(comment
  (display-plans {}))

(defn email-input [value]
  [:div.mb-4
   [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "email"} "Email Address"]
   [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
    {:name "email" :type "email" :placeholder sample-email :required true
     :value value}]])

(defn organization-inputs [member]
  (list
   [:div.mb-4
    [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "org-name"} "Organization Name"]
    [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
     {:name "org-name" :type "text" :placeholder "Acme" :autocomplete "organization" :required true
      :value (:organization_name member)}]]
   [:div.mb-4
    [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "org-url"} "URL"]
    [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
     {:name "org-url" :type "url" :placeholder "https://www.acme.com" :required true
      :value (:organization_url member)}]]))

(defn contact-email-inputs [member]
  (list
   [:div.mb-4
    [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "invoicing-email"} "Invoicing Email"
     [:span.text-gray-600.text-sm.ml-2 "Optional"]]
    [:p.text-gray-700.text-sm.mb-1 "Where we send invoices."]
    [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
     {:name "invoicing-email" :type "email" :placeholder "accounts@acme.com"
      :value (:invoicing_email member)}]]
   [:div.mb-4
    [:label.block.text-gray-700.text-sm.font-bold.mb-2 {:for "updates-email"} "News and Surveys email"
     [:span.text-gray-600.text-sm.ml-2 "Optional"]]
    [:p.text-gray-700.text-sm.mb-1 "Where we send news updates and surveys."]
    [:input#username.shadow.appearance-none.border.rounded.w-full.py-2.px-3.text-gray-700.leading-tight.focus:outline-none.focus:shadow-outline
     {:name "updates-email" :type "email" :placeholder "dev-team@acme.com"
      :value (:updates_email member)}]]))

(def optional-email (s/or :empty str/blank? :email ::specs/email))

(defn blank->nil [s]
  (when-not (str/blank? s) s))

(defn auth-routes [db email-service]
  [["/login" {:name :login
              :get {:handler (fn [req]
                               (unauthenticated! req)
                               (-> (response/ok (login-page req))
                                   (response/content-type "text/html")))}
              :post {:parameters {:form {:email ::specs/email}}
                     :handler
                     (fn [req]
                       (let [member (member-by-email db (get-in req [:form-params "email"]))]
                         (-> (if member
                               (let [login-id (UUID/randomUUID)]
                                 (->> {:insert-into :login_links
                                       :values [{:id login-id
                                                 :member_id (:id member)}]}
                                      sql/format
                                      (jdbc/execute! db))
                                 (email/send email-service {:to (:email member)
                                                            :from "hi@clojuriststogether.org"
                                                            :subject "Log in to Clojurists Together"
                                                            :body (format (str "<p>Hello,</p>"
                                                                               "<p>We received a request to log in to your Clojurists Together membership account. "
                                                                               "Use the link below to log in and manage your subscription and membership details. No password is needed.</p>"
                                                                               "<p><a clicktracking=off href='%s'>Log in to Clojurists Together</a></p>"
                                                                               "<p>This link expires in 10 minutes and can only be used once. "
                                                                               "If it expires, you can request a new link from the "
                                                                               "<a clicktracking=off href='https://members.clojuriststogether.org/login'>login page</a>.</p>"
                                                                               "<p>If you didn't request this email, you can safely ignore it.</p>"
                                                                               "<p>Thank you for supporting the Clojure community,<br>The Clojurists Together team</p>")
                                                                          (str "https://members.clojuriststogether.org/magic?token=" login-id))
                                                            :content-type "text/html"})
                                 (template/template req
                                                    [:h1 "Login success"]
                                                    [:p "Check your email for a link to manage your subscription"]))
                               (template/template req
                                                  [:h1 "Login failed"]
                                                  [:p "No membership for this email. Sign up for a " developer-member " or " company-member " membership"]))
                             (response/ok)
                             (response/content-type "text/html"))))}}]
   ["/logout" {:name :logout
               :post {:handler (fn [req]
                                 (-> (response/found (utils/route-name->path req :home))
                                     (assoc :session nil)))}}]
   ["/magic" {:name :magic-link
              :get {:parameters {:query {:token string?}}
                    :handler (fn [req]
                               (let [token (get-in req [:parameters :query :token])
                                     token-uuid (try (UUID/fromString token) (catch IllegalArgumentException e nil))
                                     now (Instant/now)
                                     ;; TODO: store selector and verifier to prevent timing attacks?
                                     login-link (when token-uuid
                                                  ;; Don't even try to query if we can't parse the token
                                                  (->> {:select [:member_id :created_at :expires_at]
                                                        :from [:login_links]
                                                        :where [:= :id token-uuid]}
                                                       (sql/format)
                                                       (jdbc/query db)
                                                       first))]
                                 ;; TODO: clean up old login links 24 hours after they expired
                                 (cond
                                   (and login-link (.isBefore now (:expires_at login-link)))
                                   (do
                                     (->> {:delete-from :login_links
                                           :where [:= :id token-uuid]}
                                          sql/format
                                          (jdbc/execute! db))
                                     (-> (response/found (utils/route-name->path req :manage))
                                         (assoc-in [:session :member-id] (:member_id login-link))
                                         ;; TODO: do we need to recreate the session here?
                                         #_(update :session vary-meta assoc :recreate true)))

                                   (and login-link (not (.isBefore now (:expires_at login-link))))
                                   (-> (template/template req
                                                          [:h1 "Link expired"]
                                                          [:p "Your login link has expired. Please "
                                                           [:a {:href (utils/login-path req) :class link-blue} "login"] " again."])
                                       (response/forbidden)
                                       (response/content-type "text/html"))

                                   :else
                                   (-> (template/template req
                                                          [:h1 "Link not found"]
                                                          [:p "Couldn't find this login link. Please "
                                                           [:a {:href (utils/login-path req) :class link-blue} "login"] " again."])
                                       (response/forbidden)
                                       (response/content-type "text/html")))))}}]
   ["/manage" {:name :manage
               :get {:handler (fn [req]
                                ;; TODO: proper authn/authz middleware
                                (if-let [member (some->> (sessions/member-id req)
                                                         (get-member db))]
                                  (-> (template/template req
                                                         [:h1 {:class "block text-2xl font-semibold text-gray-900 mb-2"} "Manage your account"]
                                                         (when (:is_admin member)
                                                           [:p.mb-4 [:a {:class link-blue :href "/admin/cashflow"} "Cashflow forecast"]])

                                                         [:h2 {:class section-heading-class} "Your details"]
                                                         [:form.bg-white.shadow-md.rounded.px-8.pt-6.pb-8
                                                          {:method "POST"}

                                                          (preferred-name-input (:preferred_name member))
                                                          (full-name-input (:person_name member))
                                                          (email-input (:email member))

                                                          (when (= "company" (:member_type member))
                                                            [:div.border-t.border-gray-200.pt-6.mt-6
                                                             (form-section-heading "Organization" nil)
                                                             (organization-inputs member)])
                                                          [:div.border-t.border-gray-200.pt-6.mt-6
                                                           (form-section-heading "Contact emails" "Optional. If left blank, these go to your email address above.")
                                                           (contact-email-inputs member)]

                                                          (anti-forgery/anti-forgery-field)
                                                          [:div.flex.items-center.justify-between
                                                           [:button.bg-blue-500.hover:bg-blue-700.text-white.font-bold.py-2.px-4.rounded.focus:outline-none.focus:shadow-outline "Update Details"]]]

                                                         [:h2 {:class section-heading-class} "Billing"]
                                                         [:div {:class (str card-class " px-6 py-4")}
                                                          [:p {:class (str eyebrow-class " mb-1")} "Current plan"]
                                                          (current-plan (:subscription_plan member))
                                                          [:form.mt-3.pt-3.border-t.border-gray-200
                                                           {:method "POST" :action (utils/route-name->path req :manage-billing)}
                                                           (anti-forgery/anti-forgery-field)
                                                           [:button {:class link-blue} "Manage billing details"]]]

                                                         (when (nil? (:subscription_plan member))
                                                           (list [:h2 {:class section-heading-class} "Choose a plan"]
                                                                 (display-plans req))))
                                      (response/ok)
                                      (response/content-type "text/html"))
                                  (response/found (utils/login-path req))))}
               :post {:parameters {:form {:name string?
                                          :email ::specs/email
                                          (ds/opt :org-name) string?
                                          (ds/opt :org-url) string?
                                          (ds/opt :invoicing-email) optional-email
                                          (ds/opt :updates-email) optional-email}}
                      :handler (fn [req]
                                 (if-let [member (some->> (sessions/member-id req)
                                                          (get-member db))]
                                   (let [{:strs [preferred-name name email org-name org-url invoicing-email updates-email]}
                                         (get req :form-params)
                                         email-owner (member-by-email db email)]
                                     (when (and email-owner (not= (:id email-owner) (:id member)))
                                       (throw (already-a-member-ex email)))
                                     (->> {:update :members
                                           :set (cond-> {:preferred_name preferred-name
                                                         :person_name name
                                                         :email email
                                                         :invoicing_email (blank->nil invoicing-email)
                                                         :updates_email (blank->nil updates-email)}
                                                  (= "company" (:member_type member))
                                                  (assoc :organization_name org-name
                                                         :organization_url org-url))
                                           :where [:= :id (:id member)]}
                                          sql/format
                                          (jdbc/execute! db))
                                     (-> (response/found "/manage")
                                         (response/content-type "text/html")))
                                   (response/found (utils/login-path req))))}}]
   ["/manage/billing" {:name :manage-billing
                       :post {:handler (fn [req]
                                         (if-let [member-id (sessions/member-id req)]
                                           (let [customer-id (:stripe_customer_id (get-member db member-id))
                                                 session (self-serve-session customer-id)]
                                             (response/found (.getUrl session)))
                                           (response/found (utils/login-path req))))}}]
   ["/manage/subscribe" {:name :manage-subscribe
                         :post {:parameters {:form {:plan ::specs/plan-id}}
                                :handler (fn [req]
                                           (if-let [member-id (sessions/member-id req)]
                                             (let [customer-id (:stripe_customer_id (get-member db member-id))
                                                   redirect-url (str "https://members.clojuriststogether.org"  (utils/route-name->path req :manage))
                                                   ;; TODO: use :parameters
                                                   session (checkout-session customer-id
                                                                             (get-in req [:form-params "plan"])
                                                                             redirect-url
                                                                             redirect-url)]
                                               (checkout-response session))
                                             (response/found (utils/login-path req))))}}]
   ["/register/developer"
    {:name :register-developer
     :get {:parameters {:query {:plan ::specs/plan-id}}
           :handler (fn [req]
                      ;; TODO: use :parameters
                      (unauthenticated! req)
                      (let [plan-id (get-in req [:query-params "plan"])
                            plan (retrieve-price-memo plan-id)
                            product (retrieve-product-memo (.getProduct plan))]
                        (-> (template/template
                             req
                             [:form.bg-white.shadow-md.rounded.px-8.pt-6.pb-8.mb-4
                              {:method "POST"}
                              (preferred-name-input nil)
                              (full-name-input nil)
                              (email-input nil)
                              [:input {:type "hidden" :name "plan" :value plan-id}]
                              (anti-forgery/anti-forgery-field)
                              (selected-plan-summary plan product)
                              [:div.flex.items-center.justify-between
                               [:button.bg-blue-500.hover:bg-blue-700.text-white.font-bold.py-2.px-4.rounded.focus:outline-none.focus:shadow-outline "Sign Up"]]])
                            (response/ok)
                            (response/content-type "text/html"))))}
     :post {:parameters {:form {:name string?
                                :email ::specs/email
                                :plan ::specs/plan-id}}
            :handler (fn [req]
                       ;; TODO: use a transaction!!
                       (let [{:strs [email name preferred-name]} (get req :form-params)
                             ;; Check if user exists
                             ;; Create member if they don't exist
                             exists? (member-exists? db email)
                             _ (when exists?
                                 ;; TODO: send them to login page
                                 ;; If they do, send them to the page to update membership details
                                 (throw (already-a-member-ex email)))
                             customer (Customer/create {"email" email
                                                        "name" name})
                             customer-id (.getId customer)
                             member (->> {:insert-into :members
                                          :values [{:email email
                                                    :person_name name
                                                    :preferred_name preferred-name
                                                    :member_type "developer"
                                                    :stripe_customer_id customer-id}]
                                          :returning [:id]}
                                         (sql/format)
                                         (jdbc/query db)
                                         (first))

                             ;; Create Checkout session
                             plan-id (get-in req [:form-params "plan"])
                             plan (retrieve-price-memo plan-id)
                             session (checkout-session customer-id (.getId plan))]

                         ;; Later:
                         ;; Add them to Mailchimp
                         ;; Add them to the website
                         ;; Add to Google docs
                         (-> (checkout-response session)
                             (assoc-in [:session :member-id] (:id member)))))}}]
   ["/register/company"
    {:name :register-company
     :get {:parameters
           {:query {:plan ::specs/plan-id}}
           :handler
           (fn [req]
             (unauthenticated! req)
             (let [plan-id (get-in req [:query-params "plan"])
                   plan (retrieve-price-memo plan-id)
                   product (retrieve-product-memo (.getProduct plan))]
               (-> (template/template
                    req
                    [:form.bg-white.shadow-md.rounded.px-8.pt-6.pb-8.mb-4
                     {:method "POST"}
                     (form-section-heading "Primary contact" "The person we'll contact about your membership.")
                     (preferred-name-input nil)
                     (full-name-input nil)
                     (email-input nil)
                     [:div.border-t.border-gray-200.pt-6.mt-6
                      (form-section-heading "Organization" nil)]
                     (organization-inputs nil)
                     [:div.border-t.border-gray-200.pt-6.mt-6
                      (form-section-heading "Contact emails" "Optional. If left blank, these go to the primary contact.")]
                     (contact-email-inputs nil)
                     [:input {:type "hidden" :name "plan" :value plan-id}]
                     (anti-forgery/anti-forgery-field)
                     (selected-plan-summary plan product)
                     [:div.flex.items-center.justify-between
                      [:button.bg-blue-500.hover:bg-blue-700.text-white.font-bold.py-2.px-4.rounded.focus:outline-none.focus:shadow-outline "Sign Up"]]])
                   (response/ok)
                   (response/content-type "text/html"))))}
     :post {:parameters
            {:form {:name string?
                    :email ::specs/email
                    :org-name string?
                    :org-url string?
                    :plan ::specs/plan-id
                    (ds/opt :invoicing-email) optional-email
                    (ds/opt :updates-email) optional-email}}
            :handler
            (fn [req]
              ;; TODO: use a transaction!!
              (let [{:strs [email name org-name org-url invoicing-email updates-email preferred-name]}
                    (get req :form-params)
                    ;; Check if user exists
                    ;; Create member if they don't exist
                    exists? (member-exists? db email)
                    _ (when exists?
                        ;; TODO: send them to login page
                        ;; If they do, send them to the page to update membership details
                        (throw (already-a-member-ex email)))
                    invoicing-email (if (str/blank? invoicing-email) nil invoicing-email)
                    updates-email (if (str/blank? updates-email) nil updates-email)
                    customer (Customer/create {"email" email
                                               "name" org-name
                                               ;; TODO: work out how to set the invoicing email via API
                                               #_#_"invoicing" {"email_to" invoicing-email}})
                    customer-id (.getId customer)
                    member (->> {:insert-into :members
                                 :values [{:email email
                                           :preferred_name preferred-name
                                           :person_name name
                                           :member_type "company"
                                           :stripe_customer_id customer-id
                                           :organization_name org-name
                                           :organization_url org-url
                                           :invoicing-email invoicing-email
                                           :updates-email updates-email}]
                                 :returning [:id]}
                                (sql/format)
                                (jdbc/query db)
                                first)

                    ;; Create Checkout session
                    plan-id (get-in req [:form-params "plan"])
                    plan (retrieve-price-memo plan-id)
                    session (checkout-session customer-id (.getId plan))]

                ;; Later:
                ;; Add them to Mailchimp
                ;; Add them to the website
                ;; Add to Google docs
                (-> (checkout-response session)
                    (assoc-in [:session :member-id] (:id member)))))}}]])
