(ns clodin.types
  "The clodin type model.

  A value type is one of the scalar keywords :boolean, :i64, :i32, :f64, :f32
  and :ptr, a typed pointer [T :*], or a struct. :ptr is the untyped pointer,
  which is what a C function or the host hands over; it carries no element
  type, so it has to be cast to a typed pointer before it can be dereferenced.
  A typed pointer is written [T :*], and a trailing run of :* is read inside
  out, so [T :* :*] is [[T :*] :*]. LLVM pointers are opaque, so a typed
  pointer and :ptr are the same machine word; the pointee is a compiler fact
  that types the accesses and is not carried into the generated code.

  A struct is named by an upper-case symbol and recorded in struct-registry.
  A generic struct takes type parameters and is written [Name type-arg ...],
  so the base-library Slice is (struct [Slice :T] ...) and a slice of f32 is
  [Slice :f32]. The canonical form carries the namespace, so Position in
  namespace my.ns is my.ns/Position, and resolve-type turns a written type
  into that canonical form because only it knows the namespace the reference
  appears in. A struct lays its fields out in declaration order with
  C-compatible alignment and padding, and a struct may refer to itself through
  a pointer because a pointer has a known size before the layout exists.

  :void is a return type only: it is not a value type, never a parameter,
  local, pointee or buffer element.

  This namespace also owns the layout facts derived from a type (size,
  alignment and the one-byte element size a buffer index is scaled by) and the
  readable text used in native symbol names and error messages. It is pure
  data so that the compiler, the globals store and the llvm-api namespace can
  share one rule instead of three."
  (:require [clojure.string :as string]
            [clojure.test :refer [deftest is testing]]))

