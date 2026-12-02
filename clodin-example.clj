;; The namespace clodin contains the clojure macros and functions to define
;; clodin procedures and globals etc. It is also the namespace for
;; built in clodin procedures that can be called from user code.
(ns clodin-example
  (:require [clodin :refer :all]))

;; this is the hello world.
(procedure main []
  (println "Hello, world!"))

;; scalar types are expressed as keywords
:i64 ;; a 64 bit integer
:f64 ;; a 64 bit floating point number
:boolean ;; an eight bit integer that can be either 1 or 0
:void ;; void means "no value"
:pointer ;; an untyped pointer

;; procedures return the value of the last expression. println does
;; not return a value so main's return type is :void above.

;; integer literals default to :i64, so this procedures return type
;; is :i64
(procedure a-sum []
  (+ 1 2))

;; if the last expression returns a value, but you don't want your
;; procedure to return a value, you can add an explicit :void return
;; type. This is a useless procedure:
(procedure a-sum [] :void
  (+ 1 2))

;; procedure argument types come after the argument symbol
(procedure sum [x :i64 y :64]
  (+ x y))

(variable the-number :i64 42)

;; buffer-set get's element size from (size-of :T)
(procedure buffer-set [pointer [:T :*] index :i64 value :T]
  (store (pointer-add pointer
                      (* index (size-of :T)))
         value))

(comment
  ;; pointer syntax
  [:i64 :*] ;; pointer to i64
  [:i64 :* :*] ;; pointer to a pointer to i64<J

  [[:i64 10] :*] ;; pointer to a slice of lenght 10
  [[:i64 10] :* :*] ;; pointer to a pointer to a i64 slice of lenght 10
  [Person :*] ;; pointer to a struct of type Person
  [Person 10] ;; a slice of 10 person structs
  [[Person 10] :*] ;; pointer to a slice of 10 person structs

  [[DynamicArray :T] :*] ;; pointer to a generic struct of type DynamicArray
  [[DynamicArray Person] :*] ;; pointer to a specialized generic struct

  ;; pointer to a procedure that takes and returns :i64
  [[procedure [number :i64] :i64] :*]

  ;; nil can be stored to pointer of any type
  ;; malloc returns untyped :pointer that must be cased to a typed pointer
  (let [pointer [:i64 :*] nil]
    (set pointer (cast (malloc (* 5 (size-of :i64)))
                       [:i64 :*]))
    (buffer-set pointer 0 42))

  ;; initializing [:i32 :*] pointer is a compile time type error
  (let [pointer [:i32 :*] (cast (malloc (* 5 (size-of :i64)))
                                [:i64 :*])])

  ;; initializing [:i32 :*] pointer with untyped :pointer pointer is a compile time type error
  (let [pointer [:i32 :*] (malloc (* 5 (size-of :i64)))])

  ;; number literals are automatically cast to the expected type
  (let [pointer :i8 200])

  )

;; to get a pointer to a variable use the "pointer" form.

(procedure bump-it-up [number [:64 :*]]
  (store number
         (+ 1 (load number))))
(comment
  (let [number :i64 41]
    (bump-it-up (pointer number))
    number))


(procedure fill-buffer-i64 [pointer [:i64 :*] value :i64 count :i64]
  (let [index :i64 0]
    (while (< index count)
      (buffer-set pointer index value)
      (set index (+ index 1)))))

;; inferred type parameters are keywords that start with upper case
;; letter.  Built in types are keywords that start with a lower case
;; letter. User defined types are symbols that start with upper case
;; letter.
(procedure fill-buffer [pointer [:T :*] value :T count :i64]
  (let [index :i64 0]
    (while (< index count)
      (buffer-set pointer index value)
      (set index (+ index 1)))))

