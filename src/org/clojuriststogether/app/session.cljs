(ns org.clojuriststogether.app.session
  "Encrypted cookie sessions with a per-session anti-forgery token."
  (:require [clojure.string :as str]
            [promesa.core :as p]
            [org.clojuriststogether.app.json :as json]))

(defn member-id [req]
  (get-in req [:session :member-id]))

(defn- bytes->base64url [^js bytes]
  (-> (js/btoa (apply str (map #(js/String.fromCharCode %) (js/Array.from bytes))))
      (str/replace "+" "-") (str/replace "/" "_") (str/replace "=" "")))

(defn- base64->bytes [s]
  (let [binary (js/atob (-> s (str/replace "-" "+") (str/replace "_" "/")))]
    (js/Uint8Array.from binary #(.charCodeAt % 0))))

(defn- random-bytes [n]
  (js/crypto.getRandomValues (js/Uint8Array. n)))

(defn random-token []
  (bytes->base64url (random-bytes 32)))

(defonce ^:private generated-secret (delay (js/btoa (apply str (map #(js/String.fromCharCode %) (random-bytes 16))))))

(defonce ^:private aes-keys (atom {}))

(defn- aes-key
  "SESSION_COOKIE_KEY is 16 base64-encoded bytes, as it was for the Ring cookie store."
  [secret]
  (let [secret (or secret @generated-secret)]
    (or (get @aes-keys secret)
        (let [key (js/crypto.subtle.importKey "raw" (base64->bytes secret) "AES-GCM" false #js ["encrypt" "decrypt"])]
          (swap! aes-keys assoc secret key)
          key))))

(defn encrypt [secret session]
  (p/let [key (aes-key secret)
          iv (random-bytes 12)
          sealed (js/crypto.subtle.encrypt #js {:name "AES-GCM" :iv iv} key
                                           (.encode (js/TextEncoder.) (json/stringify session)))]
    (let [sealed (js/Uint8Array. sealed)
          out (js/Uint8Array. (+ 12 (.-length sealed)))]
      (.set out iv 0)
      (.set out sealed 12)
      (bytes->base64url out))))

(defn decrypt
  "The session in a cookie value, or {} when it is missing, tampered with or from another key."
  [secret value]
  (if (str/blank? value)
    (p/resolved {})
    (-> (p/let [key (aes-key secret)
                bytes (base64->bytes value)
                opened (js/crypto.subtle.decrypt #js {:name "AES-GCM" :iv (.subarray bytes 0 12)} key (.subarray bytes 12))
                session (json/parse (.decode (js/TextDecoder.) opened))]
          (if (map? session) session {}))
        (p/catch (constantly {})))))

(defn cookie-name [secure?]
  (if secure? "secure-ring-session" "ring-session"))

(defn- cookie-value [req name]
  (some (fn [part]
          (let [[k v] (str/split (str/trim part) #"=" 2)]
            (when (= k name) v)))
        (str/split (str (get-in req [:headers "cookie"])) #";")))

(defn- set-cookie [name value secure? delete?]
  (str name "=" value "; Path=/; HttpOnly; SameSite=Lax"
       (when delete? "; Max-Age=0")
       (when secure? "; Secure")))

(defn- add-header [response k v]
  (update-in response [:headers k] #(conj (cond (nil? %) [] (sequential? %) (vec %) :else [%]) v)))

(def ^:private unsafe-methods #{:post :put :patch :delete})

(defn- submitted-token [req]
  (or (get-in req [:form-params "__anti-forgery-token"])
      (get-in req [:headers "x-csrf-token"])
      (get-in req [:headers "x-xsrf-token"])))

(defn- constant-time= [a b]
  (and (string? a) (string? b) (= (count a) (count b))
       (zero? (reduce bit-or 0 (map #(bit-xor (.charCodeAt a %) (.charCodeAt b %)) (range (count a)))))))

(def invalid-token-response
  {:status 403 :headers {"Content-Type" "text/html; charset=utf-8"} :body "<h1>Invalid anti-forgery token</h1>"})

(defn anti-forgery-field [req]
  [:input {:type "hidden" :name "__anti-forgery-token" :id "__anti-forgery-token" :value (:csrf-token req)}])

(defn wrap-session
  "Reads the session into :session and :csrf-token, rejects unsafe requests without the
  session's token, and writes back a response's :session (nil logs out)."
  [handler {:keys [secret secure?]}]
  (let [name (cookie-name secure?)]
    (fn [req]
      (p/let [session (decrypt secret (cookie-value req name))]
        (if (and (unsafe-methods (:method req))
                 (not (constant-time= (:csrf session) (submitted-token req))))
          invalid-token-response
          (let [token (or (:csrf session) (random-token))]
            (p/let [response (handler (assoc req :session session :csrf-token token))
                    new-session (cond (contains? response :session) (some-> (:session response) (assoc :csrf token))
                                      (not= token (:csrf session)) (assoc session :csrf token)
                                      :else ::unchanged)
                    value (when (map? new-session) (encrypt secret new-session))]
              (cond (= ::unchanged new-session) response
                    (nil? new-session) (add-header (dissoc response :session) "Set-Cookie" (set-cookie name "" secure? true))
                    :else (add-header (dissoc response :session) "Set-Cookie" (set-cookie name value secure? false))))))))))