(def scalar-types
  "The scalar value types. :ptr is the untyped pointer."
  #{:boolean :i64 :i32 :f64 :f32 :ptr})

(def ^:private core-namespace
  "The namespace whose structs are visible unqualified everywhere. Mirrors
  clodin.names/core-namespace without taking a dependency on it."
  "clodin.core")

;;; ---------------------------------------------------------------------------
;;; Struct registry
;;;
;;; struct-registry maps a canonical struct name, such as my.ns/Position, to
;;; its declaration:
;;;
;;;   {:namespace my.ns :name "Position" :qualified my.ns/Position
;;;    :type-parameters [:T ...] :fields [[:field type] ...]}
;;;
;;; A field type may mention a type parameter. struct-instances caches the
;;; instantiated layout of a concrete struct type, keyed by the canonical type
;;; itself: the symbol my.ns/Position for a plain struct, or the vector
;;; [clodin.core/Slice :f32] for a generic one.
;;;
;;; structs-in-progress holds the declarations whose fields are being resolved,
;;; so a self-referential pointer field can name its own struct before the
;;; layout exists. A value field of a struct that is still being defined cannot
;;; be laid out and is refused.
;;; ---------------------------------------------------------------------------

(defonce struct-registry (atom {}))

(defonce struct-instances (atom {}))

(defonce structs-in-progress (atom {}))

;; The struct instances whose layouts are being computed, so a struct that
;; contains itself by value is caught instead of recursing forever.
(defonce structs-instantiating (atom #{}))

(declare begin-struct! abandon-struct! register-struct!
         type-size type-alignment type-text)

;;; ---------------------------------------------------------------------------
;;; Type predicates
;;; ---------------------------------------------------------------------------

(defn typed-pointer?
  "True when type is a typed pointer [T :*]."
  [type]
  (and (vector? type)
       (= 2 (count type))
       (= :* (second type))
       (not= :void (first type))))

(deftest test-typed-pointer
  (is (typed-pointer? [:i64 :*]))
  (is (typed-pointer? [[:f32 :*] :*]))
  (is (not (typed-pointer? :ptr)))
  (is (not (typed-pointer? :i64)))
  (is (not (typed-pointer? [:i64])))
  (is (not (typed-pointer? [:void :*]))))

(defn untyped-pointer?
  "True when type is :ptr, the pointer that carries no element type."
  [type]
  (= :ptr type))

(defn pointer?
  "True when type is any pointer, typed or untyped."
  [type]
  (or (untyped-pointer? type) (typed-pointer? type)))

(deftest test-pointer
  (is (pointer? :ptr))
  (is (pointer? [:i64 :*]))
  (is (not (pointer? :i64)))
  (is (not (pointer? :void))))

(defn struct-name-form?
  "True when form is written as a struct name: a symbol whose name starts with
  an upper-case letter. That convention is what keeps a type and a variable
  apart in the places where either could appear."
  [form]
  (and (symbol? form)
       (let [text (name form)]
         (and (seq text) (Character/isUpperCase ^char (first text))))))

(defn struct-instantiation-form?
  "True when form is written as a generic struct instantiation, [Name type-arg
  ...]. Three other vector forms start with a name but are not types: a typed
  pointer ends in :*, and a struct literal ends in a field map or an
  initializer keyword, so none of them can be confused with an instantiation."
  [form]
  (and (vector? form)
       (seq form)
       (symbol? (first form))
       (let [last-element (peek form)]
         (and (not= :* last-element)
              (not (map? last-element))
              (not (#{:zeroed :uninitialized} last-element))))))

(defn- declaration-for-name
  "The declaration a canonical struct name resolves to, including one whose
  fields are still being resolved: a self-referential pointer field only needs
  the declaration's type parameter count."
  [qualified]
  (or (get @struct-registry qualified)
      (get @structs-in-progress qualified)
      (throw (ex-info (str "Unknown struct type: " (pr-str qualified))
                      {:type qualified}))))

(defn- struct-declaration
  "The declaration of a canonical struct name whose layout is needed. A struct
  that is still being declared has no fields yet, so asking for its layout
  means that it contains itself by value."
  [qualified]
  (or (get @struct-registry qualified)
      (if (contains? @structs-in-progress qualified)
        (throw (ex-info (str "The struct " (pr-str qualified) " is still being"
                             " defined; a struct cannot contain itself by value")
                        {:type qualified}))
        (throw (ex-info (str "Unknown struct type: " (pr-str qualified))
                        {:type qualified})))))

(defn struct-type?
  "True when type is a struct with a known layout: the canonical symbol of a
  plain struct, or a generic instantiation [Name type-arg ...] whose argument
  count matches its declaration."
  [type]
  (cond
    (symbol? type)
    (when-let [declaration (get @struct-registry type)]
      (empty? (:type-parameters declaration)))

    (and (vector? type)
         (>= (count type) 2)
         (symbol? (first type)))
    (when-let [declaration (get @struct-registry (first type))]
      (= (count (:type-parameters declaration)) (dec (count type))))

    :else false))

(deftest test-struct-type
  (let [person 'clodin.types-test/Person
        slice 'clodin.types-test/Slice]
    (try
      (begin-struct! person [])
      (register-struct! person [] [[:age :i32]])
      (begin-struct! slice [:T])
      (register-struct! slice [:T] [[:pointer [:T :*]] [:length :i64]])
      (is (struct-type? person))
      (is (not (struct-type? [person :*])))
      (is (struct-type? [slice :i32]))
      (is (not (struct-type? slice)))
      (is (not (struct-type? [slice])))
      (is (not (struct-type? [slice :i32 :i64])))
      (is (not (struct-type? :i64)))
      (finally
        (swap! struct-registry dissoc person slice)
        (swap! struct-instances dissoc person [slice :i32])))))

;;; ---------------------------------------------------------------------------
;;; Instantiation and layout
;;; ---------------------------------------------------------------------------

(defn upper-case-keyword?
  "True when form is a keyword whose name starts with an upper-case letter,
  which is how a type parameter is written."
  [form]
  (and (keyword? form)
       (let [text (name form)]
         (and (seq text) (Character/isUpperCase ^char (first text))))))

(defn type-parameters
  "The type parameter keywords a written type mentions, at any depth. A
  parameter is an upper-case keyword, so an unknown lower-case keyword such
  as :i8 is not mistaken for one. A struct declaration uses this to refuse a
  field that names a parameter it does not declare, and a procedure uses it
  to find its template parameters."
  [type]
  (cond
    (= :* type) #{}
    (and (upper-case-keyword? type)
         (not (contains? scalar-types type))
         (not= :void type)) #{type}
    (keyword? type) #{}
    (vector? type) (reduce (fn [parameters element]
                             (into parameters (type-parameters element)))
                           #{} type)
    :else #{}))

(defn- substitute-type
  "Replaces the type parameters in a field type of a generic struct with the
  actual arguments of one instantiation."
  [type substitution]
  (cond
    (contains? substitution type) (get substitution type)
    (typed-pointer? type) [(substitute-type (first type) substitution) :*]
    (and (vector? type) (seq type) (symbol? (first type)))
    (into [(first type)] (mapv #(substitute-type % substitution) (rest type)))
    :else type))

(defn substitute-type-parameters
  "Replaces the type parameters in a type pattern with the arguments of one
  binding, as a generic struct instantiation or a generic procedure
  specialization does."
  [type binding]
  (substitute-type type binding))

(defn value-pattern?
  "True when type is a well-formed value pattern for a generic procedure: a
  value type whose type parameter keywords come from parameters. A struct
  instantiation has to name a registered struct of the right arity, and a
  pointer pattern points at a value pattern."
  [parameters type]
  (cond
    (contains? scalar-types type) true
    (contains? parameters type) true
    (typed-pointer? type) (value-pattern? parameters (first type))
    (symbol? type) (when-let [declaration (get @struct-registry type)]
                     (empty? (:type-parameters declaration)))
    (and (vector? type) (>= (count type) 2) (symbol? (first type)))
    (when-let [declaration (get @struct-registry (first type))]
      (and (= (count (:type-parameters declaration)) (dec (count type)))
           (every? #(value-pattern? parameters %) (rest type))))
    :else false))

(defn- align-up
  [offset alignment]
  (* alignment (quot (+ offset (dec alignment)) alignment)))

(defn- struct-layout
  "The C-compatible layout of a struct: each field starts at the next offset
  that satisfies its own alignment, and the size is rounded up to the largest
  field alignment."
  [field-types]
  (loop [field-types field-types
         offset 0
         alignment 1]
    (if-let [field-type (first field-types)]
      (let [field-alignment (type-alignment field-type)]
        (recur (rest field-types)
               (+ (align-up offset field-alignment) (type-size field-type))
               (max alignment field-alignment)))
      {:size (align-up offset alignment) :alignment alignment})))

(defn- struct-instance
  "The instantiated entry of a struct type: its concrete fields, size and
  alignment, computed once and cached."
  [type]
  (or (get @struct-instances type)
      (let [[qualified arguments]
            (cond
              (symbol? type) [type []]
              (and (vector? type) (>= (count type) 2) (symbol? (first type)))
              [(first type) (vec (rest type))]
              :else
              (throw (ex-info (str "Not a struct type: " (pr-str type))
                              {:type type})))
            declaration (struct-declaration qualified)
            parameters (:type-parameters declaration)]
        (when-not (= (count parameters) (count arguments))
          (throw (ex-info (str "The struct " (pr-str qualified) " takes "
                               (count parameters) " type arguments, got "
                               (count arguments))
                          {:type type
                           :type-parameters parameters
                           :type-arguments arguments})))
        (when (contains? @structs-instantiating type)
          (throw (ex-info (str "The struct " (pr-str qualified)
                               " contains itself by value")
                          {:type type})))
        (swap! structs-instantiating conj type)
        (try
          (let [substitution (zipmap parameters arguments)
                fields (mapv (fn [[field field-type]]
                               [field (substitute-type field-type substitution)])
                             (:fields declaration))
                layout (struct-layout (map second fields))
                entry {:namespace (:namespace declaration)
                       :name (:name declaration)
                       :qualified qualified
                       :type type
                       :type-arguments arguments
                       :fields fields
                       :size (:size layout)
                       :alignment (:alignment layout)}]
            (swap! struct-instances assoc type entry)
            entry)
          (finally
            (swap! structs-instantiating disj type))))))

(defn struct-fields
  "The fields of a struct type as [field-keyword type] pairs in declaration
  order, with the type parameters of a generic struct replaced."
  [type]
  (:fields (struct-instance type)))

(defn field-index
  "The zero-based position of field in the struct, which is also its LLVM
  struct index. The field order is the layout order."
  [type field]
  (or (first (keep-indexed (fn [index [field-name _field-type]]
                             (when (= field field-name) index))
                           (struct-fields type)))
      (throw (ex-info (str "The struct " (type-text type)
                           " has no field " (pr-str field))
                      {:type type :field field}))))

(defn field-type
  "The type of one field of a struct."
  [type field]
  (second (nth (struct-fields type) (field-index type field))))

;;; ---------------------------------------------------------------------------
;;; Registration
;;; ---------------------------------------------------------------------------

(defn begin-struct!
  "Marks a struct name as being declared, with its type parameters, so its own
  pointer fields can name it before the layout exists. Pair with
  register-struct! or abandon-struct!."
  [qualified type-parameters]
  (swap! structs-in-progress assoc
         qualified {:namespace (namespace qualified)
                    :name (name qualified)
                    :qualified qualified
                    :type-parameters (vec type-parameters)
                    :fields nil})
  qualified)

(defn abandon-struct!
  "Forgets a struct that was being declared and failed to register."
  [qualified]
  (swap! structs-in-progress dissoc qualified)
  nil)

(defn register-struct!
  "Registers a struct declaration whose field types are already resolved, and
  returns it. type-parameters are the keywords the fields may mention, empty
  for a plain struct.

  The fields of a plain struct are laid out immediately, so a bad field type
  is reported at definition. A generic struct is laid out per instantiation.

  A redefinition with the same parameters and fields is a no-op. A
  redefinition with anything else is refused, because procedures already
  emitted against the old layout would keep it; change a struct in a fresh
  session instead."
  [qualified declared-parameters fields]
  (when-not (and (symbol? qualified) (namespace qualified))
    (throw (ex-info (str "A struct type must be a namespaced symbol, got "
                         (pr-str qualified))
                    {:type qualified})))
  (doseq [parameter declared-parameters]
    (when-not (keyword? parameter)
      (throw (ex-info (str "A type parameter must be a keyword, got "
                           (pr-str parameter))
                      {:type qualified :type-parameter parameter})))
    (when (or (contains? scalar-types parameter) (= :void parameter))
      (throw (ex-info (str "The type parameter " parameter
                           " shadows a built-in type")
                      {:type qualified :type-parameter parameter}))))
  (when-not (= (count declared-parameters)
               (count (distinct declared-parameters)))
    (throw (ex-info (str "The struct " qualified " repeats a type parameter")
                    {:type qualified :type-parameters (vec declared-parameters)})))
  (let [declared (set declared-parameters)
        used (reduce (fn [used [_ field-type]]
                       (into used (type-parameters field-type)))
                     #{} fields)]
    (when-let [unknown (first (remove declared used))]
      (throw (ex-info (str "The struct " qualified " uses " unknown
                           ", which is not a built-in type and not one of its"
                           " declared type parameters")
                      {:type qualified :type-parameter unknown}))))
  (let [existing (get @struct-registry qualified)]
    (when (and existing
               (or (not= (:type-parameters existing) (vec declared-parameters))
                   (not= (:fields existing) (vec fields))))
      (throw (ex-info (str "The struct " (type-text qualified)
                           " is already defined with different fields;"
                           " changing a layout needs a fresh session and a"
                           " redefinition of the code that uses it")
                      {:type qualified
                       :fields (:fields existing)
                       :new-fields (vec fields)})))
    (let [declaration {:namespace (namespace qualified)
                       :name (name qualified)
                       :qualified qualified
                       :type-parameters (vec declared-parameters)
                       :fields (vec fields)}]
      (swap! struct-registry assoc qualified declaration)
      (swap! structs-in-progress dissoc qualified)
      (try
        (when (empty? declared-parameters)
          (struct-instance qualified))
        (catch Throwable error
          (if existing
            (swap! struct-registry assoc qualified existing)
            (swap! struct-registry dissoc qualified))
          (throw error)))
      declaration)))

;;; ---------------------------------------------------------------------------
;;; Normalization and resolution
;;; ---------------------------------------------------------------------------

(defn normalize-type
  "Reads a written type into its canonical shape. A trailing run of :* makes a
  pointer, so [:f32 :* :*] becomes [[:f32 :*] :*] and nested pointers are
  always two-element vectors. A symbol is a struct name and a vector whose
  first element is a symbol is a generic struct instantiation; both are left
  for resolve-type, which knows the referring namespace. Normalizing an
  already normalized type returns it unchanged."
  [type]
  (cond
    (contains? scalar-types type) type
    (= :void type) :void
    (symbol? type) type
    (and (vector? type) (seq type) (= :* (peek type)))
    (let [elements (vec (butlast type))
          pointee (normalize-type (if (= 1 (count elements))
                                    (first elements)
                                    elements))]
      (when (= :void pointee)
        (throw (ex-info "A pointer cannot point at :void; use :ptr"
                        {:type type})))
      [pointee :*])
    (and (vector? type) (seq type) (symbol? (first type)))
    (mapv normalize-type type)
    :else
    (throw (ex-info (str "Unsupported clodin type: " (pr-str type))
                    {:type type}))))

(defn normalize-or-form
  "normalize-type, but returns the form unchanged when it is not a type at
  all. A caller that validates types itself can then report the error in its
  own words instead of propagating the generic one."
  [type]
  (try
    (normalize-type type)
    (catch clojure.lang.ExceptionInfo _error type)))

(defn- resolve-struct-name
  "The canonical struct name a written struct name refers to. An unqualified
  name resolves to the referring namespace first, then to clodin.core, like a
  procedure reference."
  [referring-namespace type]
  (if-let [type-namespace (namespace type)]
    (let [qualified (symbol type-namespace (name type))]
      (when-not (or (contains? @struct-registry qualified)
                    (contains? @structs-in-progress qualified))
        (throw (ex-info (str "Unknown struct type: " (pr-str qualified))
                        {:type qualified :namespace referring-namespace})))
      qualified)
    (or (when referring-namespace
          (let [candidate (symbol (str referring-namespace) (name type))]
            (when (or (contains? @struct-registry candidate)
                      (contains? @structs-in-progress candidate))
              candidate)))
        (let [candidate (symbol core-namespace (name type))]
          (when (or (contains? @struct-registry candidate)
                    (contains? @structs-in-progress candidate))
            candidate))
        (throw (ex-info (str "Unknown struct type: " (pr-str type))
                        {:type type :namespace referring-namespace})))))

(defn resolve-type
  "Reads a written type in the namespace of the reference and turns a struct
  name into its canonical, namespaced symbol and a generic struct into its
  canonical instantiation [Name resolved-type-arg ...]. A scalar or a
  malformed type is returned as written so the caller validates it itself; an
  unknown struct name is an error."
  [referring-namespace type]
  (cond
    (contains? scalar-types type) type
    (= :void type) :void
    (symbol? type) (resolve-struct-name referring-namespace type)
    (and (vector? type) (seq type) (= :* (peek type)))
    (let [elements (vec (butlast type))
          pointee (resolve-type referring-namespace
                                (if (= 1 (count elements))
                                  (first elements)
                                  elements))]
      (when (= :void pointee)
        (throw (ex-info "A pointer cannot point at :void; use :ptr"
                        {:type type})))
      [pointee :*])
    (and (vector? type) (seq type) (symbol? (first type)))
    (let [qualified (resolve-struct-name referring-namespace (first type))
          declaration (declaration-for-name qualified)
          arguments (mapv #(resolve-type referring-namespace %) (rest type))
          parameters (:type-parameters declaration)]
      (when-not (= (count parameters) (count arguments))
        (throw (ex-info (str "The struct " (pr-str qualified) " takes "
                             (count parameters) " type arguments, got "
                             (count arguments))
                        {:type type
                         :type-parameters parameters
                         :type-arguments arguments})))
      (if (empty? arguments)
        qualified
        (into [qualified] arguments)))
    :else type))

(deftest test-normalize-type
  (testing "scalars and :void are already normalized"
    (is (= :i64 (normalize-type :i64)))
    (is (= :ptr (normalize-type :ptr)))
    (is (= :void (normalize-type :void))))
  (testing "a struct name is left as written"
    (is (= 'my.ns/Person (normalize-type 'my.ns/Person))))
  (testing "an instantiation normalizes its type arguments"
    (is (= ['my.ns/Slice [[:i64 :*] :*]]
           (normalize-type ['my.ns/Slice [:i64 :* :*]]))))
  (testing "a typed pointer is a two element vector"
    (is (= [:f32 :*] (normalize-type [:f32 :*]))))
  (testing "a trailing run of :* nests inside out"
    (is (= [[:i64 :*] :*] (normalize-type [:i64 :* :*])))
    (is (= [[:i64 :*] :*] (normalize-type [[:i64 :*] :*]))))
  (testing "normalization is idempotent"
    (is (= (normalize-type [:f32 :* :*])
           (normalize-type (normalize-type [:f32 :* :*])))))
  (testing "an unknown or malformed type is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported clodin type"
                          (normalize-type :i8)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported clodin type"
                          (normalize-type [:i64 10])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot point at :void"
                          (normalize-type [:void :*])))))

(deftest test-resolve-type
  (let [person 'clodin.types-test/Person
        slice 'clodin.types-test/Slice]
    (try
      (begin-struct! person [])
      (register-struct! person [] [[:age :i32]])
      (begin-struct! slice [:T])
      (register-struct! slice [:T] [[:pointer [:T :*]] [:length :i64]])
      (testing "an unqualified name resolves to the referring namespace"
        (is (= person (resolve-type "clodin.types-test" 'Person))))
      (testing "a qualified name is used as written"
        (is (= person (resolve-type "other.ns" person))))
      (testing "a pointer resolves its pointee"
        (is (= [person :*] (resolve-type "clodin.types-test" ['Person :*])))
        (is (= [[person :*] :*]
               (resolve-type "clodin.types-test" ['Person :* :*]))))
      (testing "an instantiation resolves its arguments"
        (is (= [slice :i32]
               (resolve-type "clodin.types-test" ['Slice :i32])))
        (is (= [slice [person :*]]
               (resolve-type "clodin.types-test" ['Slice ['Person :*]]))))
      (testing "a generic struct needs its type arguments"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"takes 1 type argument"
                              (resolve-type "clodin.types-test" ['Slice])))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"takes 0 type arguments"
                              (resolve-type "clodin.types-test"
                                            ['Person :i64]))))
      (testing "an unknown struct name is an error"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown struct type"
                              (resolve-type "other.ns" 'Person))))
      (finally
        (swap! struct-registry dissoc person slice)
        (swap! struct-instances dissoc person)
        (swap! struct-instances dissoc [slice :i32])
        (abandon-struct! person)
        (abandon-struct! slice)))))

;;; ---------------------------------------------------------------------------
;;; Value types, layout facts and names
;;; ---------------------------------------------------------------------------

(defn value-type?
  "True when a value may have the type: a scalar, any pointer or a struct.
  :void is not a value type."
  [type]
  (or (contains? scalar-types type)
      (typed-pointer? type)
      (struct-type? type)))

(deftest test-value-type
  (is (value-type? :i64))
  (is (value-type? :ptr))
  (is (value-type? [:f32 :*]))
  (is (not (value-type? :void)))
  (is (not (value-type? :i8))))

(defn pointee-type
  "The element type of a typed pointer. An untyped :ptr has none, so it throws
  and the caller says what to cast to."
  [type]
  (if (typed-pointer? type)
    (first type)
    (throw (ex-info (str "A " (pr-str type) " is not a typed pointer;"
                         " cast an untyped :ptr to [T :*] first")
                    {:type type}))))

(deftest test-pointee-type
  (is (= :i64 (pointee-type [:i64 :*])))
  (is (= [:f32 :*] (pointee-type [[:f32 :*] :*])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a typed pointer"
                        (pointee-type :ptr))))

(defn type-size
  "The size in bytes of one value of the type. A pointer is one word on every
  supported target, so a typed pointer has the same size as :ptr. A struct
  size follows its C-compatible layout, per instantiation for a generic one."
  [type]
  (let [type (normalize-type type)]
    (cond
      (pointer? type) 8
      (or (symbol? type) (struct-type? type)) (:size (struct-instance type))
      :else
      (case type
        :boolean 1
        :i32 4
        :f32 4
        :i64 8
        :f64 8
        (throw (ex-info (str "The type " (pr-str type) " has no size")
                        {:type type}))))))

(defn type-alignment
  "The natural alignment in bytes of the type. Every type the compiler has is
  an aligned scalar, a pointer or a struct of those, so a scalar or a pointer
  alignment equals its size."
  [type]
  (let [type (normalize-type type)]
    (cond
      (pointer? type) 8
      (or (symbol? type) (struct-type? type))
      (:alignment (struct-instance type))
      :else
      (case type
        :boolean 1
        :i32 4
        :f32 4
        :i64 8
        :f64 8
        (throw (ex-info (str "The type " (pr-str type) " has no alignment")
                        {:type type}))))))

(deftest test-type-size
  (testing "scalars have their natural size"
    (is (= 1 (type-size :boolean)))
    (is (= 4 (type-size :i32)))
    (is (= 4 (type-size :f32)))
    (is (= 8 (type-size :i64)))
    (is (= 8 (type-size :f64))))
  (testing "every pointer is one word"
    (is (= 8 (type-size :ptr)))
    (is (= 8 (type-size [:i64 :*])))
    (is (= 8 (type-size [[:f32 :*] :*]))))
  (testing "the alignment of a scalar or a pointer is its size"
    (is (= 1 (type-alignment :boolean)))
    (is (= 4 (type-alignment :f32)))
    (is (= 8 (type-alignment [:i64 :*]))))
  (testing ":void has no size"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"has no size"
                          (type-size :void))))
  (testing "an unknown struct type has no size"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown struct type"
                          (type-size 'clodin.types-test/Missing)))))

(deftest test-struct-layout
  (testing "fields are laid out in order with C padding"
    (let [padded 'clodin.types-test/Padded
          mixed 'clodin.types-test/Mixed]
      (try
        (begin-struct! padded [])
        (register-struct! padded [] [[:small :boolean] [:big :i64]])
        (is (= 16 (type-size padded)))
        (is (= 8 (type-alignment padded)))
        (is (= 1 (field-index padded :big)))
        (is (= :i64 (field-type padded :big)))

        (begin-struct! mixed [])
        (register-struct! mixed [] [[:first :i32] [:second :i64] [:third :i32]])
        (is (= 24 (type-size mixed)))
        (is (= 8 (type-alignment mixed)))
        (is (= [:second :i64] (nth (struct-fields mixed) 1)))

        (testing "the field order is the layout order"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"has no field"
                                (field-index mixed :fourth))))
        (finally
          (swap! struct-registry dissoc padded mixed)
          (swap! struct-instances dissoc padded mixed)
          (abandon-struct! padded)
          (abandon-struct! mixed))))))

(deftest test-generic-struct
  (let [pair 'clodin.types-test/Pair
        node 'clodin.types-test/GenericNode]
    (try
      (begin-struct! pair [:A :B])
      (register-struct! pair [:A :B] [[:first :A] [:second :B]])
      (let [integer-pair [pair :i64 :i32]
            float-pair [pair :f32 :f64]]
        (testing "each instantiation has its own layout"
          (is (= 16 (type-size integer-pair)))
          (is (= 8 (type-alignment integer-pair)))
          (is (= 16 (type-size float-pair)))
          (is (= 8 (type-alignment float-pair)))
          (is (= [:first :i64 :second :i32]
                 (vec (mapcat identity (struct-fields integer-pair)))))
          (is (= :f64 (field-type float-pair :second))))
        (testing "the declaration itself has no layout"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"takes 2 type arguments"
                                (type-size pair))))
        (testing "instantiation is cached"
          (is (identical? (struct-fields integer-pair)
                          (struct-fields integer-pair)))))

      (begin-struct! node [:T])
      (register-struct! node [:T] [[:value :T] [:next [[node :T] :*]]])
      (testing "a generic struct may refer to itself through a pointer"
        (is (= 16 (type-size [node :i64])))
        (is (= [[node :i64] :*] (field-type [node :i64] :next))))
      (finally
        (swap! struct-registry dissoc pair node)
        (swap! struct-instances dissoc
               pair [pair :i64 :i32] [pair :f32 :f64] [node :i64])
        (abandon-struct! pair)
        (abandon-struct! node)))))

(deftest test-self-referential-struct
  (let [node 'clodin.types-test/Node]
    (try
      (begin-struct! node [])
      (register-struct! node [] [[:value :i64] [:next [node :*]]])
      (is (= 16 (type-size node)))
      (is (= 8 (type-alignment node)))
      (is (= [node :*] (field-type node :next)))
      (finally
        (swap! struct-registry dissoc node)
        (swap! struct-instances dissoc node)
        (abandon-struct! node))))

  (testing "a struct cannot contain itself by value"
    (let [recursive 'clodin.types-test/Recursive]
      (try
        (begin-struct! recursive [])
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"contains itself by value"
                              (register-struct! recursive []
                                                [[:self recursive]])))
        (finally
          (swap! struct-registry dissoc recursive)
          (swap! struct-instances dissoc recursive)
          (abandon-struct! recursive))))))

(defn type-text
  "A short stable text form for the type, used in a native symbol suffix and a
  registry key. A typed pointer appends -ptr to its pointee, so [:f32 :*] is
  f32-ptr and [[:i64 :*] :*] is i64-ptr-ptr. An instantiation joins its name to
  each argument, and a struct keeps its namespace with dots turned into dashes
  so the native symbol stays a single symbol name."
  [type]
  (let [type (normalize-type type)]
    (cond
      (typed-pointer? type) (str (type-text (pointee-type type)) "-ptr")
      (symbol? type) (if-let [type-namespace (namespace type)]
                       (str (string/replace type-namespace "." "-")
                            "-" (name type))
                       (name type))
      (struct-type? type) (str (type-text (first type)) "-"
                               (string/join "-" (mapv type-text (rest type))))
      :else (name type))))

(deftest test-type-text
  (is (= "i64" (type-text :i64)))
  (is (= "ptr" (type-text :ptr)))
  (is (= "f32-ptr" (type-text [:f32 :*])))
  (is (= "i64-ptr-ptr" (type-text [:i64 :* :*])))
  (is (= "my-ns-Person" (type-text 'my.ns/Person)))
  (let [slice 'clodin.types-test/Slice]
    (try
      (begin-struct! slice [:T])
      (register-struct! slice [:T] [[:pointer [:T :*]] [:length :i64]])
      (is (= "clodin-types-test-Slice-i64" (type-text [slice :i64])))
      (is (= "clodin-types-test-Slice-clodin-types-test-Person-ptr"
             (type-text [slice ['clodin.types-test/Person :*]])))
      (finally
        (swap! struct-registry dissoc slice)
        (swap! struct-instances dissoc [slice :i64])
        (abandon-struct! slice)))))

(defn slice-element-type
  "The element type of a slice: a struct with a :pointer field of a typed
  pointer and a :length field of :i64. Returns nil when type is not such a
  struct, so the caller can report what it expected."
  [type]
  (when (struct-type? type)
    (let [fields (struct-fields type)
          pointer-type (some (fn [[field field-type]]
                               (when (= field :pointer) field-type))
                             fields)
          length-type (some (fn [[field field-type]]
                              (when (= field :length) field-type))
                            fields)]
      (when (and (typed-pointer? pointer-type) (= :i64 length-type))
        (pointee-type pointer-type)))))

(deftest test-slice-element-type
  (let [slice 'clodin.types-test/Slice]
    (try
      (begin-struct! slice [:T])
      (register-struct! slice [:T] [[:pointer [:T :*]] [:length :i64]])
      (is (= :f32 (slice-element-type [slice :f32])))
      (is (= ['clodin.types-test/Person :*]
             (slice-element-type [slice ['clodin.types-test/Person :*]])))
      (is (nil? (slice-element-type :i64)))
      (is (nil? (slice-element-type [:i64 :*])))
      (finally
        (swap! struct-registry dissoc slice)
        (swap! struct-instances dissoc [slice :f32])
        (abandon-struct! slice)))))

(defn boundary-type?
  "True when a value of the type can cross a JVM downcall today. A struct
  value cannot, because panama needs a struct layout for it; a pointer to a
  struct is just an address."
  [type]
  (or (nil? type)
      (= :void type)
      (contains? scalar-types type)
      (typed-pointer? type)))

(defn boundary-signature?
  "True when every parameter and the return type can cross a JVM downcall."
  [param-types return-type]
  (and (every? boundary-type? param-types)
       (boundary-type? return-type)))

(deftest test-boundary-signature
  (is (boundary-signature? [:i64 :ptr [:f32 :*]] :f64))
  (is (boundary-signature? [] nil))
  (is (not (boundary-signature? [:i64] 'my.ns/Person)))
  (is (not (boundary-signature? ['my.ns/Person] nil))))
