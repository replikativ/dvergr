# Local SCI query policies

Use this interface for deterministic observations and queries. For an
effectful agent that waits on events, see [continuous programs](room-cookbook.md#keeping-a-program-alive-across-messages).

Experimental, opt-in host API. A trusted author can install a resident, fold observations, ask questions and replace the resident with a child-room representative. Normal agent sessions receive no additional grants.

## Host setup

Given a fresh SCI interpreter `i` and live rooms `project` and `ci` with the corresponding IDs and parent link, configure one controller for the session.

~~~clojure
(require '[dvergr.participant :as p])
(def c
  (p/controller
    {:speaker :lead
     :rooms {:project project :ci ci}
     :addresses #{[:project :engineering] [:ci :checks]}
     :exports {[[:project :engineering] [:ci :checks]]
               {:questions #{:status}
                :schema {:status #{:ready :blocked :waiting}}}}}))
(p/expose! i c)
~~~

Evaluate the program below using the ordinary Dvergr sandbox evaluator. Close the controller with `(p/close! c)` in a host finally clause before retiring its interpreter. Close rooms separately. Bind one controller to one interpreter. Give it only the addresses the author may manage and query directly. The child export policy limits results returned by the representative. It cannot hide the child from an author granted direct control of it.

## SCI program

~~~clojure
(require '[dvergr.participant :as p])
(def checker
  (p/install! [:ci :checks]
    {:revision :v1 :initial {:status :waiting}
     :observe (fn [_ event] (:value event))
     :answer (fn [state question] (when (= :status question) state))}))
(def team
  (p/install! [:project :engineering]
    {:revision :v1 :delegate [:ci :checks]
     :questions #{:status} :fields #{:status}}))
(p/tell! [:ci :checks] :build-1 {:status :ready :note "local"})
(p/ask! [:project :engineering] :status)  ; => {:status :ready}
(p/stop! team)
(p/stop! checker)
~~~

Use `(p/replace! checker new-policy)` to obtain a new ticket. A ticket identifies an actual joined incarnation. Replay of accepted observations precedes retirement. A failed replay preserves the old resident. A failure after retirement may leave the address unoccupied. An old ticket cannot stop its successor. Stopping a representative leaves its child alone.

## Limits

* Call the operations at the host boundary. Keep callbacks pure, finite and free of control operations. A controller serializes these calls, including independent addresses. Each representative edge must lead to a direct child. The host checks questions, fields and value predicates.
* Data and results are local. A directed ask and reply transport a single-use correlation token. The command and value stay in memory. Ordinary room messages cannot inject observation payloads. This is an explicit request interface without a general room subscription.
* Observation IDs are scoped to the controller and address. Matching redelivery returns `:duplicate`. A conflicting value fails. The five-second transport wait can end with `:dvergr.participant/unconfirmed`. Retry an observation with the same ID. Keep inputs small and history bounded by session lifetime. No recovery or exactly-once external effects are provided.
* Use a trusted, reviewed interpreter. The SCI bindings check the originating session and refuse forked use. Authority is static until close. This API does not provide a durable authorization check, autonomous policy approval or an untrusted-code boundary.

## Durable addresses

A host can opt a particular address into the [Geschichte and Datahike journal](resident-programs.md). For such an address install and replace take `{:program approved-reference}`. Explicit host recovery creates a fresh incarnation and reconstructs state from the accepted observations. Unconfigured addresses retain the session lifetime described above.
