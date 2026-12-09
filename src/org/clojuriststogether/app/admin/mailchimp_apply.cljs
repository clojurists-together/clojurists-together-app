(ns org.clojuriststogether.app.admin.mailchimp-apply
  "Brings Mailchimp in line with the app. Run on a schedule with no arguments.

  --send-notices  also emails members whose mailing address changed, for the first cleanup.
  --stripe        also updates Stripe customer emails to the app's billing email."
  (:require [promesa.core :as p]
            [org.clojuriststogether.app.admin.mailchimp-dry-run :as dry-run]
            [org.clojuriststogether.app.email :as email]
            [org.clojuriststogether.app.mailchimp :as mailchimp]
            [org.clojuriststogether.app.mailchimp-sync :as mailchimp-sync]
            [org.clojuriststogether.app.stripe :as stripe]
            [org.clojuriststogether.app.stripe-sync :as stripe-sync]))

(defn- op-applier [config interests]
  {:create-contact #(mailchimp/create-contact! config interests %)
   :add-tag #(mailchimp/set-tag! config (:contact %) (:tag %) true)
   :remove-tag #(mailchimp/set-tag! config (:contact %) (:tag %) false)
   :set-merge-field #(mailchimp/set-merge-field! config (:contact %) (:field %) (:to %))
   :clear-merge-field #(mailchimp/set-merge-field! config (:contact %) (:field %) "")
   :set-member-type #(mailchimp/set-member-type! config interests (:contact %) (:to %))
   :set-email #(mailchimp/set-email! config (:contact %) (:to %))})

(defn runnable-ops
  "Ops to run, in order. Changing an address comes last so a contact's other
  changes still find it at its current address."
  [ops]
  (->> ops
       (filter #(= :apply (:disposition %)))
       (sort-by #(= :set-email (:op %)))))

(defn run-ops!
  "Runs each op, carrying on past failures because the next run retries whatever is left.
  Returns the failed ops. Logs ids only, as scheduled output goes to shared logs."
  [appliers ops]
  (p/loop [remaining ops
           failed []]
    (if-let [op (first remaining)]
      (p/let [failure (-> (p/do ((get appliers (:op op)) op) nil)
                          (p/catch (fn [e]
                                     (println "Failed" (name (:op op)) "for member" (:member-id op) (ex-message e))
                                     op)))]
        (p/recur (rest remaining) (cond-> failed failure (conj failure))))
      failed)))

(defn- send-notices! [email-service notices failed-emails]
  (p/doseq [notice (remove #(contains? failed-emails (:to %)) notices)]
    (-> (p/do (email/send! email-service notice))
        (p/catch (fn [e]
                   (println "Failed to send a notice" (ex-message e)))))))

(defn main [{:keys [env args read-members]}]
  (let [flags (set args)
        config {:api-key (dry-run/required-env env "MAILCHIMP_API_KEY")
                :list-id (dry-run/required-env env "MAILCHIMP_LIST_ID")}
        stripe-key (when (flags "--stripe") (dry-run/required-env env "STRIPE_SECRET_KEY"))
        email-service (when (flags "--send-notices")
                        {:type :resend :api-key (dry-run/required-env env "RESEND_API_KEY")})]
    (p/let [member-rows (read-members)
            contacts (mailchimp/contacts config)
            ops (mailchimp-sync/plan member-rows contacts)]
      (if-let [reason (mailchimp-sync/unsafe-reason member-rows ops)]
        (do (println "Stopped, nothing was changed:" reason)
            2)
        (p/let [notices (mailchimp-sync/notices member-rows ops)
                runnable (runnable-ops ops)
                interests (mailchimp/interest-ids config)
                failed (run-ops! (op-applier config interests) runnable)
                failed-ids (set (map :member-id failed))
                failed-emails (set (map :email (filter #(contains? failed-ids (:id %)) member-rows)))
                stripe-failed (when stripe-key
                                (p/let [customers (stripe/customers stripe-key)
                                        changes (filter #(= :set-stripe-email (:op %))
                                                        (stripe-sync/plan member-rows customers))]
                                  (println "Stripe emails to change:" (count changes))
                                  (run-ops! {:set-stripe-email #(stripe/set-customer-email! stripe-key (:contact %) (:to %))}
                                            changes)))]
          (p/do
            (when email-service
              (p/do
                (send-notices! email-service notices failed-emails)
                (println "Notices attempted:" (count (remove #(contains? failed-emails (:to %)) notices)))))
            (println "Applied:" (- (count runnable) (count failed))
                     "| failed:" (count failed)
                     "| left for review:" (count (filter #(= :review (:disposition %)) ops)))
            (if (or (seq failed) (seq stripe-failed)) 1 0)))))))
