(ns clodin.compiler-test
  "Tests for the procedures clodin.compiler compiles and runs natively.

  Every procedure here is a defproc, and every test calls one through the
  wrapper that defproc generates, so these tests exercise the whole path from
  source form through LLVM to native code. The tests that stay in
  clodin.compiler cover the parts that need no native code: type layout,
  argument checking, name resolution, error messages and reading the stored
  bitcode.

  defproc registers a procedure when the namespace loads, so the procedures
  below are registered for the whole session. Tests that need to define a
  procedure at run time call compiler/define-proc!.

  The global storage tests (the handle, JVM access, the reset and type-change
  rules) and the standalone-build tests stayed in clodin.compiler, because
  they test the storage and the build the compiler owns rather than the
  language's procedures."
  (:refer-clojure :exclude [struct])
  (:require [clojure.java.io :as io]
            [clojure.string :as string]
            [clojure.test :refer [deftest is run-tests testing use-fixtures]]
            [clodin.compiler :as compiler
             :refer [defproc defproc- extern macro struct]]
            [clodin.globals :as globals]
            [clodin.print :as print]
            [clodin.types :as types])
  (:import (java.lang.foreign Arena FunctionDescriptor Linker Linker$Option
                              MemoryLayout MemorySegment SymbolLookup ValueLayout)
           (java.lang.invoke MethodHandles MethodType)))

(use-fixtures :each compiler/isolated-registrations)


;;; ---------------------------------------------------------------------------
;;; Arithmetic, memory, loops and intrinsics
;;; ---------------------------------------------------------------------------

(defproc substract-one [number :i64]
  (- number 1))

(defproc add-some [number :i64]
  (+ number 42))

(defproc add-both [a :i64 b :i64]
  (+ a b))

(defproc add-gigabyte [number :i64]
  (+ number 1073741824))

(defproc halve [number :f64]
  (* number 0.5))

(defproc mix-both [a :i64 b :f64]
  (+ b (halve (to-float (add-both a 1)))))

(defproc store-i64-at [pointer :ptr value :i64]
  (store :i64 pointer value))

(defproc load-i64-at [pointer :ptr]
  (load :i64 pointer))

(defproc store-i64-through-address [address :i64 value :i64]
  (store :i64 (to-pointer address) value))

(defproc store-second-i64 [pointer :ptr value :i64]
  (store :i64 (pointer-add pointer 8) value))

(defproc increment-i64-at [pointer :ptr]
  (store-i64-at pointer (+ (load :i64 pointer) 1)))

(defproc pointer-to-second-i64 [pointer :ptr]
  (pointer-add pointer 8))

(defproc shadowed-let []
  (let [x :i64 10
        x :i64 (+ x 10)]
    x))

(defproc sum-to [limit :i64]
  (let [sum :i64 0
        index :i64 0]
    (while (< index limit)
      (set sum (+ sum index))
      (set index (+ index 1)))
    sum))

(defproc count-down [start :i64]
  (let [value :i64 start
        steps :i64 0]
    (while (> value 0)
      (set value (- value 1))
      (set steps (+ steps 1)))
    steps))

(defproc sum-floats-while [limit :f64]
  (let [sum :f64 0.0
        value :f64 0.0]
    (while (< value limit)
      (set sum (+ sum value))
      (set value (+ value 1.0)))
    sum))

;; do, label and goto are the primitives the while macro expands to.
(defproc do-value []
  (do 1 2 3))

(defproc forward-goto [value :i64]
  (do
    (goto forward-goto-end)
    (label forward-goto-end)
    value))

(defproc while-ir-probe [limit :i64]
  (let [sum :i64 0
        index :i64 0]
    (while (< index limit)
      (set sum (+ sum index))
      (set index (+ index 1)))
    sum))

(defproc fill-i64 [pointer :ptr value :i64 count :i64]
  (let [index :i64 0]
    (while (< index count)
      (store :i64 (pointer-add pointer (* index 8)) value)
      (set index (+ index 1)))))

(defproc sum-array-i64 [pointer :ptr count :i64]
  (let [sum :i64 0
        index :i64 0]
    (while (< index count)
      (set sum (+ sum (load :i64 (pointer-add pointer (* index 8)))))
      (set index (+ index 1)))
    sum))

(defproc sum-squares [limit :i64]
  (let [sum :i64 0
        index :i64 0]
    (while (< index limit)
      (let [square :i64 (* index index)]
        (set sum (+ sum square)))
      (set index (+ index 1)))
    sum))
(defproc inferred-let-sum [limit :i64]
  (let [sum 0
        index 0]
    (while (< index limit)
      (set sum (+ sum index))
      (set index (+ index 1)))
    sum))

(defproc inferred-let-load [pointer :ptr]
  (let [first-value (load :i64 pointer)
        second-value (load :i64 (pointer-add pointer 8))]
    (+ first-value second-value)))

(defproc inferred-let-branch [flag :boolean]
  (let [chosen (if flag 1 2)]
    chosen))

(defproc inferred-let-mixed [start :i64]
  (let [value start
        half :f64 0.5]
    (* (to-float value) half)))

(defproc inferred-let-call [value :f64]
  (let [root (sqrt value)]
    root))

;;; Literal adaptation: a numeric literal takes the type of the position it is
;;; written in, so no cast is needed for an :i32 or :f32 parameter.

(defproc takes-i32 [value :i32]
  value)
(defproc takes-f32 [value :f32]
  value)

(defproc literal-in-let []
  (let [narrow :i32 1]
    (set narrow 2)
    narrow))

(defproc literal-in-call []
  (takes-i32 7))

(defproc literal-operands [value :i32]
  (+ (* 2 value) (- 100 value)))

(defproc literal-comparison [value :i32]
  (< value 10))

(defproc literal-f32-operand [value :f32]
  (* value 0.5))

(defproc literal-return-value [] :i32
  7)

(defproc literal-store [pointer :ptr]
  (store :i32 pointer 42))

(defproc literal-buffer-set [pointer :ptr]
  (buffer-set pointer :i32 0 42))

(defproc literal-if-arms [flag :boolean]
  (let [chosen :i32 (if flag 1 2)]
    chosen))


(defproc sqrt-of [x :f64]
  (sqrt x))

(defproc abs-float [x :f64]
  (abs x))

(defproc abs-int [x :i64]
  (abs x))

(defproc sqrt-f32-of [x :f32]
  (sqrt x))

(defproc abs-f32-value [x :f32]
  (abs x))

(defproc abs-i32-value [x :i32]
  (abs x))

(defproc min-two [a :f64 b :f64]
  (min a b))

(defproc max-three [a :f64 b :f64 c :f64]
  (max a b c))

(defproc min-int [a :i64 b :i64]
  (min a b))

(defproc max-int [a :i64 b :i64]
  (max a b))

;; A variable followed by a literal: the literal has to adopt the parameter
;; type, and the other overloads must score nil instead of failing on it.
(defproc clamp-to-32 [value :i64]
  (min value 32))

(defproc clamp-in-a-let [value :i64]
  (let [clamped (min value 32)]
    clamped))

(defproc clamp-to-f32-limit [value :f32]
  (min value 1.5))

;; An intrinsic is declared and called like any other external function.
;; LLVM recognizes the llvm.-prefixed name and lowers the call.
(extern llvm.minnum.f64 [:f64 :f64] :f64)
(extern llvm.maxnum.f64 [:f64 :f64] :f64)
(extern llvm.minnum.f32 [:f32 :f32] :f32)

(defproc intrinsic-min-f64 [a :f64 b :f64]
  (llvm.minnum.f64 a b))

(defproc intrinsic-max-f64 [a :f64 b :f64]
  (llvm.maxnum.f64 a b))

(defproc intrinsic-min-f32 [a :f32 b :f32]
  (llvm.minnum.f32 a b))

;; Procedures overload by parameter types and by arity. The definitions
;; deliberately interleave types and arities to exercise the registry keys.
(defproc overloaded-add [value :i64]
  (+ value 1))

(defproc overloaded-add [value :f64]
  (+ value 0.5))

(defproc overloaded-add [a :i64 b :i64]
  (+ a b))

(defproc overloaded-add [a :f64 b :f64 c :f64]
  (+ (+ a b) c))

(defproc overloaded-add-i64 [value :i64]
  (overloaded-add value))

(defproc overloaded-add-f64 [value :f64]
  (overloaded-add value))

(defproc overloaded-add-two [a :i64 b :i64]
  (overloaded-add a b))

(defproc overloaded-add-three [a :f64 b :f64 c :f64]
  (overloaded-add a b c))

(defproc overloaded-add-literals []
  (overloaded-add 2 3))

;; A private procedure is an implementation detail of its namespace.
(defproc- private-double [value :i64]
  (* value 2))

(defproc uses-private-double [value :i64]
  (private-double value))

;; Macros are Clojure functions executed while clodin forms are expanded.
(macro add-one [expression]
  `(+ ~expression 1))

;; A macro may emit a call to a private procedure, because only source is
;; checked: the expansion is produced after the source was checked.
(macro call-private-double [value]
  `(private-double ~value))

(defproc uses-private-double-through-a-macro [value :i64]
  (call-private-double value))

(defproc macro-add-one [value :i64]
  (add-one value))

(macro ^:no-clojure-wrapper no-wrapper-add [expression]
  `(+ ~expression 1))

(defproc macro-no-wrapper [value :i64]
  (no-wrapper-add value))

;; A macro may generate a top-level do block of ordinary definitions.
(macro define-constant-overloads [name value]
  `(do
     (defproc ~name [] ~value)
     (defproc ~name [ignored :i64] ~value)))

(define-constant-overloads macro-generated 42)

