(ns org.clojuriststogether.app.cli
  (:require [promesa.core :as p]
            [org.clojuriststogether.app.admin.mailchimp-apply :as mailchimp-apply]
            [org.clojuriststogether.app.admin.mailchimp-dry-run :as mailchimp-dry-run]))

(def ^:private commands
  {"mailchimp-dry-run" mailchimp-dry-run/main
   "mailchimp-apply" mailchimp-apply/main})

(defn- env [name]
  (unchecked-get js/process.env name))

(defn main [& [command & args]]
  (let [local? (some #{"--local"} args)
        wrangler-env (or (env "WRANGLER_ENV") "production")]
    (if-let [run (commands command)]
      (-> (p/do (run {:env env
                      :args (remove #{"--local"} args)
                      :read-members #(mailchimp-dry-run/d1-members {:wrangler-env wrangler-env :local? local?})}))
          (p/then (fn [code] (set! (.-exitCode js/process) code)))
          (p/catch (fn [e]
                     (js/console.error (if (ex-data e) (ex-message e) e))
                     (set! (.-exitCode js/process) 1))))
      (do (js/console.error "Usage: node out/cli.cjs mailchimp-dry-run [--local] [details-file]")
          (js/console.error "       node out/cli.cjs mailchimp-apply [--local] [--send-notices] [--stripe]")
          (set! (.-exitCode js/process) 1)))))
