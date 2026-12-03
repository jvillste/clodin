(ns examples.clodin-spring-layout
  "Native counterpart of the spring layout example. The physics of
  `examples.spring-layout` is ported to clodin procedures that operate on
  caller-owned buffers, so the hot loop runs as native code inside the
  LLJIT module and the JVM only crosses the boundary once per simulation
  run.

  The coordinates are 32 bit floats, halving the coordinate buffer compared
  with the f64 reference and letting LLVM pack twice as many lanes per SIMD
  vector. A layout is a set of memory segments in a shared arena: positions
  and a displacement scratch buffer hold 2 f32s per node (x at index
  2*node, y at 2*node+1), and the neighbour lists live in CSR form
  (offsets + indices). See `layout-buffers`.

  The counted loops are expanded from the clodin macro `for-index`, and the
  per-node displacement procedures are defproc- helpers, so the file also
  shows the current language surface: typed pointers that carry their
  element type, the Position struct that makes a node one indexing unit,
  macros, private procedures, ssa values, let bindings typed from their
  values and an if in value position. The arena buffers stay MemorySegments
  on the Clojure side; a typed pointer parameter takes one like the untyped
  :ptr did."
  (:refer-clojure :exclude [struct])
  (:require [clodin.annotate :as annotate]
            [clodin.compiler :refer [defproc defproc- macro struct]]
            [clodin.inspect :as inspect]
            [clojure.test :refer [deftest is testing]]
            [examples.spring-layout :as spring-layout])
  (:import (java.lang.foreign Arena ValueLayout)))

;;; ---------------------------------------------------------------------------
;;; Buffer ergonomics
;;; ---------------------------------------------------------------------------

(defn- write-csr!
  "Fills the offsets and indices buffers of a layout from a neighbours
  vector-of-vectors, so that the neighbours of node i are
  indices[offsets[i] .. offsets[i+1])."
  [layout neighbours]
  (let [counts (mapv count neighbours)
        offsets (reductions + 0 counts)]
    (dotimes [node-index (inc (count neighbours))]
      (.setAtIndex (:offsets layout) ValueLayout/JAVA_LONG node-index
                   (long (nth offsets node-index))))
    (doseq [[node-index neighbour-indices] (map-indexed vector neighbours)
            [offset-in-node neighbour-index] (map-indexed vector neighbour-indices)]
      (.setAtIndex (:indices layout) ValueLayout/JAVA_LONG
                   (+ (long (nth offsets node-index)) offset-in-node)
                   (long neighbour-index)))))

(defn layout-buffers
  "Allocates the shared arena and the memory segments for a native
  simulation of the given neighbours (a vector with, for every node, the
  vector of its neighbour node indices):

  - :positions and :displacements hold 2 f32s per node,
  - :offsets (node-count + 1 i64s) and :indices (one i64 per neighbour)
    hold the neighbours in CSR form.

  The arena must be closed by the caller when the simulation is done."
  [neighbours]
  (let [node-count (count neighbours)
        neighbour-count (transduce (map count) + 0 neighbours)
        arena (Arena/ofShared)
        layout {:arena arena
                :node-count node-count
                :positions (.allocate arena (* 2 node-count 4))
                :displacements (.allocate arena (* 2 node-count 4))
                :offsets (.allocate arena (* (inc node-count) 8))
                :indices (.allocate arena (* neighbour-count 8))}]
    (write-csr! layout neighbours)
    layout))

(defn write-positions!
  "Stores the given vector of [x y] pairs into the positions buffer of the
  layout."
  [layout positions]
  (doseq [[node-index [x y]] (map-indexed vector positions)]
    (.setAtIndex (:positions layout) ValueLayout/JAVA_FLOAT (* node-index 2) (float x))
    (.setAtIndex (:positions layout) ValueLayout/JAVA_FLOAT (inc (* node-index 2)) (float y))))

(defn read-positions
  "Returns the positions stored in the positions buffer of the layout as a
  vector of [x y] pairs."
  [layout]
  (vec (for [node-index (range (:node-count layout))]
         [(.getAtIndex (:positions layout) ValueLayout/JAVA_FLOAT (* node-index 2))
          (.getAtIndex (:positions layout) ValueLayout/JAVA_FLOAT (inc (* node-index 2)))])))

