(ns clodin.core
  "The procedures and macros every clodin namespace sees unqualified, like
  clojure.core.

  They are written in clodin itself and loaded lazily by clodin.compiler on
  the first procedure definition, because they need the defproc macro from
  that namespace. A procedure here is ordinary clodin code, so it is
  compiled, reloaded and linked like any other. A macro here is a derived
  form: if, when and while lower control flow to branch, label, goto, ssa
  and phi, sqrt and abs dispatch on the operand type, and buffer-get and
  buffer-set scale an index by the element size.

  The file is written bottom up: the first procedures use only the few forms
  the compiler provides, and later ones build on the procedures above them.
  The math procedures at the bottom call LLVM intrinsics through ordinary
  extern declarations. An intrinsic is just an external function whose name
  starts with llvm. A procedure that prints must come after the core
  procedures the print runtime calls, because compiling the first print
  loads clodin.runtime."
  ;; A clodin procedure named not replaces clojure.core/not in this namespace.
  (:refer-clojure :exclude [not min max while])
  (:require [clodin.compiler :as compiler
             :refer [defproc extern macro]]
            [clodin.names :as names]))

(defproc not [value :boolean]
  (= false value))

(defproc is-null [value :ptr]
  (= value (to-pointer 0)))

;; if is a macro over branch, labels, SSA values and phi. The macro sees
;; whether its position needs a value and what type it expects.
(macro ^:no-clojure-wrapper if [condition then else]
  (let [value-needed? (::compiler/value-needed? &env)
        expected-type (::compiler/expected-type &env)
        then-type (compiler/macro-form-type &env then)
        else-type (compiler/macro-form-type &env else)
        value? (and value-needed?
                    (or then-type else-type))
        then-label (gensym "if-then")
        else-label (gensym "if-else")
        join-label (gensym "if-join")
        then-value (gensym "if-then-value")
        else-value (gensym "if-else-value")
        type-args (if expected-type [expected-type] [])]
    (if value?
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
                [~else-label ~else-value]))
      `(do
         (~'branch ~condition ~then-label ~else-label)
         (~'label ~then-label)
         ~then
         (~'goto ~join-label)
         (~'label ~else-label)
         ~else
         (~'label ~join-label)))))

;; when is a macro over branch, label and goto, like while below. It does not
;; expand to if: a statement form must not grow a value, and an if in value
;; position would merge the arms with a phi.
(macro ^:no-clojure-wrapper when [condition & body]
  (let [then-label (gensym "when-then")
        end-label (gensym "when-end")]
    `(do
       (~'branch ~condition ~then-label ~end-label)
       (~'label ~then-label)
       ~@body
       (~'goto ~end-label)
       (~'label ~end-label))))

;; Buffer access is an index scaled by the element size plus a load or a
;; store. The size is a compiler type-layout fact, so the macros ask the
;; compiler for it while they expand.
(macro ^:no-clojure-wrapper buffer-get [pointer type index]
  `(~'load ~type
           (~'pointer-add ~pointer
                          (~'* ~index ~(compiler/element-size type)))))

(macro ^:no-clojure-wrapper buffer-set [pointer type index value]
  `(~'store ~type
            (~'pointer-add ~pointer
                           (~'* ~index ~(compiler/element-size type)))
            ~value))

;; LLVM intrinsics are declared like any other external function. The suffix
;; names the overload, so llvm.minnum.f64 is the f64 version of llvm.minnum.
;; LLVM recognizes the declaration by its name and lowers the call to an
;; instruction, so the JIT never looks the symbol up in the host process.
(extern llvm.fabs.f64 [:f64] :f64)
(extern llvm.fabs.f32 [:f32] :f32)
(extern llvm.sqrt.f64 [:f64] :f64)
(extern llvm.sqrt.f32 [:f32] :f32)
(extern llvm.minnum.f64 [:f64 :f64] :f64)
(extern llvm.minnum.f32 [:f32 :f32] :f32)
(extern llvm.maxnum.f64 [:f64 :f64] :f64)
(extern llvm.maxnum.f32 [:f32 :f32] :f32)
(extern llvm.smin.i64 [:i64 :i64] :i64)
(extern llvm.smin.i32 [:i32 :i32] :i32)
(extern llvm.smax.i64 [:i64 :i64] :i64)
(extern llvm.smax.i32 [:i32 :i32] :i32)

;; Integer abs has no one-argument intrinsic, so it is written in clodin.
(defproc abs-i64 [value :i64]
  (if (< value 0)
    (- 0 value)
    value))

(defproc abs-i32 [value :i32]
  (if (< value 0)
    (- 0 value)
    value))

(defproc abs-f64 [value :f64]
  (llvm.fabs.f64 value))

(defproc abs-f32 [value :f32]
  (llvm.fabs.f32 value))

(defproc sqrt-f64 [value :f64]
  (llvm.sqrt.f64 value))

(defproc sqrt-f32 [value :f32]
  (llvm.sqrt.f32 value))

;; sqrt and abs pick the procedure above that implements them for the operand
;; type. The operand type is asked of the compiler at expansion time, the
;; same way if decides between a value and a statement expansion.
(def ^:private math-procedures
  {:sqrt {:f64 'sqrt-f64 :f32 'sqrt-f32}
   :abs {:f64 'abs-f64 :f32 'abs-f32 :i64 'abs-i64 :i32 'abs-i32}})

(macro ^:no-clojure-wrapper sqrt [value]
  (let [type (compiler/macro-form-type &env value)]
    (if-let [procedure (get-in math-procedures [:sqrt type])]
      `(~(symbol names/core-namespace (str procedure)) ~value)
      (throw (ex-info (str "sqrt expects a float operand, got "
                           (or type "no value"))
                      {:type type :form &form})))))

(macro ^:no-clojure-wrapper abs [value]
  (let [type (compiler/macro-form-type &env value)]
    (if-let [procedure (get-in math-procedures [:abs type])]
      `(~(symbol names/core-namespace (str procedure)) ~value)
      (throw (ex-info (str "abs expects a number, got " (or type "no value"))
                      {:type type :form &form})))))

(defproc min-i64 [a :i64 b :i64]
  (llvm.smin.i64 a b))

(defproc max-i64 [a :i64 b :i64]
  (llvm.smax.i64 a b))

(defproc min-i32 [a :i32 b :i32]
  (llvm.smin.i32 a b))

(defproc max-i32 [a :i32 b :i32]
  (llvm.smax.i32 a b))

(defproc min-f64 [a :f64 b :f64]
  (llvm.minnum.f64 a b))

(defproc max-f64 [a :f64 b :f64]
  (llvm.maxnum.f64 a b))

(defproc min-f32 [a :f32 b :f32]
  (llvm.minnum.f32 a b))

(defproc max-f32 [a :f32 b :f32]
  (llvm.maxnum.f32 a b))

;; min and max are generated because their only difference is the intrinsic
;; and the chain length. The macro expands to an ordinary top-level do block,
;; so every generated definition is a normal clodin procedure.
(macro def-min-max-overloads [operator]
  (let [types [:i64 :i32 :f64 :f32]
        argument-symbols '[a b c d]
        intrinsic-symbol (fn [type]
                           (symbol (str "llvm."
                                        (cond
                                          (= operator 'min)
                                          (if (#{:f64 :f32} type) "minnum" "smin")
                                          (= operator 'max)
                                          (if (#{:f64 :f32} type) "maxnum" "smax"))
                                        "." (name type))))]
    `(do
       ~@(for [type types
               arity (range 1 5)]
           (let [arguments (take arity argument-symbols)
                 params (mapcat (fn [argument] [argument type]) arguments)
                 body (reduce (fn [accumulate argument]
                                (list (intrinsic-symbol type) accumulate argument))
                              (first arguments) (rest arguments))]
             `(defproc ~operator [~@params] ~body))))))

(def-min-max-overloads min)
(def-min-max-overloads max)

;; `while` is a macro over the if form and the label/goto forms. The two
;; arms both end in a goto, so the if produces no dead join block. The end
;; label is a live forward target from the false arm.
(macro while [condition & body]
  (let [loop-label (gensym "while-loop")
        end-label (gensym "while-end")]
    `(do
       (label ~loop-label)
       (if ~condition
         (do
           ~@body
           (goto ~loop-label))
         (goto ~end-label))
       (label ~end-label))))