;; & rest arguments are passed as a sequence of forms, like Clojure.
(macro sum-all [& expressions]
  (reduce (fn [left right] (list '+ left right)) expressions))

(defproc macro-sum-three [a :i64 b :i64 c :i64]
  (sum-all a b c))

(macro changeable [value]
  `(+ ~value 1))

(defproc macro-changeable [value :i64]
  (changeable value))

;; A macro can read the expected type from &env and generate SSA values and a
;; phi instead of a stack temporary.
(macro ssa-if [condition then else]
  (let [expected-type (::compiler/expected-type &env)
        then-label (gensym "ssa-if-then")
        else-label (gensym "ssa-if-else")
        join-label (gensym "ssa-if-join")
        then-value (gensym "ssa-if-then-value")
        else-value (gensym "ssa-if-else-value")
        type-args (if expected-type [expected-type] [])]
    `(do
       (~'branch ~condition ~then-label ~else-label)
       (~'label ~then-label)
       (~'ssa ~then-value ~@type-args ~then)
       (~'goto ~join-label)
       (~'label ~else-label)
       (~'ssa ~else-value ~@type-args ~else)
       (~'goto ~join-label)
       (~'label ~join-label)
       (~'phi ~@type-args ~join-label
              [~then-label ~then-value]
              [~else-label ~else-value]))))

(defproc ssa-if-i32 [condition :boolean a :i32 b :i32] :i32
  (ssa-if condition a b))

(defproc ssa-if-f64-let [condition :boolean]
  (let [value :f64 (ssa-if condition 1.5 2.5)]
    value))

(defproc ssa-used-value []
  (do
    (ssa answer 42)
    answer))

(defproc ssa-if-untyped [condition :boolean]
  (let [value (ssa-if condition 1 2)]
    value))

;; The then arm diverges to end, so only else reaches the join block. The
;; phi clause for then names an SSA value that is never defined.
(defproc divergence-aware-phi [flag :boolean] :i64
  (do
    (branch flag then-label else-label)
    (label then-label)
    (goto end-label)
    (label else-label)
    (ssa else-value :i64 7)
    (goto join-label)
    (label join-label)
    (phi :i64 join-label
         [then-label then-value]
         [else-label else-value])
    (goto end-label)
    (label end-label)
    9))

;; Neither arm branches to join, so the empty phi becomes unreachable and
;; the following end label is reached from both arms.
(defproc both-arms-diverge [flag :boolean] :i64
  (do
    (branch flag then-label else-label)
    (label then-label)
    (goto end-label)
    (label else-label)
    (goto end-label)
    (label join-label)
    (phi :i64 join-label
         [then-label then-value]
         [else-label else-value])
    (goto end-label)
    (label end-label)
    9))

;; min and max are generated by macros in clodin.core, so these exercise the
;; generated arities and types.
(defproc min-one-i64 [value :i64]
  (min value))

(defproc min-four-i64 [a :i64 b :i64 c :i64 d :i64]
  (min a b c d))

(defproc max-four-f32 [a :f32 b :f32 c :f32 d :f32]
  (max a b c d))

(defproc fill-buffer-f64 [pointer :ptr value :f64 count :i64]
  (let [index :i64 0]
    (while (< index count)
      (buffer-set pointer :f64 index value)
      (set index (+ index 1)))))

(defproc sum-buffer-f64 [pointer :ptr count :i64]
  (let [sum :f64 0.0
        index :i64 0]
    (while (< index count)
      (set sum (+ sum (buffer-get pointer :f64 index)))
      (set index (+ index 1)))
    sum))

(defproc buffer-i32-at [pointer :ptr index :i64]
  (buffer-get pointer :i32 index))

(defproc buffer-f64-at [pointer :ptr index :i64]
  (buffer-get pointer :f64 index))

(defproc buffer-i32-set-at [pointer :ptr index :i64 value :i32]
  (buffer-set pointer :i32 index value))

(deftest test-buffer-get-set
  (let [arena (Arena/ofShared)
        buffer (.allocate arena 40)]
    (try
      (testing "f64 elements are 8 bytes apart"
        (fill-buffer-f64 buffer 2.5 4)
        (is (= 10.0 (sum-buffer-f64 buffer 4)))
        (is (= 2.5 (.getAtIndex buffer ValueLayout/JAVA_DOUBLE 3))))

      (testing "i32 elements are 4 bytes apart"
        (buffer-i32-set-at buffer 1 33)
        (buffer-i32-set-at buffer 2 44)
        (is (= 33 (buffer-i32-at buffer 1)))
        (is (= 44 (buffer-i32-at buffer 2)))
        (is (= 33 (.getAtIndex buffer ValueLayout/JAVA_INT 1)))
        (is (= 44 (.getAtIndex buffer ValueLayout/JAVA_INT 2)))
        (is (= 0 (.getAtIndex buffer ValueLayout/JAVA_INT 0))))

      (testing "f64 and i32 views address the same bytes"
        ;; f64 index 1 occupies bytes 8-15, which are exactly i32 indices 2
        ;; and 3, so a write through the i32 view must be visible through the
        ;; f64 view (little-endian: i32 2 is the low half, i32 3 the high).
        (fill-buffer-f64 buffer 0.0 2)
        (buffer-i32-set-at buffer 2 123456789)
        (buffer-i32-set-at buffer 3 -987654321)
        (is (= 123456789 (buffer-i32-at buffer 2)))
        (is (= -987654321 (buffer-i32-at buffer 3)))
        (is (= 123456789 (.getAtIndex buffer ValueLayout/JAVA_INT 2)))
        (is (= -987654321 (.getAtIndex buffer ValueLayout/JAVA_INT 3)))
        (is (= (.getAtIndex buffer ValueLayout/JAVA_LONG 1)
               (Double/doubleToRawLongBits (buffer-f64-at buffer 1)))))
      (finally
        (.close arena)))))

(deftest test-math-intrinsics
  (testing "sqrt"
    (is (= 3.0 (sqrt-of 9.0))))

  (testing "abs"
    (is (= 4.0 (abs-float -4.0)))
    (is (= 7 (abs-int -7))))

  (testing "min/max"
    (is (= 2.0 (min-two 5.0 2.0)))
    (is (= 9.0 (max-three 1.0 9.0 3.0)))
    (is (= 3 (min-int 7 3)))
    (is (= 8 (max-int 8 2))))

  (testing "an overload takes a literal after a variable"
    (is (= 32 (clamp-to-32 100)))
    (is (= 10 (clamp-to-32 10)))
    (is (= 32 (clamp-in-a-let 100)))
    (is (= 1.5 (clamp-to-f32-limit 4.0)))
    (is (= 1.0 (clamp-to-f32-limit 1.0))))

  (testing "an intrinsic is an ordinary extern declaration"
    (is (= 2.0 (intrinsic-min-f64 5.0 2.0)))
    (is (= 5.0 (intrinsic-max-f64 2.0 5.0)))
    (is (= 2.0 (intrinsic-min-f32 5.0 2.0)))))

(deftest test-procedure-overloading
  (testing "parameter types select the overload"
    (is (= 6 (overloaded-add-i64 5)))
    (is (= 2.0 (overloaded-add-f64 1.5))))

  (testing "arity selects the overload"
    (is (= 5 (overloaded-add-two 2 3)))
    (is (= 6.0 (overloaded-add-three 1.0 2.0 3.0))))

  (testing "the Clojure wrapper dispatches by runtime argument types"
    (is (= 6 (overloaded-add 5)))
    (is (= 2.0 (overloaded-add 1.5)))
    (is (= 5 (overloaded-add 2 3))))

  (testing "literal arguments select by the same rules as native calls"
    (is (= 5 (overloaded-add-literals))))

  (testing "each overload has its own native symbol"
    (let [entries (->> @compiler/procedure-registry
                       (filter (fn [[_name entry]]
                                 (= "clodin.compiler-test"
                                    (:namespace entry))))
                       (filter (fn [[_name entry]]
                                 (= "overloaded-add" (:name entry))))
                       vals)]
      (is (= 4 (count entries)))
      (is (= 4 (count (distinct (map :body-symbol entries))))))))

(deftest test-procedure-overloading-in-reloadable-mode
  (try
    (compiler/set-build-mode! :reloadable)
    (compiler/define-proc! "clodin.compiler" "reload-overload" ['value] [:i64]
      '[(+ value 1)] nil false)
    (compiler/define-proc! "clodin.compiler" "reload-overload" ['value] [:f64]
      '[(+ value 0.5)] nil false)
    (compiler/define-proc! "clodin.compiler" "reload-overload-caller" ['value] [:i64]
      '[(reload-overload value)] nil false)
    (is (= 6 (compiler/invoke-procedure
              "clodin.compiler/reload-overload-caller" [5])))
    (is (= 2.0 (compiler/invoke-procedure
                "clodin.compiler/reload-overload" [1.5])))
    (compiler/define-proc! "clodin.compiler" "reload-overload" ['value] [:i64]
      '[(+ value 100)] nil false)
    (is (= 105 (compiler/invoke-procedure
                "clodin.compiler/reload-overload-caller" [5])))
    (finally
      (compiler/set-build-mode! :monolithic))))


(deftest test-macros
  (testing "a macro in a body expands before type inference"
    (is (= 6 (macro-add-one 5)))
    (is (= :i64 (:return-type (get @compiler/procedure-registry
                                   "clodin.compiler-test/macro-add-one")))))

  (testing "a macro can expand to a top-level do block of definitions"
    (is (= 42 (macro-generated)))
    (is (= 42 (macro-generated 7))))

  (testing "& rest passes the remaining argument forms"
    (is (= 6 (macro-sum-three 1 2 3))))

  (testing "^:no-clojure-wrapper registers without a Clojure macro var"
    (is (= 6 (macro-no-wrapper 5)))
    (is (nil? (ns-resolve 'clodin.compiler-test 'no-wrapper-add))))

  (testing "a qualified macro is visible from another namespace"
    (compiler/define-proc! "examples.other" "macro-qualified-caller"
      ['value] [:i64]
      '[(clodin.compiler-test/add-one value)] nil false)
    (is (= 6 (compiler/invoke-procedure
              "examples.other/macro-qualified-caller" [5]))))

  (testing "macros and procedures share the namespace"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"conflicts with a macro"
                          (compiler/define-proc! "clodin.compiler-test" "add-one"
                            [] [] '[1] nil false)))
    (is (try
          (binding [*ns* (find-ns 'clodin.compiler-test)]
            (eval '(clodin.compiler/macro overloaded-add [value] value)))
          false
          (catch clojure.lang.Compiler$CompilerException error
            (boolean (re-find #"conflicts with a procedure"
                              (ex-message (ex-cause error)))))))))

(deftest test-core-derived-forms
  (testing "sqrt and abs pick the overload for the argument type"
    (is (= 3.0 (sqrt-of 9.0)))
    (is (= 3.0 (sqrt-f32-of 9.0)))
    (is (= 7 (abs-int -7)))
    (is (= 7 (abs-i32-value -7)))
    (is (= 7.5 (abs-float -7.5)))
    (is (= 7.5 (abs-f32-value -7.5))))

  (testing "an argument type no overload takes is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"No overload of clodin.core/sqrt"
                          (compiler/define-proc! "clodin.compiler-test"
                            "sqrt-of-integer" ['value] [:i64]
                            '[(sqrt value)] nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"No overload of clodin.core/abs"
                          (compiler/define-proc! "clodin.compiler-test"
                            "abs-of-pointer" ['value] [:ptr]
                            '[(abs value)] nil false))))

  (testing "a buffer type with no element size is refused while expanding"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"has no size"
                          (compiler/define-proc! "clodin.compiler-test"
                            "buffer-get-void" ['pointer] [:ptr]
                            '[(buffer-get pointer :void 0)]
                            nil false))))

  (testing "the macros produce the type of the form they lower to"
    (let [environment {:clodin.compiler/namespace "clodin.compiler-test"
                       'pointer {:type :ptr}
                       'integer {:type :i64}
                       'flag {:type :boolean}}]
      (is (= :i64 (compiler/macro-form-type
                   environment '(buffer-get pointer :i64 0))))
      (is (= :i32 (compiler/macro-form-type
                   environment '(buffer-get pointer :i32 integer))))
      (is (= :f64 (compiler/macro-form-type environment '(sqrt 9.0))))
      (is (= :i32 (compiler/macro-form-type environment '(abs (to-i32 integer)))))
      (is (nil? (compiler/macro-form-type
                 environment '(when flag (set integer 1))))))))

(deftest test-private-procedures
  (testing "a private procedure is callable from its own namespace"
    (is (= 6 (uses-private-double 3))))

  (testing "a macro may emit a call to a private procedure"
    (is (= 8 (uses-private-double-through-a-macro 4))))

  (testing "another namespace cannot name it, qualified or not"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"private to clodin.compiler-test"
                          (compiler/define-proc! "examples.other" "private-qualified"
                            ['value] [:i64]
                            '[(clodin.compiler-test/private-double value)]
                            nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"private to clodin.core"
                          (compiler/define-proc! "examples.other" "private-core-helper"
                            ['value] [:i64]
                            '[(print-i64 value)]
                            nil false))))

  (testing "a private procedure is private in every namespace but its own"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"private to clodin.core"
                          (compiler/define-proc! "clodin.compiler-test" "private-core-qualified"
                            [] []
                            '[(clodin.core/print-i64 1)]
                            nil false)))))

(deftest test-ssa-and-phi
  (testing "a macro can build a value if from ssa and phi"
    (is (= 7 (ssa-if-i32 true 7 9)))
    (is (= 9 (ssa-if-i32 false 7 9)))
    (is (= 1.5 (ssa-if-f64-let true)))
    (is (= 2.5 (ssa-if-f64-let false))))

  (testing "an inferred SSA definition is visible to a later use"
    (is (= 42 (ssa-used-value))))

  (testing "phi infers its type when no expected type is available"
    (is (= 1 (ssa-if-untyped true)))
    (is (= 2 (ssa-if-untyped false)))
    (is (= :i64 (:return-type
                 (get @compiler/procedure-registry
                      "clodin.compiler-test/ssa-if-untyped")))))

  (testing "a phi ignores an incoming edge from a diverging arm"
    (is (= 9 (divergence-aware-phi true)))
    (is (= 9 (divergence-aware-phi false))))

  (testing "an empty phi emits unreachable when both arms diverge"
    (is (= 9 (both-arms-diverge true)))
    (is (= 9 (both-arms-diverge false))))

  (testing "the SSA value is a phi, not a stack temporary"
    (let [ir ((requiring-resolve 'clodin.inspect/llvm-ir) "ssa-if-i32")]
      (is (string/includes? ir "phi i32"))
      (is (not (string/includes? ir "alloca i32"))))))


(deftest test-macro-redefinition-reexpands-dependents
  (is (= 6 (macro-changeable 5)))
  (try
    (binding [*ns* (find-ns 'clodin.compiler-test)]
      (eval '(clodin.compiler/macro changeable [value] `(+ ~value 10))))
    (is (= 15 (macro-changeable 5)))
    (finally
      (binding [*ns* (find-ns 'clodin.compiler-test)]
        (eval '(clodin.compiler/macro changeable [value] `(+ ~value 1)))))))

(deftest test-top-level-macro-redefinition-regenerates-definitions
  (is (= 42 (macro-generated)))
  (try
    (binding [*ns* (find-ns 'clodin.compiler-test)]
      (eval '(clodin.compiler/macro define-constant-overloads [name value]
               `(do
                  (defproc ~name [] (+ ~value 1))
                  (defproc ~name [ignored :i64] (+ ~value 1))))))
    (is (= 43 (macro-generated)))
    (is (= 43 (macro-generated 7)))
    (finally
      (binding [*ns* (find-ns 'clodin.compiler-test)]
        (eval '(clodin.compiler/macro define-constant-overloads [name value]
                 `(do
                    (defproc ~name [] ~value)
                    (defproc ~name [ignored :i64] ~value))))))))


(deftest test-min-max-overloads
  (testing "one argument is the identity"
    (is (= 5 (min-one-i64 5))))
  (testing "generated arities up to four"
    (is (= 1 (min-four-i64 4 1 3 2)))
    (is (= 4.0 (max-four-f32 1.0 4.0 2.0 3.0))))
  (testing "a fifth argument has no overload"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"no overload that takes 5 arguments"
                          (compiler/define-proc! "clodin.compiler" "min-too-many"
                            [] [] '[(min 1 2 3 4 5)] nil false)))))

(deftest test-substract-one
  (is (= 9 (substract-one 10))))

(deftest test-add-some
  (is (= 43 (add-some 1))))

(deftest test-add-both
  (is (= 7 (add-both 3 4)))
  (is (= -2 (add-both 2 -4))))

(deftest test-procedure-namespace
  (testing "defproc records the namespace that defines the procedure"
    (is (= "clodin.compiler-test"
           (:namespace (get @compiler/procedure-registry
                            "clodin.compiler-test/add-both"))))))

(deftest test-add-gigabyte
  (testing "untyped constant integers are 64 bit integers"
    (is (= 1073741825 (add-gigabyte 1)))))

(deftest test-halve
  (is (= 2.5 (halve 5.0))))

(deftest test-mix-both
  (testing "native procedures call each other and float calls flow through"
    (is (< (abs (- 6.0 (mix-both 3 4.0))) 0.000001))))

(deftest test-pointer-memory
  (let [arena (Arena/ofShared)
        buffer (.allocate arena 16)]
    (try
      (store-i64-at buffer 42)
      (is (= 42 (load-i64-at buffer)))
      (is (= 42 (.getAtIndex buffer ValueLayout/JAVA_LONG 0)))
      (store-second-i64 buffer 99)
      (is (= 99 (.getAtIndex buffer ValueLayout/JAVA_LONG 1)))
      (store-i64-through-address (.address buffer) 7)
      (is (= 7 (load-i64-at buffer)))
      (increment-i64-at buffer)
      (is (= 8 (load-i64-at buffer)))
      (store-i64-at (pointer-to-second-i64 buffer) 123)
      (is (= 123 (load-i64-at (pointer-to-second-i64 buffer))))
      (finally
        (.close arena)))))

(deftest test-coerce-pointer-argument
  (let [arena (Arena/ofShared)
        buffer (.allocate arena 8)]
    (try
      (is (identical? buffer (compiler/coerce-argument :ptr buffer)))
      (is (instance? MemorySegment (compiler/coerce-argument :ptr (.address buffer))))
      (finally
        (.close arena)))))

(deftest test-shadowed-let
  (testing "a later let binding shadows an earlier one"
    (is (= 20 (shadowed-let)))))

(deftest test-while
  (is (= 10 (sum-to 5)))
  (is (= 0 (sum-to 0)))
  (is (= 5 (count-down 5)))
  (is (= 6.0 (sum-floats-while 4.0))))

(deftest test-do-label-goto
  (testing "do compiles its forms in order and returns the last value"
    (is (= 3 (do-value))))

  (testing "a goto may target a label defined later"
    (is (= 42 (forward-goto 42))))

  (testing "duplicate and undefined labels are compile errors"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"defined more than once"
                          (compiler/define-proc! "clodin.compiler"
                            "duplicate-label-probe" [] []
                            '[(do (label again) (label again))] nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"has no label missing"
                          (compiler/define-proc! "clodin.compiler"
                            "missing-label-probe" [] []
                            '[(goto missing)] nil false))))

  (testing "the while macro emits no unreachable join block"
    (let [ir ((requiring-resolve 'clodin.inspect/llvm-ir) "while-ir-probe")]
      (is (string/includes? ir "br i1"))
      (is (not (string/includes? ir "unreachable"))))))

(deftest test-while-with-memory
  (let [arena (Arena/ofShared)
        buffer (.allocate arena 32)]
    (try
      (fill-i64 buffer 3 4)
      (is (= 12 (sum-array-i64 buffer 4)))
      (is (= 3 (.getAtIndex buffer ValueLayout/JAVA_LONG 3)))
      (finally
        (.close arena)))))

(deftest test-let-inside-while
  (testing "a let inside a while is hoisted and reused"
    (is (= 14 (sum-squares 4)))
    (is (= 0 (sum-squares 0)))))
(deftest test-inferred-let-bindings
  (testing "a binding written without a type takes the type of its value"
    (is (= 10 (inferred-let-sum 5)))
    (is (= 3.0 (inferred-let-call 9.0)))
    (is (= 1 (inferred-let-branch true)))
    (is (= 2 (inferred-let-branch false)))
    (is (= 4.0 (inferred-let-mixed 8))))
  (testing "an inferred binding can be set inside a loop"
    (is (= 0 (inferred-let-sum 0)))
    (is (= 45 (inferred-let-sum 10))))
  (testing "a typed and an untyped binding can share one vector"
    (is (= :f64 (:return-type (get @compiler/procedure-registry
                                   "clodin.compiler-test/inferred-let-mixed")))))
  (testing "an inferred binding can hold a loaded value"
    (let [arena (Arena/ofShared)
          buffer (.allocate arena 16)]
      (try
        (.setAtIndex buffer ValueLayout/JAVA_LONG 0 5)
        (.setAtIndex buffer ValueLayout/JAVA_LONG 1 7)
        (is (= 12 (inferred-let-load buffer)))
        (finally
          (.close arena)))))
  (testing "the stored AST carries the inferred type"
    (let [let-form (first (:ast (get @compiler/procedure-registry
                                     "clodin.compiler-test/inferred-let-branch")))]
      (is (= 'let (first let-form)))
      (is (= :i64 (nth (second let-form) 1)))))
  (testing "a value that produces no value cannot be inferred"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot infer the type"
                          (compiler/define-proc!
                            "clodin.compiler-test" "inferred-let-void-value" [] []
                            '[(let [value (when true 1)] value)] :i64 false)))))

(deftest test-inferred-binding-mismatch-message
  (testing "setting an inferred binding to another type names the inference"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"inferred from its initial value"
         (compiler/define-proc!
           "clodin.compiler-test" "inferred-set-wrong-type" [] []
           '[(let [value 1] (set value 2.0))] nil false)))))

(deftest test-literal-adaptation
  (testing "a binding, an argument and a return value can be a literal"
    (is (= 2 (literal-in-let)))
    (is (= 7 (literal-in-call)))
    (is (= 7 (literal-return-value)))
    (is (= 1.5 (takes-f32 1.5))))
  (testing "an arithmetic or comparison operand can be a literal"
    (is (= 104 (literal-operands 4)))
    (is (true? (literal-comparison 9)))
    (is (false? (literal-comparison 10)))
    (is (= 2.0 (literal-f32-operand 4.0))))
  (testing "an if arm in a typed position can be a literal"
    (is (= 1 (literal-if-arms true)))
    (is (= 2 (literal-if-arms false))))
  (testing "a stored or buffered element can be a literal"
    (let [arena (Arena/ofShared)
          buffer (.allocate arena 4)]
      (try
        (literal-store buffer)
        (is (= 42 (.getAtIndex buffer ValueLayout/JAVA_INT 0)))
        (literal-buffer-set buffer)
        (is (= 42 (.getAtIndex buffer ValueLayout/JAVA_INT 0)))
        (finally
          (.close arena)))))
  (testing "a literal that does not fit the expected type is an error"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"does not fit"
         (compiler/define-proc! "clodin.compiler-test"
           "literal-that-does-not-fit" [] []
           '[(let [narrow :i32 3000000000] narrow)]
           nil false))))
  (testing "an integer and a float still do not mix"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"Mixed operand types"
         (compiler/define-proc! "clodin.compiler-test"
           "literal-mixed-operands" [] []
           '[(+ 1 2.0)] nil false)))))


(defproc if-choose [a :i64 b :i64]
  (if (< a b) a b))

(defproc if-store [pointer :ptr flag :boolean]
  (if flag
    (store :i64 pointer 1)
    (store :i64 pointer 2)))

(defproc if-arms-are-exclusive [flag :boolean]
  (let [turns :i64 0]
    (if flag
      (set turns (+ turns 1))
      (set turns (+ turns 10)))
    turns))

(defproc if-nested [a :i64 b :i64] :i64
  (if (< a b)
    (if (= a 0) 100 200)
    300))

(defproc if-inside-loop [limit :i64] :i64
  (let [sum :i64 0
        index :i64 0]
    (while (< index limit)
      (set sum (+ sum (if (= index 0) 10 1)))
      (set index (+ index 1)))
    sum))

(defproc when-store [pointer :ptr flag :boolean]
  (store :i64 pointer 0)
  (when flag
    (store :i64 pointer 7))
  (load :i64 pointer))

(defproc when-composed-not-store [pointer :ptr flag :boolean]
  (store :i64 pointer 0)
  (when (not flag)
    (store :i64 pointer 7))
  (load :i64 pointer))

(defproc when-runs-one-side-effect [flag :boolean]
  (let [turns :i64 0]
    (when flag
      (set turns (+ turns 5)))
    turns))

(defproc when-literal-false []
  (let [turns :i64 0]
    (when false
      (set turns (+ turns 5)))
    turns))

(defproc while-literal-false []
  (let [turns :i64 0]
    (while false
      (set turns (+ turns 5)))
    turns))

(defproc choice-abs [x :f64]
  (if (< x 0.0) (abs x) x))

(defproc halve-f32 [x :f32]
  (/ x (to-f32 2)))

(defproc f32-from-f64 [x :f64]
  (to-f32 x))

(defproc f32-from-i64 [x :i64]
  (to-f32 x))

(deftest test-if
  (testing "a value if produces the taken arm's value"
    (is (= 2 (if-choose 2 5)))
    (is (= 2 (if-choose 5 2)))
    (is (= 3.0 (choice-abs -3.0)))
    (is (= 3.0 (choice-abs 3.0))))

  (testing "a statement if runs exactly one arm"
    (let [arena (Arena/ofShared)
          buffer (.allocate arena 8)]
      (try
        (if-store buffer true)
        (is (= 1 (.get buffer ValueLayout/JAVA_LONG 0)))
        (if-store buffer false)
        (is (= 2 (.get buffer ValueLayout/JAVA_LONG 0)))
        (finally
          (.close arena)))))

  (testing "the untaken arm does not run"
    (is (= 1 (if-arms-are-exclusive true)))
    (is (= 10 (if-arms-are-exclusive false))))

  (testing "nested and loop-hosted ifs"
    (is (= 100 (if-nested 0 5)))
    (is (= 200 (if-nested 1 5)))
    (is (= 300 (if-nested 9 5)))
    (is (= 12 (if-inside-loop 3)))))

(deftest test-branch-bookkeeping
  (testing "a callee referenced only inside a branch is still recorded"
    (compiler/define-proc! "clodin.compiler" "branch-test-leaf" [] [] [5] nil false)
    (compiler/define-proc! "clodin.compiler" "branch-test-caller" ['flag] [:boolean]
      '[(if flag (branch-test-leaf) 1)] :i64 false)
    (is (contains? (:callees (get @compiler/procedure-registry
                                  "clodin.compiler/branch-test-caller"))
                   "clodin.compiler/branch-test-leaf")))

  (testing "a global referenced only inside a branch is still recorded"
    (compiler/define-proc! "clodin.compiler" "branch-test-global-reader" ['flag] [:boolean]
      '[(if flag clodin.compiler/globals-test-counter 0)] :i64 false)
    (is (contains? (:globals (get @compiler/procedure-registry
                                  "clodin.compiler/branch-test-global-reader"))
                   "clodin.compiler.globals-test-counter"))))

(deftest test-if-value-uses-a-phi
  (testing "the join block merges both arms with a phi node"
    (let [ir (requiring-resolve 'clodin.inspect/llvm-ir)]
      (is (string/includes? (ir "if-choose") "phi i64")))))

(deftest test-if-arm-mismatch
  (testing "mixing a value arm with a statement arm is a clear error"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"ssa .* declares .* but its value has type"
         (compiler/define-proc! "clodin.compiler" "if-arm-mismatch" ['pointer] [:ptr]
           '[(if true 1 (store :i64 pointer 0))] :i64 false)))))

(deftest test-when
  (testing "when runs its body only when the condition is true"
    (let [arena (Arena/ofShared)
          buffer (.allocate arena 8)]
      (try
        (is (= 7 (when-store buffer true)))
        (is (= 0 (when-store buffer false)))
        (finally
          (.close arena)))))

  (testing "a literal false condition is a condition, not a missing one"
    (is (= 0 (when-literal-false)))
    (is (= 0 (while-literal-false))))

  (testing "when has no value, so it cannot be used where one is needed"
    (is (= 5 (when-runs-one-side-effect true)))
    (is (= 0 (when-runs-one-side-effect false)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (compiler/define-proc! "clodin.compiler" "when-as-value" [] []
                   '[(let [value :i64 (when true 1)] value)] :i64 false)))))

(deftest test-to-f32
  (is (= 2.5 (halve-f32 5.0)))
  (is (= 1.5 (f32-from-f64 1.5)))
  (is (= 3.0 (f32-from-i64 3))))


;;; ---------------------------------------------------------------------------
;;; External C functions
;;; ---------------------------------------------------------------------------

(defproc print-nothing []
  (printf ""))

(defproc string-length-of-hello []
  (strlen "hello"))

(defproc string-length-of-empty []
  (strlen ""))

(defproc format-value-into-buffer [buffer :ptr]
  (sprintf buffer "value=%ld" 12345))

(defproc format-f32-into-buffer [buffer :ptr value :f32]
  (sprintf buffer "%.1f" value))

(defproc print-value [value :i64]
  (println "value = " value))

(defproc print-without-newline [value :i64]
  (print "value = " value))

(defproc print-mixed [flag :boolean ratio :f64 label :ptr]
  (println label " " flag " " ratio))

(defproc truncate-to-i32 [value :i64]
  (to-i32 value))

(defproc widen-to-i64 [value :i32]
  (to-i64 value))

(defproc is-greater [a :i64 b :i64]
  (> a b))

(defproc is-different [a :i64 b :i64]
  (not (= a b)))

(defproc choose-by-flag [flag :boolean a :i64 b :i64]
  (if flag a b))

(defproc count-if-greater [a :i64 b :i64]
  (let [flag :boolean (> a b)]
    (if flag 1 0)))

(defproc flip-flag [flag :boolean]
  (let [current :boolean flag]
    (set current (not current))
    (if current 1 0)))

(defproc negate-flag [flag :boolean]
  (not flag))

(defproc always-true []
  true)

(defproc flag-to-i32 [a :i64 b :i64]
  (to-i32 (> a b)))

(defproc flag-to-i64 [a :i64 b :i64]
  (to-i64 (> a b)))

(defproc set-flag [pointer :ptr index :i64 value :boolean]
  (buffer-set pointer :boolean index value))

(defproc get-flag [pointer :ptr index :i64]
  (buffer-get pointer :boolean index))

(defproc seed-random [seed :i32]
  (srand seed))


;;; ---------------------------------------------------------------------------
;;; Printing, conversion and boolean procedures
;;; ---------------------------------------------------------------------------

(deftest test-extern-printf
  (testing "printf is callable and returns the number of bytes written"
    (is (= 0 (print-nothing)))))

(deftest test-println-writes-to-out
  (testing "println writes to the calling thread's *out*"
    (is (= "value = 42\n" (with-out-str (print-value 42)))))

  (testing "print does not append a newline"
    (is (= "value = 42" (with-out-str (print-without-newline 42)))))

  (testing "println formats booleans, floats and C strings"
    (let [arena (Arena/ofShared)
          label (.allocateFrom arena "label")]
      (try
        (is (= "label true 1.5\n" (with-out-str (print-mixed true 1.5 label))))
        (finally
          (.close arena)))))

  (testing "a procedure called from a future prints to the conveyed *out*"
    (let [output (deref (future (with-out-str (print-value 7))) 5000 ::timeout)]
      (is (= "value = 7\n" output)))))

(deftest test-build-library
  (let [output (str (System/getProperty "java.io.tmpdir")
                    "/clodin-test-lib-" (System/nanoTime)
                    (if (string/includes? (System/getProperty "os.name") "Mac")
                      ".dylib" ".so"))]
    (try
      (compiler/build-library! 'examples.standalone-lib {:output output})
      (let [arena (Arena/ofConfined)]
        (try
          (let [lookup (SymbolLookup/libraryLookup output arena)
                greet-length (.orElseThrow (.find lookup "greet-length"))
                descriptor (FunctionDescriptor/of
                            ValueLayout/JAVA_LONG
                            (into-array java.lang.foreign.MemoryLayout
                                        [ValueLayout/ADDRESS]))
                handle (.downcallHandle (Linker/nativeLinker) greet-length descriptor
                                        (make-array Linker$Option 0))
                text (.allocateFrom arena "library")]
            ;; greet-length calls extern strlen, so the test exercises the
            ;; linked library without writing to the process stdout.
            (is (= 7 (long (.invokeWithArguments handle (object-array [text]))))))
          (finally
            (.close arena))))
      (finally
        (io/delete-file output true)))))

(deftest test-extern-strlen
  (testing "string literals are null terminated C strings"
    (is (= 5 (string-length-of-hello)))
    (is (= 0 (string-length-of-empty)))))

(deftest test-extern-sprintf
  (let [arena (Arena/ofShared)
        buffer (.allocate arena 64)]
    (try
      (is (= 11 (format-value-into-buffer buffer)))
      (is (= "value=12345" (.getString buffer 0)))
      (is (= 3 (format-f32-into-buffer buffer 2.5)))
      (is (= "2.5" (.getString buffer 0)))
      (finally
        (.close arena)))))

(deftest test-to-i32
  (testing "to-i32 truncates a 64 bit integer"
    (is (= 42 (truncate-to-i32 42)))
    (is (= 0 (truncate-to-i32 4294967296)))))

(deftest test-to-i64
  (testing "to-i64 sign extends a 32 bit integer"
    (is (= 42 (widen-to-i64 42)))
    (is (= -1 (widen-to-i64 -1)))))

(deftest test-boolean
  (testing "comparisons produce :boolean values that cross the jvm boundary"
    (is (true? (is-greater 5 3)))
    (is (false? (is-greater 3 5))))

  (testing ":boolean parameters and let bindings"
    (is (= 7 (choose-by-flag true 7 9)))
    (is (= 9 (choose-by-flag false 7 9)))
    (is (= 1 (count-if-greater 5 3)))
    (is (= 0 (count-if-greater 3 5))))
  (is (= 1 (flip-flag false)))
  (is (= 0 (flip-flag true)))

  (testing "boolean literals are :boolean"
    (is (true? (always-true))))

  (testing ":boolean widens to i32 and i64"
    (is (= 1 (flag-to-i32 5 3)))
    (is (= 0 (flag-to-i32 3 5)))
    (is (= 1 (flag-to-i64 5 3)))
    (is (= 0 (flag-to-i64 3 5)))))

(deftest test-not
  (testing "not is a procedure in clodin.core, not a compiler form"
    (is (contains? @compiler/procedure-registry "clodin.core/not")))

  (testing "not negates a :boolean"
    (is (false? (negate-flag true)))
    (is (true? (negate-flag false))))

  (testing "when composes with not to run the body only when false"
    (let [arena (Arena/ofShared)
          buffer (.allocate arena 8)]
      (try
        (is (= 0 (when-composed-not-store buffer true)))
        (is (= 7 (when-composed-not-store buffer false)))
        (finally
          (.close arena)))))

  (testing "not checks its argument type"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"do not match parameters"
                          (compiler/define-proc! "clodin.compiler" "not-on-integer" [] []
                            '[(not 1)] :boolean false)))))

(deftest test-not-equal
  (testing "not= is composed from not and ="
    (is (true? (is-different 1 2)))
    (is (false? (is-different 2 2))))

  (testing "not= is no longer a compiler form"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Unknown clodin procedure: not="
                          (compiler/define-proc! "clodin.compiler" "not-equal-removed" [] []
                            '[(if (not= 1 2) 1 0)] :i64 false)))))

(deftest test-boolean-buffer
  (let [arena (Arena/ofShared)
        buffer (.allocate arena 4)]
    (try
      (set-flag buffer 0 true)
      (set-flag buffer 1 false)
      (set-flag buffer 2 true)
      (is (true? (get-flag buffer 0)))
      (is (false? (get-flag buffer 1)))
      (is (true? (get-flag buffer 2)))
      (is (true? (.get buffer ValueLayout/JAVA_BOOLEAN 0)))
      (is (false? (.get buffer ValueLayout/JAVA_BOOLEAN 1)))
      (finally
        (.close arena)))))

(deftest test-extern-void-return
  (testing "a void external function produces no value"
    (is (nil? (seed-random 1)))))

(deftest test-optimization-level
  (testing "compiler/set-optimization-level! preserves results at every level"
    (try
      (compiler/set-optimization-level! :O3)
      (is (= 2.5 (halve 5.0)))
      (is (= 7 (add-both 3 4)))
      (finally
        (compiler/set-optimization-level! :none))))
  (testing "rejects unknown levels"
    (is (thrown? clojure.lang.ExceptionInfo
                 (compiler/set-optimization-level! :O9)))))


;;; ---------------------------------------------------------------------------
;;; Reloadable mode
;;; ---------------------------------------------------------------------------

(deftest test-reloadable-redefinition-propagates
  (try
    (compiler/set-build-mode! :reloadable)
    (compiler/define-proc! "clodin.compiler" "reload-test-value" [] [] [1] nil false)
    (compiler/define-proc! "clodin.compiler" "reload-test-caller" [] []
      '[(reload-test-value)] nil false)
    (is (= 1 (compiler/invoke-procedure "reload-test-caller" [])))
    (compiler/define-proc! "clodin.compiler" "reload-test-value" [] [] [2] nil false)
    (testing "an already compiled native caller sees the new body"
      (is (= 2 (compiler/invoke-procedure "reload-test-caller" []))))
    (testing "the body symbol is versioned but the stub keeps its name"
      (is (string/includes? (:body-symbol (get @compiler/procedure-registry
                                               "clodin.compiler/reload-test-value"))
                            "$"))
      (is (= "clodin.compiler.reload-test-value"
             (:stub-symbol (get @compiler/procedure-registry
                                "clodin.compiler/reload-test-value")))))
    (finally
      (compiler/set-build-mode! :monolithic))))

(deftest test-reloadable-preserves-buffer-state
  (let [arena (Arena/ofShared)
        buffer (.allocate arena 8)]
    (try
      (compiler/set-build-mode! :reloadable)
      (compiler/define-proc! "clodin.compiler" "reload-test-bump" ['pointer] [:ptr]
        '[(let [value :i64 (load :i64 pointer)]
            (store :i64 pointer (+ value 1))
            value)]
        :i64 false)
      (is (= 0 (compiler/invoke-procedure "reload-test-bump" [buffer])))
      (is (= 1 (compiler/invoke-procedure "reload-test-bump" [buffer])))
      (compiler/define-proc! "clodin.compiler" "reload-test-bump" ['pointer] [:ptr]
        '[(let [value :i64 (load :i64 pointer)]
            (store :i64 pointer (+ value 10))
            value)]
        :i64 false)
      (testing "the new body reads the memory the old body wrote"
        (is (= 2 (compiler/invoke-procedure "reload-test-bump" [buffer])))
        (is (= 12 (compiler/invoke-procedure "reload-test-bump" [buffer]))))
      (finally
        (compiler/set-build-mode! :monolithic)
        (.close arena)))))

(deftest test-reloadable-signature-change-cascades
  (try
    (compiler/set-build-mode! :reloadable)
    (compiler/define-proc! "clodin.compiler" "reload-test-producer" [] [] [1] nil false)
    (compiler/define-proc! "clodin.compiler" "reload-test-consumer" [] []
      '[(reload-test-producer)] nil false)
    (is (= 1 (compiler/invoke-procedure "reload-test-consumer" [])))
    (compiler/define-proc! "clodin.compiler" "reload-test-producer" [] [] [1.5] nil false)
    (testing "the callers are re-emitted and their inferred types follow"
      (is (= 1.5 (compiler/invoke-procedure "reload-test-producer" [])))
      (is (= 1.5 (compiler/invoke-procedure "reload-test-consumer" [])))
      (is (= :f64 (:return-type (get @compiler/procedure-registry
                                     "clodin.compiler/reload-test-consumer")))))
    (testing "the old stub is replaced by a signature stub"
      (is (not= "clodin.compiler.reload-test-producer"
                (:stub-symbol (get @compiler/procedure-registry
                                   "clodin.compiler/reload-test-producer")))))
    (finally
      (compiler/set-build-mode! :monolithic))))

(deftest test-build-mode-switch
  (try
    (compiler/set-build-mode! :reloadable)
    (compiler/define-proc! "clodin.compiler" "reload-test-mode" [] [] [7] nil false)
    (is (= 7 (compiler/invoke-procedure "reload-test-mode" [])))
    (compiler/set-build-mode! :monolithic)
    (is (= :monolithic (compiler/current-build-mode)))
    (is (= 7 (compiler/invoke-procedure "reload-test-mode" [])))
    (compiler/set-build-mode! :reloadable)
    (is (= :reloadable (compiler/current-build-mode)))
    (is (= 7 (compiler/invoke-procedure "reload-test-mode" [])))
    (finally
      (compiler/set-build-mode! :monolithic))))

(deftest test-reloadable-native-loop-sees-new-body
  (let [arena (Arena/ofShared)
        flag (.allocate arena 8)
        out (.allocate arena 8)
        previous-level (compiler/current-optimization-level)]
    (try
      (compiler/set-optimization-level! :none)
      (compiler/set-build-mode! :reloadable)
      (.set flag ValueLayout/JAVA_LONG 0 0)
      (compiler/define-proc! "clodin.compiler" "reload-test-loop-synth" [] [] [1] nil false)
      (compiler/define-proc! "clodin.compiler" "reload-test-loop-driver" ['flag 'out] [:ptr :ptr]
        '[(let [index :i64 0]
            (while (= (load :i64 flag) 0)
              (buffer-set out :i64 0 (reload-test-loop-synth))
              (set index (+ index 1)))
            index)]
        :i64 false)
      (let [worker (future (compiler/invoke-procedure "reload-test-loop-driver" [flag out]))]
        (try
          (Thread/sleep 200)
          (is (= 1 (.get out ValueLayout/JAVA_LONG 0)))
          (compiler/define-proc! "clodin.compiler" "reload-test-loop-synth" [] [] [2] nil false)
          (Thread/sleep 200)
          (testing "the running native loop picks up the new body"
            (is (= 2 (.get out ValueLayout/JAVA_LONG 0))))
          (finally
            (.set flag ValueLayout/JAVA_LONG 0 1)))
        (is (integer? (deref worker 10000 ::timeout))))
      (finally
        (.set flag ValueLayout/JAVA_LONG 0 1)
        (compiler/set-build-mode! :monolithic)
        (compiler/set-optimization-level! previous-level)
        (.close arena)))))


;;; ---------------------------------------------------------------------------
;;; Globals reached from native code
;;; ---------------------------------------------------------------------------

(defproc globals-test-background-printer [] :i64
  (let [turns :i64 0]
    (while clodin.compiler/globals-test-boolean
      (set turns (+ turns 1)))
    (println "background turns = " turns)
    turns))

(deftest test-globals-native-access
  (try
    (reset! compiler/globals-test-counter 7)
    (reset! compiler/globals-test-boolean true)
    (compiler/define-proc! "clodin.compiler" "globals-test-read-counter" [] []
      '[(+ clodin.compiler/globals-test-counter 1)] nil false)
    (compiler/define-proc! "clodin.compiler" "globals-test-write-counter" ['value] [:i64]
      '[(set clodin.compiler/globals-test-counter value)] nil false)
    (compiler/define-proc! "clodin.compiler" "globals-test-read-boolean" [] []
      '[clodin.compiler/globals-test-boolean] nil false)
    (compiler/define-proc! "clodin.compiler" "globals-test-clear-boolean" [] []
      '[(set clodin.compiler/globals-test-boolean false)] nil false)

    (testing "native code reads a global written by Clojure"
      (is (= 8 (compiler/invoke-procedure "globals-test-read-counter" [])))
      (reset! compiler/globals-test-counter 40)
      (is (= 41 (compiler/invoke-procedure "globals-test-read-counter" []))))

    (testing "a native set is visible to Clojure"
      (compiler/invoke-procedure "globals-test-write-counter" [99])
      (is (= 99 @compiler/globals-test-counter)))

    (testing "a :boolean global crosses the boundary as a boolean"
      (is (true? (compiler/invoke-procedure "globals-test-read-boolean" [])))
      (compiler/invoke-procedure "globals-test-clear-boolean" [])
      (is (false? @compiler/globals-test-boolean))
      (is (false? (compiler/invoke-procedure "globals-test-read-boolean" []))))
    (finally
      (reset! compiler/globals-test-counter 7)
      (reset! compiler/globals-test-boolean true))))

(deftest test-background-print-goes-to-conveyed-out
  (testing "a loop started in a future prints to the future's *out*"
    (reset! compiler/globals-test-boolean true)
    (let [output (java.io.StringWriter.)
          worker (binding [*out* output]
                   (future (globals-test-background-printer)))]
      (try
        (Thread/sleep 100)
        (is (not (realized? worker)))
        (reset! compiler/globals-test-boolean false)
        (is (integer? (deref worker 20000 ::timeout)))
        (is (re-find #"background turns = [0-9]+" (str output)))
        (finally
          (reset! compiler/globals-test-boolean false))))))

(deftest test-globals-native-loop-sees-reset
  (let [previous-level (compiler/current-optimization-level)]
    (try
      ;; Optimization is the point of this test: a plain, non-atomic load of a
      ;; loop invariant is hoisted out of the loop at every level, so an
      ;; optimized build only terminates because the load is atomic.
      (compiler/set-optimization-level! :O3)
      (reset! compiler/globals-test-boolean true)
      (compiler/define-proc! "clodin.compiler" "globals-test-spin" [] []
        '[(let [turns :i64 0]
            (while clodin.compiler/globals-test-boolean
              (set turns (+ turns 1)))
            turns)]
        :i64 false)
      (let [worker (future (compiler/invoke-procedure "globals-test-spin" []))]
        (try
          (Thread/sleep 100)
          (is (not (realized? worker)))
          (reset! compiler/globals-test-boolean false)
          (is (integer? (deref worker 20000 ::timeout)))
          (finally
            (reset! compiler/globals-test-boolean true))))
      (finally
        (reset! compiler/globals-test-boolean true)
        (compiler/set-optimization-level! previous-level)))))


;;; ---------------------------------------------------------------------------
;;; Global storage through a native rebuild
;;; ---------------------------------------------------------------------------

(deftest test-globals-reloadable-preserves-value
  (try
    (compiler/set-build-mode! :reloadable)
    (reset! compiler/globals-test-counter 0)
    (compiler/define-proc! "clodin.compiler" "globals-test-bump" [] []
      '[(let [next-value :i64 (+ clodin.compiler/globals-test-counter 1)]
          (set clodin.compiler/globals-test-counter next-value)
          next-value)]
      :i64 false)
    (is (= 1 (compiler/invoke-procedure "globals-test-bump" [])))
    (is (= 2 (compiler/invoke-procedure "globals-test-bump" [])))
    (testing "a procedure redefinition keeps the live global value"
      (compiler/define-proc! "clodin.compiler" "globals-test-bump" [] []
        '[(let [next-value :i64 (+ clodin.compiler/globals-test-counter 10)]
            (set clodin.compiler/globals-test-counter next-value)
            next-value)]
        :i64 false)
      (is (= 12 (compiler/invoke-procedure "globals-test-bump" [])))
      (is (= 12 @compiler/globals-test-counter)))
    (finally
      (reset! compiler/globals-test-counter 7)
      (compiler/set-build-mode! :monolithic))))

(deftest test-globals-reset-reinitialises
  (try
    (compiler/define-proc! "clodin.compiler" "globals-test-reading" [] []
      '[clodin.compiler/globals-test-counter] nil false)
    ;; A monolithic build replaces the whole JIT and links fresh storage, so a
    ;; global does not survive a rebuild in that mode. This is the documented
    ;; trade-off: stateful programs use :reloadable mode.
    (is (= 7 (compiler/invoke-procedure "globals-test-reading" [])))
    (reset! compiler/globals-test-counter 10)
    (reset! compiler/globals-test-boolean false)
    (is (= 10 (compiler/invoke-procedure "globals-test-reading" [])))
    (compiler/reset-module!)
    (testing "a full reset restores the source initial values"
      (is (= 7 @compiler/globals-test-counter))
      (is (true? @compiler/globals-test-boolean)))
    (testing "re-emitted native code reads the rebuilt storage"
      (is (= 7 (compiler/invoke-procedure "globals-test-reading" []))))
    (finally
      (reset! compiler/globals-test-counter 7))))

(deftest test-globals-forget-unlinked-storage
  ;; A monolithic rebuild links storage only for the globals its procedures
  ;; use. A global left out of the new generation must lose its address: the
  ;; address belongs to the JIT that is about to be disposed, and reading
  ;; through it would dereference freed memory.
  (try
    (compiler/set-build-mode! :monolithic)
    (compiler/define-var! "clodin.compiler" "globals-test-unlinked" :i64 3)
    (compiler/define-proc! "clodin.compiler" "globals-test-unlinked-reader" [] []
      '[globals-test-unlinked] nil false)
    (is (= 3 (compiler/invoke-procedure "globals-test-unlinked-reader" [])))
    (testing "a rebuild that links no user of the global forgets its address"
      (swap! compiler/procedure-registry dissoc
             "clodin.compiler/globals-test-unlinked-reader")
      (swap! compiler/procedure-handles dissoc
             "clodin.compiler/globals-test-unlinked-reader")
      (reset! compiler/module-dirty true)
      (compiler/compile-module!)
      (is (nil? (:address (globals/entry
                           "clodin.compiler/globals-test-unlinked")))))
    (testing "the next access installs fresh storage at the source value"
      (is (= 3 (globals/read-value
                "clodin.compiler/globals-test-unlinked"))))
    (finally
      (swap! compiler/procedure-registry dissoc
             "clodin.compiler/globals-test-unlinked-reader")
      (swap! compiler/procedure-handles dissoc
             "clodin.compiler/globals-test-unlinked-reader")
      (swap! globals/registry dissoc
             "clodin.compiler/globals-test-unlinked"))))


(deftest test-globals-type-change
  (try
    (compiler/set-build-mode! :reloadable)
    (compiler/define-var! "clodin.compiler" "globals-test-retyped" :i64 5)
    (compiler/define-proc! "clodin.compiler" "globals-test-retyped-reader" [] []
      '[globals-test-retyped] nil false)
    (is (= 5 (compiler/invoke-procedure "globals-test-retyped-reader" [])))
    (testing "a type change mints a new native symbol"
      (let [[entry changed?] (globals/register! "clodin.compiler"
                                                "globals-test-retyped" :f64 1.5)]
        (is (true? changed?))
        (is (= "clodin.compiler.globals-test-retyped$g1" (:symbol entry)))
        (is (= :f64 (:type entry)))))
    (testing "the re-emitted body reads the new layout"
      (compiler/define-proc! "clodin.compiler" "globals-test-retyped-reader" [] []
        '[(+ globals-test-retyped 0.5)] nil false)
      (is (= 2.0 (compiler/invoke-procedure "globals-test-retyped-reader" []))))
    (finally
      ;; The registries are keyed by qualified name, so the cleanup has to use
      ;; the qualified names too; otherwise the next run of this test starts
      ;; from the leftovers of the previous one.
      (swap! globals/registry dissoc "clodin.compiler/globals-test-retyped")
      (swap! compiler/procedure-registry dissoc
             "clodin.compiler/globals-test-retyped-reader")
      (swap! compiler/procedure-handles dissoc
             "clodin.compiler/globals-test-retyped-reader")
      (compiler/set-build-mode! :monolithic))))


;;; ---------------------------------------------------------------------------
;;; Helpers that hand native code a real address
;;; ---------------------------------------------------------------------------

(defn- libc-symbol
  "Resolves a name in the default lookup, which covers the C library, and
  returns its address as a :ptr, so a test can hand clodin a real code pointer."
  [name]
  (let [lookup (.defaultLookup (Linker/nativeLinker))]
    (.orElseThrow (.find lookup name))))

(defn- upcall-stub
  "Builds a JVM upcall stub with the given FunctionDescriptor that invokes
  handler, and returns its segment. This is how a test hands native code an
  address that re-enters the JVM."
  [^Arena arena ^FunctionDescriptor descriptor handler]
  (let [method-type (.toMethodType descriptor)
        argument-count (.parameterCount method-type)
        invoke-type (MethodType/methodType
                     Object (into-array Class (repeat argument-count Object)))
        handle (-> (.findVirtual (MethodHandles/publicLookup)
                                 clojure.lang.IFn "invoke" invoke-type)
                   (.bindTo handler)
                   (.asType method-type))]
    (clojure.lang.Reflector/invokeInstanceMethod
     (Linker/nativeLinker) "upcallStub"
     (to-array [handle descriptor arena (make-array Linker$Option 0)]))))

(defn- record-i64-upcall
  "A void(i64) upcall that records its argument."
  [^Arena arena recorded]
  (upcall-stub arena
               (FunctionDescriptor/ofVoid
                (into-array MemoryLayout [ValueLayout/JAVA_LONG]))
               (fn [value] (reset! recorded value))))

(defn- echo-i64-upcall
  "An i64(i64) upcall that returns its argument."
  [^Arena arena]
  (upcall-stub arena
               (FunctionDescriptor/of ValueLayout/JAVA_LONG
                                      (into-array MemoryLayout [ValueLayout/JAVA_LONG]))
               (fn [value] value)))


;;; ---------------------------------------------------------------------------
;;; is-null and pointer-call
;;; ---------------------------------------------------------------------------

(defproc is-null-pointer [pointer :ptr]
  (if (is-null pointer) 1 0))

(defproc pointer-call-strlen [strlen :ptr]
  (pointer-call strlen [:ptr] :i64 "hello"))

(defproc pointer-call-inferred [strlen :ptr]
  (pointer-call strlen [:ptr] :i64 "hello"))

(defproc pointer-call-if-null [callback :ptr value :i64]
  (if (is-null callback)
    -1
    (pointer-call callback [:i64] :i64 value)))

(defproc pointer-call-void-callback [callback :ptr value :i64]
  (pointer-call callback [:i64] :void value))

(deftest test-is-null
  (testing "is-null is a procedure in clodin.core, not a compiler form"
    (is (contains? @compiler/procedure-registry "clodin.core/is-null")))
  (testing "a :ptr holding address zero is null and any other address is not"
    (let [arena (Arena/ofShared)]
      (try
        (is (= 1 (is-null-pointer nil)))
        (is (= 1 (is-null-pointer (MemorySegment/ofAddress 0))))
        (is (= 0 (is-null-pointer (.allocate arena 8))))
        (finally
          (.close arena)))))

  (testing "is-null rejects a type that cannot hold a null"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"do not match parameters"
                          (compiler/define-proc! "clodin.compiler" "is-null-non-pointer" [] []
                            '[(if (is-null 5) 1 0)] :i64 false))))

  (testing "is-null expects exactly one operand"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"expects 1 arguments"
                          (compiler/define-proc! "clodin.compiler" "is-null-arity" [] []
                            '[(if (is-null) 1 0)] :i64 false)))))

(deftest test-pointer-call
  (testing "a pointer-call reaches a libc function address"
    (is (= 5 (pointer-call-strlen (libc-symbol "strlen")))))

  (testing "an argument and return type written at the call site are used"
    (is (= :i64 (:return-type (get @compiler/procedure-registry
                                   "clodin.compiler-test/pointer-call-inferred")))))

  (testing "a void signature produces no value"
    (let [arena (Arena/ofShared)
          recorded (atom nil)]
      (try
        (is (nil? (pointer-call-void-callback (record-i64-upcall arena recorded) 42)))
        (is (= 42 @recorded))
        (finally
          (.close arena)))))

  (testing "a pointer-call reaches a JVM upcall stub"
    (let [arena (Arena/ofShared)]
      (try
        (is (= 7 (pointer-call-if-null (echo-i64-upcall arena) 7)))
        (finally
          (.close arena)))))

  (testing "a null pointer is the caller's problem, tested with is-null"
    (is (= -1 (pointer-call-if-null nil 7))))

  (testing "the written signature is checked as far as it can be"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"expects a :ptr function address"
                          (compiler/define-proc! "clodin.compiler" "pointer-call-non-pointer" [] []
                            '[(pointer-call 5 [] :void)] nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"takes 1 arguments, got 0"
                          (compiler/define-proc! "clodin.compiler" "pointer-call-arity" ['callback] [:ptr]
                            '[(pointer-call callback [:i64] :void)] nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"do not match pointer-call parameters"
                          (compiler/define-proc! "clodin.compiler" "pointer-call-argument-types"
                            ['callback] [:ptr]
                            '[(pointer-call callback [:i64] :void 1.5)]
                            nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"literal vector of parameter types"
                          (compiler/define-proc! "clodin.compiler" "pointer-call-non-literal"
                            ['callback] [:ptr]
                            '[(pointer-call callback :i64 :void)]
                            nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"parameter types are"
                          (compiler/define-proc! "clodin.compiler" "pointer-call-void-parameter"
                            ['callback] [:ptr]
                            '[(pointer-call callback [:void] :void)]
                            nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"return type is"
                          (compiler/define-proc! "clodin.compiler" "pointer-call-silly-return"
                            ['callback] [:ptr]
                            '[(pointer-call callback [] :i8)]
                            nil false))))

  (testing "a void call has no value to bind"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"its value is no value"
                          (compiler/define-proc! "clodin.compiler" "pointer-call-void-value"
                            ['callback] [:ptr]
                            '[(let [value :i64 (pointer-call callback [] :void)]
                                value)]
                            nil false)))))


;;; ---------------------------------------------------------------------------
;;; Statement position and :void return types
;;; ---------------------------------------------------------------------------

(defproc store-and-return [pointer :ptr value :i64]
  (store :i64 pointer value)
  value)

(defproc store-only [pointer :ptr value :i64] :void
  (store :i64 pointer value))

(defproc statement-if-mixed-arms [pointer :ptr flag :boolean] :void
  (if flag
    (store-only pointer 1)
    (store-and-return pointer 2)))

(defproc statement-if-nonfinal [pointer :ptr flag :boolean]
  (if flag
    (store-only pointer 3)
    (store-and-return pointer 4))
  (load :i64 pointer))

(defproc statement-let [pointer :ptr flag :boolean]
  (let [ignored :i64 0]
    (if flag
      (store-only pointer 5)
      (store-and-return pointer 6)))
  (load :i64 pointer))

(defproc statement-when [pointer :ptr flag :boolean]
  (when flag
    (if flag
      (store-only pointer 7)
      (store-and-return pointer 8)))
  (load :i64 pointer))

(defproc statement-while [pointer :ptr count :i64]
  (let [index :i64 0]
    (while (< index count)
      (set index (+ index 1))
      (if (= index 0)
        (store-only pointer 9)
        (store-and-return pointer 10)))
    (load :i64 pointer)))

(defproc void-value-body [] :void
  42)

(deftest test-statement-position
  (testing "a statement if runs one arm and discards both values"
    (let [arena (Arena/ofShared)
          pointer (.allocate arena 8)]
      (try
        (is (nil? (statement-if-mixed-arms pointer true)))
        (is (= 1 (.getAtIndex pointer ValueLayout/JAVA_LONG 0)))
        (statement-if-mixed-arms pointer false)
        (is (= 2 (.getAtIndex pointer ValueLayout/JAVA_LONG 0)))
        (finally
          (.close arena)))))

  (testing "the same mismatch is legal as a non-final body form"
    (let [arena (Arena/ofShared)
          pointer (.allocate arena 8)]
      (try
        (is (= 3 (statement-if-nonfinal pointer true)))
        (is (= 4 (statement-if-nonfinal pointer false)))
        (finally
          (.close arena)))))

  (testing "statement position reaches a let body's last form"
    (let [arena (Arena/ofShared)
          pointer (.allocate arena 8)]
      (try
        (is (= 5 (statement-let pointer true)))
        (is (= 6 (statement-let pointer false)))
        (finally
          (.close arena)))))

  (testing "statement position reaches a when body's last form"
    (let [arena (Arena/ofShared)
          pointer (.allocate arena 8)]
      (try
        (is (= 7 (statement-when pointer true)))
        ;; The untaken body must not write, so a sentinel survives.
        (.set pointer ValueLayout/JAVA_LONG 0 0)
        (is (= 0 (statement-when pointer false)))
        (finally
          (.close arena)))))

  (testing "statement position reaches a while body's last form"
    (let [arena (Arena/ofShared)
          pointer (.allocate arena 8)]
      (try
        (is (= 10 (statement-while pointer 3)))
        (.set pointer ValueLayout/JAVA_LONG 0 0)
        (is (= 0 (statement-while pointer 0)))
        (finally
          (.close arena)))))

  (testing "a statement if builds no phi"
    (let [ir (requiring-resolve 'clodin.inspect/llvm-ir)]
      (is (not (string/includes? (ir "statement-if-mixed-arms") "phi")))))

  (testing "value position still requires both arms to agree"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"ssa .* declares .* but its value has type"
         (compiler/define-proc! "clodin.compiler" "statement-if-value-position" ['pointer] [:ptr]
           '[(if true 1 (store :i64 pointer 0))] :i64 false)))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"ssa .* declares .* but its value has type"
         (compiler/define-proc! "clodin.compiler" "statement-if-let-value" ['pointer] [:ptr]
           '[(let [value :i64 (if true 1 (store :i64 pointer 0))] value)]
           nil false)))))

(deftest test-void-return-type
  (testing ":void is a declarable return type and the call produces no value"
    (is (nil? (void-value-body)))
    (is (nil? (store-only (.allocate (Arena/ofShared) 8) 1))))

  (testing "the registry keeps the declaration but reports a void ABI"
    (let [entry (get @compiler/procedure-registry "clodin.compiler-test/void-value-body")]
      (is (nil? (:return-type entry)))
      (is (= :void (:explicit-return-type entry)))))

  (testing "a declared :void body is a statement, so it has no value to return"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"has no value to return"
                          (compiler/define-proc! "clodin.compiler" "void-declared-i64" ['pointer] [:ptr]
                            '[(if true (store :i64 pointer 1)
                                  (store :i64 pointer 2))]
                            :i64 false))))

  (testing ":void is rejected as a parameter type"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot take a :void parameter"
                          (compiler/define-proc! "clodin.compiler" "void-parameter" ['value] [:void]
                            '[1] nil false))))

  (testing "an unsupported declared return type is a clear error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unsupported return type"
                          (compiler/define-proc! "clodin.compiler" "unsupported-return" [] []
                            '[1] :i8 false)))))


;;; ---------------------------------------------------------------------------
;;; Print runtime
;;; ---------------------------------------------------------------------------

(def ^:private writer-global "clodin.core/clodin-write")

(defn- writer-address
  "The address the writer global currently holds, or nil when it is null."
  []
  (some-> ^MemorySegment (globals/read-value writer-global) (.address)))

(defproc runtime-print-caller [value :i64]
  (println "value = " value))

(deftest test-runtime-writer
  (testing "a build installs the writer upcall address"
    (is (= (print/writer-address) (writer-address))))

  (testing "a procedure that prints records the print procedures as callees"
    (let [callees (:callees (get @compiler/procedure-registry
                                 "clodin.compiler-test/runtime-print-caller"))]
      (is (contains? callees "clodin.core/print-bytes"))
      (is (contains? callees "clodin.core/print-i64"))
      (is (contains? callees "clodin.core/print-newline"))))

  (testing "the print runtime is part of clodin.core"
    (is (contains? @compiler/procedure-registry "clodin.core/write-to-out"))
    (is (some? (globals/entry writer-global))))

  (testing "a reset installs it again after it was cleared"
    (globals/write-value! writer-global 0)
    (is (nil? (writer-address)))
    (compiler/reset-module!)
    (is (= (print/writer-address) (writer-address))))

  (testing "a monolithic rebuild installs it again after it was cleared"
    (try
      (compiler/set-build-mode! :monolithic)
      (compiler/reset-module!)
      (globals/write-value! writer-global 0)
      (is (nil? (writer-address)))
      (reset! compiler/module-dirty true)
      (compiler/compile-module!)
      (is (= (print/writer-address) (writer-address)))
      (finally
        (compiler/set-build-mode! :monolithic)))))

;;; ---------------------------------------------------------------------------
;;; Typed pointers, cast, size-of, align-of and trap
;;; ---------------------------------------------------------------------------

(defproc typed-load [pointer [:i64 :*]]
  (load pointer))

(defproc typed-store-and-load [pointer [:i64 :*] value :i64]
  (store pointer value)
  (load pointer))

(defproc typed-second-address [pointer [:i64 :*]]
  (pointer-add pointer 8))

(defproc typed-second-value [pointer [:i64 :*]]
  (load (pointer-add pointer 8)))

(defproc typed-f32-pair-sum [pointer [:f32 :*] first-value :f32 second-value :f32]
  (buffer-set pointer 0 first-value)
  (buffer-set pointer 1 second-value)
  (+ (buffer-get pointer 0) (buffer-get pointer 1)))

(defproc typed-pointer-to-pointer [pointer [[:i64 :*] :*]]
  (typed-load (load pointer)))

(defproc untyped-buffer-still-needs-its-type [pointer :ptr]
  (buffer-get pointer :i64 0))

(defproc choose-pointer [flag :boolean first-pointer [:i64 :*]
                         second-pointer [:i64 :*]]
  (if flag first-pointer second-pointer))

(deftest test-typed-pointers
  (let [arena (Arena/ofShared)
        pointer (.allocate arena 16)]
    (try
      (testing "a typed pointer carries the element type of a load and store"
        (is (= 42 (typed-store-and-load pointer 42)))
        (is (= 42 (typed-load pointer))))
      (testing "pointer-add keeps the pointer type"
        (is (= (+ (.address pointer) 8) (.address (typed-second-address pointer))))
        (is (= 7 (typed-store-and-load (typed-second-address pointer) 7)))
        (is (= 7 (typed-second-value pointer))))
      (testing "an untyped :ptr still takes the element type"
        (is (= 42 (untyped-buffer-still-needs-its-type pointer))))
      (testing "an if in value position merges two typed pointers with a phi"
        (is (= (.address pointer)
               (.address (choose-pointer true pointer (typed-second-address pointer)))))
        (is (= (.address (typed-second-address pointer))
               (.address (choose-pointer false pointer (typed-second-address pointer))))))
      (testing "buffer-get and buffer-set read the element type from the pointer"
        (is (= 1.5 (typed-f32-pair-sum pointer 0.5 1.0))))
      (finally
        (.close arena)))))

(deftest test-pointer-to-pointer
  (let [arena (Arena/ofShared)
        inner (.allocate arena 8)
        outer (.allocate arena 8)]
    (try
      (.setAtIndex inner ValueLayout/JAVA_LONG 0 99)
      (.set outer ValueLayout/ADDRESS 0 inner)
      (is (= 99 (typed-pointer-to-pointer outer)))
      (finally
        (.close arena)))))

(defproc cast-to-i32 [value :i64]
  (cast value :i32))

(defproc cast-to-i64 [value :i32]
  (cast value :i64))

(defproc cast-to-f64 [value :i64]
  (cast value :f64))

(defproc cast-f64-to-i32 [value :f64]
  (cast value :i32))

(defproc cast-to-f32 [value :f64]
  (cast value :f32))

(defproc cast-to-float [value :f32]
  (cast value :f64))

(defproc cast-pointer-to-integer [pointer :ptr]
  (cast pointer :i64))

(defproc cast-integer-to-pointer [address :i64]
  (cast address [:i64 :*]))

(defproc cast-pointer-to-pointer [pointer :ptr]
  (cast pointer [:f64 :*]))

(deftest test-cast
  (testing "integers truncate and sign extend"
    (is (= 1 (cast-to-i32 4294967297)))
    (is (= -5 (cast-to-i64 -5))))
  (testing "integers and floats convert in both directions"
    (is (= 42.0 (cast-to-f64 42)))
    (is (= 3 (cast-f64-to-i32 3.9)))
    (is (= -3 (cast-f64-to-i32 -3.9))))
  (testing "floats extend and truncate"
    (is (instance? Float (cast-to-f32 0.5)))
    (is (= 0.5 (double (cast-to-f32 0.5))))
    (is (= 0.5 (cast-to-float (float 0.5)))))
  (testing "a pointer converts to an integer of pointer width and back"
    (let [arena (Arena/ofShared)
          pointer (.allocate arena 8)]
      (try
        (let [address (cast-pointer-to-integer pointer)]
          (is (= (.address pointer) address))
          (is (= address (.address (cast-integer-to-pointer address)))))
        (testing "a pointer to pointer cast renames the type without moving it"
          (is (= (.address pointer) (.address (cast-pointer-to-pointer pointer)))))
        (finally
          (.close arena)))))
  (testing "a pointer does not narrow to a 32 bit integer"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot cast"
                          (compiler/define-proc! "clodin.compiler" "bad-narrow-cast"
                            ['pointer] [:ptr]
                            '[(cast pointer :i32)] nil false)))))

(deftest test-pointer-operators-are-refused
  (testing "pointer arithmetic is not integer arithmetic"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Arithmetic needs numeric operands"
                          (compiler/define-proc! "clodin.compiler" "pointer-sum"
                            ['pointer] [:ptr]
                            '[(+ pointer pointer)] nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Mixed operand types"
                          (compiler/define-proc! "clodin.compiler" "pointer-and-integer"
                            ['pointer] [:ptr]
                            '[(+ pointer 8)] nil false))))
  (testing "pointers compare only for equality"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Pointers compare only with ="
                          (compiler/define-proc! "clodin.compiler" "pointer-order"
                            ['pointer] [:ptr]
                            '[(< pointer pointer)] nil false)))))

(deftest test-typed-pointer-signature-errors
  (testing "a load through a typed pointer checks the written element type"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"accesses"
                          (compiler/define-proc! "clodin.compiler" "mismatched-load"
                            ['pointer] [[:i64 :*]]
                            '[(load :f32 pointer)] nil false))))
  (testing "an untyped pointer needs the element type written out"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs the element type"
                          (compiler/define-proc! "clodin.compiler" "untyped-load"
                            ['pointer] [:ptr]
                            '[(load pointer)] nil false)))))

(defproc size-of-i64 []
  (size-of :i64))

(defproc size-of-typed-pointer []
  (size-of [:f32 :*]))

(defproc alignment-of-f32 []
  (align-of :f32))

(defproc alignment-of-pointer []
  (align-of [:i64 :*]))

(deftest test-size-and-alignment
  (is (= 8 (size-of-i64)))
  (is (= 8 (size-of-typed-pointer)))
  (is (= 4 (alignment-of-f32)))
  (is (= 8 (alignment-of-pointer))))

(defproc trap-unless-flag [flag :boolean value :i64]
  (if flag value (trap)))

(defproc trap-only []
  (trap))

(deftest test-trap
  (testing "the reaching arm produces the value"
    (is (= 7 (trap-unless-flag true 7))))
  (testing "trap terminates the block with llvm.trap"
    (let [ir ((requiring-resolve 'clodin.inspect/llvm-ir) "trap-only")]
      (is (string/includes? ir "llvm.trap"))
      (is (string/includes? ir "unreachable")))))

(deftest test-typed-pointer-global
  (try
    (compiler/define-var! "clodin.compiler" "typed-pointer-global" [:i64 :*] nil)
    (compiler/define-proc! "clodin.compiler" "typed-pointer-global-null" [] []
      '[(= typed-pointer-global (to-pointer 0))] nil false)
    (is (true? (compiler/invoke-procedure "typed-pointer-global-null" [])))
    (let [arena (Arena/ofShared)
          pointer (.allocate arena 8)]
      (try
        (globals/reset-value! "clodin.compiler/typed-pointer-global" pointer)
        (is (false? (compiler/invoke-procedure "typed-pointer-global-null" [])))
        (is (= pointer (globals/read-value "clodin.compiler/typed-pointer-global")))
        (finally
          (.close arena))))
    (finally
      (swap! globals/registry dissoc "clodin.compiler/typed-pointer-global")
      (swap! compiler/procedure-registry dissoc
             "clodin.compiler/typed-pointer-global-null")
      (swap! compiler/procedure-handles dissoc
             "clodin.compiler/typed-pointer-global-null"))))

;;; ---------------------------------------------------------------------------
;;; Structs
;;; ---------------------------------------------------------------------------

(struct Position
  :x :f32
  :y :f32)

(struct Padded
  :flag :boolean
  :value :i64)

(struct Inner
  :value :i64)

(struct Outer
  :inner Inner
  :label :i32)

(struct Node
  :value :i64
  :next [Node :*])

(defproc- make-position [x :f32 y :f32] Position
  [Position {:x x :y y}])

(defproc position-magnitude [position Position] :f32
  (+ (* (:x position) (:x position))
     (* (:y position) (:y position))))

(defproc position-magnitude-of [x :f32 y :f32] :f32
  (position-magnitude (make-position x y)))

(defproc struct-local-sum [] :f32
  (let [position [Position {:x 3.0 :y 4.0}]]
    (+ (:x position) (:y position))))

(defproc zeroed-position-sum [] :f32
  (let [position Position :zeroed]
    (+ (:x position) (:y position))))

(defproc initializer-defaults-missing-fields [x :f32] :f32
  (let [position [Position {:x x}]]
    (+ (:x position) (:y position))))

(defproc reassigned-struct-field [x :f32] :f32
  (let [position [Position {:x x :y 0.0}]]
    (set-field position :x (+ (:x position) 1.0))
    (:x position)))

(defproc copied-struct-is-independent [x :f32] :f32
  (let [first-position [Position {:x x :y 0.0}]
        second-position first-position]
    (set-field second-position :x (+ (:x second-position) 1.0))
    (:x first-position)))

(defproc assigned-struct-value [x :f32] :f32
  (let [position [Position {:x 0.0 :y 0.0}]
        other [Position {:x x :y 1.0}]]
    (set position other)
    (+ (:x position) (:y position))))

(defproc uninitialized-then-set [x :f32] :f32
  (let [position Position :uninitialized]
    (set-field position :x x)
    (:x position)))

(defproc set-position-field [pointer [Position :*] x :f32] :void
  (set-field pointer :x x))

(defproc read-position-field [pointer [Position :*]] :f32
  (:x pointer))

(defproc store-positions [pointer [Position :*] index :i64 x :f32 y :f32] :f32
  (buffer-set pointer index [Position {:x x :y y}])
  (let [position (buffer-get pointer index)]
    (+ (:x position) (:y position))))

(defproc set-nested-field [pointer [Outer :*] value :i64] :i64
  (set-field (:inner pointer) :value value)
  (:value (:inner pointer)))

(defproc padded-size [] :i64
  (size-of Padded))

(defproc padded-alignment [] :i64
  (align-of Padded))

(defproc position-size [] :i64
  (size-of Position))

(defproc node-size [] :i64
  (size-of Node))

(defproc outer-size [] :i64
  (size-of Outer))

(deftest test-struct-layout
  (is (= 8 (position-size)))
  (is (= 16 (padded-size)))
  (is (= 8 (padded-alignment)))
  (is (= 16 (node-size)))
  (is (= 16 (outer-size))))

(deftest test-struct-values
  (testing "a struct literal reads its fields back"
    (is (= 7.0 (struct-local-sum))))
  (testing "an unspecified field of a map literal is zero"
    (is (= 2.5 (initializer-defaults-missing-fields 2.5))))
  (testing ":zeroed starts from zero bytes"
    (is (= 0.0 (zeroed-position-sum))))
  (testing "set-field writes one field of a local"
    (is (= 4.0 (reassigned-struct-field 3.0))))
  (testing "assignment copies the struct"
    (is (= 3.0 (copied-struct-is-independent 3.0))))
  (testing "set copies a whole struct value"
    (is (= 5.0 (assigned-struct-value 4.0))))
  (testing ":uninitialized is writable before it is read"
    (is (= 6.0 (uninitialized-then-set 6.0))))
  (testing "a struct value crosses a native call and return"
    (is (= 25.0 (position-magnitude-of 3.0 4.0)))))

(deftest test-struct-through-pointers
  (let [arena (Arena/ofShared)
        positions (.allocate arena 16)]
    (try
      (testing "a struct field is read and written through a typed pointer"
        (is (nil? (set-position-field positions 1.5)))
        (is (= 1.5 (read-position-field positions))))
      (testing "a buffer of structs is indexed by struct size"
        (is (= 3.0 (store-positions positions 0 1.0 2.0)))
        (is (= 7.0 (store-positions positions 1 3.0 4.0)))
        (is (= 1.0 (read-position-field positions))))
      (testing "a nested struct field is written through the parent pointer"
        (is (= 42 (set-nested-field positions 42))))
      (finally
        (.close arena)))))

(deftest test-struct-boundary
  (testing "a struct value cannot be passed across the JVM boundary"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"struct value"
                          (position-magnitude nil)))))

(def ^:private register-struct-type!
  "The compiler's struct registration step, so a test can submit a malformed
  definition without eval wrapping the error in a CompilerException."
  @#'clodin.compiler/register-struct-type!)

(deftest test-struct-definition-errors
  (testing "a struct name must start with an upper-case letter"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"upper-case"
                          (register-struct-type! "clodin.compiler-test"
                                                 'lower-case-name
                                                 [:value :i64]))))
  (testing "a struct name is unqualified"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unqualified"
                          (register-struct-type! "clodin.compiler-test"
                                                 'other.ns/Person
                                                 [:value :i64]))))
  (testing "a field name is a keyword"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must be a"
                          (register-struct-type! "clodin.compiler-test"
                                                 'BadField
                                                 ["value" :i64]))))
  (testing "a field name is unique"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"repeats a field"
                          (register-struct-type! "clodin.compiler-test"
                                                 'RepeatedField
                                                 [:value :i64 :value :f32]))))
  (testing "an unknown field type is an error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown struct type"
                          (register-struct-type! "clodin.compiler-test"
                                                 'UnknownField
                                                 [:value 'NotDefinedAnywhere])))))

(deftest test-struct-redefinition
  (let [qualified 'clodin.compiler-test/Redefined]
    (try
      (is (nil? (register-struct-type! "clodin.compiler-test"
                                       'Redefined [:value :i64])))
      (testing "the same fields are a no-op"
        (is (nil? (register-struct-type! "clodin.compiler-test"
                                         'Redefined [:value :i64])))
        (is (= 8 (types/type-size qualified))))
      (testing "a changed layout is refused"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"different fields"
                              (register-struct-type! "clodin.compiler-test"
                                                     'Redefined
                                                     [:value :i64
                                                      :other :i64]))))
      (finally
        (swap! types/struct-registry dissoc qualified)
        (swap! types/struct-instances dissoc qualified)))))

(deftest test-struct-usage-errors
  (testing "a struct value cannot be compared"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot be compared"
                          (compiler/define-proc! "clodin.compiler" "compare-structs"
                            ['first-position 'second-position]
                            ['clodin.compiler-test/Position
                             'clodin.compiler-test/Position]
                            '[(= first-position second-position)] nil false))))
  (testing "a struct literal field must exist"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"has no field"
                          (compiler/define-proc! "clodin.compiler" "bad-field"
                            [] []
                            '[[clodin.compiler-test/Position {:z 1.0}]] nil false))))
  (testing "a struct global is not implemented"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not implemented"
                          (globals/register! "clodin.compiler" "struct-global"
                                             'clodin.compiler-test/Position nil))))
  (testing "an external function cannot take a struct value"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"pointer to a struct"
                          (compiler/register-external!
                           'struct-extern []
                           'clodin.compiler-test/Position false))))
  (testing "a procedure cannot name an unknown struct type"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown struct type"
                          (compiler/define-proc! "clodin.compiler" "ghost-struct"
                            ['value] ['NotDefinedAnywhere] '[1] nil false)))))

;;; ---------------------------------------------------------------------------
;;; Generic structs and slices
;;; ---------------------------------------------------------------------------

(struct [Box :T]
  :value :T)

(struct [Pair :A :B]
  :first :A
  :second :B)

(struct View
  :pointer [:i64 :*]
  :length :i64)

(defproc box-value [x :i64] :i64
  (let [box [Box :i64 {:value x}]]
    (:value box)))

(defproc zeroed-box-value [] :i64
  (let [box [Box :i64] :zeroed]
    (:value box)))

(defproc box-pointer-value [pointer [[Box :i64] :*]] :i64
  (:value pointer))

(defproc pair-second [pointer [[Pair :i64 :f32] :*]] :f32
  (:second pointer))

(defproc slice-info [pointer [:i64 :*] length :i64] :i64
  (let [slice (to-slice pointer length)]
    (+ (* 100 (:length slice)) (slice-get slice 0))))

(defproc fill-slice [pointer [:i32 :*] length :i64] :i32
  (let [slice [Slice :i32] (to-slice pointer length)
        index :i64 0]
    (while (< index (:length slice))
      (slice-set slice index (to-i32 index))
      (set index (+ index 1)))
    (slice-get slice (- length 1))))

(defproc slice-sum-of-pointer [pointer [:i64 :*] length :i64] :i64
  (let [slice (to-slice pointer length)
        sum :i64 0
        index :i64 0]
    (while (< index (:length slice))
      (set sum (+ sum (slice-get slice index)))
      (set index (+ index 1)))
    sum))

(defproc position-slice-x [pointer [Position :*] length :i64] :f32
  (:x (slice-get (to-slice pointer length) 0)))

(defproc view-first [pointer [:i64 :*] length :i64] :i64
  (let [view [View {:pointer pointer :length length}]]
    (slice-get view 0)))

(defproc slice-get-out-of-range [pointer [:i64 :*] length :i64 index :i64] :i64
  (slice-get (to-slice pointer length) index))

(defproc slice-bounds [] :i64
  (+ (size-of [Slice :i64]) (size-of [Pair :i64 :f32])))

(deftest test-generic-structs
  (testing "an instantiation literal and field access"
    (is (= 42 (box-value 42)))
    (is (= 0 (zeroed-box-value)))
    (is (= 7 (let [arena (Arena/ofShared)
                   box (.allocate arena 8)]
               (try
                 (.setAtIndex box ValueLayout/JAVA_LONG 0 7)
                 (box-pointer-value box)
                 (finally
                   (.close arena)))))))
  (testing "each instantiation has its own field types and layout"
    (is (= 32 (slice-bounds)))
    (let [arena (Arena/ofShared)
          pair (.allocate arena 16)]
      (try
        (.setAtIndex pair ValueLayout/JAVA_LONG 0 1)
        (.setAtIndex pair ValueLayout/JAVA_FLOAT 2 2.5)
        (is (= 2.5 (pair-second pair)))
        (finally
          (.close arena))))))

(deftest test-slices
  (testing "to-slice builds the view and slice-get reads it"
    (let [arena (Arena/ofShared)
          values (.allocate arena 16)]
      (try
        (.setAtIndex values ValueLayout/JAVA_LONG 0 7)
        (.setAtIndex values ValueLayout/JAVA_LONG 1 9)
        (is (= 207 (slice-info values 2)))
        (is (= 16 (slice-sum-of-pointer values 2)))
        (finally
          (.close arena)))))
  (testing "slice-set writes through the view"
    (let [arena (Arena/ofShared)
          values (.allocate arena 16)]
      (try
        (is (= 3 (fill-slice values 4)))
        (is (= 0 (.getAtIndex values ValueLayout/JAVA_INT 0)))
        (is (= 3 (.getAtIndex values ValueLayout/JAVA_INT 3)))
        (finally
          (.close arena)))))
  (testing "a slice of structs reads its elements"
    (let [arena (Arena/ofShared)
          positions (.allocate arena 8)]
      (try
        (.setAtIndex positions ValueLayout/JAVA_FLOAT 0 1.25)
        (.setAtIndex positions ValueLayout/JAVA_FLOAT 1 2.5)
        (is (= 1.25 (position-slice-x positions 1)))
        (finally
          (.close arena)))))
  (testing "the check works for any struct with :pointer and :length"
    (let [arena (Arena/ofShared)
          values (.allocate arena 8)]
      (try
        (.setAtIndex values ValueLayout/JAVA_LONG 0 11)
        (is (= 11 (view-first values 1)))
        (finally
          (.close arena))))))

(deftest test-slice-bounds-trap
  (let [ir ((requiring-resolve 'clodin.inspect/llvm-ir) "slice-get-out-of-range")]
    (is (string/includes? ir "llvm.trap"))))

;;; ---------------------------------------------------------------------------
;;; Generic procedures
;;; ---------------------------------------------------------------------------

(defproc generic-identity [value :T] :T
  value)

(defproc identity-integer [] :i64
  (generic-identity 41))

(defproc identity-float [] :f64
  (generic-identity 2.5))

(defproc generic-second-of-pair [first-value :T second-value :T] :T
  second-value)

(defproc second-of-integers [] :i64
  (generic-second-of-pair 1 2))

(defproc generic-fill [pointer [:T :*] value :T count :i64]
  (let [index :i64 0]
    (while (< index count)
      (buffer-set pointer index value)
      (set index (+ index 1)))))

(defproc fill-i64-values [pointer [:i64 :*] value :i64 count :i64]
  (generic-fill pointer value count))

(defproc generic-first-of-three [first-value :f32 second-value :T
                                 third-value :T] :T
  second-value)

(defproc first-of-three-f64 [] :f64
  (generic-first-of-three 1.5 2.5 3.5))

(defproc fill-f32-values [pointer [:f32 :*] value :f32 count :i64]
  (generic-fill pointer value count))

(defproc generic-slice-first [slice [Slice :T]] :T
  (slice-get slice 0))

(defproc first-i64-of [pointer [:i64 :*] length :i64] :i64
  (generic-slice-first (to-slice pointer length)))

(defproc generic-slice-sum [slice [Slice :T]] :T
  (+ (slice-get slice 0) (slice-get slice 1)))

(defproc sum-first-two-i32 [pointer [:i32 :*] length :i64] :i32
  (generic-slice-sum (to-slice pointer length)))

(defproc sum-first-two-f32 [pointer [:f32 :*] length :i64] :f32
  (generic-slice-sum (to-slice pointer length)))

(deftest test-generic-procedures
  (testing "one template instantiates once per argument type"
    (is (= 41 (identity-integer)))
    (is (= 2.5 (identity-float)))
    (let [template (get @compiler/generic-procedure-registry
                        "clodin.compiler-test/generic-identity#generic$T")]
      (is (= 2 (count (:specializations template))))
      (is (= #{:i64 :f64}
             (set (map (comp :T :binding)
                       (vals (:specializations template))))))))
  (testing "a type parameter may appear more than once"
    (is (= 2 (second-of-integers))))
  (testing "a literal adapts to a concrete scalar parameter"
    (is (= 2.5 (first-of-three-f64))))
  (testing "a pointer pattern binds the element type"
    (let [arena (Arena/ofShared)
          values (.allocate arena 32)]
      (try
        (fill-i64-values values 7 3)
        (is (= 7 (.getAtIndex values ValueLayout/JAVA_LONG 0)))
        (is (= 7 (.getAtIndex values ValueLayout/JAVA_LONG 2)))
        (fill-f32-values values 1.5 3)
        (is (= 1.5 (.getAtIndex values ValueLayout/JAVA_FLOAT 0)))
        (finally
          (.close arena)))))
  (testing "a slice pattern binds the element type"
    (let [arena (Arena/ofShared)
          integers (.allocate arena 16)
          small-integers (.allocate arena 8)
          floats (.allocate arena 8)]
      (try
        (.setAtIndex integers ValueLayout/JAVA_LONG 0 10)
        (.setAtIndex integers ValueLayout/JAVA_LONG 1 20)
        (is (= 10 (first-i64-of integers 2)))
        (.setAtIndex small-integers ValueLayout/JAVA_INT 0 10)
        (.setAtIndex small-integers ValueLayout/JAVA_INT 1 20)
        (is (= 30 (sum-first-two-i32 small-integers 2)))
        (.setAtIndex floats ValueLayout/JAVA_FLOAT 0 1.5)
        (.setAtIndex floats ValueLayout/JAVA_FLOAT 1 2.5)
        (is (= 4.0 (sum-first-two-f32 floats 2)))
        (finally
          (.close arena))))))

(deftest test-generic-errors
  (testing "a type parameter that only occurs in the return type is not inferable"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot be inferred"
                          (compiler/define-proc! "clodin.compiler-test"
                            "return-only" [] [] '[1] :T false))))
  (testing "the same parameter must bind the same type every time"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No generic specialization"
                          (compiler/define-proc! "clodin.compiler-test"
                            "mixed-generics" [] []
                            '[(clodin.compiler-test/generic-second-of-pair 1 2.5)]
                            nil false))))
  (testing "a recursive call needs an explicit return type"
    (compiler/define-proc! "clodin.compiler-test" "recursive-inferred"
      ['value] [:T] '[(recursive-inferred value)] nil false)
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"explicit return type"
                          (compiler/define-proc! "clodin.compiler-test"
                            "call-recursive-inferred" [] []
                            '[(recursive-inferred 1)] nil false)))))

(deftest test-generic-reloadable
  (try
    (compiler/set-build-mode! :reloadable)
    (compiler/define-proc! "clodin.compiler-test" "generic-reloadable"
      ['value] [:T] '[(+ value value)] nil false)
    (compiler/define-proc! "clodin.compiler-test" "call-reloadable" [] []
      '[(generic-reloadable 4)] nil false)
    (is (= 8 (compiler/invoke-procedure "clodin.compiler-test/call-reloadable" [])))
    (testing "a redefinition refreshes the specialization behind its stub"
      (compiler/define-proc! "clodin.compiler-test" "generic-reloadable"
        ['value] [:T] '[(+ value value value)] nil false)
      (is (= 12 (compiler/invoke-procedure "clodin.compiler-test/call-reloadable" []))))
    (finally
      (doseq [name ["generic-reloadable" "call-reloadable"]]
        (let [qualified (str "clodin.compiler-test/" name)]
          (swap! compiler/procedure-registry
                 (fn [registry]
                   (into {}
                         (remove (fn [[key entry]]
                                   (.startsWith (str (or (:qualified-name entry)
                                                         key))
                                                qualified)))
                         registry)))
          (swap! compiler/procedure-handles
                 (fn [handles]
                   (into {}
                         (remove (fn [[key _]] (.startsWith (str key) qualified)))
                         handles))))
        (swap! compiler/generic-procedure-registry
               dissoc (str "clodin.compiler-test/generic-reloadable#generic$T")))
      (compiler/set-build-mode! :monolithic))))

(deftest test-generic-redefinition
  (try
    (compiler/define-proc! "clodin.compiler-test" "redefined-generic"
      ['value] [:T] '[(+ value value)] nil false)
    (compiler/define-proc! "clodin.compiler-test" "call-redefined" [] []
      '[(redefined-generic 3)] nil false)
    (is (= 6 (compiler/invoke-procedure "clodin.compiler-test/call-redefined" [])))
    (testing "a redefinition with the same patterns refreshes every specialization"
      (compiler/define-proc! "clodin.compiler-test" "redefined-generic"
        ['value] [:T] '[(+ value value value)] nil false)
      (is (= 9 (compiler/invoke-procedure "clodin.compiler-test/call-redefined" []))))
    (finally
      (doseq [name ["redefined-generic" "call-redefined"]]
        (let [qualified (str "clodin.compiler-test/" name)]
          (swap! compiler/procedure-registry
                 (fn [registry]
                   (into {}
                         (remove (fn [[key entry]]
                                   (= qualified (or (:qualified-name entry) key))))
                         registry)))
          (swap! compiler/procedure-handles
                 (fn [handles]
                   (into {}
                         (remove (fn [[key _]] (.startsWith (str key) qualified)))
                         handles))))
        (swap! compiler/generic-procedure-registry
               dissoc (str "clodin.compiler-test/redefined-generic#generic$T"))))))
