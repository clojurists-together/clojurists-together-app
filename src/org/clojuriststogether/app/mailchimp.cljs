(ns org.clojuriststogether.app.mailchimp
  "Mailchimp audience client. Contacts are addressed by email, which Mailchimp hashes."
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.json :as json]))

(def ^:private crypto (js/require "node:crypto"))

(def member-type-category "Member Type")
(def email-types-category "Email Types")

(defn- request [{:keys [api-key]} method path {:keys [query-params body]}]
  (let [datacenter (last (str/split api-key #"-"))
        query (when (seq query-params) (str "?" (js/URLSearchParams. (clj->js query-params))))
        init (cond-> {:method (str/upper-case (name method))
                      :headers (cond-> {"Authorization" (str "Basic " (js/btoa (str "sync:" api-key)))
                                        "Accept" "application/json"}
                                 body (assoc "Content-Type" "application/json"))}
               body (assoc :body (json/stringify body)))]
    (p/let [^js response (js/fetch (str "https://" datacenter ".api.mailchimp.com/3.0" path query) (clj->js init))
            text (.text response)]
      (if (.-ok response)
        (when-not (str/blank? text) (json/parse text))
        (throw (ex-info (str "Mailchimp returned HTTP " (.-status response)) {:status (.-status response)}))))))

(defn- get-json [config path params]
  (request config :get path {:query-params params}))

(defn- send-json [config method path body]
  (request config method path {:body body}))

(defn- get-all [config path field params]
  (p/loop [items []]
    (p/let [page (get-json config path (assoc params :count 1000 :offset (count items)))]
      (let [items (into items (get page field))]
        (if (or (empty? (get page field))
                (>= (count items) (:total_items page)))
          items
          (p/recur items))))))

(defn- subscriber-hash [email]
  (-> (.createHash crypto "md5")
      (.update (str/lower-case email) "utf8")
      (.digest "hex")))

(defn- member-path [{:keys [list-id]} email]
  (str "/lists/" list-id "/members/" (subscriber-hash email)))

(defn interest-ids
  "The audience's interests by category title, as {title {name id}}."
  [{:keys [list-id] :as config}]
  (p/let [categories (get-all config (str "/lists/" list-id "/interest-categories") :categories {})
          interests (p/all (for [category categories]
                             (get-all config
                                      (str "/lists/" list-id "/interest-categories/" (:id category) "/interests")
                                      :interests
                                      {})))]
    (into {}
          (map (fn [category interests]
                 [(:title category) (into {} (map (juxt :name :id)) interests)])
               categories
               interests))))

(defn parse-contact [type-names contact]
  {:email (:email_address contact)
   :status (:status contact)
   :merge-fields (into {} (map (fn [[k v]] [(name k) v])) (:merge_fields contact))
   :tags (set (map :name (:tags contact)))
   :member-types (->> (:interests contact)
                      (filter val)
                      (keep (fn [[id _]] (get type-names (name id))))
                      set)})

(defn contacts [{:keys [list-id] :as config}]
  (p/let [interests (interest-ids config)
          members (get-all config
                           (str "/lists/" list-id "/members")
                           :members
                           {:fields "members.email_address,members.status,members.merge_fields,members.tags,members.interests,total_items"})]
    (let [type-names (into {} (map (fn [[type-name id]] [id type-name]))
                           (get interests member-type-category))]
      (mapv #(parse-contact type-names %) members))))

(defn create-contact! [{:keys [list-id] :as config} interests {:keys [contact status merge-fields tags member-type]}]
  (send-json config :post (str "/lists/" list-id "/members")
             {:email_address contact
              :status status
              :merge_fields merge-fields
              :tags (vec tags)
              :interests (-> (zipmap (vals (get interests email-types-category)) (repeat true))
                             (assoc (get-in interests [member-type-category member-type]) true))}))

(defn set-tag! [config email tag active?]
  (send-json config :post (str (member-path config email) "/tags")
             {:tags [{:name tag :status (if active? "active" "inactive")}]}))

(defn set-merge-field! [config email field value]
  (send-json config :patch (member-path config email) {:merge_fields {field value}}))

(defn set-member-type! [config interests email member-type]
  (send-json config :patch (member-path config email)
             {:interests (into {}
                               (map (fn [[type-name id]] [id (= type-name member-type)]))
                               (get interests member-type-category))}))

(defn set-email! [config email new-email]
  (send-json config :patch (member-path config email) {:email_address new-email}))
