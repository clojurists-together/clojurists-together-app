(ns org.clojuriststogether.app.admin.mailchimp-apply-test
  (:require [cljs.test :refer [deftest is testing async]]
            [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.admin.mailchimp-apply :as apply]
            [org.clojuriststogether.app.admin.mailchimp-dry-run :as dry-run]
            [org.clojuriststogether.app.json :as json]))

(defn- capturing-output [f]
  (let [out (atom [])
        original *print-fn*]
    (set! *print-fn* #(swap! out conj %))
    (-> (p/do (f))
        (p/then (fn [result] [result (str/join "\n" @out)]))
        (p/finally (fn [] (set! *print-fn* original))))))

(deftest only-unattended-ops-run-and-address-changes-go-last
  (let [ops [{:op :set-email :disposition :apply}
             {:op :add-tag :disposition :apply}
             {:op :create-contact :disposition :review}
             {:op :remove-tag :disposition :apply}]]
    (is (= [:add-tag :remove-tag :set-email] (map :op (apply/runnable-ops ops))))))

(deftest one-failure-does-not-stop-the-rest
  (async done
         (let [ran (atom [])
               appliers {:add-tag #(swap! ran conj (:member-id %))
                         :set-email (fn [_] (throw (ex-info "rejected" {})))}]
           (-> (p/let [[failed output] (capturing-output
                                        #(apply/run-ops! appliers [{:op :add-tag :member-id 1}
                                                                   {:op :set-email :member-id 2}
                                                                   {:op :add-tag :member-id 3}]))]
                 (is (= [{:op :set-email :member-id 2}] failed))
                 (is (= [1 3] @ran))
                 (testing "the log holds ids, not addresses"
                   (is (re-find #"Failed set-email for member 2" output))))
               (p/catch (fn [e] (is (nil? e))))
               (p/finally done)))))

(deftest notices-skip-failed-members-and-can-be-limited-to-developers
  (let [notices [{:to "dev@example.com" :member-type "developer"}
                 {:to "co@example.com" :member-type "company"}
                 {:to "failed@example.com" :member-type "developer"}]
        failed #{"failed@example.com"}]
    (is (= ["dev@example.com" "co@example.com"] (map :to (apply/notices-to-send notices failed nil))))
    (is (= ["dev@example.com"] (map :to (apply/notices-to-send notices failed "developer"))))))

(def member
  {:id 1 :email "ada@example.com" :updates_email nil :invoicing_email nil :person_name "Ada Lovelace"
   :preferred_name "Ada" :member_type "developer" :stripe_customer_id "cus_ada"
   :subscription_plan "plan_a" :organization_name nil})

(def env {"MAILCHIMP_API_KEY" "key-us7" "MAILCHIMP_LIST_ID" "L1"})

(def interest-pages
  {"/3.0/lists/L1/interest-categories" {:categories [{:id "c-type" :title "Member Type"}
                                                     {:id "c-email" :title "Email Types"}]
                                        :total_items 2}
   "/3.0/lists/L1/interest-categories/c-type/interests" {:interests [{:id "i-dev" :name "Developer"}
                                                                     {:id "i-co" :name "Company"}]
                                                         :total_items 2}
   "/3.0/lists/L1/interest-categories/c-email/interests" {:interests [{:id "i-news" :name "News"}]
                                                          :total_items 1}})

(defn- mailchimp-contact [email tags]
  {:email_address email :status "subscribed"
   :merge_fields {:FNAME "Ada" :FULLNAME "Ada Lovelace" :STRIPE_ID "cus_ada"}
   :tags (mapv (fn [t] {:name t}) tags)
   :interests {:i-dev true :i-co false}})

(defn- with-mailchimp
  [contacts f]
  (let [calls (atom [])
        original js/globalThis.fetch]
    (set! js/globalThis.fetch
          (fn [url ^js init]
            (let [url (js/URL. url)
                  method (.-method init)
                  body (some-> (.-body init) json/parse)]
              (swap! calls conj {:method method :url (str url) :auth (unchecked-get (.-headers init) "Authorization") :body body})
              (js/Promise.resolve
               (if (= "GET" method)
                 (let [offset (js/parseInt (.get (.-searchParams url) "offset"))
                       page (if (= "/3.0/lists/L1/members" (.-pathname url))
                              {:members (take 1 (drop offset contacts)) :total_items (count contacts)}
                              (get interest-pages (.-pathname url)))]
                   (js/Response. (js/JSON.stringify (clj->js page)) #js {:status 200}))
                 (js/Response. nil #js {:status 204}))))))
    (-> (p/do (f calls))
        (p/finally (fn [] (set! js/globalThis.fetch original))))))

(defn- writes [calls]
  (remove #(= "GET" (:method %)) @calls))

(deftest apply-tags-an-existing-contact-across-pages
  (async done
         (-> (with-mailchimp [(mailchimp-contact "Ada@Example.com" []) {:email_address "reader@example.com" :status "subscribed" :merge_fields {:FULLNAME "Grace Hopper"} :tags [] :interests {}}]
               (fn [calls]
                 (p/let [[code output] (capturing-output #(apply/main {:env env :args [] :read-members (constantly [member])}))]
                   (is (= 0 code))
                   (is (re-find #"Applied: 1 \| failed: 0 \| left for review: 0" output))
                   (is (every? #(= "Basic c3luYzprZXktdXM3" (:auth %)) @calls))
                   (is (every? #(str/starts-with? (:url %) "https://us7.api.mailchimp.com/3.0/") @calls))
                   (is (= [{:method "POST"
                            :url "https://us7.api.mailchimp.com/3.0/lists/L1/members/3e3417d7ef77d5932a6734b916515ed5/tags"
                            :body {:tags [{:name "Member" :status "active"}]}}]
                          (map #(dissoc % :auth) (writes calls)))))))
             (p/catch (fn [e] (is (nil? e))))
             (p/finally done))))

(deftest apply-creates-a-contact-for-a-new-member
  (async done
         (-> (with-mailchimp []
               (fn [calls]
                 (p/let [[code] (capturing-output #(apply/main {:env env :args [] :read-members (constantly [member])}))]
                   (is (= 0 code))
                   (is (= [{:method "POST"
                            :url "https://us7.api.mailchimp.com/3.0/lists/L1/members"
                            :body {:email_address "ada@example.com"
                                   :status "subscribed"
                                   :merge_fields {:FNAME "Ada" :FULLNAME "Ada Lovelace" :STRIPE_ID "cus_ada"}
                                   :tags ["Member"]
                                   :interests {:i-news true :i-dev true}}}]
                          (map #(dissoc % :auth) (writes calls)))))))
             (p/catch (fn [e] (is (nil? e))))
             (p/finally done))))

(deftest apply-stops-without-changes-when-unsafe
  (async done
         (-> (with-mailchimp [(mailchimp-contact "ada@example.com" ["Member"])]
               (fn [calls]
                 (p/let [[code output] (capturing-output
                                        #(apply/main {:env env :args [] :read-members (constantly [(assoc member :subscription_plan nil)])}))]
                   (is (= 2 code))
                   (is (re-find #"Stopped, nothing was changed: No members with a plan" output))
                   (is (empty? (writes calls))))))
             (p/catch (fn [e] (is (nil? e))))
             (p/finally done))))

(deftest missing-env-stops-before-reading-members
  (let [read? (atom false)]
    (doseq [[main args] [[dry-run/main []] [apply/main ["--stripe"]] [apply/main ["--send-notices"]] [apply/main ["--send-developer-notices"]]]]
      (is (thrown-with-msg? js/Error #"^Set (MAILCHIMP_API_KEY|STRIPE_SECRET_KEY|RESEND_API_KEY)$"
                            (main {:env (if (= [] args) {} env) :args args :read-members #(reset! read? true)}))))
    (is (false? @read?))))

(deftest dry-run-prints-a-summary-and-writes-details
  (async done
         (let [path (str (.tmpdir (js/require "node:os")) "/mailchimp-dry-run-test-" (js/Date.now) ".md")]
           (-> (with-mailchimp [(mailchimp-contact "ada@example.com" [])]
                 (fn [calls]
                   (p/let [[code output] (capturing-output
                                          #(dry-run/main {:env env :args [path] :read-members (constantly [member])}))]
                     (is (= 0 code))
                     (is (empty? (writes calls)))
                     (is (str/includes? output "Dry run. Nothing was changed or sent."))
                     (is (str/includes? output "Members: 1 | with a plan: 1 | Mailchimp contacts: 1"))
                     (is (str/includes? output (str "apply   add-tag              Member" (apply str (repeat 35 " ")) "1")))
                     (is (str/includes? output "Stripe: skipped, set STRIPE_READ_KEY to include it"))
                     (is (str/includes? output "Notices that would be sent: 0"))
                     (is (str/includes? (.readFileSync (js/require "node:fs") path "utf8")
                                        "\n## apply: add-tag (1)\n\n- Ada Lovelace | ada@example.com | {:member-id 1, :tag \"Member\"}")))))
               (p/catch (fn [e] (is (nil? e))))
               (p/finally done)))))
