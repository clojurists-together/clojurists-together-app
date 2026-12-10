(ns org.clojuriststogether.app.pages.member-list
  (:require [promesa.core :as p]
            [org.clojuriststogether.app.db :as db]
            [org.clojuriststogether.app.json :as json]))

(def plans-mapping
  {;; Production
   "plan_GYMOB8MprRabK5" "contributing"
   "plan_GYMObrXegHTSlE" "contributing"
   "plan_GYMO2CgIuB3Np5" "contributing"
   "plan_GYMNm9yAidO1vT" "contributing"
   "plan_GYMNXYyH3HcN66" "contributing"
   "plan_GYMNjKYl7lisqd" "contributing"
   "plan_GYMNnnaqsO6SMJ" "contributing"
   "plan_GYMMcAKph9dU4h" "contributing"
   "plan_GYMHqy2AGshlAO" "reduce"
   "plan_GYMGYWlY1YEeXF" "reduce"
   "plan_GYMGm73x4ZiN0f" "map"
   "plan_GYMGklEctvcvl2" "map"
   "plan_GYMFD9fLVTXvNH" "transduce"
   "plan_GYMFuEYbKe7nhC" "transduce"
   "price_1JNPd4GYL0HLUlSLxdt1vJz8" "transduce"
   "price_1JjavuGYL0HLUlSLHKnx0qWD" "transduce"
   "plan_GYMEwKK79GIrt1" "filter"
   "plan_GYMD6AQHDFhQGw" "filter"
   "price_1KNjkRGYL0HLUlSLlJ6VD4It" "filter"
   "price_1LebTWGYL0HLUlSLFRdTEVZv" "filter"
   "plan_GYMDwLn4mu4TVa" "into"
   "plan_GYMCd3ySx0VVXt" "into"
   "plan_GYMCg0s8rWxvt3" "cons"
   "plan_GYMBpiJ6waMSee" "cons"
   "plan_GYMBwMeoR5Ry8O" "assoc"
   "plan_GYMBnWZmbhqcHx" "assoc"
   "plan_GYMAh3sq7k89ca" "developer"
   "plan_GYM04c8OhQ3oJB" "developer"

   ;; Sandbox
   "plan_HGLFgYEkItJGf8" "contributing"
   "plan_HGLEqqukKXBaXh" "contributing"
   "plan_GY8nEzNqbLlALp" "developer"
   "plan_GY8ntpqaHEUlza" "developer"})

(defn get-members [sys]
  (p/let [rows (db/query (:db sys) ["SELECT person_name, organization_name, organization_url, founding_member, member_type, subscription_plan, logo_slug, tagline FROM members ORDER BY member_type, created_at, id"])]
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
                 {:level (get plans-mapping (:subscription_plan member))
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
