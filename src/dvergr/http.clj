(ns dvergr.http
  "HTTP clients for dvergr's own requests (`babashka.http-client`).

   Unlike `babashka.http-client`'s implicit default client, these do not
   follow redirects unless asked: dvergr's requests carry credentials, and a
   redirect would send them on to wherever the response points."
  (:require [babashka.http-client :as http]))

(defn client
  "A client with `babashka.http-client`'s default options, except that it
   follows no redirects unless `opts` says so (`:follow-redirects`)."
  ([] (client {}))
  ([opts]
   (http/client (merge http/default-client-opts {:follow-redirects :never} opts))))

(def default
  "The shared non-redirecting client."
  (delay (client)))