;; the slice length is the template parameter :N. slice-length gives
;; the length at compile time. slice-set checks that index is less
;; than length. Accessing slice with two large index throws a runtime
;; exception.
(procedure fill-slice-i64 [slice [:i64 :N] value :i64]
  (let [index :i64 0]
    (while (< index (slice-length slice))
      (slice-set slice index value)
      (set index (+ index 1)))
    slice))


(comment
  ;; slice types have fixed size at compile time. At runtime they are
  ;; bare pointers.
  (let [slice [:i64 10] :zeroed] ;; zero initialized slice
    (fill-slice-i64 slice 42))

  (let [slice [:i64 10] :uninitialized] ;; uninitialized slice
    (fill-slice-i64 slice 42))

  ;; slice literals
  [:i64 [1 2 3]]
  [:i64 500 :zeroed]
  [:i64 500 :uninitialized]

  (let [slice [:i64 3] [:i64 [1 2 3]]]
    (slice-get slice 1))

  ;; this mismatch in type length 6 and literal length 3 throws an
  ;; exception
  (let [slice [:i64 6] [:i64 [1 2 3]]])

  )

;; composite types are symbols, because they have a definition in
;; the source code and they are represented as vars with the source
;; code file and line in the metadata

(struct [DynamicArray :T]
  :pointer [:T :*]
  :length :i64
  :capacity :i64)

;; in clojure DynamicArrray is a var that contains:

{:name "DynamicArray"
 :type-variables [:T]
 :fields [:pointer [:T :*]
          :length :i64
          :capacity :i64]}

(procedure dynamic-array-set [dynamic-array [DynamicArray :T]
                              index :i64
                              value :T]
  (when (< index (:length dynamic-array))
    (buffer-set (:pointer dynamic-array) index value)))

(struct [Slice :T]
  :pointer [:T :*]
  :length :i64)

;; types can be given new names with the "alias" form
(alias String [Slice :i8])

(comment
  ;; string literals compile to String structs
  (:length "Hello") ;; evaluates to 5

  ;; this turns String struct into a null terminated c string by
  ;; copying the string and adding the terimnating null.
  ;; the c-string is stack allocated
  (clodin.core/to-c-string "Hello")

  )

(struct Person
  :name String
  :age :i8)


(macro set-fields [struct & field-value-pairs]
       (assert (< (count field-value-pairs)))

       )

(comment

  ;; set-fields sets one or more struct filelds and returns the struct
  ;; all of these return 10
  (:age (let [person [Person :zeroed]]
          (set-fields person :age 10)
          (set-fields person :name "Jack")))

  (:age (let [person [Person :zeroed]]
          (set-fields person
                      :name "Jack"
                      :age 10)))

  (:age (set-fields [Person :zeroed]
                    :name "Jack"
                    :age 10))

  ;; "pointer" creates a pointer to a variable. set-fields mutates the
  ;; pointee and returns the pointer
  (let [person Person :zeroed
        person-pointer [Person :*] (pointer person)]
    (set-fields person-pointer :name "Jack")
    (set-fields person-pointer :age 10))

  )

;; this creates person struct in the stack. Assoc calls mutate it and
;; finally it is copied to the caller as a retrun value
(procedure create-person [name String age :i8]
  (let [person [Person :zeroed]]
    (set-fields person :name name)
    (set-fields person :age age)))

;; this mutates the pointee and returns the pointer
(procedure set-person-name [person-pointer [Person :*]]
  (set-fields person-pointer :name "Jack"))

(comment
  ;; struct literals
  [Person {:name "Jack"
           :age 50}]
  [Person :zeroed]
  [Person :uninitialized]

  ;; uninitialized fields in a struct literal are zero initialized
  ;; this returns 0
  (let [jack Person [Person {:name "Jack"}]]
    (:age jack))

  )

;; overloading procedures

(struct [DynamicArray :T]
  :pointer [:T :*]
  :length :i64
  :capacity :i64)

(procedure update [pointer [:T :*]
                   a-procedure [procedure [value :T] :T]]
  (store pointer
         (a-procedure (load pointer))))

