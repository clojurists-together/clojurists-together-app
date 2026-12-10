(ns org.clojuriststogether.app.html
  "Hiccup-style HTML rendering. Strings are always escaped; wrap trusted markup in `raw`."
  (:require [clojure.string :as str]))

(defrecord Raw [html])

(defn raw [s] (->Raw s))

(defn escape [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")))

(def ^:private void-tags
  #{"area" "base" "br" "col" "embed" "hr" "img" "input" "link" "meta" "source" "track" "wbr"})

(defn- parse-tag [tag]
  (let [[_ tag-name id classes] (re-matches #"([^.#]+)(?:#([^.]+))?(?:\.(.*))?" (name tag))]
    {:tag tag-name
     :id id
     :classes (when classes (str/split classes #"\."))}))

(defn- class-names [value]
  (cond (nil? value) []
        (sequential? value) (remove nil? value)
        :else [value]))

(defn- render-attrs [attrs]
  (apply str
         (for [[k v] attrs
               :when (and (some? v) (not (false? v)))]
           (if (true? v)
             (str " " (name k))
             (str " " (name k) "=\"" (escape v) "\"")))))

(declare render)

(defn- render-element [[tag & content]]
  (let [{tag-name :tag :keys [id classes]} (parse-tag tag)
        [attrs children] (if (and (map? (first content)) (not (instance? Raw (first content)))) [(first content) (rest content)] [{} content])
        class (str/join " " (concat classes (class-names (:class attrs))))
        attrs (concat (when-let [id (or (:id attrs) id)] [[:id id]])
                      (when (seq class) [[:class class]])
                      (dissoc attrs :class :id))]
    (str "<" tag-name (render-attrs attrs) ">"
         (when-not (void-tags tag-name)
           (str (render children) "</" tag-name ">")))))

(defn render [content]
  (cond (nil? content) ""
        (instance? Raw content) (:html content)
        (vector? content) (render-element content)
        (seq? content) (apply str (map render content))
        :else (escape content)))

(defn html5 [attrs & content]
  (str "<!DOCTYPE html>\n" (render-element (into [:html attrs] content))))
