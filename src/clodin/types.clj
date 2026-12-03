(ns clodin.types
  "The clodin type model.

  A value type is one of the scalar keywords :boolean, :i64, :i32, :f64, :f32
  and :ptr, or a typed pointer. :ptr is the untyped pointer, which is what a C
  function or the host hands over; it carries no element type, so it has to be
  cast to a typed pointer before it can be dereferenced. A typed pointer is
  written [T :*], and a trailing run of :* is read inside out, so [T :* :*] is
  [[T :*] :*]. LLVM pointers are opaque, so a typed pointer and :ptr are the
  same machine word; the pointee is a compiler fact that types the accesses
  and is not carried into the generated code.

  :void is a return type only: it is not a value type, never a parameter,
  local, pointee or buffer element.

  This namespace also owns the layout facts derived from a type (size,
  alignment and the one-byte element size a buffer index is scaled by) and the
  readable text used in native symbol names and error messages. It is pure
  data so that the compiler, the globals store and the base library can share
  one rule instead of three."
  (:require [clojure.test :refer [deftest is testing]]))

(def scalar-types
  "The scalar value types. :ptr is the untyped pointer."
  #{:boolean :i64 :i32 :f64 :f32 :ptr})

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
  "Reads a written type into its canonical form. A trailing run of :* makes a
  pointer, so [:f32 :* :*] becomes [[:f32 :*] :*] and nested pointers are
  always two-element vectors. Normalizing an already normalized type returns
  it unchanged."
  [type]
  (cond
    (contains? scalar-types type) type
    (= :void type) :void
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
  all. A caller that validates types itself can then report the error in
  its own words instead of propagating the generic one."
  [type]
  (try
    (normalize-type type)
    (catch clojure.lang.ExceptionInfo _error type)))

(deftest test-normalize-type
  (testing "scalars and :void are already normalized"
    (is (= :i64 (normalize-type :i64)))
    (is (= :ptr (normalize-type :ptr)))
    (is (= :void (normalize-type :void))))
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

(defn value-type?
  "True when a value may have the type: a scalar or any pointer. :void is not
  a value type."
  [type]
  (or (contains? scalar-types type) (typed-pointer? type)))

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
  supported target, so a typed pointer has the same size as :ptr."
  [type]
  (let [type (normalize-type type)]
    (cond
      (pointer? type) 8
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
  "The natural alignment in bytes of the type. Every type the compiler has so
  far is an aligned scalar or a pointer, so this equals the size."
  [type]
  (type-size type))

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
                          (type-size :void)))))

(defn type-text
  "A short stable text form for the type, used in a native symbol suffix and a
  registry key. A typed pointer appends -ptr to its pointee, so [:f32 :*] is
  f32-ptr and [[:i64 :*] :*] is i64-ptr-ptr."
  [type]
  (let [type (normalize-type type)]
    (if (typed-pointer? type)
      (str (type-text (pointee-type type)) "-ptr")
      (name type))))

(deftest test-type-text
  (is (= "i64" (type-text :i64)))
  (is (= "ptr" (type-text :ptr)))
  (is (= "f32-ptr" (type-text [:f32 :*])))
  (is (= "i64-ptr-ptr" (type-text [:i64 :* :*]))))
