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
  The canonical form of a struct type carries its namespace, so Position in
  namespace my.ns is my.ns/Position. resolve-type turns a written type into
  that canonical form, because only it knows the namespace the reference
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
;;; struct-registry maps a canonical struct type symbol, such as
;;; my.ns/Position, to {:namespace ... :name ... :qualified ...
;;; :fields [[field-keyword type] ...] :size ... :alignment ...}.
;;;
;;; structs-in-progress holds the structs whose fields are being resolved, so
;;; a self-referential pointer field can name its own struct before the layout
;;; exists. A value field of the struct being defined is not in the registry
;;; and is refused by type-size.
;;; ---------------------------------------------------------------------------

(defonce struct-registry (atom {}))

(defonce structs-in-progress (atom #{}))

(declare type-size type-alignment type-text)

(defn struct-name-form?
  "True when form is written as a struct name: a symbol whose name starts with
  an upper-case letter. That convention is what keeps a type and a variable
  apart in the places where either could appear."
  [form]
  (and (symbol? form)
       (let [text (name form)]
         (and (seq text) (Character/isUpperCase ^char (first text))))))

(defn struct-type?
  "True when type is a registered struct type. Only the canonical, namespaced
  symbol is registered, so resolve-type has to run first."
  [type]
  (and (symbol? type) (contains? @struct-registry type)))

(defn begin-struct!
  "Marks the canonical struct type as being defined, so its own pointer fields
  can name it. Pair with register-struct! or abandon-struct!."
  [qualified]
  (swap! structs-in-progress conj qualified)
  qualified)

(defn abandon-struct!
  "Forgets a struct that was being defined and failed to register."
  [qualified]
  (swap! structs-in-progress disj qualified)
  nil)

(defn- struct-description
  "The registry entry for a canonical struct type, or an error that says
  whether the struct is unknown or still being defined."
  [type]
  (or (get @struct-registry type)
      (if (contains? @structs-in-progress type)
        (throw (ex-info (str "The struct " (type-text type)
                             " is still being defined; a struct cannot contain"
                             " itself by value")
                        {:type type}))
        (throw (ex-info (str "Unknown struct type: " (pr-str type))
                        {:type type})))))

(defn struct-fields
  "The fields of a struct type as [field-keyword type] pairs in declaration
  order."
  [type]
  (:fields (struct-description type)))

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

(defn register-struct!
  "Registers a canonical struct type whose field types are already resolved,
  and returns its registry entry.

  A redefinition with the same fields is a no-op. A redefinition with other
  fields is refused, because procedures already emitted against the old layout
  would keep it; change a struct in a fresh session instead."
  [qualified fields]
  (when-not (and (symbol? qualified) (namespace qualified))
    (throw (ex-info (str "A struct type must be a namespaced symbol, got "
                         (pr-str qualified))
                    {:type qualified})))
  (let [existing (get @struct-registry qualified)]
    (when (and existing (not= (:fields existing) (vec fields)))
      (throw (ex-info (str "The struct " (type-text qualified)
                           " is already defined with different fields;"
                           " changing a layout needs a fresh session and a"
                           " redefinition of the code that uses it")
                      {:type qualified
                       :fields (:fields existing)
                       :new-fields (vec fields)})))
    (let [layout (struct-layout (map second fields))
          entry {:namespace (namespace qualified)
                 :name (name qualified)
                 :qualified qualified
                 :fields (vec fields)
                 :size (:size layout)
                 :alignment (:alignment layout)}]
      (swap! struct-registry assoc qualified entry)
      (swap! structs-in-progress disj qualified)
      entry)))

;;; ---------------------------------------------------------------------------
;;; Type predicates and normalization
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

(defn normalize-type
  "Reads a written type into its canonical shape. A trailing run of :* makes a
  pointer, so [:f32 :* :*] becomes [[:f32 :*] :*] and nested pointers are
  always two-element vectors. A symbol is a struct name and is left for
  resolve-type, which knows the referring namespace. Normalizing an already
  normalized type returns it unchanged."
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

(defn- resolve-struct-type
  "The canonical struct type symbol a written struct name refers to. An
  unqualified name resolves to the referring namespace first, then to
  clodin.core, like a procedure reference."
  [referring-namespace type]
  (let [qualified (if-let [type-namespace (namespace type)]
                    (symbol type-namespace (name type))
                    (or (when referring-namespace
                          (let [candidate (symbol (str referring-namespace)
                                                  (name type))]
                            (when (or (contains? @struct-registry candidate)
                                      (contains? @structs-in-progress candidate))
                              candidate)))
                        (let [candidate (symbol core-namespace (name type))]
                          (when (or (contains? @struct-registry candidate)
                                    (contains? @structs-in-progress candidate))
                            candidate))
                        (throw (ex-info (str "Unknown struct type: "
                                             (pr-str type))
                                        {:type type
                                         :namespace referring-namespace}))))]
    (when-not (or (contains? @struct-registry qualified)
                  (contains? @structs-in-progress qualified))
      (throw (ex-info (str "Unknown struct type: " (pr-str qualified))
                      {:type qualified :namespace referring-namespace})))
    qualified))

(defn resolve-type
  "Reads a written type in the namespace of the reference and turns a struct
  name into its canonical, namespaced symbol. A scalar or a malformed type is
  returned as written so the caller validates it itself; an unknown struct
  name is an error."
  [referring-namespace type]
  (cond
    (contains? scalar-types type) type
    (= :void type) :void
    (symbol? type) (resolve-struct-type referring-namespace type)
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
    :else type))

(deftest test-normalize-type
  (testing "scalars and :void are already normalized"
    (is (= :i64 (normalize-type :i64)))
    (is (= :ptr (normalize-type :ptr)))
    (is (= :void (normalize-type :void))))
  (testing "a struct name is left as written"
    (is (= 'my.ns/Person (normalize-type 'my.ns/Person))))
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
  (let [person 'clodin.types-test/Person]
    (try
      (begin-struct! person)
      (register-struct! person [[:age :i32]])
      (testing "an unqualified name resolves to the referring namespace"
        (is (= person (resolve-type "clodin.types-test" 'Person))))
      (testing "a qualified name is used as written"
        (is (= person (resolve-type "other.ns" person))))
      (testing "a pointer resolves its pointee"
        (is (= [person :*] (resolve-type "clodin.types-test" ['Person :*])))
        (is (= [[person :*] :*]
               (resolve-type "clodin.types-test" ['Person :* :*]))))
      (testing "an unknown struct name is an error"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown struct type"
                              (resolve-type "other.ns" 'Person))))
      (finally
        (swap! struct-registry dissoc person)
        (abandon-struct! person)))))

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
  size follows its C-compatible layout."
  [type]
  (let [type (normalize-type type)]
    (cond
      (pointer? type) 8
      (symbol? type) (:size (struct-description type))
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
      (symbol? type) (:alignment (struct-description type))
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
        (begin-struct! padded)
        (register-struct! padded [[:small :boolean] [:big :i64]])
        (is (= 16 (type-size padded)))
        (is (= 8 (type-alignment padded)))
        (is (= 1 (field-index padded :big)))
        (is (= :i64 (field-type padded :big)))

        (begin-struct! mixed)
        (register-struct! mixed [[:first :i32] [:second :i64] [:third :i32]])
        (is (= 24 (type-size mixed)))
        (is (= 8 (type-alignment mixed)))
        (is (= [:second :i64] (nth (struct-fields mixed) 1)))

        (testing "the field order is the layout order"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"has no field"
                                (field-index mixed :fourth))))
        (finally
          (swap! struct-registry dissoc padded)
          (abandon-struct! padded)
          (swap! struct-registry dissoc mixed)
          (abandon-struct! mixed))))))

(deftest test-self-referential-struct
  (let [node 'clodin.types-test/Node]
    (try
      (begin-struct! node)
      (register-struct! node [[:value :i64] [:next [node :*]]])
      (is (= 16 (type-size node)))
      (is (= 8 (type-alignment node)))
      (is (= [node :*] (field-type node :next)))
      (finally
        (swap! struct-registry dissoc node)
        (abandon-struct! node))))

  (testing "a struct cannot contain itself by value"
    (let [recursive 'clodin.types-test/Recursive]
      (try
        (begin-struct! recursive)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"cannot contain itself by value"
                              (register-struct! recursive [[:self recursive]])))
        (finally
          (swap! struct-registry dissoc recursive)
          (abandon-struct! recursive))))))

(defn type-text
  "A short stable text form for the type, used in a native symbol suffix and a
  registry key. A typed pointer appends -ptr to its pointee, so [:f32 :*] is
  f32-ptr and [[:i64 :*] :*] is i64-ptr-ptr. A struct keeps its namespace,
  with dots turned into dashes so the native symbol stays a single symbol
  name."
  [type]
  (let [type (normalize-type type)]
    (cond
      (typed-pointer? type) (str (type-text (pointee-type type)) "-ptr")
      (symbol? type) (if-let [type-namespace (namespace type)]
                       (str (string/replace type-namespace "." "-")
                            "-" (name type))
                       (name type))
      :else (name type))))

(deftest test-type-text
  (is (= "i64" (type-text :i64)))
  (is (= "ptr" (type-text :ptr)))
  (is (= "f32-ptr" (type-text [:f32 :*])))
  (is (= "i64-ptr-ptr" (type-text [:i64 :* :*])))
  (is (= "my-ns-Person" (type-text 'my.ns/Person))))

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