(procedure update [slice [Slice [:T]]
                   index :i64
                   a-procedure [procedure [value :T] :T]]
  (set slice index
       (a-procedure (get sclice index))))

(procedure map! [array [DynamicArray :T]
                 a-procedure [procedure [value :T] :T]]
  (let [index :i64 0]
    (while (< index (:length array))
      (dynamic-array/set array
                         index
                         (a-procedure (dynamic-array/get array
                                                         index))))))

;; ------- SHAPES --------

;; These procedure overloads duplicate each other since the collection
;; type is a struct with :pointer and :length fields in both
;; cases.

;; Fixed-arrays behave like structs at compile time, even though they
;; are bare pointers at runtime. That is why the code that operates on
;; them can have the same structure as code that operates on structs.

(procedure set [slice [Slice [:T]]
                index :i64
                value :T]
  (assert (< index (:length slice)))
  (store (pointer-add (:pointer slice)
                      (* index (size-of :T)))
         value))

(procedure set [fixed-array [:T :N]
                index :i64
                value :T]
  (assert (< index (:length slice)))
  (store (pointer-add (:pointer fixed-array)
                      (* index (size-of :T)))
         value))

;; Shape is for structs what interfaces are for classes in object
;; oriented programming. It defines what fields should exist in a
;; struct for it to have the shape.  Procedures can be defined for
;; shapes and the compiler can then generate implementations for each
;; procedure/struct combination used in the code.

;; The above set procedure overloads for slices and fixed-arrays can
;; be replaced with a single definition that uses SliceShape. It works
;; also for DynamicArray.

(shape [SliceShape [:T]]
  :pointer [:T :*]
  :length :i64)

(procedure set [slice-shape [SliceShape [:T]]
                index :i64
                value :T]
  (assert (< index (:length slice-shape)))
  (store (pointer-add (:pointer slice-shape)
                      (* index (size-of :T)))
         value))

(procedure get [slice-shape [SliceShape [:T]]
                index :i64]
  (assert (< index (:length slice-shape)))
  (load (pointer-add (:pointer slice-shape)
                     (* index (size-of :T)))))

;; ------- INTERFACES --------

;; Interfaces define what procedurs should be defined for a set of
;; types to conform to an interface. In contrast to interfaces in
;; object oriented languages, there can be many type parameters and
;; they can be used at any positions in the procedure argument lists.

(interface [IndexableCollection :Collection :Value]
  (set [indexable-collection :Collection
        index :i64
        value :Value]
       :Void)

  (get [indexable-collection :Collection
        index :i64]
       :Value))

(procedure update [indexable-collection [IndexableCollection :Collection :T]
                   index :i64]
  (set indexable-collection index
       (a-procedure (get indexable-collection index))))


(interface [Conversion :From :To]
  (convert [from :From] :To))

(procedure convert [float :i64] :f64
  ;; TODO
  )

;; When interface has multiple type paramters a type may conform to
;; one or more of those. In this procedure, the elements in the "from"
;; collection have to conform to only the :From parameter in
;; Conversion inteface.

(procedure convert-all [from [IndexableCollection [Conversion :From]]
                        to [IndexableCollection [Conversion :To]]]
  (assert (<= (:length from)
              (:length to)))
  (let [index :i64 0]
    (while (< index (:length from))
      (set to index
           (convert (get from index))))))

(comment
  (let [from [:i64 [1 2 3]]
        to [:f64 :zeroed]]
    (convert-all from to)
    to)
  )

;; field names as runctions and interfaces for structs

(interface [SliceInterface [:Struct :T]]
  (:pointer [struct :Struct]
            [:T :*])

  (:length [struct :Struct]
           :i64))

;; since fields take only one parameter the parameter for field names can be omitted
(interface [SliceInterface [:T]]
  (:pointer [:T :*])
  (:length :i64))