;;; ---------------------------------------------------------------------------
;;; Native control flow
;;; ---------------------------------------------------------------------------

;; for-index is a clodin macro, so it runs while a procedure body is
;; elaborated and produces the let/while/set scaffold the loops below would
;; otherwise repeat. The end is bound once, so the bound expression is
;; evaluated once even though the condition is tested every iteration.
(macro for-index [index-name start end & body]
  (let [end-name (gensym "end")]
    `(let [~end-name ~end
           ~index-name :i64 ~start]
       (while (< ~index-name ~end-name)
         ~@body
         (set ~index-name (+ ~index-name 1))))))

;;; ---------------------------------------------------------------------------
;;; Native simulation
;;; ---------------------------------------------------------------------------

;; One node is two f32s, x at offset 0 and y at offset 4, which is exactly how
;; the Clojure side writes and reads the positions buffer. The struct makes a
;; node one indexing unit, so the interleaved 2*node / 2*node+1 stride
;; arithmetic disappears from the physics.
(struct Position
  :x :f32
  :y :f32)

(defproc- repulsive-displacement!
  ;; Writes the displacement that the repulsion of all other nodes causes on
  ;; the node at node-index into its slot of the displacement-scratch slice.
  ;; The node repels itself by zero (the displacement is multiplied by a zero
  ;; difference), so every node can be visited in one loop.
  [positions [Slice Position] displacement-scratch [Slice Position] node-distance :f32 node-index :i64]
  (let [position (slice-get positions node-index)
        x (:x position)
        y (:y position)
        ;; An untyped binding is typed from its value. The accumulators start
        ;; at a bare float literal, which alone would infer :f64, so their type
        ;; is written out to keep the accumulation in f32.
        displacement-x :f32 0.0
        displacement-y :f32 0.0]
    ;; ideal-squared does not change in the loop, so an ssa value keeps it in
    ;; one register instead of a stack slot.
    (ssa ideal-squared (* node-distance node-distance))
    (for-index other-index 0 (:length positions)
      (let [other (slice-get positions other-index)
            difference-x (- x (:x other))
            difference-y (- y (:y other))
            distance-squared (+ (* difference-x difference-x)
                                (* difference-y difference-y))
            ;; repulsion scale is ideal^2 / distance^2, which uses the
            ;; squared distance directly, so no sqrt is needed per pair
            scale (/ ideal-squared (max 1.0e-18 distance-squared))]
        (set displacement-x (+ displacement-x (* difference-x scale)))
        (set displacement-y (+ displacement-y (* difference-y scale)))))
    (slice-set displacement-scratch node-index
               [Position {:x displacement-x :y displacement-y}])))

(defproc- attraction-displacement!
  ;; Adds the displacement that the attraction of the dependencies of the node
  ;; at node-index causes on it to its slot of the displacement-scratch slice,
  ;; which must already contain the repulsion displacement. The CSR offsets
  ;; and indices are slices too, so the neighbour range comes from the data
  ;; instead of a count threaded through every call.
  [positions [Slice Position] displacement-scratch [Slice Position] offsets [Slice :i64] indices [Slice :i64] node-index :i64 node-distance :f32]
  (let [position (slice-get positions node-index)
        x (:x position)
        y (:y position)
        neighbour-start (slice-get offsets node-index)
        neighbour-end (slice-get offsets (+ node-index 1))
        displacement (slice-get displacement-scratch node-index)
        displacement-x (:x displacement)
        displacement-y (:y displacement)]
    (for-index neighbour-slot neighbour-start neighbour-end
      (let [neighbour-index (slice-get indices neighbour-slot)
            neighbour (slice-get positions neighbour-index)
            difference-x (- x (:x neighbour))
            difference-y (- y (:y neighbour))
            distance (max 1.0e-9
                          (sqrt (+ (* difference-x difference-x)
                                   (* difference-y difference-y))))
            scale (/ distance node-distance)]
        (set displacement-x (- displacement-x (* difference-x scale)))
        (set displacement-y (- displacement-y (* difference-y scale)))))
    (slice-set displacement-scratch node-index
               [Position {:x displacement-x :y displacement-y}])))

(defproc- step-layout-slices
  ;; One step of the physics on slices: compute the combined displacement of
  ;; every node into the displacement-scratch slice, then move the nodes by
  ;; their displacements limited to the temperature, so that the layout
  ;; settles down instead of oscillating. The node count comes from the slice
  ;; length.
  [positions [Slice Position] displacement-scratch [Slice Position] offsets [Slice :i64] indices [Slice :i64] node-distance :f32 temperature :f32]
  (for-index node-index 0 (:length positions)
    (repulsive-displacement! positions displacement-scratch node-distance node-index)
    (attraction-displacement! positions displacement-scratch offsets indices node-index node-distance))
  (for-index node-index 0 (:length positions)
    (let [position (slice-get positions node-index)
          displacement (slice-get displacement-scratch node-index)
          displacement-x (:x displacement)
          displacement-y (:y displacement)
          length (sqrt (+ (* displacement-x displacement-x)
                          (* displacement-y displacement-y)))
          ;; An if is an expression here: a zero length would divide by zero,
          ;; and a zero scale leaves the node where it is either way. The
          ;; literal arm alone would infer :f64, so the binding is typed.
          scale :f32 (if (< length 1.0e-9)
                       0.0
                       (/ (min length temperature) length))]
      (slice-set positions node-index
                 [Position {:x (+ (:x position) (* displacement-x scale))
                            :y (+ (:y position) (* displacement-y scale))}]))))

(defproc step-layout-native
  ;; One step of the simulation, the entry point the JVM and the UI call. The
  ;; signature keeps the arena pointers because a slice value cannot cross the
  ;; JVM boundary yet; the slices are built once here and the physics runs on
  ;; them. A slice-get or slice-set outside a slice traps instead of reading
  ;; or writing memory next to it.
  [positions [Position :*] displacement-scratch [Position :*] offsets [:i64 :*] indices [:i64 :*] node-count :i64 node-distance :f32 temperature :f32]
  (step-layout-slices (to-slice positions node-count)
                      (to-slice displacement-scratch node-count)
                      (to-slice offsets (+ node-count 1))
                      (to-slice indices (buffer-get offsets node-count))
                      node-distance
                      temperature))

(defproc run-simulation-native
  ;; Runs the given number of steps of the spring layout simulation in place
  ;; on the positions buffer. The temperature starts high so that the nodes
  ;; can find their places and cools down linearly to zero. The four slices
  ;; are built once, so the whole cooling run indexes through them. Returns
  ;; nothing; read the positions buffer afterwards.
  [positions [Position :*] displacement-scratch [Position :*] offsets [:i64 :*] indices [:i64 :*] node-count :i64 node-distance :f32 iterations :i64]
  (let [positions-slice (to-slice positions node-count)
        displacement-slice (to-slice displacement-scratch node-count)
        offsets-slice (to-slice offsets (+ node-count 1))
        indices-slice (to-slice indices (buffer-get offsets node-count))
        initial-temperature (/ (* node-distance (sqrt (to-f32 node-count))) 2.0)]
    (for-index iteration 0 iterations
      (let [temperature (* initial-temperature
                           (- 1.0 (/ (to-f32 iteration) (to-f32 iterations))))]
        (step-layout-slices positions-slice displacement-slice offsets-slice
                            indices-slice node-distance temperature)))))

(defn run-simulation!
  "Runs iterations of the native spring layout simulation in place on the
  positions buffer of the layout and returns the final positions as a vector
  of [x y] pairs."
  [layout node-distance iterations]
  (run-simulation-native (:positions layout) (:displacements layout)
                         (:offsets layout) (:indices layout)
                         (long (:node-count layout))
                         (float node-distance) (long iterations))
  (read-positions layout))

;;; ---------------------------------------------------------------------------
;;; Whole-graph convenience API
;;; ---------------------------------------------------------------------------

;; The helpers below mirror the (private) graph plumbing of
;; `examples.spring-layout` so this namespace stays self-contained; the pure
;; implementation is only used for the starting circle positions and for the
;; verification test.

(defn- index-by-var
  [vars]
  (into {} (map-indexed (fn [node-index var] [var node-index]) vars)))

(defn- edge-index-pairs
  [dependency-graph index-by-var]
  (->> dependency-graph
       (map (fn [{:keys [dependent dependency]}]
              [(get index-by-var dependent)
               (get index-by-var dependency)]))
       (distinct)
       (remove (fn [[from-index to-index]] (= from-index to-index)))
       (vec)))

(defn- neighbours-by-node-index
  [edge-index-pairs node-count]
  (reduce (fn [neighbours [from-index to-index]]
            (-> neighbours
                (update from-index (fnil conj []) to-index)
                (update to-index (fnil conj []) from-index)))
          (vec (repeat node-count []))
          edge-index-pairs))

(defn graph-layout
  "Allocates a layout for the given dependency graph: the shared arena, the
  position and displacement scratch buffers, the CSR neighbour buffers, and
  the initial circle positions written into the positions buffer. Returns
  {:vars [...] :layout <layout>} where layout is the map from
  layout-buffers. The arena stays open until the caller closes it, so this
  can be used for live simulations."
  [dependency-graph & [{:keys [node-distance] :or {node-distance 10}}]]
  (let [initial (spring-layout/layout-dependency-graph dependency-graph
                                                       {:node-distance node-distance
                                                        :iterations 0})
        vars (vec (keys initial))
        neighbours (neighbours-by-node-index (edge-index-pairs dependency-graph
                                                               (index-by-var vars))
                                             (count vars))
        initial-positions (mapv (fn [var] (let [{:keys [x y]} (get initial var)] [x y])) vars)
        layout (layout-buffers neighbours)]
    (write-positions! layout initial-positions)
    {:vars vars :layout layout}))

(defn layout-dependency-graph-native
  "Native counterpart of `examples.spring-layout/layout-dependency-graph`:
  returns a map from every var of the dependency graph to {:x ... :y ...}
  after the given number of spring layout steps, computed by the clodin
  procedures on a single f32 coordinate buffer. The initial circle positions
  come from the pure implementation (which returns them for zero iterations),
  so both simulations start from the same place."
  [dependency-graph & [{:keys [node-distance iterations]
                        :or {node-distance 10 iterations 200}}]]
  (let [{:keys [vars layout]} (graph-layout dependency-graph
                                            {:node-distance node-distance})]
    (try
      (run-simulation! layout node-distance iterations)
      (into {}
            (map-indexed (fn [node-index [x y]]
                           [(nth vars node-index) {:x x :y y}]))
            (read-positions layout))
      (finally
        (.close (:arena layout))))))

;;; ---------------------------------------------------------------------------
;;; Tests
;;; ---------------------------------------------------------------------------

(deftest test-layout-buffers-csr
  (let [layout (layout-buffers [[1 2] [0] [0]])]
    (try
      (is (= 3 (:node-count layout)))
      (is (= [0 2 3 4]
             (mapv (fn [node-index]
                     (.getAtIndex (:offsets layout) ValueLayout/JAVA_LONG node-index))
                   (range 4))))
      (is (= [1 2 0 0]
             (mapv (fn [neighbour-slot]
                     (.getAtIndex (:indices layout) ValueLayout/JAVA_LONG neighbour-slot))
                   (range 4))))
      (finally
        (.close (:arena layout))))))

(deftest test-write-and-read-positions
  (let [layout (layout-buffers [[] []])]
    (try
      (write-positions! layout [[1.0 2.0] [3.5 -4.25]])
      (is (= [[1.0 2.0] [3.5 -4.25]] (read-positions layout)))
      (finally
        (.close (:arena layout))))))

(deftest test-single-node-does-not-move
  (testing "a node with no displacement keeps its position"
    (let [layout (layout-buffers [[]])]
      (try
        (write-positions! layout [[3.0 4.0]])
        (is (= [[3.0 4.0]] (run-simulation! layout 10 1)))
        (finally
          (.close (:arena layout)))))))

(def ^:private example-graph
  [{:dependent :a1 :dependency :c2}
   {:dependent :b1 :dependency :a2}
   {:dependent :c1 :dependency :b2}])

(def ^:private star-graph
  [{:dependent :leaf1 :dependency :hub}
   {:dependent :leaf2 :dependency :hub}
   {:dependent :leaf3 :dependency :hub}])

(def ^:private chain-graph
  [{:dependent :b :dependency :a}
   {:dependent :c :dependency :b}
   {:dependent :d :dependency :c}])

(defn- position-distance
  [{first-x :x first-y :y} {second-x :x second-y :y}]
  (Math/sqrt (+ (* (- first-x second-x) (- first-x second-x))
                (* (- first-y second-y) (- first-y second-y)))))

(defn- mean-distance
  "Returns the mean distance between the given pairs of vars in positions."
  [positions var-pairs]
  (if (empty? var-pairs)
    0.0
    (/ (reduce + (for [[first-var second-var] var-pairs]
                   (position-distance (get positions first-var)
                                      (get positions second-var))))
       (count var-pairs))))

(def ^:private verification-tolerance 0.5)

(def ^:private all-example-graphs
  [example-graph star-graph chain-graph
   [{:dependent :a :dependency :a}] []])

(deftest test-native-matches-pure
  (testing "the native simulation starts from the same circle as the pure one"
    (doseq [dependency-graph all-example-graphs]
      (let [native (layout-dependency-graph-native dependency-graph
                                                   {:node-distance 10
                                                    :iterations 0})
            pure (spring-layout/layout-dependency-graph dependency-graph
                                                        {:node-distance 10
                                                         :iterations 0})]
        (is (= (set (keys pure)) (set (keys native))))
        (doseq [[var pure-position] pure]
          (is (< (position-distance pure-position (get native var)) 1.0e-4))))))

  (testing "the native and pure layouts have the same shape after cooling"
    ;; f32 rounding breaks the symmetric graphs' symmetry at intermediate
    ;; steps (the chain and star have shallow modes), so compare the
    ;; rotation/translation-invariant pairwise distances at full cooling
    ;; instead of point-wise positions.
    (doseq [dependency-graph all-example-graphs]
      (let [native (layout-dependency-graph-native dependency-graph {:node-distance 10})
            pure (spring-layout/layout-dependency-graph dependency-graph {:node-distance 10})
            vars (vec (keys pure))]
        (is (= (set vars) (set (keys native))))
        (doseq [[first-index first-var] (map-indexed vector vars)
                second-index (range (inc first-index) (count vars))
                :let [second-var (nth vars second-index)
                      distance-difference (Math/abs
                                           (- (position-distance (get native first-var)
                                                                 (get native second-var))
                                              (position-distance (get pure first-var)
                                                                 (get pure second-var))))]]
          (is (< distance-difference verification-tolerance)
              (str "distance between " first-var " and " second-var " differs")))))))

(deftest test-native-is-deterministic
  (is (= (layout-dependency-graph-native example-graph {:node-distance 10})
         (layout-dependency-graph-native example-graph {:node-distance 10}))))

(defproc- sum-indices [count :i64] :i64
  ;; Exercises the for-index macro with a loop from zero and an empty loop.
  (let [total 0]
    (for-index index 0 count
      (set total (+ total index)))
    total))

(deftest test-for-index
  (is (= 45 (sum-indices 10)))
  (is (= 0 (sum-indices 0))))

(deftest test-native-layout-quality
  (testing "places connected vars closer to each other than unconnected vars"
    (let [positions (layout-dependency-graph-native example-graph {:node-distance 10})]
      (is (< (mean-distance positions [[:a1 :c2] [:b1 :a2] [:c1 :b2]])
             (mean-distance positions [[:a1 :a2] [:a1 :b2] [:b1 :b2]]))))))

(comment
  (clodin.inspect/print-module-llvm-ir! *ns*)
  (clodin.inspect/print-annotated-module-assembly! *ns*)
  (clodin.inspect/print-annotated-module-disassembly! *ns*)

  (clodin.inspect/print-llvm-ir! "step-layout-native")
  (clodin.inspect/print-annotated-proc-assembly! "step-layout-native")
  (clodin.inspect/print-disassembly! "step-layout-native"))
