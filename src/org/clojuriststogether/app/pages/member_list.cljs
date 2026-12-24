(ns org.clojuriststogether.app.pages.member-list
  (:require [promesa.core :as p]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.json :as json]))

(def product-levels
  {"prod_GYML5XlU7a1yt8" "contributing"
   "prod_HIgNMmS1r2IsPA" "contributing"
   "prod_HIgU7Wq65BuPjv" "contributing"
   "prod_HIgUxZANBBMys2" "contributing"
   "prod_GYMF3YqajOvvq1" "map"
   "prod_GYMFlO9xQOaKdP" "transduce"
   "prod_GYMDMFStAZohEV" "filter"
   "prod_GYMClhsrqsG2gA" "into"
   "prod_GYMBmAnfv11dv5" "cons"
   "prod_GYMAgCWqdvtEQB" "assoc"
   "prod_GYLzBjv8flp1qb" "developer"})

(def plan-levels
  "Plans whose product isn't in product-levels."
  {"plan_GYMHqy2AGshlAO" "reduce"
   "plan_GYMGYWlY1YEeXF" "reduce"

   ;; Sandbox
   "plan_HGLFgYEkItJGf8" "contributing"
   "plan_HGLEqqukKXBaXh" "contributing"
   "plan_GY8nEzNqbLlALp" "developer"
   "plan_GY8ntpqaHEUlza" "developer"})

(defn member-level [{:keys [subscription_product subscription_plan]}]
  (or (product-levels subscription_product) (plan-levels subscription_plan)))

(defn get-members [sys]
  (p/let [rows (db/query (:db sys) ["SELECT person_name, organization_name, organization_url, founding_member, member_type, subscription_plan, subscription_product, logo_slug, tagline FROM members ORDER BY member_type, created_at, id"])]
    (->> rows
         (map (fn [member]
                (merge
                 (if (= "company" (:member_type member))
                   {:name (:organization_name member)
                    :member_type (:member_type member)
                    :url (:organization_url member)
                    :logo (:logo_slug member)}
                   {:name (:person_name member)
                    :member_type (:member_type member)})
                 {:level (member-level member)
                  :founding (:founding_member member)}
                 (when-let [tagline (:tagline member)]
                   {:tagline tagline}))))
         (filter :level)
         vec)))

(defn get-member-stats [sys]
  (p/let [rows (db/query (:db sys) ["SELECT COUNT(*) AS count, member_type FROM members WHERE subscription_plan IS NOT NULL GROUP BY member_type"])]
    (into {} (map (juxt :member_type :count)) rows)))

(def routes
  [[:get "/member-list"
    {:handler (fn [sys _req]
                (p/let [members (get-members sys)
                        stats (get-member-stats sys)]
                  {:status 200
                   :headers {"Content-Type" "application/json; charset=utf-8"}
                   :body (json/stringify {:members members :member_stats stats} 2)}))}]])
