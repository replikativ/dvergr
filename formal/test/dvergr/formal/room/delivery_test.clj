(ns dvergr.formal.room.delivery-test
  (:require [ansatz.core :as a]
            [clojure.test :refer [deftest is]]
            [dvergr.formal.room.delivery :as m]))

(deftest delivery-theorems-in-kernel
  (doseq [theorem '[room-step-accounts room-step-ordered room-trace room-safe
                    room-replay room-refusal room-no-evidence room-no-overdraft
                    room-handoff-unfunded]]
    (is (some? (.lookup ^ansatz.kernel.Env @a/ansatz-env
                        (ansatz.kernel.Name/fromString (str theorem))))
        (str theorem))))

;; Ansatz's JVM representation uses the constructor index in the first slot.
(defn- event [[op & args]]
  (into [({:grant 0 :request 1 :answer 2 :publish 3 :handoff 4 :resample 5} op)] args))

(defn- run [s & events] (m/room-run s (mapv event events)))

(deftest interrupted-delivery
  (let [start (m/room-start 5)
        funded (run start [:grant 3])
        claimed (run funded [:request true true])
        recovered (run claimed [:resample 32] [:handoff 2] [:grant 2])
        saved (run recovered [:answer true])
        final (run saved [:publish true])]
    (is (= start (run start [:grant 6] [:request true true] [:answer true] [:publish true])))
    (is (= [2 3] ((juxt :manager :worker) funded)))
    (is (= funded (run funded [:request false true] [:request true false])))
    (is (= [2 2 1 true] ((juxt :manager :worker :spent :claimed) claimed)))
    (is (= claimed (run claimed [:publish true] [:request true true] [:answer false])))
    (is (= [2 2 1] ((juxt :manager :worker :spent) recovered)))
    (is (= recovered (run recovered [:request true true] [:publish true])))
    (is (= saved (run saved [:publish false])))
    (is (:published final))
    (is (= final (run final [:answer true] [:publish true] [:resample 999] [:request true true])))
    (is (= 5 (m/room-total final)))))
