(ns org.clojuriststogether.app.admin-auth
  (:require [promesa.core :as p]
            [org.clojuriststogether.app.pages.auth :as auth]
            [org.clojuriststogether.app.session :as session]))

(defn wrap-admin
  "Reloads the role on every request so revoking access also affects existing sessions."
  [handler]
  (fn [sys req]
    (p/let [member (when-let [id (session/member-id req)] (auth/get-member sys id))
            response (cond
                       (nil? member) {:status 302 :headers {"Location" "/login"} :body ""}
                       (not (true? (:is_admin member))) {:status 403 :body "Admin access required"}
                       :else (handler sys (assoc req :admin-member member)))]
      (assoc-in response [:headers "Cache-Control"] "no-store"))))
