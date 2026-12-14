(ns clodin.compiler
  "A low level odin-like language hosted in clojure.

  Clodin source code is written as clojure data structures. The defproc
  macro type-checks a procedure, generates its LLVM IR through the LLVM C
  API (clodin.llvm-api) and serialises the finished module to in-memory
  bitcode. The bitcode is stored in the registry. When a procedure is
  first called the whole module (all registered procedures, linked from
  their stored bitcode) is compiled in-process with LLVM's ORC/LLJIT JIT
  and the wrappers downcall into it through panama. Nothing is written to
  disk and no clang process is involved.

  Native procedures call each other with direct llvm calls inside the JIT
  module, so those calls never touch the jvm. The jvm is only involved at
  the boundary, when clojure code calls a native procedure.

  Untyped constant integers are treated as 64 bit integers. Booleans use the
  :boolean type: comparisons produce :boolean, true and false are :boolean
  literals, and :boolean can be used for locals, parameters, returns and
  buffer elements.

  There is no not= form: write (not (= a b)), which composes the not
  procedure with =.

  Pointers are the untyped :ptr or the typed [T :*]. A typed pointer carries
  its element type, so (load pointer) and (store pointer value) need no type
  argument and a mismatched access is caught at compile time. The type can
  still be written out, (load type pointer), for the untyped :ptr that a C
  function or the host hands over. (cast value type) is the explicit
  conversion between scalar and pointer types. (pointer-add pointer offset)
  keeps the pointer's type and counts bytes. (size-of type) and (align-of
  type) are compile-time :i64 constants. (trap) aborts the process and does
  not return.

  A typed pointer is indexed with (buffer-get pointer index) and
  (buffer-set pointer index value), where index counts elements and is
  scaled by the element size. Both are generic procedures in clodin.core, so
  a new element type instantiates one specialization; an untyped :ptr has no
  element type and must be cast to [T :*] first. Every pointer is the same
  opaque LLVM pointer type, so a typed pointer costs no instruction.

  A struct is declared with (struct Name :field type ...) and is a value type
  with a C-compatible layout: a field starts at the next offset that satisfies
  its alignment and the size is rounded up to the largest field alignment.
  (:field value) reads a field of a struct value or of a typed pointer to a
  struct, and (set-field place :field value) writes one field of a struct
  local, a pointer or a nested field. [Name {…}], [Name :zeroed] and
  [Name :uninitialized] build a struct value, where an unspecified field of
  the map form is zero. A struct name may take type parameters, so
  (struct [Slice :T] ...) is generic and a slice of f32 is [Slice :f32]. A
  struct value does not cross the JVM downcall boundary yet, so a procedure
  called from Clojure takes and returns pointers to structs; native calls pass
  struct values by value.

  (to-slice pointer length) builds the base-library [Slice T] view of a typed
  pointer and an :i64 length. slice-get and slice-set, macros in clodin.core,
  check an index against that length and trap outside it. The one-argument
  to-slice, which views a fixed array place, waits for fixed arrays.

  A procedure parameter or return pattern may mention a type parameter
  keyword, so (defproc fill-buffer [pointer [:T :*] value :T count :i64] ...)
  is a template. A call unifies the argument types with the patterns and
  instantiates one specialization per binding, shared by every call that binds
  the same types. A type parameter that only occurs in the return type is
  refused because it cannot be inferred, and a recursive generic call needs an
  explicit return type because inference has no base case. A name with
  concrete overloads resolves those first; a template is used when the name
  has no concrete overloads. buffer-get, buffer-set, slice-get and slice-set
  are generic procedures in clodin.core, so the base library specializes them
  per element type. Generic procedures are called from clodin code: their
  Clojure wrapper refuses, because the specialization is chosen by clodin
  types rather than by runtime Java values.

  External C functions are declared with extern, for example
  (extern printf [:ptr] :i32 :varargs). The JIT resolves the symbol from the
  host process, so libc functions are available without linking anything.
  An LLVM intrinsic is declared the same way, with the overloaded name LLVM
  uses: (extern llvm.minnum.f64 [:f64 :f64] :f64). LLVM lowers calls to it
  instead of resolving a host symbol. Clojure string literals compile to
  constant C strings and are passed as :ptr.

  Standalone executables are built with
  (build-executable! 'my.namespace {:output \"my-program\"}), which links the
  procedures defined in my.namespace and the namespaces they call, then hands
  the object file to the system C linker. One of those namespaces must define
  a procedure named main.

  Macros are defined with the macro form. A macro is a Clojure function run
  while clodin forms are expanded, before let elaboration and type
  inference. It receives unevaluated argument forms, may return a top-level
  (do ...) of definitions, and follows the same namespace rules as
  procedures. A macro and a procedure cannot share a qualified name.
  Redefining a macro re-expands and re-emits every dependent procedure.
  During expansion the macro environment carries ::expected-type and the
  visible local bindings, so a macro can adapt to the type its position
  expects. The expected type is nil when no context supplies one.

  A clodin expression can be evaluated directly with the evaluate macro,
  which compiles it as a new procedure and runs it at once:
  (evaluate (+ 1 2)) returns 3.

  Source-level SSA values are defined with (ssa name value) or
  (ssa name type value). They are immutable LLVM values, not stack
  temporaries. (phi type join-label [predecessor-label value] ...) merges
  SSA values from predecessor blocks; the type may be omitted when the
  compiler can infer it at codegen time.

  Local variables are introduced with (let [name value ...] body...) and
  mutated with (set name value). A binding may also be written as
  (let [name type value ...]): the declared type is then checked against the
  value instead of inferred from it. A binding written without a type takes the
  :void call, cannot be bound. Loops are written with
  (while condition body...), a macro in clodin.core over do, label, goto and
  if.

  Every procedure and global is registered under a qualified name,
  namespace/name, and its native symbol carries the namespace too, as
  namespace.name. A procedure name may have several overloads, selected by
  parameter types and arity; each overload has its own registry key and
  native symbol suffix. A reference resolves to the namespace the procedure
  is defined in first, then to clodin.core, so only core names are visible
  without a namespace. A procedure that lives elsewhere is called by its
  qualified name:

  (defproc my.ns/log [value :i64] :void
    (println \"log: \" value))

  (defproc other.ns/report [value :i64] :void
    (my.ns/log value))

  A procedure defined with defproc- is private to its namespace: source in
  another namespace may not name it, unqualified or qualified, so a private
  procedure is an implementation detail rather than part of the language.
  clodin.core defines its sqrt, abs and print helpers that way. A macro
  expansion may still call one, because only source is checked.

  There is no require, refer or alias form yet. A definition may shadow a
  built in form such as let or stack-allocate, but an unqualified reference
  always means the form, so the procedure is then reachable only by its
  qualified name; defproc and defvar warn when that happens.

  Math helpers: (sqrt x) and (abs x) are overloaded procedures in
  clodin.core, one overload for each argument type they accept. The float
  overloads call llvm.sqrt and llvm.fabs through ordinary extern declarations,
  and integer abs is written in clodin because it has no one-argument
  intrinsic. min and max are overloaded procedures too, generated by a macro
  for :i64, :i32, :f64 and :f32 and for arities one through four. One argument
  returns it unchanged; larger arities fold llvm.minnum/llvm.maxnum or
  llvm.smin/llvm.smax calls. An arity above four has no overload.

  (to-float x) converts an integer to a 64 bit float and (to-f32 x)
  converts an integer or a 64 bit float to a 32 bit float. (to-i32 x)
  truncates a 64 bit integer to 32 bits and (to-i64 x) sign extends a 32 bit
  integer to 64 bits.

  A numeric literal has no type of its own: it is read as the type its position
  expects, so (let [x :i32 1] ...), (add x 1) and (defproc f [] :i32 7) need
  no cast, and a literal :f32 position takes 1.0e-9 as written. A literal that
  does not fit the expected type is an error, never a truncation. Integers and
  floats still do not cross implicitly, so (to-float 1) and (to-f32 1) remain
  the only way to turn an integer literal into a float, and a literal that the
  surrounding form does not type falls back to :i64 or :f64.

  (if condition then else) is a macro in clodin.core, like Clojure's if:
  only the taken arm runs. The macro sees whether its position needs a value
  and the expected type. Value position defines SSA arm values and merges
  them with a phi; statement position uses labels and gotos and produces no
  value. A diverging arm contributes no phi input, and if both arms diverge
  the empty phi emits unreachable.

  (when condition body...) is a macro in clodin.core over branch, label and
  goto. It runs its body only when the condition is true and produces no
  value, because clodin has no nil to return otherwise; use if when a value
  is needed.

  (do form...) compiles forms in sequence and produces the last form's value.
  (label name) starts a function-scoped basic block, (goto name) branches
  to it and (branch condition then-label else-label) branches conditionally.
  A goto or branch may target a label defined later. They are statements and
  produce no value. Duplicate labels and undefined targets are errors.

  (not value) negates a :boolean and (is-null pointer) tests address zero.
  Both are procedures in clodin.core, written in clodin itself like
  clojure.core, not compiler forms; at :O3 LLVM inlines them, so not costs
  the same single xor instruction as the form did.

  Raw memory is reached through (load pointer), (store pointer value),
  (pointer-add pointer offset), (buffer-get pointer index) and
  (buffer-set pointer index value). (stack-allocate byte-count alignment)
  reserves an uninitialised block on the stack and yields a :ptr to it, one
  block per call however often a loop runs it. (pointer-call pointer
  [param-types] return-type arguments...) calls a function address with its
  signature written at the call site, because a :ptr carries no type.

  Top level mutable state is declared with (defvar name type literal), for
  example (defvar running? :boolean true). In clodin source the name reads as
  a value and (set name value) writes it. Access is atomic on both sides, so a
  native loop that spins on a global sees a write from another thread. The
  name is also bound in Clojure to a handle implementing clojure.lang.IDeref
  and clojure.lang.IAtom2, so @running?, (reset! running? false) and
  (swap! counter inc) work from the REPL.

  (print ...) and (println ...) write to *out* through a JVM upcall on the
  calling thread, so with-out-str and CIDER capture them. Operands are
  concatenated without separators; add spaces explicitly. A string literal
  and a :ptr are written as text, numbers are formatted with snprintf, and a
  :boolean writes true or false. (println) appends a newline. extern printf
  stays raw libc output and goes to the process stdout.

  print and println are macros in clodin.core, not procedures: they are
  variadic and lower each operand by its type to the procedures that format
  it. Those procedures are ordinary clodin code, and only the final write
  crosses into the JVM. The clodin-write global holds the JVM upcall address,
  so an offline build leaves it null and the write falls back to
  write(1, ...).

  The procedures the test suite compiles and calls natively live in
  clodin.compiler-test, under test/. The tests here cover the parts that need
  no native call: type layout, argument checking, name resolution, error
  messages and the JIT-free standalone builds."
  (:require [clodin.globals :as globals]
            [clodin.llvm-api :as llvm]
            [clodin.names :as names]
            [clodin.types :as types]
            [clodin.print :as print]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as string]
            [clojure.test :refer [deftest is run-tests testing use-fixtures]])
  (:refer-clojure :exclude [struct])
  (:import (java.lang.foreign Arena FunctionDescriptor Linker Linker$Option
                              MemoryLayout MemorySegment SymbolLookup ValueLayout)
           (java.lang.invoke MethodHandles MethodType)))

(declare compile-expression compile-body compile-statement compile-do
         form-type body-form-type resolve-overload-for-forms
         macroexpand-clodin-form type-name binding-groups
         generic-templates-for-name procedure-name? resolve-generic-template
         specialize! generic-call-return-type)

;;; ---------------------------------------------------------------------------
;;; Module state
;;;
;;; procedure-registry maps a procedure name to
;;; {:param-types [...] :return-type ... :bitcode byte[] :callees {...}}.
;;; The bitcode is produced once, at defproc evaluation, and reused on
;;; every whole-module rebuild.
;;; procedure-handles maps a procedure name to a panama downcall
;;; MethodHandle into the most recent JIT generation.
;;; module-dirty is true when a procedure has been registered after the
;;; last successful JIT compile.
;;; ---------------------------------------------------------------------------

(defonce procedure-registry
  ;; defonce, not def: reloading this namespace must not drop the procedures
  ;; that clodin.core registered, because that namespace is not reloaded with
  ;; this one and would never re-register them.
  (atom {}))

;;; generic-procedure-registry maps a template key to a generic procedure
;;; template: {:qualified-name ... :param-names [...] :param-patterns [...]
;;; :explicit-return-type pattern-or-:void-or-nil :source-ast [...]
;;; :specializations {binding-key {:binding ... :registry-key ...}}
;;; :version n ...}. A specialization is an ordinary procedure registry entry
;;; under a synthetic qualified name, so nothing else has to know about it.
(defonce generic-procedure-registry (atom {}))

;;; generic-return-type-cache remembers the inferred return type of one
;;; specialization per [template-key binding-key].
(defonce generic-return-type-cache (atom {}))

;;; generic-inference-in-progress guards the return-type inference of a
;;; specialization against a recursive call that would need it.
(defonce generic-inference-in-progress (atom #{}))

;;; external-registry maps an external C function name to
;;; {:param-types [...] :return-type ... :varargs? bool}. External functions
;;; are declared with the extern macro and resolved by the JIT from the host
;;; process, so they need no bitcode of their own.
(defonce external-registry
  ;; defonce like the procedure registry: clodin.core declares externs such
  ;; as snprintf, and reloading this namespace must not forget them, because
  ;; re-emitting a core body would then fail to resolve the call.
  (atom {}))

;;; macro-registry maps a qualified name to
;;; {:namespace ... :name ... :function ...}. Macros are Clojure functions
;;; defined by the macro form and executed while clodin forms are expanded.
;;; They share the namespace and short name with procedures, so a name is
;;; either a macro or a procedure, never both.
(defonce macro-registry
  ;; defonce like the procedure registry: clodin.core defines macros while it
  ;; loads, and reloading clodin.compiler must not forget them.
  (atom {}))

;;; top-level-macro-expansions records each top-level macro call whose expansion
;;; generated definitions, so redefining the macro can evaluate the original
;;; call again. The id is attached as metadata while Clojure expands nested
;;; macro calls from the same expansion.
(defonce top-level-macro-expansions
  (atom {}))

(defonce macro-expansion-counter
  (atom 0))

(defn- warn!
  "Writes a definition-time warning to *err*. A definition that shadows an
  existing name is allowed, so a warning is the only signal that the compiler
  will still prefer the extern or the built in form."
  [message]
  (binding [*out* *err*]
    (println (str "WARNING: " message)))
  nil)

(defn register-external!
  "Registers the signature of an external C function so clodin procedures can
  call it. The function is resolved by the JIT from the host process at call
  time. varargs? declares a C variadic function such as printf. Parameter
  types are normalized here, so [:f32 :* :*] and [[:f32 :*] :*] name the same
  function."
  [name param-types return-type varargs?]
  (when-not (symbol? name)
    (throw (ex-info "External function name must be a symbol" {:name name})))
  (when-not (vector? param-types)
    (throw (ex-info "External function parameter types must be a vector"
                    {:name name :param-types param-types})))
  (let [param-types (mapv #(types/resolve-type names/core-namespace %)
                          param-types)
        return-type (when return-type
                      (types/resolve-type names/core-namespace return-type))]
    (doseq [type (concat param-types (when return-type [return-type]))]
      (when (types/struct-type? type)
        (throw (ex-info (str "External function " name " names the struct type "
                             (types/type-text type)
                             "; an external function takes a pointer to a struct,"
                             " not a struct value")
                        {:name name :type type})))
      (when-not (types/value-type? type)
        (throw (ex-info (str "Unsupported external function type: " (pr-str type))
                        {:name name :type type}))))
    (when (contains? @procedure-registry (str name))
      (throw (ex-info (str "External function " name
                           " conflicts with a clodin procedure of the same name")
                      {:name name})))
    (let [signature {:param-types param-types
                     :return-type return-type
                     :varargs? (boolean varargs?)}
          existing (get @external-registry (str name))]
      ;; Re-declaring with another signature replaces it, so editing an extern
      ;; and reloading its namespace takes effect. Bodies already emitted keep
      ;; the call they emitted, though: their bitcode is reused on every
      ;; rebuild, so the warning says what has to be redefined.
      (when (and existing (not= existing signature))
        (warn! (str "external function " name " is redeclared with " signature
                    " instead of " existing
                    "; procedures that call it keep the old call until they are"
                    " redefined")))
      (swap! external-registry assoc (str name) signature))
    nil))

(defmacro extern
  "Declares an external C function so clodin procedures can call it.

  (extern printf [:ptr] :i32 :varargs)
  (extern strlen [:ptr] :i64)

  param-types lists the fixed argument types. A trailing :varargs makes the
  function variadic, so calls may pass extra arguments after the fixed ones.
  A return type of :void (or nil) declares a function that returns nothing.
  The symbol is resolved by the JIT from the host process, so libc functions
  such as printf and strlen are available without linking anything.

  An LLVM intrinsic is declared the same way, using the overloaded name
  LLVM knows, for example (extern llvm.minnum.f64 [:f64 :f64] :f64). LLVM
  recognizes the name and lowers the call to an instruction, so no host
  symbol is needed. clodin.core declares the math intrinsics this way."
  [name param-types return-type & options]
  (doseq [option options]
    (when-not (= option :varargs)
      (throw (ex-info (str "Unknown extern option: " option)
                      {:option option}))))
  (register-external! name param-types
                      (when-not (= :void return-type) return-type)
                      (boolean (some #{:varargs} options)))
  nil)

(defonce procedure-handles
  ;; defonce for the same reason as procedure-registry: a handle stays valid
  ;; while its JIT generation is alive, and a reload does not dispose it.
  (atom {}))
(def module-dirty (atom true))
(defonce current-jit (atom nil))
(defonce compile-lock (Object.))

(defonce build-mode (atom :monolithic))

(defonce body-counter (atom 0))

(defonce installed-stubs (atom {}))

(declare compile-module! define-proc! reemit-all-bodies! reset-module! set-build-mode!
         install-globals!)

;;; The LLVM IR optimization level used when a module is built, one of
;;; :none (JIT the IR as emitted, the default) or :O0/:O1/:O2/:O3. The
;;; pipeline only optimizes, never changes IEEE floating point results, so
;;; all levels produce the same numerical output.
;;;
(def ^:private optimization-level (atom :O3 #_:none))

(defn set-optimization-level!
  "Sets the LLVM IR optimization level used on the next module build and
  forces a recompile. Levels: :none, :O0, :O1, :O2, :O3."
  [level]
  (when-not (contains? #{:none :O0 :O1 :O2 :O3} level)
    (throw (ex-info (str "Unknown optimization level: " level) {:level level})))
  (reset! optimization-level level)
  (if (= @build-mode :reloadable)
    (reset-module!)
    (reset! module-dirty true))
  nil)

(defn current-optimization-level
  "The LLVM IR optimization level used for the next module build."
  []
  @optimization-level)

;;; ---------------------------------------------------------------------------
;;; Panama integration
;;; ---------------------------------------------------------------------------

(defn value-layout
  "The Java memory layout of one value of a clodin type. Every pointer, typed
  or untyped, is an address at the JVM boundary."
  [type]
  (let [type (types/normalize-type type)]
    (cond
      (types/pointer? type) ValueLayout/ADDRESS
      (types/struct-type? type)
      (throw (ex-info (str "The struct value " (types/type-text type)
                           " cannot cross the JVM boundary yet; pass a pointer"
                           " to it")
                      {:type type}))
      :else
      (case type
        :boolean ValueLayout/JAVA_BOOLEAN
        :i64 ValueLayout/JAVA_LONG
        :i32 ValueLayout/JAVA_INT
        :f64 ValueLayout/JAVA_DOUBLE
        :f32 ValueLayout/JAVA_FLOAT
        (throw (ex-info (str "Unsupported clodin type: " (pr-str type))
                        {:type type}))))))

(deftest test-value-layout
  (is (= ValueLayout/JAVA_BOOLEAN (value-layout :boolean)))
  (is (= ValueLayout/JAVA_LONG (value-layout :i64)))
  (is (= ValueLayout/JAVA_INT (value-layout :i32)))
  (is (= ValueLayout/JAVA_DOUBLE (value-layout :f64)))
  (is (= ValueLayout/JAVA_FLOAT (value-layout :f32)))
  (is (= ValueLayout/ADDRESS (value-layout :ptr)))
  (testing "a typed pointer is an address like the untyped one"
    (is (= ValueLayout/ADDRESS (value-layout [:i64 :*])))
    (is (= ValueLayout/ADDRESS (value-layout [:f32 :* :*]))))
  (is (thrown? clojure.lang.ExceptionInfo (value-layout :i8))))

(defn- function-descriptor
  [return-type param-types]
  (let [argument-layouts (into-array java.lang.foreign.MemoryLayout
                                     (map value-layout param-types))]
    (if return-type
      (FunctionDescriptor/of (value-layout return-type) argument-layouts)
      (FunctionDescriptor/ofVoid argument-layouts))))

(defn coerce-argument
  "Converts a clojure value into the java value that the panama downcall
  descriptor expects for the given clodin type. A typed pointer takes the
  same value as :ptr: a MemorySegment, an integer address or nil."
  [type value]
  (let [type (types/normalize-type type)]
    (cond
      (types/pointer? type)
      (cond
        (instance? MemorySegment value) value
        (nil? value) (MemorySegment/ofAddress 0)
        (integer? value) (MemorySegment/ofAddress (long value))
        :else (throw (ex-info (str "Expected a MemorySegment or integer address for "
                                   (pr-str type) ", got "
                                   (some-> value class .getName))
                              {:type type :value value})))

      (types/struct-type? type)
      (throw (ex-info (str "The struct value " (types/type-text type)
                           " cannot cross the JVM boundary yet; pass a pointer"
                           " to it")
                      {:type type :value value}))

      :else
      (case type
        :boolean (cond
                   (instance? Boolean value) value
                   (integer? value) (not (zero? value))
                   :else (throw (ex-info (str "Expected a boolean or integer for :boolean, got "
                                              (some-> value class .getName))
                                         {:type type :value value})))
        :i64 (long value)
        :i32 (int value)
        :f64 (double value)
        :f32 (float value)
        (throw (ex-info (str "Unsupported clodin type: " (pr-str type))
                        {:type type}))))))

;;; ---------------------------------------------------------------------------
;;; Expression compilation
;;;
;;; The emitter state is
;;; {:arena ... :context ... :module ... :builder ... :function ...
;;;  :entry-block ... :current-block ... :callees {...}}.
;;; The LLVM handles are opaque MemorySegments. Expression compilation
;;; returns [state value type] where value is an LLVMValueRef (or nil for
;;; a form that produces no value such as store, set or while).
;;;
;;; :namespace is the namespace the procedure is defined in, which unqualified
;;; procedure and global references resolve against.
;;;
;;; The environment maps a local name to {:type ... :value ... :kind ...}.
;;; Parameters are raw LLVM values (:kind :param); let bindings live in
;;; stack slots (:kind :local) so a set inside a loop is visible in the
;;; next iteration without building phi nodes. Local allocas are hoisted
;;; to the front of the entry block, so a let inside a loop does not grow
;;; the stack on every iteration.
;;; ---------------------------------------------------------------------------

(defn- compile-operands
  [state environment operand-forms]
  (reduce (fn [[state values types] operand-form]
            (let [[state value type] (compile-expression state environment operand-form)]
              [state (conj values value) (conj types type)]))
          [state [] []]
          operand-forms))

(defn- compile-operands-as
  "Compiles operand forms in positions that expect a type, so a literal
  argument can adopt a parameter's type. expected-types is nil or a sequence;
  a missing entry means that operand has no expectation."
  [state environment operand-forms expected-types]
  (reduce (fn [[state values types] index]
            (let [[state value type]
                  (compile-expression state environment (nth operand-forms index)
                                      (get expected-types index))]
              [state (conj values value) (conj types type)]))
          [state [] []]
          (range (count operand-forms))))

(defn- reference-global
  "Returns the module-level global value for a clodin global name. The
  procedure module only declares the symbol; the storage lives in the
  global's own module, so a global is never duplicated into a procedure. The
  symbol carries a revision suffix after a type change, so code emitted
  before the change cannot read the new layout through the old type.

  The declaration carries the storage alignment, because LLVM only lowers an
  atomic access inline when it can prove the access is naturally aligned;
  otherwise it emits a call to __atomic_load/__atomic_store, which the JIT
  cannot resolve."
  [state name]
  (let [{:keys [symbol type]} (globals/entry name)
        name-token (llvm/c-string (:arena state) symbol)
        existing (llvm/named-global (:module state) name-token)]
    (if (llvm/null? existing)
      (llvm/global-declaration (:module state)
                               (llvm/type-for (:context state)
                                              (globals/storage-type type))
                               name-token
                               (globals/storage-size type))
      existing)))

(defn- record-global
  "Records that the procedure being emitted reads or writes the named global,
  so an offline link knows which storage modules to include."
  [state name]
  (update state :globals conj (:symbol (globals/entry name))))

(defn- compile-global-reference
  "Compiles a read of a clodin global as an atomic acquire load. The load is
  atomic because another thread, native or JVM, may write the global, so the
  optimizer must not cache the value across loop iterations. A :boolean
  global is stored as :i32 and converted to i1 here."
  [state name]
  (let [state (record-global state name)
        {:keys [context builder arena]} state
        type (globals/global-type name)
        storage (globals/storage-type type)
        pointer (reference-global state name)
        loaded (llvm/build-atomic-load builder (llvm/type-for context storage)
                                       pointer arena (str name)
                                       (globals/storage-size type))]
    (if (= :boolean type)
      (let [zero (llvm/const-int-of-type context :i32 0)
            flag (llvm/build-icmp builder 'not= loaded zero arena)]
        [state flag :boolean])
      [state loaded type])))

(defn- compile-global-store
  "Compiles (set global value) as an atomic release store. A :boolean value
  is zero extended to the :i32 storage slot."
  [state name value]
  (let [state (record-global state name)
        {:keys [context builder arena]} state
        type (globals/global-type name)
        storage (globals/storage-type type)
        pointer (reference-global state name)
        stored (if (= :boolean type)
                 (llvm/build-zext builder value
                                  (llvm/type-for context storage) arena nil)
                 value)]
    (llvm/build-atomic-store builder stored pointer arena
                             (globals/storage-size type))
    [state nil nil]))

(defn- resolve-global-name
  "The qualified name of the global a source symbol refers to in the given
  namespace, or nil when there is none."
  [referring-namespace name]
  (names/resolve-name referring-namespace name globals/entry))

(defn- compile-local-reference
  "Compiles a symbol reference. A local or parameter shadows a global of the
  same name; otherwise a registered clodin global is read atomically."
  [state environment name]
  (if-let [local (get environment name)]
    (if (= :param (:kind local))
      [state (:value local) (:type local)]
      (let [value (llvm/build-load (:builder state)
                                   (llvm/type-for (:context state) (:type local))
                                   (:value local) (:arena state) nil)]
        [state value (:type local)]))
    (if-let [ssa (get (:ssa state) name)]
      [state (:value ssa) (:type ssa)]
      (if-let [qualified (resolve-global-name (:namespace state) name)]
        (compile-global-reference state qualified)
        (throw (ex-info (str "Unknown symbol: " name
                             " (not a local, and not a global of "
                             (:namespace state) " or " names/core-namespace ")")
                        {:symbol name
                         :namespace (:namespace state)}))))))

(defn- float-type?
  [type]
  (#{:f64 :f32} type))

(defn- integer-type?
  [type]
  (#{:i64 :i32} type))

(defn- adaptable-literal?
  "True when form is a numeric literal, which carries no type of its own and
  so can be read as whatever type the surrounding form expects."
  [form]
  (or (integer? form) (float? form)))

(defn- literal-fits?
  "True when a literal can be read as type without losing information. An
  integer fits :i64 or :i32 when the value is in that range and a float fits
  :f64 or :f32. Integers and floats never cross: an integer literal does not
  become a float without to-float, and the arithmetic forms likewise refuse
  mixed int and float operands."
  [form type]
  (cond
    (integer? form) (and (integer-type? type)
                         (case type
                           :i64 (and (<= Long/MIN_VALUE form)
                                     (<= form Long/MAX_VALUE))
                           :i32 (and (<= Integer/MIN_VALUE form)
                                     (<= form Integer/MAX_VALUE))))
    (float? form) (float-type? type)
    :else false))

(deftest test-literal-fits
  (testing "an integer literal fits the integer types it is in range for"
    (is (literal-fits? 0 :i64))
    (is (literal-fits? -1 :i32))
    (is (literal-fits? Integer/MAX_VALUE :i32))
    (is (not (literal-fits? (inc Integer/MAX_VALUE) :i32)))
    (is (literal-fits? Integer/MIN_VALUE :i32))
    (is (not (literal-fits? (dec Integer/MIN_VALUE) :i32)))
    (is (literal-fits? Long/MAX_VALUE :i64))
    (is (not (literal-fits? (inc (bigint Long/MAX_VALUE)) :i64))))
  (testing "a float literal fits only the float types"
    (is (literal-fits? 1.5 :f32))
    (is (literal-fits? 1.5 :f64))
    (is (not (literal-fits? 1.5 :i64))))
  (testing "an integer literal does not become a float"
    (is (not (literal-fits? 1 :f64)))
    (is (not (literal-fits? 1 :f32))))
  (testing "a literal does not fit a non numeric type"
    (is (not (literal-fits? 1 :ptr)))
    (is (not (literal-fits? 1 :boolean)))))

(defn- retype-literal
  "Returns [value type] for a numeric literal read as target-type, or nil
  when form is not a literal or does not fit. Used to unify the operands of
  arithmetic, comparisons and min/max, where a literal has to follow the type
  the other operands settle on."
  [context form target-type]
  (cond
    (and (integer? form) (literal-fits? form target-type))
    [(llvm/const-int-of-type context target-type form) target-type]

    (and (float? form) (literal-fits? form target-type))
    [(llvm/const-real context target-type form) target-type]

    :else nil))

(defn- compile-unified-operands
  "Compiles operands that must all share one type, which is what arithmetic,
  comparisons and min/max require.

  A numeric literal has no type of its own, so it follows the other operands:
  the type of the first operand that is not a literal decides, then
  expected-type decides when every operand is a literal, and 64 bit integers
  are the fallback. A literal that does not fit is left as it is, so the
  caller reports a mixed operand type rather than a silent narrowing."
  [state environment operand-forms expected-type]
  (let [[state values types] (compile-operands state environment operand-forms)
        target (or (some (fn [[operand-form operand-type]]
                           (when-not (adaptable-literal? operand-form)
                             operand-type))
                         (map vector operand-forms types))
                   expected-type
                   (first types))
        [values types]
        (reduce (fn [[values types] [index operand-form]]
                  (if (adaptable-literal? operand-form)
                    (if-let [[value retyped]
                             (retype-literal (:context state) operand-form target)]
                      [(assoc values index value) (assoc types index retyped)]
                      [values types])
                    [values types]))
                [(vec values) (vec types)]
                (map-indexed vector operand-forms))]
    [state values types]))

(defn- compile-arithmetic
  "Compiles a variadic arithmetic form by folding llvm binary operations
  left to right. Every operand must end up with one type: a numeric literal
  follows the type the other operands settle on, which is what lets
  (+ total 1) work against an :i32 total and (* 2 value) work the other way
  round."
  [state environment operator operand-forms expected-type]
  (when (< (count operand-forms) 2)
    (throw (ex-info (str "Arithmetic operator " operator " needs at least 2 operands")
                    {:operator operator})))
  (let [[state values types]
        (compile-unified-operands state environment operand-forms expected-type)
        distinct-types (distinct types)]
    (when-not (= 1 (count distinct-types))
      (throw (ex-info (str "Mixed operand types " (vec distinct-types)
                           " for operator " operator)
                      {:operator operator :types types})))
    (when-not (or (integer-type? (first distinct-types))
                  (float-type? (first distinct-types)))
      (throw (ex-info (str "Arithmetic needs numeric operands, got "
                           (type-name (first distinct-types)))
                      {:operator operator :type (first distinct-types)})))
    (let [type (first distinct-types)
          builder (:builder state)
          arena (:arena state)
          step (fn [accumulate value]
                 (if (float-type? type)
                   (case operator
                     + (llvm/build-float-add builder accumulate value nil arena)
                     - (llvm/build-float-sub builder accumulate value nil arena)
                     * (llvm/build-float-mul builder accumulate value nil arena)
                     / (llvm/build-float-div builder accumulate value nil arena))
                   (case operator
                     + (llvm/build-int-add builder accumulate value nil arena)
                     - (llvm/build-int-sub builder accumulate value nil arena)
                     * (llvm/build-int-mul builder accumulate value nil arena)
                     / (llvm/build-int-sdiv builder accumulate value nil arena))))
          result (reduce step (first values) (rest values))]
      [state result type])))

(def ^:dynamic *symbol-style*
  "How native procedure and global symbols are named. :qualified keeps the
  namespace in the symbol, which a JIT build needs so two namespaces can
  define the same short name. An offline build binds :plain, because the
  system linker exports the plain names and the entry point has to be exactly
  main."
  :qualified)

(defn- procedure-entries-for-name
  "The registry entries whose base qualified name is qualified-name, as
  pairs of registry key and entry. Overloads share the base name but have a
  unique registry key; a procedure with no overloads uses the base name as
  its key."
  [qualified-name]
  (filter (fn [[key entry]]
            (= qualified-name (or (:qualified-name entry) key)))
          @procedure-registry))

(defn- procedure-overloads
  "Every registered overload of qualified-name, in registration order."
  [qualified-name]
  (mapv second (procedure-entries-for-name qualified-name)))

(defn- param-types-slot
  "A stable text form for a parameter type list, used in registry keys and
  native symbol suffixes."
  [param-types]
  (let [type-names (map types/type-text param-types)]
    (if (seq type-names)
      (string/join "$" type-names)
      "0")))

(defn- find-overload-entry
  "The [registry-key entry] for the overload with exactly param-types, or
  nil when qualified-name has no such overload."
  [qualified-name param-types]
  (some (fn [[key entry]]
          (when (= (vec param-types) (vec (:param-types entry)))
            [key entry]))
        (procedure-entries-for-name qualified-name)))

(defn- procedure-overload-identity
  "Returns [registry-key symbol-suffix existing-entry] for a definition.

  The parameter types identify the overload. Redefining the same
  parameter types reuses its key, native symbol suffix and stub; a new
  parameter list gets a key and symbol suffix derived from the types. The
  first overload of a name keeps the plain qualified name and native
  symbol, so ordinary procedures and AOT entry points are unchanged."
  [qualified-name param-types]
  (if-let [[key entry] (find-overload-entry qualified-name param-types)]
    [key (or (:symbol-suffix entry) "") entry]
    (if (seq (procedure-entries-for-name qualified-name))
      [(str qualified-name "#" (param-types-slot param-types))
       (str "$" (param-types-slot param-types))
       nil]
      [qualified-name "" nil])))

(defn- procedure-symbol
  "The native symbol for a procedure entry in the current symbol style."
  [entry]
  (str (names/symbol-name (:namespace entry) (:name entry) *symbol-style*)
       (or (:symbol-suffix entry) "")))

(def ^:dynamic *call-target*
  "How a call site names its callee: :stub in reloadable mode and :public for
  monolithic builds and AOT output."
  :stub)

(defn- call-target-symbol
  "The symbol a call site should reference for the given procedure. In
  monolithic and offline builds that is the procedure's own symbol; in
  reloadable mode it is the stub, which every caller shares."
  [procedure]
  (if (= *call-target* :public)
    (procedure-symbol procedure)
    (or (:stub-symbol procedure) (procedure-symbol procedure))))

(defn- procedure-signature
  "The ABI signature of a procedure registry entry."
  [entry]
  {:param-types (vec (:param-types entry))
   :return-type (:return-type entry)})

(defn- void-declared?
  "True when a procedure entry declared :void as its return type. The registry
  keeps :void in :explicit-return-type and nil in :return-type, so the ABI is
  void while the declaration is still visible here and to settle-signatures!."
  [entry]
  (= :void (:explicit-return-type entry)))

(defn- next-body-symbol
  "A fresh body symbol for name. Body symbols are never reused."
  [name]
  (str name "$" (swap! body-counter inc)))

(defn- procedure-by-argument-types
  "Resolves a procedure reference and already compiled argument types to one
  overload. A single overload is returned even when the types do not match, so
  the caller reports the usual signature error. A base name with several
  overloads must match parameter types exactly."
  [qualified-name argument-types]
  (let [candidates (procedure-overloads qualified-name)
        argument-types (vec argument-types)]
    (cond
      (seq candidates)
      (or (some (fn [entry]
                  (when (= argument-types (vec (:param-types entry)))
                    entry))
                candidates)
          (when (= 1 (count candidates))
            (first candidates))
          (throw (ex-info (str "No overload of " qualified-name
                               " accepts argument types " argument-types)
                          {:procedure qualified-name
                           :argument-types argument-types
                           :candidates (mapv :param-types candidates)})))

      :else
      (or (get @procedure-registry qualified-name)
          (throw (ex-info (str "Unknown clodin procedure: " qualified-name)
                          {:procedure qualified-name}))))))

(defn- emit-entry-call
  "Emits a call to one resolved procedure entry with already compiled
  arguments. Checks the signature, records the callee for AOT selection and
  re-emission, and returns [state value type]."
  [state procedure argument-values argument-types]
  (let [qualified-name (or (:qualified-name procedure)
                           (:registry-key procedure))]
    (when-not (= (count argument-values) (count (:param-types procedure)))
      (throw (ex-info (str "Procedure " qualified-name " expects "
                           (count (:param-types procedure))
                           " arguments, got " (count argument-values))
                      {:procedure qualified-name})))
    (when-not (= (vec argument-types) (vec (:param-types procedure)))
      (throw (ex-info (str "Argument types " (vec argument-types)
                           " do not match parameters " (:param-types procedure)
                           " for procedure " qualified-name)
                      {:procedure qualified-name
                       :argument-types (vec argument-types)})))
    (let [{:keys [module context builder arena]} state
          target-name (call-target-symbol procedure)
          name-token (llvm/c-string arena target-name)
          callee-type (llvm/function-type context arena (:return-type procedure)
                                          (:param-types procedure))
          callee (llvm/get-or-add-function module name-token callee-type)
          result (llvm/build-call builder callee-type callee argument-values arena)
          callee-key (or (:registry-key procedure) qualified-name)
          state (assoc state :callees
                       (assoc (:callees state) callee-key
                              {:param-types (vec (:param-types procedure))
                               :return-type (:return-type procedure)}))]
      (if (:return-type procedure)
        [state result (:return-type procedure)]
        [state nil nil]))))

(defn- emit-procedure-call
  "Emits a call to a procedure reference and already compiled arguments.

  compile-procedure-call compiles the argument forms first and delegates
  here, and the print lowering calls it directly because its arguments are
  already compiled."
  [state qualified-name argument-values argument-types]
  (emit-entry-call state
                   (procedure-by-argument-types qualified-name argument-types)
                   argument-values argument-types))

(defn- compile-procedure-call
  "Compiles a call to another clodin procedure. A name with concrete overloads
  uses those, selected from the argument forms; a generic name unifies the
  argument types with the templates and specializes the match. Every argument
  is then compiled expecting the selected parameter's type, so a literal can
  be passed without a cast."
  [state environment qualified-name argument-forms]
  (let [procedure
        (if (seq (procedure-overloads qualified-name))
          (resolve-overload-for-forms environment qualified-name argument-forms)
          (let [argument-types (mapv #(form-type environment %) argument-forms)
                match (when (every? some? argument-types)
                        (resolve-generic-template qualified-name argument-forms
                                                  argument-types))]
            (if match
              (specialize! (first match) (second match))
              (throw (ex-info (str "No generic specialization of "
                                   qualified-name " matches the argument types "
                                   (vec argument-types))
                              {:procedure qualified-name
                               :argument-types argument-types
                               :candidates (mapv :param-patterns
                                                 (generic-templates-for-name
                                                  qualified-name))})))))
        param-types (:param-types procedure)
        [state argument-values argument-types]
        (compile-operands-as state environment argument-forms param-types)]
    (emit-entry-call state procedure argument-values argument-types)))

(defn- promote-variadic-argument
  "Applies the C default argument promotion to a variadic argument. Clodin
  has no types narrower than 32 bits, so only f32 needs promoting to f64."
  [state value type]
  (if (= :f32 type)
    [(llvm/build-fpext (:builder state) value
                       (llvm/type-for (:context state) :f64)
                       (:arena state) nil)
     :f64]
    [value type]))

(defn- compile-external-call
  "Compiles a call to an external C function declared with extern. The
  function is declared in the module and resolved by the JIT from the host
  process. Variadic arguments are promoted the way a C compiler would."
  [state environment procedure-symbol
   {:keys [param-types return-type varargs?]} argument-forms]
  (let [fixed-count (count param-types)
        argument-count (count argument-forms)]
    (when (or (< argument-count fixed-count)
              (and (not varargs?) (not= argument-count fixed-count)))
      (throw (ex-info (str "External function " procedure-symbol " expects "
                           (if varargs?
                             (str "at least " fixed-count)
                             (str fixed-count))
                           " arguments, got " argument-count)
                      {:procedure procedure-symbol
                       :param-types param-types
                       :varargs? varargs?})))
    (let [[state argument-values argument-types]
          (compile-operands-as state environment argument-forms param-types)
          [state argument-values argument-types]
          (if varargs?
            (reduce (fn [[state values types] index]
                      (if (< index fixed-count)
                        [state values types]
                        (let [[value type]
                              (promote-variadic-argument state (nth values index)
                                                         (nth types index))]
                          [state (assoc values index value)
                           (assoc types index type)])))
                    [state (vec argument-values) (vec argument-types)]
                    (range argument-count))
            [state (vec argument-values) (vec argument-types)])
          fixed-types (subvec argument-types 0 fixed-count)]
      (when-not (= fixed-types param-types)
        (throw (ex-info (str "Argument types " fixed-types
                             " do not match fixed parameters " param-types
                             " for external function " procedure-symbol)
                        {:procedure procedure-symbol
                         :argument-types fixed-types})))
      (let [{:keys [context module builder arena]} state
            function-type (llvm/function-type context arena return-type
                                              param-types varargs?)
            callee (llvm/get-or-add-function
                    module (llvm/c-string arena (str procedure-symbol))
                    function-type)
            result (llvm/build-call builder function-type callee
                                    argument-values arena)]
        (if return-type
          [state result return-type]
          [state nil nil])))))

(defn- compile-call
  "Dispatches a call to a clodin procedure or to an external C function.

  A procedure reference resolves like a global reference: the referring
  namespace first, then clodin.core, or the qualified name as written. An
  external C function is a bare name with no namespace, so it is considered
  only when no procedure matches."
  [state environment procedure-symbol argument-forms]
  (let [qualified (names/resolve-name (:namespace state) procedure-symbol
                                      procedure-name?)]
    (cond
      qualified
      (compile-procedure-call state environment qualified argument-forms)

      (contains? @external-registry (str procedure-symbol))
      (compile-external-call state environment procedure-symbol
                             (get @external-registry (str procedure-symbol))
                             argument-forms)

      :else
      (throw (ex-info (str "Unknown clodin procedure: " procedure-symbol
                           " (not in " (:namespace state) ", not in "
                           names/core-namespace ", and not an external function)")
                      {:procedure procedure-symbol
                       :namespace (:namespace state)})))))

(defn- compile-to-float
  "Compiles (to-float x), a cast of an integer or a 32 bit float value to a
  64 bit float."
  [state environment expression]
  (when-not (= 2 (count expression))
    (throw (ex-info "to-float expects exactly one operand" {:expression expression})))
  (let [[state value type] (compile-expression state environment (second expression))]
    (case type
      (:i64 :i32)
      (let [result (llvm/build-sitofp (:builder state) value
                                      (llvm/type-for (:context state) :f64)
                                      (:arena state) nil)]
        [state result :f64])
      :f32
      (let [result (llvm/build-fpext (:builder state) value
                                     (llvm/type-for (:context state) :f64)
                                     (:arena state) nil)]
        [state result :f64])
      (throw (ex-info (str "to-float expects an integer or an :f32, got " type)
                      {:type type})))))

(defn- compile-to-f32
  "Compiles (to-f32 x), a cast of an integer or a 64 bit float value to a
  32 bit float."
  [state environment expression]
  (when-not (= 2 (count expression))
    (throw (ex-info "to-f32 expects exactly one operand" {:expression expression})))
  (let [[state value type] (compile-expression state environment (second expression))]
    (case type
      :f64 (let [result (llvm/build-fptrunc (:builder state) value
                                            (llvm/type-for (:context state) :f32)
                                            (:arena state) nil)]
             [state result :f32])
      (:i64 :i32) (let [result (llvm/build-sitofp (:builder state) value
                                                  (llvm/type-for (:context state) :f32)
                                                  (:arena state) nil)]
                    [state result :f32])
      (throw (ex-info (str "to-f32 expects an integer or a 64 bit float, got " type)
                      {:type type})))))

(defn- compile-to-i32
  "Compiles (to-i32 x), truncating a 64 bit integer to 32 bits or zero
  extending a :boolean."
  [state environment expression]
  (when-not (= 2 (count expression))
    (throw (ex-info "to-i32 expects exactly one operand" {:expression expression})))
  (let [[state value type] (compile-expression state environment (second expression))]
    (case type
      :i32 [state value :i32]
      :i64 (let [result (llvm/build-trunc (:builder state) value
                                          (llvm/type-for (:context state) :i32)
                                          (:arena state) nil)]
             [state result :i32])
      :boolean (let [result (llvm/build-zext (:builder state) value
                                             (llvm/type-for (:context state) :i32)
                                             (:arena state) nil)]
                 [state result :i32])
      (throw (ex-info (str "to-i32 expects an integer, got " type)
                      {:type type})))))

(defn- compile-to-i64
  "Compiles (to-i64 x), sign extending a 32 bit integer to 64 bits or zero
  extending a :boolean."
  [state environment expression]
  (when-not (= 2 (count expression))
    (throw (ex-info "to-i64 expects exactly one operand" {:expression expression})))
  (let [[state value type] (compile-expression state environment (second expression))]
    (case type
      :i64 [state value :i64]
      :i32 (let [result (llvm/build-sext (:builder state) value
                                         (llvm/type-for (:context state) :i64)
                                         (:arena state) nil)]
             [state result :i64])
      :boolean (let [result (llvm/build-zext (:builder state) value
                                             (llvm/type-for (:context state) :i64)
                                             (:arena state) nil)]
                 [state result :i64])
      (throw (ex-info (str "to-i64 expects an integer, got " type)
                      {:type type})))))

(defn- compile-string-literal
  "Compiles a Clojure string literal into a private constant null terminated
  UTF-8 global and returns its address as a :ptr."
  [state value]
  (let [index (:string-counter state)
        global-name (str ".clodin." (:procedure-name state) ".string." index)
        global (llvm/build-global-string (:context state) (:module state)
                                         (:arena state) value global-name)]
    [(update state :string-counter inc) global :ptr]))

(defn- checked-pointer-type
  "The type of a form that dereferences a pointer. A load, a store and a
  pointer-add need a pointer; anything else is the programmer's error."
  [pointer-type form-name]
  (if (types/pointer? pointer-type)
    pointer-type
    (throw (ex-info (str form-name " expects a pointer, got "
                         (pr-str pointer-type))
                    {:type pointer-type}))))

(defn- element-type-of
  "The element type an access reads or writes. A typed pointer carries it,
  so a written type is only needed for an untyped :ptr; when both are
  present they must agree, so a stale cast cannot silently reinterpret."
  [referring-namespace element-type-form pointer-type form-name]
  (let [pointee (when (types/typed-pointer? pointer-type)
                  (types/pointee-type pointer-type))
        element-type (if element-type-form
                       (types/resolve-type referring-namespace element-type-form)
                       (or pointee
                           (throw (ex-info (str form-name " needs the element type: "
                                                (pr-str pointer-type)
                                                " is an untyped pointer")
                                           {:type pointer-type}))))]
    (when-not (types/value-type? element-type)
      (throw (ex-info (str form-name " cannot access " (pr-str element-type))
                      {:element-type element-type})))
    (when (and pointee (not= element-type pointee))
      (throw (ex-info (str form-name " accesses " (pr-str element-type)
                           " through a pointer to " (pr-str pointee))
                      {:type pointer-type :element-type element-type})))
    element-type))

(defn- load-and-store-arguments
  "Splits the arguments of a load or store into [element-type-form
  pointer-form ...]. untyped form is (load pointer), typed is (load type
  pointer)."
  [expression argument-counts form-name]
  (let [arguments (rest expression)]
    (case (count arguments)
      1 [nil (first arguments)]
      2 [(first arguments) (second arguments)]
      (throw (ex-info (str form-name " expects (" form-name " pointer"
                           " ...) or (" form-name " type pointer ...)")
                      {:expression expression :counts argument-counts})))))

(defn- compile-load
  "Compiles (load pointer) or (load type pointer) into an llvm load. The
  element type comes from a typed pointer, so the written form is only
  needed for an untyped :ptr."
  [state environment expression]
  (let [[element-type-form pointer-form]
        (load-and-store-arguments expression [1 2] "load")
        [state pointer-value pointer-type]
        (compile-expression state environment pointer-form)
        _ (checked-pointer-type pointer-type "load")
        element-type (element-type-of (:namespace state) element-type-form
                                      pointer-type "load")
        result (llvm/build-load (:builder state)
                                (llvm/type-for (:context state) element-type)
                                pointer-value (:arena state) nil)]
    [state result element-type]))

(defn- compile-store
  "Compiles (store pointer value) or (store type pointer value) into an
  llvm store. A store does not produce a value."
  [state environment expression]
  (let [arguments (rest expression)]
    (when-not (#{2 3} (count arguments))
      (throw (ex-info (str "store expects (store pointer value) or"
                           " (store type pointer value)")
                      {:expression expression})))
    (let [[element-type-form pointer-form value-form]
          (if (= 2 (count arguments))
            [nil (first arguments) (second arguments)]
            arguments)
          [state pointer-value pointer-type]
          (compile-expression state environment pointer-form)
          _ (checked-pointer-type pointer-type "store")
          element-type (element-type-of (:namespace state) element-type-form
                                        pointer-type "store")
          [state stored-value stored-type]
          (compile-expression state environment value-form element-type)]
      (when-not (= element-type stored-type)
        (throw (ex-info (str "store expects a " (pr-str element-type)
                             " value, got " (pr-str stored-type))
                        {:element-type element-type :value-type stored-type})))
      (llvm/build-store (:builder state) stored-value pointer-value)
      [state nil nil])))

(defn- compile-pointer-add
  "Compiles (pointer-add pointer offset) into a getelementptr. The offset
  is measured in bytes and the result keeps the pointer's type."
  [state environment expression]
  (when-not (= 3 (count expression))
    (throw (ex-info "pointer-add expects (pointer-add pointer offset)"
                    {:expression expression})))
  (let [[pointer-form offset-form] (rest expression)
        [state pointer-value pointer-type]
        (compile-expression state environment pointer-form)
        _ (checked-pointer-type pointer-type "pointer-add")
        [state offset-value offset-type]
        (compile-expression state environment offset-form)]
    (when-not (integer-type? offset-type)
      (throw (ex-info (str "pointer-add expects an integer offset, got "
                           (pr-str offset-type))
                      {:type offset-type})))
    (let [result (llvm/build-bytes-gep state pointer-value offset-value)]
      [state result pointer-type])))

(defn element-size
  "The size in bytes of one value of the given type. The buffer-get and
  buffer-set macros in clodin.core scale their index with it, so this is
  the one place that says how a type is laid out in a buffer."
  [type]
  (types/type-size type))

(deftest test-element-size
  (testing "every buffer element type has a size"
    (is (= 1 (element-size :boolean)))
    (is (= 8 (element-size :i64)))
    (is (= 4 (element-size :i32)))
    (is (= 8 (element-size :f64)))
    (is (= 4 (element-size :f32)))
    (is (= 8 (element-size :ptr))))
  (testing "a pointer element is one word"
    (is (= 8 (element-size [:f32 :*])))
    (is (= 8 (element-size [:i64 :* :*]))))
  (testing "a type that cannot be a buffer element is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"has no size"
                          (element-size :void)))))

(defn- compile-to-pointer
  "Compiles (to-pointer address), converting an integer address to :ptr."
  [state environment expression]
  (when-not (= 2 (count expression))
    (throw (ex-info "to-pointer expects (to-pointer address)"
                    {:expression expression})))
  (let [[state value type]
        (compile-expression state environment (second expression))]
    (when-not (#{:i64 :i32} type)
      (throw (ex-info (str "to-pointer expects an integer address, got " type)
                      {:type type})))
    (let [result (llvm/build-inttoptr (:builder state) value
                                      (llvm/type-for (:context state) :ptr)
                                      (:arena state) nil)]
      [state result :ptr])))

(def ^:private maximum-stack-alignment
  "The largest stack-allocate alignment in bytes. LLVM allows up to 2^32, but
  LLVMSetAlignment takes the alignment as a 32 bit unsigned integer and no real
  stack block needs more than this."
  65536)

(defn- stack-allocate-literal
  "Returns one compile time argument of stack-allocate as a long. The block is
  a single alloca, so neither its size nor its alignment may depend on a runtime
  value, and both must fit in a long."
  [argument-name form]
  (if (and (integer? form) (<= 0 form Long/MAX_VALUE))
    (long form)
    (throw (ex-info (str "stack-allocate expects a literal non-negative integer "
                         argument-name ", got " (pr-str form))
                    {:argument argument-name :value form}))))

(deftest test-stack-allocate-literal
  (testing "integer literals are accepted"
    (is (= 32 (stack-allocate-literal "byte-count" 32)))
    (is (= 0 (stack-allocate-literal "alignment" 0))))
  (testing "a runtime value or a non-integer is rejected"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"literal non-negative integer byte-count"
                          (stack-allocate-literal "byte-count" 'byte-count)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (stack-allocate-literal "byte-count" -8)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (stack-allocate-literal "alignment" 1.5)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (stack-allocate-literal "byte-count" 18446744073709551616N)))))

(defn- power-of-two?
  "True when value is a positive power of two, which is what LLVM accepts as an
  alloca alignment."
  [value]
  (and (pos? value) (zero? (bit-and value (dec value)))))

(deftest test-power-of-two
  (is (every? power-of-two? [1 2 4 8 16 32 1024]))
  (is (not-any? power-of-two? [0 3 6 12 24 -16])))

(defn- compile-stack-allocate
  "Compiles (stack-allocate byte-count alignment), which reserves an
  uninitialised block of byte-count bytes aligned to alignment bytes on the
  stack and yields a :ptr to it. Both arguments are compile time integer
  literals and alignment is a power of two.

  The block is hoisted to the entry block, so one inside a while is the same
  bytes on every iteration instead of growing the stack, and a loop has to
  initialise what it reads. Each call of the procedure gets its own block, so
  the pointer is per-call scratch that dies with the call and must not be
  returned or stored into longer lived memory."
  [state _environment expression]
  (when-not (= 3 (count expression))
    (throw (ex-info "stack-allocate expects (stack-allocate byte-count alignment)"
                    {:expression expression})))
  (let [[byte-count-form alignment-form] (rest expression)
        byte-count (stack-allocate-literal "byte-count" byte-count-form)
        alignment (stack-allocate-literal "alignment" alignment-form)]
    (when (zero? byte-count)
      (throw (ex-info "stack-allocate needs at least one byte"
                      {:byte-count byte-count})))
    (when-not (power-of-two? alignment)
      (throw (ex-info (str "stack-allocate alignment must be a power of two, got "
                           alignment)
                      {:alignment alignment})))
    (when (> alignment maximum-stack-alignment)
      (throw (ex-info (str "stack-allocate alignment must be at most "
                           maximum-stack-alignment ", got " alignment)
                      {:alignment alignment})))
    (let [context (:context state)
          block (llvm/hoisted-alloca
                 (:builder state) context (:arena state)
                 (:entry-block state) (:current-block state)
                 (llvm/array-type (llvm/i8-type context) byte-count)
                 alignment)]
      [state block :ptr])))

(defn- compile-cast
  "Compiles (cast value type), the explicit conversion between scalar and
  pointer types. LLVM pointers are opaque, so a pointer to pointer cast
  renames the type without an instruction; an integer of pointer width and a
  pointer convert with ptrtoint and inttoptr. Integers widen with a sign
  extension and narrow with a truncation, a :boolean zero extends, integers
  and floats convert with sitofp and fptosi, and floats extend or truncate.
  An integer and a :boolean never convert, because a :boolean is not an
  integer."
  [state environment expression]
  (when-not (= 3 (count expression))
    (throw (ex-info "cast expects (cast value type)"
                    {:expression expression})))
  (let [[value-form target-form] (rest expression)
        target-type (types/resolve-type (:namespace state) target-form)
        [state value source-type]
        (compile-expression state environment value-form target-type)]
    (when-not (types/value-type? target-type)
      (throw (ex-info (str "cast target is not a value type: "
                           (pr-str target-type))
                      {:type target-type})))
    (let [{:keys [builder context]} state
          destination (llvm/type-for context target-type)
          convert (fn [build] [state (build) target-type])
          unsupported (fn []
                        (throw (ex-info (str "Cannot cast " (pr-str source-type)
                                             " to " (pr-str target-type))
                                        {:source-type source-type
                                         :target-type target-type})))]
      (cond
        (= source-type target-type) [state value target-type]

        (and (types/pointer? source-type) (types/pointer? target-type))
        [state value target-type]

        (and (types/pointer? source-type) (= :i64 target-type))
        (convert #(llvm/build-ptrtoint builder value destination (:arena state) nil))

        (and (= :i64 source-type) (types/pointer? target-type))
        (convert #(llvm/build-inttoptr builder value destination (:arena state) nil))

        (types/pointer? source-type)
        (unsupported)

        (and (= :boolean source-type) (integer-type? target-type))
        (convert #(llvm/build-zext builder value destination (:arena state) nil))

        (and (integer-type? source-type) (integer-type? target-type))
        (convert #(if (= :i64 target-type)
                    (llvm/build-sext builder value destination (:arena state) nil)
                    (llvm/build-trunc builder value destination (:arena state) nil)))

        (and (integer-type? source-type) (float-type? target-type))
        (convert #(llvm/build-sitofp builder value destination (:arena state) nil))

        (and (float-type? source-type) (integer-type? target-type))
        (convert #(llvm/build-fptosi builder value destination (:arena state) nil))

        (and (float-type? source-type) (float-type? target-type))
        (convert #(if (= :f64 target-type)
                    (llvm/build-fpext builder value destination (:arena state) nil)
                    (llvm/build-fptrunc builder value destination (:arena state) nil)))

        :else (unsupported)))))

(defn- compile-type-size
  "Compiles (size-of type) or (align-of type) into an :i64 constant. The
  argument is a type expression, not a value, so it is read at compile
  time."
  [state expression form-name measure]
  (when-not (= 2 (count expression))
    (throw (ex-info (str form-name " expects one type argument")
                    {:expression expression})))
  (let [type (types/resolve-type (:namespace state) (second expression))]
    [state (llvm/const-int-of-type (:context state) :i64 (measure type)) :i64]))

(defn- compile-trap
  "Compiles (trap), which calls llvm.trap and then marks the block
  unreachable. The process aborts instead of continuing with a value the
  program does not have, and a form after a trap is unreachable. It produces
  no value."
  [state _environment expression]
  (when-not (= 1 (count expression))
    (throw (ex-info "trap expects (trap)" {:expression expression})))
  (let [{:keys [context module builder arena]} state
        function-type (llvm/function-type context arena nil [])
        trap (llvm/get-or-add-function
              module (llvm/c-string arena "llvm.trap") function-type)]
    (llvm/build-call builder function-type trap [] arena)
    (llvm/build-unreachable builder)
    [(assoc state :terminated? true :result-value nil :return-type nil) nil nil]))

(defn- base-slice-type
  "The [Slice T] type of the base library for one element type. to-slice and
  the slice macros always mean clodin.core/Slice, even when a namespace
  defines a struct called Slice."
  [element-type]
  (types/resolve-type names/core-namespace
                      [(symbol names/core-namespace "Slice") element-type]))

(defn- compile-to-slice
  "Compiles (to-slice pointer length), the [Slice T] view of a typed pointer
  and an :i64 length. It checks neither that the pointer and length describe
  valid storage nor that the length is non-negative. The one-argument form
  builds a slice from a fixed array place, which does not exist yet."
  [state environment expression]
  (when-not (= 3 (count expression))
    (throw (ex-info (str "to-slice expects (to-slice pointer length); the"
                         " one-argument form needs fixed arrays")
                    {:expression expression})))
  (let [[pointer-form length-form] (rest expression)
        [state pointer pointer-type]
        (compile-expression state environment pointer-form)]
    (when-not (types/typed-pointer? pointer-type)
      (throw (ex-info (str "to-slice expects a typed pointer such as [T :*],"
                           " got " (type-name pointer-type))
                      {:type pointer-type})))
    (let [[state length length-type]
          (compile-expression state environment length-form :i64)]
      (when-not (= :i64 length-type)
        (throw (ex-info (str "to-slice expects an :i64 length, got "
                             (type-name length-type))
                        {:type length-type})))
      (let [slice-type (base-slice-type (types/pointee-type pointer-type))
            context (:context state)
            slice-llvm-type (llvm/type-for context slice-type)
            pointer-index (types/field-index slice-type :pointer)
            length-index (types/field-index slice-type :length)
            with-pointer (llvm/build-insert-value
                          (:builder state)
                          (llvm/const-null slice-llvm-type)
                          pointer pointer-index (:arena state))
            value (llvm/build-insert-value (:builder state) with-pointer length
                                           length-index (:arena state))]
        [state value slice-type]))))

(defn- struct-literal-form?
  "True for [StructName type-arg... initializer], where the initializer is a
  field map, :zeroed or :uninitialized. A plain struct has no type arguments,
  so [Position {:x 1.0}] has two elements; a generic one has one element per
  type argument before the initializer. A type vector never ends in a map or
  an initializer keyword, so the two forms cannot be confused."
  [form]
  (and (vector? form)
       (>= (count form) 2)
       (types/struct-name-form? (first form))
       (let [initializer (peek form)]
         (or (map? initializer)
             (= :zeroed initializer)
             (= :uninitialized initializer)))))

(defn- compile-initializer
  "Compiles the :zeroed and :uninitialized initializer keywords. Both need an
  expected type, because the keyword itself carries none. :zeroed is the
  all-zero value, which is also what an unspecified struct field gets;
  :uninitialized leaves the bytes undefined."
  [state expression expected-type]
  (when-not expected-type
    (throw (ex-info (str expression " needs a type; declare the binding,"
                         " parameter or field type, or use a struct literal")
                    {:expression expression})))
  (let [context (:context state)]
    [state (if (= :zeroed expression)
             (llvm/const-null (llvm/type-for context expected-type))
             (llvm/get-undef context expected-type))
     expected-type]))

(defn- compile-struct-literal
  "Compiles [StructName initializer], a struct value. The map form inserts the
  written fields into a zeroed value, so an unspecified field is zero; a field
  map is evaluated in declaration order. :zeroed and :uninitialized are the
  whole-struct initializers."
  [state environment expression]
  (let [struct-name (first expression)
        initializer (peek expression)
        type-argument-forms (subvec expression 1 (dec (count expression)))
        struct-form (if (seq type-argument-forms)
                      (into [struct-name] type-argument-forms)
                      struct-name)
        struct-type (types/resolve-type (:namespace state) struct-form)
        llvm-type (llvm/type-for (:context state) struct-type)]
    (cond
      (= initializer :zeroed)
      [state (llvm/const-null llvm-type) struct-type]

      (= initializer :uninitialized)
      [state (llvm/get-undef (:context state) struct-type) struct-type]

      (map? initializer)
      (let [fields (types/struct-fields struct-type)
            known (set (map first fields))]
        (doseq [field (keys initializer)]
          (when-not (contains? known field)
            (throw (ex-info (str "The struct " (types/type-text struct-type)
                                 " has no field " (pr-str field))
                            {:type struct-type :field field}))))
        (let [[state value]
              (reduce (fn [[state value] [index [field field-type]]]
                        (if-let [[_ field-form] (find initializer field)]
                          (let [[state field-value field-value-type]
                                (compile-expression state environment field-form
                                                    field-type)]
                            (when-not (= field-type field-value-type)
                              (throw (ex-info
                                      (str "The struct field " field " is "
                                           (pr-str field-type) ", but its value is "
                                           (type-name field-value-type))
                                      {:field field :type field-type
                                       :value-type field-value-type})))
                            [state (llvm/build-insert-value
                                    (:builder state) value field-value index
                                    (:arena state))])
                          [state value]))
                      [state (llvm/const-null llvm-type)]
                      (map-indexed vector fields))]
          [state value struct-type]))

      :else
      (throw (ex-info (str "A struct literal is [StructName {…}], [StructName"
                           " :zeroed] or [StructName :uninitialized], got "
                           (pr-str initializer))
                      {:expression expression})))))

(defn- compile-field-access
  "Compiles (:field object), a struct field read. The object may be a struct
  value or a typed pointer to a struct; a pointer is loaded first, so the
  access reads the struct through the pointer."
  [state environment expression]
  (when-not (= 2 (count expression))
    (throw (ex-info "A field access is (:field object)"
                    {:expression expression})))
  (let [[field object-form] expression
        [state object object-type]
        (compile-expression state environment object-form)
        struct-type (if (types/typed-pointer? object-type)
                      (types/pointee-type object-type)
                      object-type)]
    (when-not (types/struct-type? struct-type)
      (throw (ex-info (str "Cannot read the field " (pr-str field) " of "
                           (type-name object-type) "; it is not a struct")
                      {:type object-type :field field})))
    (let [value (if (types/typed-pointer? object-type)
                  (llvm/build-load (:builder state)
                                   (llvm/type-for (:context state) struct-type)
                                   object (:arena state) nil)
                  object)
          index (types/field-index struct-type field)
          result (llvm/build-extract-value (:builder state) value index
                                           (:arena state))]
      [state result (types/field-type struct-type field)])))

(defn- pointer-struct-place
  "The [state address struct-type] of a typed pointer whose pointee is a
  struct."
  [state pointer pointer-type form-name]
  (let [pointee (types/pointee-type pointer-type)]
    (if (types/struct-type? pointee)
      [state pointer pointee]
      (throw (ex-info (str form-name " needs a pointer to a struct, got "
                           (pr-str pointer-type))
                      {:type pointer-type})))))

(defn- compile-struct-place
  "The address of a struct place and its struct type. A place is a struct
  local, a typed pointer to a struct, or a struct field of one of those. A
  struct parameter is a value, not a place, so it has no address; pass a
  pointer to the struct to set its fields."
  [state environment place-form]
  (cond
    (symbol? place-form)
    (if-let [local (get environment place-form)]
      (cond
        (and (= :local (:kind local)) (types/struct-type? (:type local)))
        [state (:value local) (:type local)]

        (= :param (:kind local))
        (if (types/typed-pointer? (:type local))
          (pointer-struct-place state (:value local) (:type local) "set-field")
          (throw (ex-info (str "Cannot set a field of the struct parameter "
                               place-form
                               "; a parameter is a value, so pass a pointer to"
                               " the struct instead")
                          {:name place-form :type (:type local)})))

        (types/typed-pointer? (:type local))
        (let [pointer (llvm/build-load (:builder state)
                                       (llvm/type-for (:context state)
                                                      (:type local))
                                       (:value local) (:arena state) nil)]
          (pointer-struct-place state pointer (:type local) "set-field"))

        :else
        (throw (ex-info (str "Cannot set a field of " place-form " of type "
                             (type-name (:type local)))
                        {:name place-form :type (:type local)})))
      (if-let [qualified (resolve-global-name (:namespace state) place-form)]
        (let [global-type (globals/global-type qualified)]
          (cond
            (types/struct-type? global-type)
            (throw (ex-info (str "Aggregate global storage is not implemented,"
                                 " so the struct global " qualified
                                 " cannot be written")
                            {:global qualified :type global-type}))

            (and (types/typed-pointer? global-type)
                 (types/struct-type? (types/pointee-type global-type)))
            (let [[state pointer _type] (compile-global-reference state qualified)]
              (pointer-struct-place state pointer global-type "set-field"))

            :else
            (throw (ex-info (str "Cannot set a field of the global " place-form
                                 ", which is neither a struct nor a pointer to"
                                 " one")
                            {:global qualified :type global-type}))))
        (throw (ex-info (str "Cannot set a field of " place-form
                             "; it is not a local, a parameter or a global")
                        {:name place-form}))))

    (and (seq? place-form) (keyword? (first place-form)))
    (let [[field parent-form] place-form]
      (when-not (= 2 (count place-form))
        (throw (ex-info "A field place is (:field place)"
                        {:expression place-form})))
      (let [[state parent-address parent-type]
            (compile-struct-place state environment parent-form)
            index (types/field-index parent-type field)]
        [state (llvm/build-struct-gep
                (:builder state)
                (llvm/type-for (:context state) parent-type)
                parent-address index (:arena state))
         (types/field-type parent-type field)]))

    :else
    (let [[state value value-type]
          (compile-expression state environment place-form)]
      (pointer-struct-place state value value-type "set-field"))))

(defn- compile-set-field
  "Compiles (set-field place :field value). The place is a struct local, a
  typed pointer to a struct or a struct field of one; the write goes through
  the field address, so only that field is stored."
  [state environment expression]
  (when-not (= 4 (count expression))
    (throw (ex-info "set-field expects (set-field place :field value)"
                    {:expression expression})))
  (let [[place-form field value-form] (rest expression)]
    (when-not (keyword? field)
      (throw (ex-info (str "set-field expects a keyword field, got "
                           (pr-str field))
                      {:expression expression :field field})))
    (let [[state place-address struct-type]
          (compile-struct-place state environment place-form)
          index (types/field-index struct-type field)
          field-address (llvm/build-struct-gep
                         (:builder state)
                         (llvm/type-for (:context state) struct-type)
                         place-address index (:arena state))
          field-type (types/field-type struct-type field)
          [state value value-type]
          (compile-expression state environment value-form field-type)]
      (when-not (= field-type value-type)
        (throw (ex-info (str "Cannot set the field " field " of type "
                             (pr-str field-type) " to " (type-name value-type))
                        {:field field :type field-type
                         :value-type value-type})))
      (llvm/build-store (:builder state) value field-address)
      [state nil nil])))

(defn- type-name
  "A readable name for a clodin type. nil means the form produced no value."
  [type]
  (if (nil? type) "no value" (pr-str type)))

(defonce core-loaded
  (atom false))

(defn- require-core!
  "Loads clodin.core once. The flag is set before the require so the core's
  own defproc forms, which run while it loads, do not recurse."
  []
  (when-not @core-loaded
    (reset! core-loaded true)
    (require (symbol names/core-namespace)))
  nil)

(defn- pointer-call-signature
  "Reads the literal signature of a pointer-call: a vector of parameter types
  and a return type, where :void (or nil) means the call produces no value.

  The signature is written at the call site because a function address is a
  pointer and a pointer value carries no signature. LLVM trusts the function
  type it is given, so a mismatch does not fail at build time, it silently
  reinterprets values; this checks everything the written form can be checked
  against."
  ([param-type-forms return-type-form]
   (pointer-call-signature names/core-namespace param-type-forms
                           return-type-form))
  ([referring-namespace param-type-forms return-type-form]
   (when-not (vector? param-type-forms)
     (throw (ex-info "pointer-call expects a literal vector of parameter types"
                     {:param-types param-type-forms})))
   (let [resolve (fn [type-form kind]
                   (try
                     (types/resolve-type referring-namespace type-form)
                     (catch clojure.lang.ExceptionInfo _error
                       (throw (ex-info (str "pointer-call " kind
                                            " is a value type or :void, got "
                                            (pr-str type-form))
                                       {kind type-form})))))]
     (let [param-types (mapv #(resolve % "parameter types are")
                             param-type-forms)]
       (doseq [param-type param-types]
         (when (types/struct-type? param-type)
           (throw (ex-info (str "pointer-call cannot pass the struct value "
                                (types/type-text param-type)
                                "; pass a pointer to it")
                           {:param-type param-type})))
         (when-not (types/value-type? param-type)
           (throw (ex-info (str "pointer-call parameter types are value types, got "
                                (pr-str param-type))
                           {:param-type param-type}))))
       (let [void-return? (or (nil? return-type-form)
                              (= :void return-type-form))
             return-type (when-not void-return?
                           (resolve return-type-form "return type is"))]
         (when-not (or void-return? (types/value-type? return-type))
           (throw (ex-info (str "pointer-call return type is a value type or :void, got "
                                (pr-str return-type-form))
                           {:return-type return-type-form})))
         (when (types/struct-type? return-type)
           (throw (ex-info (str "pointer-call cannot return the struct value "
                                (types/type-text return-type)
                                "; return a pointer to it")
                           {:return-type return-type-form})))
         {:param-types param-types
          :return-type (when-not void-return? return-type)})))))

(deftest test-pointer-call-signature
  (is (= {:param-types [:ptr :i64] :return-type :i32}
         (pointer-call-signature [:ptr :i64] :i32)))
  (is (= {:param-types [] :return-type nil}
         (pointer-call-signature [] :void)))
  (is (= {:param-types [] :return-type nil}
         (pointer-call-signature [] nil)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"literal vector"
                        (pointer-call-signature '(:ptr) :i64)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"parameter types are"
                        (pointer-call-signature [:void] :i64)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"return type is"
                        (pointer-call-signature [] :i8))))

(defn- compile-pointer-call
  "Compiles (pointer-call pointer [param-types] return-type arguments...), an
  indirect call through a :ptr that holds a function address, so clodin source
  can reach a JVM upcall stub or a C function address.

  There is no null guard: a null pointer jumps to address zero and takes the
  process down. A caller whose pointer may be absent tests it first with
  is-null, which is what the print runtime's writer pointer does."
  [state environment expression]
  (when (< (count expression) 4)
    (throw (ex-info (str "pointer-call expects (pointer-call pointer"
                         " [param-types] return-type arguments...)")
                    {:expression expression})))
  (let [[pointer-form param-type-forms return-type-form & argument-forms]
        (rest expression)
        {:keys [param-types return-type]}
        (pointer-call-signature (:namespace state) param-type-forms
                                return-type-form)
        [state pointer-value pointer-type]
        (compile-expression state environment pointer-form)]
    (when-not (types/pointer? pointer-type)
      (throw (ex-info (str "pointer-call expects a :ptr function address, got "
                           (type-name pointer-type))
                      {:type pointer-type})))
    (when-not (= (count argument-forms) (count param-types))
      (throw (ex-info (str "pointer-call signature " (vec param-types) " takes "
                           (count param-types) " arguments, got "
                           (count argument-forms))
                      {:param-types param-types
                       :argument-count (count argument-forms)})))
    (let [[state argument-values argument-types]
          (compile-operands-as state environment argument-forms param-types)]
      (when-not (= argument-types param-types)
        (throw (ex-info (str "Argument types " argument-types
                             " do not match pointer-call parameters " param-types)
                        {:argument-types argument-types
                         :param-types param-types})))
      (let [{:keys [context builder arena]} state
            function-type (llvm/function-type context arena return-type param-types)
            result (llvm/build-call builder function-type pointer-value
                                    argument-values arena)]
        (if return-type
          [state result return-type]
          [state nil nil])))))

(defn- compile-let
  "Compiles (let [name type value ...] body...). The type is always written
  out here, because elaborate-form gives a binding written as [name value] the
  type of its initial value. Every binding gets its own stack slot, so a later
  binding may shadow an earlier one and the initial value of a binding is
  evaluated in the environment of the bindings before it.

  value-needed? false compiles the body in statement position, which a let in
  statement position forwards to its own last body form."
  [state environment expression value-needed?]
  (let [bindings (second expression)
        body-forms (drop 2 expression)]
    (when-not (vector? bindings)
      (throw (ex-info "let expects a vector of bindings" {:expression expression})))
    (when-not (zero? (mod (count bindings) 3))
      (throw (ex-info "let bindings must come in name, type, value triples"
                      {:bindings bindings})))
    (when (empty? body-forms)
      (throw (ex-info "let expects at least one body form" {:expression expression})))
    (let [[state environment]
          (reduce (fn [[state environment] [name type value-form]]
                    (when-not (symbol? name)
                      (throw (ex-info (str "let binding name must be a symbol, got " name)
                                      {:name name})))
                    (llvm/type-for (:context state) type)
                    (let [[state value value-type]
                          (compile-expression state environment value-form type)]
                      (when-not (= type value-type)
                        ;; A declared type is the user's, so a mismatch is their
                        ;; error. An inferred type came from form-type, so a
                        ;; mismatch means the type rule and codegen disagree.
                        (throw (ex-info (if (:inferred (meta name))
                                          (str "The let binding " name
                                               " was inferred as " type
                                               " but compiling its value produced "
                                               (type-name value-type))
                                          (str "let binding " name " is declared as " type
                                               " but its value is " (type-name value-type)))
                                        {:name name :type type :value-type value-type})))
                      (let [alloca (llvm/hoisted-alloca
                                    (:builder state) (:context state) (:arena state)
                                    (:entry-block state) (:current-block state)
                                    (llvm/type-for (:context state) type))
                            _ (llvm/build-store (:builder state) value alloca)]
                        [state (assoc environment name
                                      (cond-> {:type type :value alloca :kind :local}
                                        (:inferred (meta name)) (assoc :inferred? true)))])))
                  [state environment]
                  (partition 3 bindings))]
      (let [inner (compile-body state environment body-forms value-needed?)]
        [inner (:result-value inner) (:return-type inner)]))))

(defn- compile-set
  "Compiles (set name value). A local or parameter is written to its stack
  slot; a global is written through an atomic release store. A set does not
  produce a value. Parameters are raw values and cannot be set."
  [state environment expression]
  (when-not (= 3 (count expression))
    (throw (ex-info "set expects (set name value)" {:expression expression})))
  (let [[name value-form] (rest expression)]
    (when-not (symbol? name)
      (throw (ex-info (str "set expects a local or global name, got " name)
                      {:name name})))
    (if-let [local (get environment name)]
      (do
        (when (= :param (:kind local))
          (throw (ex-info (str "Cannot set the function parameter " name
                               "; parameters are raw llvm values, not stack slots")
                          {:name name})))
        (let [[state value value-type]
              (compile-expression state environment value-form (:type local))]
          (when-not (= (:type local) value-type)
            (throw (ex-info (str "Cannot set " name " of type " (:type local)
                                 " to a value of type " (type-name value-type)
                                 (when (:inferred? local)
                                   "; its type was inferred from its initial value"))
                            {:name name :type (:type local) :value-type value-type})))
          (llvm/build-store (:builder state) value (:value local))
          [state nil nil]))
      (if-let [qualified (resolve-global-name (:namespace state) name)]
        (let [global-type (globals/global-type qualified)
              [state value value-type]
              (compile-expression state environment value-form global-type)]
          (when-not (= global-type value-type)
            (throw (ex-info (str "Cannot set global " name " of type " global-type
                                 " to a value of type " (type-name value-type))
                            {:name name :type global-type :value-type value-type})))
          (compile-global-store state qualified value))
        (throw (ex-info (str "Cannot set unknown local or global: " name)
                        {:symbol name}))))))

(defn- compile-comparison
  "Compiles a binary comparison into an llvm icmp or fcmp instruction.
  The result is a :boolean. Both operands must end up with one type, and a
  numeric literal follows the type the other operand settles on. Pointers
  compare only with =, also across the typed and untyped spelling, which is
  how a null check is written; ordering a pointer is refused."
  [state environment operator operand-forms expected-type]
  (when-not (= 2 (count operand-forms))
    (throw (ex-info (str "Comparison " operator " needs exactly 2 operands")
                    {:operator operator})))
  (let [[state values types]
        (compile-unified-operands state environment operand-forms expected-type)
        pointer-types (filter types/pointer? types)]
    (when (some types/struct-type? types)
      (throw (ex-info (str "Struct values cannot be compared; compare a field"
                           " or the pointer that holds the struct")
                      {:operator operator :types types})))
    (if (seq pointer-types)
      (do
        (when-not (= 2 (count pointer-types))
          (throw (ex-info (str "Cannot compare " (type-name (first types))
                               " with " (type-name (second types)))
                          {:types types})))
        (when-not (= '= operator)
          (throw (ex-info (str "Pointers compare only with =, not " operator)
                          {:operator operator :types types})))
        (let [result (llvm/build-icmp (:builder state) operator
                                      (first values) (second values)
                                      (:arena state))]
          [state result :boolean]))
      (let [distinct-types (distinct types)]
        (when-not (= 1 (count distinct-types))
          (throw (ex-info (str "Mixed operand types " (vec distinct-types)
                               " for comparison " operator)
                          {:operator operator :types types})))
        (let [type (first distinct-types)
              builder (:builder state)
              arena (:arena state)
              result (if (float-type? type)
                       (llvm/build-fcmp builder operator (first values)
                                        (second values) arena)
                       (llvm/build-icmp builder operator (first values)
                                        (second values) arena))]
          [state result :boolean])))))

(defn- compile-boolean-condition
  "Compiles a branching form's condition and checks that it is a :boolean."
  [state environment condition-form form-name]
  (let [[state value type] (compile-expression state environment condition-form)]
    (when-not (= :boolean type)
      (throw (ex-info (str form-name " condition must be a :boolean, got " type)
                      {:form form-name :type type})))
    [state value]))

(defn- label-form?
  "True for a (label name) form, which may resume execution after a
  terminated block."
  [form]
  (and (seq? form) (= 'label (first form))))

(defn- label-name
  "Validates and returns the symbol a label or goto form names."
  [expression form-name]
  (when-not (= 2 (count expression))
    (throw (ex-info (str form-name " expects a label name" {:expression expression}))))
  (let [label-name (second expression)]
    (when-not (symbol? label-name)
      (throw (ex-info (str form-name " label must be a symbol, got "
                           (pr-str label-name))
                      {:expression expression :label label-name})))
    label-name))

(defn- compile-label
  "Compiles (label name) as a basic block. A label is function scoped and
  may be the target of a forward goto. A duplicate definition is an error.
  Falling through from the current block branches to the label block."
  [state environment expression]
  (let [label (label-name expression "label")
        {:keys [context function builder arena labels]} state
        existing (get labels label)]
    (when (:defined? existing)
      (throw (ex-info (str "Label " label " is defined more than once")
                      {:label label})))
    (let [block (or (:block existing)
                    (llvm/new-block context arena (str "label." label)))]
      (when-not existing
        (llvm/append-block function block))
      (when-not (:terminated? state)
        (llvm/build-br builder block))
      (llvm/position-at-end builder block)
      [(assoc state
              :current-block block
              :terminated? false
              :labels (assoc labels label {:block block :defined? true})
              :result-value nil
              :return-type nil)
       nil nil])))

(defn- compile-goto
  "Compiles (goto name) as an unconditional branch. A forward target gets
  its block created now and is filled in when its label is reached."
  [state environment expression]
  (let [label (label-name expression "goto")
        {:keys [context function builder arena labels]} state
        existing (get labels label)
        block (or (:block existing)
                  (llvm/new-block context arena (str "label." label)))]
    (when-not existing
      (llvm/append-block function block))
    (llvm/build-br builder block)
    [(assoc state
            :labels (assoc labels label
                           {:block block
                            :defined? (boolean (:defined? existing))})
            :terminated? true
            :result-value nil
            :return-type nil)
     nil nil]))

(defn- same-block?
  "True when two LLVM block handles name the same block."
  [left right]
  (and left right
       (= (.address ^MemorySegment left) (.address ^MemorySegment right))))

(defn- label-block
  "The block a label names, or an error when no such label exists."
  [state label form-name]
  (let [entry (get (:labels state) label)]
    (when-not entry
      (throw (ex-info (str form-name " refers to unknown label " label)
                      {:label label :form form-name})))
    (:block entry)))

(defn- ensure-label-block
  "Returns [state block] for label, creating and appending the block when
  it is first referenced by a forward branch."
  [state label]
  (let [{:keys [context function arena labels]} state
        existing (get labels label)
        block (or (:block existing)
                  (llvm/new-block context arena (str "label." label)))]
    (when-not existing
      (llvm/append-block function block))
    [(assoc state :labels
            (assoc labels label
                   {:block block
                    :defined? (boolean (:defined? existing))}))
     block]))

(defn- compile-branch
  "Compiles (branch condition then-label else-label) as a conditional
  branch to two labels. It is a statement and marks the current block
  terminated."
  [state environment expression]
  (when-not (= 4 (count expression))
    (throw (ex-info "branch expects (branch condition then-label else-label)"
                    {:expression expression})))
  (let [condition-form (second expression)
        then-label (nth expression 2)
        else-label (nth expression 3)]
    (when-not (symbol? then-label)
      (throw (ex-info "branch then label must be a symbol"
                      {:expression expression})))
    (when-not (symbol? else-label)
      (throw (ex-info "branch else label must be a symbol"
                      {:expression expression})))
    (let [[state condition-value]
          (compile-boolean-condition state environment condition-form "branch")
          [state then-block] (ensure-label-block state then-label)
          [state else-block] (ensure-label-block state else-label)]
      (llvm/build-cond-br (:builder state) condition-value then-block else-block)
      [(assoc state
              :terminated? true
              :result-value nil
              :return-type nil)
       nil nil])))

(defn- type-form?
  "True when form is written as a type rather than as an expression: a
  scalar keyword, :void, a pointer vector, a struct name or a generic struct
  instantiation. Used to recognize an optional type in a position that could
  otherwise hold a value."
  [form]
  (or (keyword? form)
      (and (vector? form) (seq form) (= :* (peek form)))
      (types/struct-name-form? form)
      (types/struct-instantiation-form? form)))

(defn- validate-ssa-type
  "Checks that type is a value type an SSA value may have."
  [type expression]
  (when-not (types/value-type? type)
    (throw (ex-info (str "Unsupported SSA type: " (pr-str type))
                    {:type type :expression expression})))
  type)

(defn- compile-ssa
  "Compiles (ssa name value) or (ssa name type value) as an immutable SSA
  definition in the current block. It produces no language value. A value
  form that does not return, such as a trap, defines nothing: the block is
  already terminated and a phi that names this arm drops the clause."
  [state environment expression expected-type]
  (let [[name explicit-type value-form]
        (cond
          (= 3 (count expression))
          [(second expression) nil (nth expression 2)]
          (= 4 (count expression))
          [(second expression) (types/resolve-type (:namespace state)
                                                   (nth expression 2))
           (nth expression 3)]
          :else
          (throw (ex-info "ssa expects (ssa name value) or (ssa name type value)"
                          {:expression expression})))]
    (when-not (symbol? name)
      (throw (ex-info (str "ssa name must be a symbol, got " (pr-str name))
                      {:expression expression})))
    (when explicit-type (validate-ssa-type explicit-type expression))
    (let [[state value value-type]
          (compile-expression state environment value-form
                              (or explicit-type expected-type))]
      (if (:terminated? state)
        [state nil nil]
        (let [type (or explicit-type value-type)]
          (when-not type
            (throw (ex-info (str "ssa value for " name " produces no value")
                            {:expression expression})))
          (when (and explicit-type (not= explicit-type value-type))
            (throw (ex-info (str "ssa " name " declares " (pr-str explicit-type)
                                 " but its value has type " (pr-str value-type))
                            {:name name :type explicit-type
                             :value-type value-type})))
          [(assoc state
                  :ssa (assoc (:ssa state) name
                              {:value value :type type
                               :block (:current-block state)})
                  :result-value nil
                  :return-type nil)
           nil nil])))))

(defn- compile-phi
  "Compiles a phi as (phi join-label [pred-label value] ...) or
  (phi type join-label [pred-label value] ...). A clause whose predecessor
  does not branch to the join block is ignored, so an if macro can always
  list both arms even when one of them diverges."
  [state environment expression expected-type]
  (let [[explicit-type join-label clause-forms]
        (if (and (>= (count expression) 3)
                 (type-form? (second expression)))
          [(types/resolve-type (:namespace state) (second expression))
           (nth expression 2) (drop 3 expression)]
          [nil (second expression) (drop 2 expression)])]
    (when-not (symbol? join-label)
      (throw (ex-info (str "phi join label must be a symbol, got "
                           (pr-str join-label))
                      {:expression expression})))
    (when explicit-type (validate-ssa-type explicit-type expression))
    (let [join-block (label-block state join-label "phi")
          predecessors (llvm/predecessor-blocks (:function state) join-block)
          clauses (keep (fn [clause]
                          (when-not (and (vector? clause) (= 2 (count clause)))
                            (throw (ex-info "phi clauses must be [label value]"
                                            {:clause clause})))
                          (let [predecessor (nth clause 0)
                                value-name (nth clause 1)]
                            (when-not (symbol? predecessor)
                              (throw (ex-info "phi predecessor must be a label symbol"
                                              {:clause clause})))
                            (when-not (symbol? value-name)
                              (throw (ex-info "phi value must be an SSA name"
                                              {:clause clause})))
                            (let [ssa (get (:ssa state) value-name)
                                  ssa-block (:block ssa)]
                              ;; The label must still name a real block, but the
                              ;; incoming edge is the SSA value's final block: a
                              ;; nested if changes the arm's current block.
                              (label-block state predecessor "phi")
                              (when (and ssa
                                         (some #(same-block? % ssa-block)
                                               predecessors))
                                {:value (:value ssa)
                                 :type (:type ssa)
                                 :block ssa-block}))))
                        clause-forms)
          types (distinct (map :type clauses))
          result-type (or explicit-type (first types))]
      (if (empty? clauses)
        (do
          (llvm/build-unreachable (:builder state))
          [(assoc state
                  :terminated? true
                  :result-value nil
                  :return-type nil)
           nil nil])
        (do
          (when-not (= (count predecessors) (count clauses))
            (throw (ex-info
                    "phi is missing an incoming value for a predecessor"
                    {:predecessors (count predecessors)
                     :clauses (count clauses)})))
          (when-not (or explicit-type (= 1 (count types)))
            (throw (ex-info (str "phi incoming values have mixed types "
                                 (vec types))
                            {:types (vec types)})))
          (when (= :void result-type)
            (throw (ex-info "phi cannot produce :void"
                            {:expression expression})))
          (when (and explicit-type (not= 1 (count types)))
            (throw (ex-info (str "phi incoming values have mixed types "
                                 (vec types))
                            {:types (vec types)})))
          (let [phi (llvm/build-phi (:builder state)
                                    (llvm/type-for (:context state) result-type)
                                    (:arena state))]
            (llvm/add-incoming phi (:arena state)
                               (mapv :value clauses)
                               (mapv :block clauses))
            [state phi result-type]))))))

(defn- compile-expression
  "Compiles one form and returns [state value type].

  expected-type is the type the surrounding form wants, so that a numeric
  literal, which has no type of its own, is read as that type instead of
  64 bit. nil means no expectation, and everything that is not a literal is
  compiled the same way either way. An integer literal that does not fit the
  expected type is an error, so a narrowing never truncates silently."
  ([state environment expression]
   (compile-expression state environment expression nil))
  ([state environment expression expected-type]
   (cond
     (integer? expression)
     (cond
       (and (integer-type? expected-type)
            (not (literal-fits? expression expected-type)))
       (throw (ex-info (str "The integer literal " expression " does not fit in "
                            expected-type)
                       {:literal expression :type expected-type}))

       (integer-type? expected-type)
       [state (llvm/const-int-of-type (:context state) expected-type expression)
        expected-type]

       :else
       [state (llvm/const-int (:context state) expression) :i64])

     (float? expression)
     (let [type (if (float-type? expected-type) expected-type :f64)]
       [state (llvm/const-real (:context state) type expression) type])

     (boolean? expression) [state (llvm/const-int-of-type (:context state) :boolean
                                                          (if expression 1 0))
                            :boolean]
     (string? expression) (compile-string-literal state expression)
     (symbol? expression) (compile-local-reference state environment expression)
     (#{:zeroed :uninitialized} expression)
     (compile-initializer state expression expected-type)
     (vector? expression)
     (if (struct-literal-form? expression)
       (compile-struct-literal state environment expression)
       (throw (ex-info (str "A vector is not an expression; a struct literal"
                            " is [StructName {…}]")
                       {:expression expression})))
     (seq? expression)
     (let [operator (first expression)
           {:keys [context module builder arena] :as state} state]
       (cond
         (keyword? operator)
         (compile-field-access state environment expression)

         (#{'+ '- '* '/} operator)
         (compile-arithmetic state environment operator (rest expression)
                             expected-type)
         (#{'< '<= '> '>= '=} operator)
         (compile-comparison state environment operator (rest expression)
                             expected-type)
         (= operator 'to-float) (compile-to-float state environment expression)
         (= operator 'to-f32) (compile-to-f32 state environment expression)
         (= operator 'to-i32) (compile-to-i32 state environment expression)
         (= operator 'to-i64) (compile-to-i64 state environment expression)
         (= operator 'load) (compile-load state environment expression)
         (= operator 'store) (compile-store state environment expression)
         (= operator 'pointer-add) (compile-pointer-add state environment expression)
         (= operator 'to-pointer) (compile-to-pointer state environment expression)
         (= operator 'pointer-call) (compile-pointer-call state environment expression)
         (= operator 'stack-allocate) (compile-stack-allocate state environment expression)
         (= operator 'cast) (compile-cast state environment expression)
         (= operator 'size-of) (compile-type-size state expression
                                                  "size-of" types/type-size)
         (= operator 'align-of) (compile-type-size state expression
                                                   "align-of" types/type-alignment)
         (= operator 'to-slice) (compile-to-slice state environment expression)
         (= operator 'trap) (compile-trap state environment expression)
         (= operator 'let) (compile-let state environment expression true)
         (= operator 'set) (compile-set state environment expression)
         (= operator 'set-field) (compile-set-field state environment expression)
         (= operator 'do) (compile-do state environment expression true expected-type)
         (= operator 'label) (compile-label state environment expression)
         (= operator 'goto) (compile-goto state environment expression)
         (= operator 'branch) (compile-branch state environment expression)
         (= operator 'ssa) (compile-ssa state environment expression expected-type)
         (= operator 'phi) (compile-phi state environment expression expected-type)
         :else (compile-call state environment operator (rest expression))))
     :else (throw (ex-info (str "Unsupported clodin expression: " expression)
                           {:expression expression})))))

(defn- compile-body
  "Compiles the body expressions in order and returns the emitter state
  extended with the result value and return type of the last expression.
  A body form that produces no value, such as set or a label, leaves the
  result value nil.

  Every form but the last is compiled in statement position, because its value
  is discarded. value-needed? false does the same for the last form, for a body
  whose value is discarded too: a when or do body, or the body of a procedure
  declared :void.

  Once a form terminates the current block, ordinary forms are skipped, but a
  label resumes compilation because it starts a new reachable block.

  expected-type is what the last form's value is wanted as, which a declared
  return type supplies so that a literal body can be the return value."
  ([state environment body-forms]
   (compile-body state environment body-forms true))
  ([state environment body-forms value-needed?]
   (compile-body state environment body-forms value-needed? nil))
  ([state environment body-forms value-needed? expected-type]
   (let [last-index (dec (count body-forms))]
     (reduce (fn [state index]
               (let [body-form (nth body-forms index)]
                 (if (and (:terminated? state)
                          (not (label-form? body-form)))
                   state
                   (let [[state value type]
                         (if (and value-needed? (= index last-index))
                           (compile-expression state environment body-form
                                               expected-type)
                           (compile-statement state environment body-form))]
                     (assoc state :result-value value :return-type type)))))
             (assoc state :result-value nil :return-type nil)
             (range (count body-forms))))))

(defn- compile-do
  "Compiles (do form...) as a sequence. Earlier forms are statements and the
  last form supplies the value unless value-needed? is false."
  [state environment expression value-needed? expected-type]
  (let [state (compile-body state environment (rest expression)
                            value-needed? expected-type)]
    [state (:result-value state) (:return-type state)]))

(defn- compile-statement
  "Compiles a form for its side effects only: any value it produces is
  discarded and the form may produce none at all.

  Statement position propagates into the forms that forward their value, so an
  if compiles both arms as statements and a let compiles its body the same way.
  Every other form is compiled in value position and its value dropped, which
  keeps the rule in one place: a form's subexpressions are always value
  position unless the form itself is a branching or binding form that discards
  its result."
  [state environment expression]
  (let [operator (when (seq? expression) (first expression))]
    (cond
      (= operator 'let) (compile-let state environment expression false)
      (= operator 'do) (compile-do state environment expression false nil)
      :else (let [[state _value _type] (compile-expression state environment expression)]
              [state nil nil]))))

(def ^:private compiler-forms
  "The names the compiler lowers itself. A definition may shadow one, because
  an unqualified reference always means the form, so a procedure or global
  with one of these names is reachable only by its qualified name."
  '#{+ - * / < <= > >= = do label goto branch let set load store
     pointer-add to-pointer to-float to-f32 to-i32 to-i64 stack-allocate
     pointer-call ssa phi cast size-of align-of set-field to-slice trap})

(def ^:private form-type-rules
  "How form-type types a compiler form whose result type is fixed or comes
  from one operand. :operand means the type of the first operand, because
  compile-arithmetic also makes every other operand share it. A nil rule
  means the form produces no value.

  A form whose type depends on more than that, such as load, let or phi, has
  a branch of its own in form-type instead. test-form-type-rules-cover-
  every-compiler-form keeps the two lists together with compiler-forms, and
  form-type refuses to treat an unlisted compiler form as a procedure call."
  '{+ :operand
    - :operand
    * :operand
    / :operand
    < :boolean
    <= :boolean
    > :boolean
    >= :boolean
    = :boolean
    to-float :f64
    to-f32 :f32
    to-i32 :i32
    to-i64 :i64
    pointer-add :operand
    to-pointer :ptr
    stack-allocate :ptr
    size-of :i64
    align-of :i64
    store nil
    set nil
    label nil
    goto nil
    branch nil
    ssa nil
    set-field nil
    trap nil})

(def ^:private form-type-specials
  "The compiler forms whose result type form-type reads from the shape of the
  form itself: the element type of a memory access, the body of a let, the
  sequence of a do, a phi's type, a cast target and the signature of a
  pointer call."
  '#{load let do pointer-call phi cast to-slice})

(deftest test-form-type-rules-cover-every-compiler-form
  (is (= compiler-forms
         (into form-type-specials (keys form-type-rules)))))

(defn- form-type
  "The clodin type a form produces, or nil when it produces no value. This is
  the single place that says what type a form has: elaboration asks it for the
  type of an untyped let binding, return type inference asks it for the type
  of a procedure body, and codegen has to produce a value of the type it
  returns.

  A struct type name resolves to its canonical symbol and a struct literal to
  the struct it names. An if is typed from both arms, because the branch
  produces a value only when they agree. Neither arm is known to diverge
  here, so an early return would have to tell form-type which arms
  terminate."
  [environment form]
  (let [referring-namespace (get environment ::namespace)]
    (cond
      (integer? form) :i64
      (float? form) :f64
      (boolean? form) :boolean
      (string? form) :ptr
      (symbol? form) (or (when-let [local-type (:type (get environment form))]
                           (types/resolve-type referring-namespace local-type))
                         (some-> (resolve-global-name referring-namespace form)
                                 globals/global-type)
                         (when (types/struct-name-form? form)
                           (types/resolve-type referring-namespace form)))
      (vector? form) (when (struct-literal-form? form)
                       (let [struct-name (first form)
                             type-argument-forms
                             (subvec form 1 (dec (count form)))]
                         (types/resolve-type
                          referring-namespace
                          (if (seq type-argument-forms)
                            (into [struct-name] type-argument-forms)
                            struct-name))))
      (seq? form)
      (let [operator (first form)]
        (cond
          (keyword? operator)
          (let [object-type (form-type environment (second form))
                struct-type (if (types/typed-pointer? object-type)
                              (types/pointee-type object-type)
                              object-type)]
            (when (types/struct-type? struct-type)
              (types/field-type struct-type operator)))

          (not (symbol? operator)) nil

          :else
          (do
            (when (and (contains? compiler-forms operator)
                       (not (or (contains? form-type-rules operator)
                                (contains? form-type-specials operator))))
              (throw (ex-info (str "No type rule for the compiler form " operator)
                              {:operator operator :form form})))
            (cond
              (contains? form-type-rules operator)
              (let [rule (get form-type-rules operator)]
                (if (= :operand rule)
                  ;; A literal operand has no type of its own, so the first
                  ;; operand that is not a literal decides, which is the same
                  ;; choice compile-unified-operands makes.
                  (or (some (fn [operand-form]
                              (when-not (adaptable-literal? operand-form)
                                (form-type environment operand-form)))
                            (rest form))
                      (form-type environment (second form)))
                  rule))

              (= operator 'do)
              (when (seq (rest form))
                (body-form-type environment (rest form)))

              (= operator 'phi)
              (let [explicit-type (when (type-form? (second form))
                                    (types/resolve-type referring-namespace
                                                        (second form)))
                    clauses (if explicit-type
                              (drop 3 form)
                              (drop 2 form))]
                (or explicit-type
                    (some (fn [clause]
                            (when (and (vector? clause)
                                       (= 2 (count clause)))
                              (let [value-name (second clause)]
                                (when (symbol? value-name)
                                  (:type (get environment value-name))))))
                          clauses)))

              (= operator 'load)
              (let [arguments (rest form)]
                (case (count arguments)
                  1 (let [pointer-type (form-type environment (first arguments))]
                      (when (types/typed-pointer? pointer-type)
                        (types/pointee-type pointer-type)))
                  2 (types/resolve-type referring-namespace (first arguments))
                  nil))

              (= operator 'cast)
              (when (= 3 (count form))
                (types/resolve-type referring-namespace (nth form 2)))

              (= operator 'to-slice)
              (let [arguments (rest form)]
                (when (= 2 (count arguments))
                  (let [pointer-type (form-type environment (first arguments))]
                    (when (types/typed-pointer? pointer-type)
                      (base-slice-type (types/pointee-type pointer-type))))))

              (= operator 'let)
              (let [[_ bindings & inner-body] form
                    environment
                    (if (vector? bindings)
                      (reduce (fn [environment [name declared-type value-form]]
                                (let [type (or declared-type
                                               (form-type environment
                                                          value-form))]
                                  (if type
                                    (assoc environment name
                                           {:type (types/resolve-type
                                                   referring-namespace type)})
                                    environment)))
                              environment
                              (binding-groups bindings))
                      environment)]
                (body-form-type environment inner-body))

              (= operator 'pointer-call)
              (when (>= (count form) 4)
                (:return-type (pointer-call-signature
                               referring-namespace (nth form 2) (nth form 3))))

              :else
              (let [qualified (names/resolve-name
                               referring-namespace operator
                               procedure-name?)
                    external (get @external-registry (str operator))]
                (if qualified
                  (if (seq (procedure-overloads qualified))
                    (:return-type (resolve-overload-for-forms
                                   environment qualified (rest form)))
                    (generic-call-return-type environment qualified
                                              (rest form)))
                  (:return-type external)))))))
      :else nil)))

(defn- body-form-type
  "The type of the last form in a body, with ssa names added to the
  environment as their definitions are seen."
  [environment forms]
  (loop [environment environment
         forms forms]
    (if-let [form (first forms)]
      (let [remaining (rest forms)]
        (if (and (seq? form) (= 'ssa (first form)))
          (let [name (second form)
                explicit-type (when (= 4 (count form))
                                (types/resolve-type
                                 (get environment ::namespace) (nth form 2)))
                value-index (if explicit-type 3 2)
                value-form (nth form value-index nil)
                type (or explicit-type
                         (when value-form
                           (form-type environment value-form)))]
            (recur (if type
                     (assoc environment name {:type type})
                     environment)
                   remaining))
          (if (seq remaining)
            (recur environment remaining)
            (form-type environment form))))
      nil)))

(defn- literal-default-type
  "The type an untyped literal falls back to when no position expects a type."
  [form]
  (cond
    (integer? form) :i64
    (float? form) :f64
    (string? form) :ptr
    (boolean? form) :boolean))

(defn- overload-score
  "A score for entry against the argument forms, or nil when they cannot
  match. Non literal arguments have to have exactly the parameter type. A
  literal is allowed to adopt a parameter type it fits, and the default type
  of the literal breaks ties between several fitting overloads.

  One argument that does not match makes the whole entry score nil, so the
  reduce stops scoring instead of adding to nil: (min value 32) fails the
  :i32 entry on value and must not then score its literal."
  [environment entry argument-forms]
  (when (= (count argument-forms) (count (:param-types entry)))
    (reduce (fn [score [argument-form param-type]]
              (when (some? score)
                (cond
                  (adaptable-literal? argument-form)
                  (when (literal-fits? argument-form param-type)
                    (+ score (if (= (literal-default-type argument-form)
                                    param-type)
                               1
                               0)))

                  :else
                  (when (= (form-type environment argument-form) param-type)
                    (+ score 2)))))
            0
            (map vector argument-forms (:param-types entry)))))

(deftest test-overload-score
  (let [environment {'narrow {:type :i32}
                     'integer {:type :i64}}
        narrow-pair {:param-types [:i32 :i32]}
        integer-pair {:param-types [:i64 :i64]}]
    (testing "a matching argument scores two and a literal adds its tie break"
      (is (= 2 (overload-score environment narrow-pair '[narrow 2])))
      (is (= 3 (overload-score environment integer-pair '[integer 2]))))
    (testing "an argument that does not match makes the entry score nil"
      (is (nil? (overload-score environment narrow-pair '[integer 2])))
      (is (nil? (overload-score environment narrow-pair '[narrow 2.0])))
      (is (nil? (overload-score environment narrow-pair '[integer 2.0]))))
    (testing "a different arity does not score at all"
      (is (nil? (overload-score environment {:param-types [:i64]} '[integer 2]))))))

(defn- resolve-overload-for-forms
  "Selects the overload of qualified-name that matches argument-forms.
  A name with one overload returns it without checking, so arity and type
  errors still come from the normal call check and keep their messages.
  Several overloads are first narrowed by arity, then scored by the
  argument types; the default type of a literal breaks ties."
  [environment qualified-name argument-forms]
  (let [overloads (procedure-overloads qualified-name)]
    (when (empty? overloads)
      (throw (ex-info (str "Unknown clodin procedure: " qualified-name)
                      {:procedure qualified-name})))
    (if (= 1 (count overloads))
      (first overloads)
      (let [argument-count (count argument-forms)
            by-arity (filter #(= argument-count (count (:param-types %)))
                             overloads)]
        (when (empty? by-arity)
          (throw (ex-info (str "Procedure " qualified-name
                               " has no overload that takes "
                               argument-count " arguments")
                          {:procedure qualified-name
                           :argument-count argument-count
                           :candidates (mapv :param-types overloads)})))
        (let [scored (keep (fn [entry]
                             (when-let [score (overload-score environment
                                                              entry
                                                              argument-forms)]
                               [score entry]))
                           by-arity)]
          (when (empty? scored)
            (throw (ex-info (str "No overload of " qualified-name
                                 " matches the argument types")
                            {:procedure qualified-name
                             :argument-forms (vec argument-forms)
                             :candidates (mapv :param-types by-arity)})))
          (let [best-score (reduce max (map first scored))
                winners (map second (filter #(= best-score (first %)) scored))]
            (if (= 1 (count winners))
              (first winners)
              (throw (ex-info (str "Ambiguous call to " qualified-name
                                   "; more than one overload matches")
                              {:procedure qualified-name
                               :argument-forms (vec argument-forms)
                               :candidates (mapv :param-types winners)})))))))))

(deftest test-form-type
  (let [environment {'integer {:type :i64}
                     'narrow {:type :i32}
                     'single {:type :f32}
                     'ratio {:type :f64}
                     'flag {:type :boolean}
                     'pointer {:type :ptr}}]
    (testing "a literal"
      (is (= :i64 (form-type environment 1)))
      (is (= :f64 (form-type environment 1.5)))
      (is (= :boolean (form-type environment true)))
      (is (= :ptr (form-type environment "text"))))
    (testing "a name reads its type from the environment"
      (is (= :i32 (form-type environment 'narrow))))
    (testing "an operand-typed form takes the first non literal operand type"
      (is (= :f32 (form-type environment '(* single single))))
      (is (= :f64 (form-type environment '(* ratio 2))))
      (is (= :i64 (form-type environment '(max integer integer))))
      (is (= :i32 (form-type environment '(* 2 narrow))))
      (is (= :i32 (form-type environment '(+ narrow 1))))
      (is (= :i64 (form-type environment '(+ 1 2)))))
    (testing "a fixed result type"
      (is (= :boolean (form-type environment '(< integer integer))))
      (is (= :i32 (form-type environment '(to-i32 integer))))
      (is (= :f64 (form-type environment '(to-float integer))))
      (is (= :ptr (form-type environment '(pointer-add pointer 8)))))
    (testing "a memory access takes the element type from its first argument"
      (is (= :f64 (form-type environment '(load :f64 pointer))))
      (is (= :i32 (form-type environment '(load :i32 (pointer-add pointer 4))))))
    (testing "a form that produces no value"
      (is (nil? (form-type environment '(println "text"))))
      (is (nil? (form-type environment '(store :i64 pointer integer))))
      (is (nil? (form-type environment '(set integer integer))))
      (is (nil? (form-type environment '(label after-branch)))))
    (testing "a let reads its body in the environment of its bindings"
      (is (= :f32 (form-type environment '(let [value :f32 single] value)))))
    (testing "the if macro produces the type both arms agree on"
      (is (= :i64
             (form-type environment
                        (macroexpand-clodin-form environment
                                                 '(if flag 1 2) true nil))))
      (is (nil? (form-type environment
                           (macroexpand-clodin-form environment
                                                    '(if flag (set integer 1)
                                                         (set integer 2))
                                                    false nil)))))
    (testing "an untyped compiler form is refused rather than read as a call"
      (with-redefs [compiler-forms (conj compiler-forms 'mystery)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No type rule"
                              (form-type environment '(mystery 1))))))
    (testing "a malformed pointer-call has no type rather than an error"
      (is (nil? (form-type environment '(pointer-call pointer [:i64])))))))

;;; ---------------------------------------------------------------------------
;;; Macros
;;;
;;; A macro is a Clojure function registered by the macro form. Expansion
;;; happens before let elaboration and type inference, so a macro sees source
;;; forms and returns source forms. Compiler forms keep precedence; a macro
;;; named like a compiler form would be unreachable unqualified.
;;; ---------------------------------------------------------------------------

(def ^:dynamic *macro-dependencies*
  "When bound to an atom, macro expansion adds every macro it used to it."
  nil)

(defn- resolve-macro-name
  "The qualified name of the macro operator names, or nil. Compiler forms
  take precedence, so an operator with a compiler form name is never a macro."
  [environment operator]
  (when (and (symbol? operator)
             (not (contains? compiler-forms operator)))
    (names/resolve-name (get environment ::namespace) operator
                        #(get @macro-registry %))))

(defn- invoke-macro
  "Expands one macro call. The macro receives the whole form as &form, the
  environment as &env and the argument forms unchanged, like a Clojure
  macro. The returned form is expanded again by the caller."
  [macro-name environment form]
  (let [macro-entry (get @macro-registry macro-name)
        expansion (apply (:function macro-entry) form environment (rest form))]
    (when *macro-dependencies*
      (swap! *macro-dependencies* conj macro-name))
    expansion))

(defn- core-visible-symbol?
  "True when short names a compiler form, a clodin.core procedure or a
  clodin.core macro. Those are the Clojure syntax-quote resolutions that
  have a clodin meaning when a macro emits them unqualified."
  [short]
  (let [qualified (names/qualified-name names/core-namespace (str short))]
    (or (contains? compiler-forms short)
        (seq (procedure-entries-for-name qualified))
        (get @macro-registry qualified))))

(defn- normalize-macro-symbol
  "Syntax quote resolves an unqualified symbol to clojure.core/name, or to a
  clodin namespace when the name has no Clojure var. When the short name is
  a compiler form, or a clodin.core form, procedure or macro, drop the
  namespace so the generated form means the compiler form or core one."
  [form]
  (if-not (symbol? form)
    form
    (let [short (symbol (name form))
          symbol-namespace (namespace form)]
      (cond
        (and (= "clojure.core" symbol-namespace)
             (core-visible-symbol? short))
        short

        (and (= names/core-namespace symbol-namespace)
             (contains? compiler-forms short))
        short

        :else form))))

(declare macroexpand-clodin-form macroexpand-body-forms)

(defn- macroexpand-body-forms
  "Expands body forms, passing expected type and value-needed only to the
  last form and adding ordinary ssa definitions to the environment seen by
  later macros."
  [environment forms value-needed? expected-type]
  (let [last-index (dec (count forms))]
    (loop [environment environment
           index 0
           result []]
      (if (>= index (count forms))
        result
        (let [last? (= index last-index)
              expanded (macroexpand-clodin-form
                        environment (nth forms index)
                        (and last? value-needed?)
                        (when last? expected-type))
              environment
              (if (and (seq? expanded) (= 'ssa (first expanded)))
                (let [name (second expanded)
                      explicit-type (when (= 4 (count expanded))
                                      (types/normalize-type (nth expanded 2)))
                      value-index (if explicit-type 3 2)
                      value-form (nth expanded value-index nil)
                      type (or explicit-type
                               (when value-form
                                 (form-type environment value-form)))]
                  (if type
                    (assoc environment name {:type type})
                    environment))
                environment)]
          (recur environment (inc index) (conj result expanded)))))))

(defn- macroexpand-clodin-form
  "Recursively expands macro calls before type elaboration. value-needed?
  is whether the position consumes a value and expected-type is the type it
  wants, or nil. Macros receive both as ::value-needed? and
  ::expected-type in &env, and special forms forward them to their value
  positions so nested macros see the same context."
  ([environment form]
   (macroexpand-clodin-form environment form true nil))
  ([environment form expected-type]
   (macroexpand-clodin-form environment form true expected-type))
  ([environment form value-needed? expected-type]
   (cond
     (seq? form)
     (let [operator (normalize-macro-symbol (first form))]
       (if-let [macro-name (resolve-macro-name environment operator)]
         (let [macro-environment (assoc environment
                                        ::expected-type expected-type
                                        ::value-needed? value-needed?)]
           (macroexpand-clodin-form
            macro-environment
            (invoke-macro macro-name macro-environment form)
            value-needed? expected-type))
         (cond
           (= operator 'let)
           (let [[_ bindings & body] form]
             (if (vector? bindings)
               (let [[expanded-bindings binding-environment]
                     (loop [index 0 result [] binding-environment environment]
                       (if (>= index (count bindings))
                         [result binding-environment]
                         (let [binding-name (nth bindings index)
                               annotated? (and (< (inc index) (count bindings))
                                               (type-form? (nth bindings (inc index))))
                               value-index (if annotated? (+ index 2) (inc index))]
                           (when (>= value-index (count bindings))
                             (throw (ex-info (str "let binding " binding-name
                                                  " needs a value")
                                             {:bindings bindings})))
                           (let [value-type (when annotated? (nth bindings (inc index)))
                                 expanded-value (macroexpand-clodin-form
                                                 binding-environment
                                                 (nth bindings value-index)
                                                 true value-type)
                                 binding-type (or value-type
                                                  (form-type binding-environment
                                                             expanded-value))
                                 binding-environment
                                 (if binding-type
                                   (assoc binding-environment binding-name
                                          {:type binding-type})
                                   binding-environment)
                                 result (cond-> (conj result binding-name)
                                          annotated? (conj value-type)
                                          true (conj expanded-value))]
                             (recur (inc value-index) result
                                    binding-environment)))))]
                 (apply list 'let expanded-bindings
                        (macroexpand-body-forms binding-environment body
                                                value-needed? expected-type)))
               (let [expanded (apply list 'let
                                     (map #(macroexpand-clodin-form
                                            environment % true nil)
                                          bindings))]
                 (apply list expanded
                        (macroexpand-body-forms environment body
                                                value-needed? expected-type)))))

           (= operator 'do)
           (apply list 'do
                  (macroexpand-body-forms environment (rest form)
                                          value-needed? expected-type))

           (= operator 'ssa)
           (let [explicit-type (when (= 4 (count form))
                                 (types/normalize-type (nth form 2)))
                 value-index (if explicit-type 3 2)]
             (if (< value-index (count form))
               (let [expanded-value (macroexpand-clodin-form
                                     environment
                                     (nth form value-index)
                                     true
                                     (or explicit-type expected-type))]
                 (if explicit-type
                   (list 'ssa (nth form 1) explicit-type expanded-value)
                   (list 'ssa (nth form 1) expanded-value)))
               (apply list 'ssa
                      (map #(macroexpand-clodin-form environment % true nil)
                           (rest form)))))

           :else
           (let [expanded (apply list operator
                                 (map #(macroexpand-clodin-form
                                        environment % true nil)
                                      (rest form)))]
             (if (meta form) (with-meta expanded (meta form)) expanded)))))
     (vector? form) (mapv #(macroexpand-clodin-form environment % true nil) form)
     (map? form) (into (empty form)
                       (map (fn [[key value]]
                              [key (macroexpand-clodin-form
                                    environment value true nil)]))
                       form)
     (symbol? form) (normalize-macro-symbol form)
     :else form)))

(defn macro-form-type
  "The clodin type a macro argument form produces, after macro expansion. A
  struct name in a declared binding is resolved in the namespace the form
  appears in, so a macro sees the canonical type before elaboration. Used by
  macros that need to choose a statement or value expansion, and by the slice
  macros to find their element type."
  [environment form]
  (when-let [type (form-type environment
                             (macroexpand-clodin-form environment form
                                                      true nil))]
    (types/resolve-type (get environment ::namespace) type)))

(defn- annotate-top-level-expansion
  "Marks the top-level forms an expansion produced and descends into a do
  block, so nested macro calls inherit the same expansion id."
  [form expansion-id macro-names]
  (cond
    (and (seq? form) (= 'do (first form)))
    (apply list 'do
           (map #(annotate-top-level-expansion % expansion-id macro-names)
                (rest form)))

    (seq? form)
    (with-meta form
      (assoc (meta form)
             ::top-level-expansion
             {:id expansion-id :macros macro-names}))

    :else form))

(defn- wrap-top-level-macro
  "Wraps a Clojure macro var so a top-level expansion is recorded before
  Clojure evaluates it. The original function is the one the compiler calls
  for body expansion, where no top-level record is needed."
  [namespace qualified original-function]
  (fn [form environment & arguments]
    (let [inherited (::top-level-expansion (meta form))
          macro-names (conj (or (:macros inherited) #{}) qualified)
          expansion-id (or (:id inherited)
                           (str (swap! macro-expansion-counter inc)))]
      (if inherited
        (swap! top-level-macro-expansions update expansion-id
               #(assoc % :macros macro-names))
        (swap! top-level-macro-expansions assoc expansion-id
               {:namespace namespace
                :form form
                :macros macro-names}))
      (annotate-top-level-expansion
       (apply original-function form environment arguments)
       expansion-id macro-names))))

(defn- reevaluate-top-level-expansions!
  "Evaluates again every recorded top-level macro call that used qualified.
  This regenerates definitions produced by a top-level do expansion; body
  expansion of the generated procedures is handled by reemit-all-bodies!."
  [qualified]
  (let [expansions (filter (fn [[_expansion-id expansion]]
                             (contains? (:macros expansion) qualified))
                           @top-level-macro-expansions)]
    (doseq [[expansion-id {:keys [namespace form]}] expansions]
      (swap! top-level-macro-expansions dissoc expansion-id)
      (binding [*ns* (or (find-ns (symbol namespace)) *ns*)]
        (eval form))))
  nil)

;;; ---------------------------------------------------------------------------
;;; Untyped let bindings
;;;
;;; A let binding is written [name type value] or [name value]. The short form
;;; is elaborated into the typed one at macroexpansion, so codegen,
;;; form-type and the stored AST read a single shape and a type is
;;; inferred exactly once.
;;; ---------------------------------------------------------------------------

(defn- binding-groups
  "Splits a let binding vector into [name annotated-type value-form] triples,
  with a nil annotated-type for a binding written without a type. A type form
  in the second slot is the declared type: a scalar keyword, a pointer vector
  or an upper-case struct name. Any other second element is the value form,
  so [copy original] stays an untyped binding."
  [bindings]
  (when-not (vector? bindings)
    (throw (ex-info "let expects a vector of bindings" {:bindings bindings})))
  (loop [index 0 groups []]
    (if (>= index (count bindings))
      groups
      (let [name (nth bindings index)
            annotated? (and (< (inc index) (count bindings))
                            (type-form? (nth bindings (inc index))))
            value-index (if annotated? (+ index 2) (inc index))]
        (when-not (symbol? name)
          (throw (ex-info (str "let binding name must be a symbol, got "
                               (pr-str name))
                          {:bindings bindings :name name})))
        (when (>= value-index (count bindings))
          (throw (ex-info (str "let binding " name " needs a value: write"
                               " [name value] or [name type value]")
                          {:bindings bindings :name name})))
        (recur (inc value-index)
               (conj groups [name (when annotated? (nth bindings (inc index)))
                             (nth bindings value-index)]))))))

(deftest test-binding-groups
  (testing "a typed binding is a name, type, value triple"
    (is (= '[[value :i64 1]] (binding-groups '[value :i64 1]))))
  (testing "an untyped binding has no declared type"
    (is (= '[[value nil 1]] (binding-groups '[value 1]))))
  (testing "typed and untyped bindings mix"
    (is (= '[[a :i64 1] [b nil 2.0] [c :ptr (stack-allocate 8 8)]]
           (binding-groups '[a :i64 1 b 2.0 c :ptr (stack-allocate 8 8)]))))
  (testing "a typed pointer is a declared type"
    (is (= '[[pointer [:i64 :*] source]]
           (binding-groups '[pointer [:i64 :*] source]))))
  (testing "a keyword inside the value form is not a type"
    (is (= '[[value nil (load :i64 pointer)]]
           (binding-groups '[value (load :i64 pointer)]))))
  (testing "an incomplete binding is an error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a value"
                          (binding-groups '[value 1 other])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a value"
                          (binding-groups '[value :i64])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must be a symbol"
                          (binding-groups '[:i64 1])))))

(declare elaborate-form)

(defn- elaborate-let-bindings
  "Elaborates the bindings of one let inside out: a value form is elaborated
  before the binding that holds it, an untyped binding takes the type of its
  elaborated value, and the next binding sees it. Returns [bindings
  environment], where bindings is the flat name, type, value vector the form
  needs and environment maps every bound name to its type for the body.

  A name whose type was inferred is marked with :inferred metadata, so a
  later mismatch can say that the type is nowhere in the source."
  [environment bindings]
  (loop [groups (binding-groups bindings) typed [] environment environment]
    (if-let [[name annotated-type value-form] (first groups)]
      (let [value-form (elaborate-form environment value-form)
            type (if annotated-type
                   (types/resolve-type (get environment ::namespace)
                                       annotated-type)
                   (form-type environment value-form))]
        (when-not type
          (throw (ex-info (str "Cannot infer the type of the let binding " name
                               ": its initial value " (pr-str value-form)
                               " produces no value")
                          {:name name :value-form value-form})))
        (recur (rest groups)
               (conj typed (if annotated-type
                             name
                             (vary-meta name assoc :inferred true))
                     type value-form)
               (assoc environment name {:type type
                                        :inferred? (not annotated-type)})))
      [typed environment])))

(deftest test-elaborate-let-bindings
  (testing "an untyped binding takes the type of its value"
    (is (= '[value :i64 1] (first (elaborate-let-bindings {} '[value 1])))))
  (testing "a later binding sees the type of an earlier one"
    (is (= '[first-value :i64 1 second-value :i64 first-value]
           (first (elaborate-let-bindings {}
                                          '[first-value 1 second-value first-value])))))
  (testing "the parameter types are visible"
    (is (= '[root :f64 (* value 2)]
           (first (elaborate-let-bindings {'value {:type :f64}}
                                          '[root (* value 2)])))))
  (testing "a declared type is kept"
    (is (= '[value :f32 (to-f32 1.0)]
           (first (elaborate-let-bindings {} '[value :f32 (to-f32 1.0)])))))
  (testing "the returned environment types every bound name"
    (is (= {'value {:type :boolean :inferred? true}}
           (second (elaborate-let-bindings {} '[value (< 1 2)])))))
  (testing "an inferred name is marked and a declared one is not"
    (let [[bindings _environment]
          (elaborate-let-bindings {} '[inferred 1 declared :i64 2])]
      (is (true? (:inferred (meta (nth bindings 0)))))
      (is (nil? (:inferred (meta (nth bindings 3)))))))
  (testing "a value that produces no value has no type to infer"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot infer the type"
                          (elaborate-let-bindings {} '[value (when true 1)])))))

(defn- elaborate-form
  "Returns form with every let binding typed, recursively. A binding written
  without a type is given the type of its initial value; an already typed
  binding keeps its declared type, so elaboration is idempotent. Everything
  downstream reads (let [name type value] ...) only."
  [environment form]
  (if-not (seq? form)
    form
    (let [operator (first form)
          elaborated (if (= operator 'let)
                       (let [[bindings environment]
                             (elaborate-let-bindings environment (second form))]
                         (apply list 'let bindings
                                (map #(elaborate-form environment %)
                                     (drop 2 form))))
                       (apply list operator
                              (map #(elaborate-form environment %)
                                   (rest form))))]
      (if (meta form) (with-meta elaborated (meta form)) elaborated))))

(defn- private-procedure?
  "True when qualified-name names a procedure or generic template that is
  private to its namespace."
  [qualified-name]
  (or (boolean (some :private (procedure-overloads qualified-name)))
      (boolean (some :private (generic-templates-for-name qualified-name)))))

(defn- check-private-reference
  "Throws when operator names a private procedure of another namespace."
  [environment operator]
  (when (and (symbol? operator) (some? (get environment ::namespace)))
    (let [referring-namespace (get environment ::namespace)
          qualified (names/resolve-name referring-namespace operator
                                        procedure-name?)
          defining-namespace (names/qualified-namespace qualified)]
      (when (and qualified
                 (not= referring-namespace defining-namespace)
                 (private-procedure? qualified))
        (throw (ex-info (str "The procedure " qualified " is private to "
                             defining-namespace)
                        {:procedure qualified
                         :namespace referring-namespace}))))))

(defn- check-private-references
  "Refuses every reference to a private procedure of another namespace in a
  source form.

  The check runs on source, before macro expansion, so it covers what a
  programmer writes and not what a macro returns: an expansion may call the
  private procedures of the macro's namespace, which is how print and sqrt
  reach their helpers. A source form that a macro splices into its expansion
  was checked here first, because it was source too."
  [environment form]
  (cond
    (seq? form)
    (do (check-private-reference environment (first form))
        (run! #(check-private-references environment %) (rest form)))
    (vector? form) (run! #(check-private-references environment %) form)
    (map? form) (run! #(check-private-references environment %) (vals form))
    :else nil))

(deftest test-check-private-references
  (let [environment {::namespace "clodin.core"}]
    (testing "a compiler form and a public procedure pass"
      (is (nil? (check-private-references environment '(let [value 1] value))))
      (is (nil? (check-private-references
                 environment '(clodin.core/is-null (to-pointer 0))))))
    (testing "a private procedure of the same namespace passes"
      (with-redefs [procedure-overloads
                    (fn [qualified]
                      (when (= "clodin.core/private-helper" qualified)
                        [{:name "private-helper" :private true}]))]
        (is (nil? (check-private-references
                   environment '(private-helper 1))))
        (testing "but not from another namespace, qualified or not"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"private to clodin.core"
               (check-private-references
                {::namespace "my.ns"} '(clodin.core/private-helper 1))))
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"private to clodin.core"
               (check-private-references {::namespace "my.ns"} '(private-helper 1)))))
        (testing "and not when it is an operand of a macro call"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"private to clodin.core"
               (check-private-references
                {::namespace "my.ns"} '(when true (private-helper 1))))))))))

(defn- prepare-body-forms
  "Macroexpands source-forms with the expected type and value context of
  the last form and elaborates the result. Returns
  [elaborated-forms used-macro-names]."
  ([environment source-forms]
   (prepare-body-forms environment source-forms true nil))
  ([environment source-forms expected-type]
   (prepare-body-forms environment source-forms true expected-type))
  ([environment source-forms value-needed? expected-type]
   (run! #(check-private-references environment %) source-forms)
   (let [dependencies (atom #{})
         expanded (binding [*macro-dependencies* dependencies]
                    (macroexpand-body-forms environment source-forms
                                            value-needed? expected-type))]
     [(mapv #(elaborate-form environment %) expanded) @dependencies])))

(deftest test-elaborate-form
  (testing "an untyped binding is given the type of its value"
    (is (= '(let [value :i64 1] value)
           (elaborate-form {} '(let [value 1] value)))))
  (testing "a typed binding is left alone"
    (is (= '(let [value :i64 start] value)
           (elaborate-form {'start {:type :i64}}
                           '(let [value :i64 start] value)))))
  (testing "nested lets and branches are elaborated"
    (is (= '(if flag (let [value :i64 1] value) (let [ratio :f64 0.5] ratio))
           (elaborate-form {'flag {:type :boolean}}
                           '(if flag
                              (let [value 1] value)
                              (let [ratio 0.5] ratio))))))
  (testing "elaboration is idempotent"
    (is (= (elaborate-form {} '(let [value 1] value))
           (elaborate-form {} (elaborate-form {} '(let [value 1] value))))))
  (testing "every other form is traversed structurally"
    (is (= '(< (load :i64 pointer) (let [limit :i64 8] limit))
           (elaborate-form {'pointer {:type :ptr}}
                           '(< (load :i64 pointer) (let [limit 8] limit)))))))

;;; Procedure -> bitcode
;;; ---------------------------------------------------------------------------

(defn- build-procedure!
  "Builds the LLVM IR for a single procedure through the C API and returns
  {:bitcode byte[] :return-type ... :result-value ... :callees {...}}.
  name is the public procedure name used in error messages and string
  symbol names; emitted-name is the function and module symbol. In
  reloadable mode emitted-name is foo$N, in monolithic mode it is foo.

  statement-body? means the procedure declared :void, so its body is compiled
  in statement position and whatever the last form produces is discarded."
  [referring-namespace name emitted-name param-names param-types return-type
   body-forms statement-body?]
  (let [arena (Arena/ofConfined)
        context (llvm/new-context)
        module (llvm/new-module context (str emitted-name))
        function-type (llvm/function-type context arena return-type param-types)]
    (try
      (let [function (llvm/add-function module (llvm/c-string arena (str emitted-name))
                                        function-type)
            builder (llvm/new-builder context)
            entry-block (llvm/append-entry-block function builder context arena "entry")
            state {:arena arena :context context :module module :builder builder
                   :function function :entry-block entry-block :current-block entry-block
                   :procedure-name emitted-name :string-counter 0
                   :namespace referring-namespace
                   :callees {} :globals #{} :labels {} :ssa {}}
            ;; The namespace lets form-type resolve a struct name in an
            ;; argument form while codegen unifies a generic call.
            environment (into {::namespace referring-namespace}
                              (map (fn [param-name param-type index]
                                     [param-name {:type param-type
                                                  :value (llvm/get-param function index)
                                                  :kind :param}])
                                   param-names param-types (range)))
            state (compile-body state environment body-forms
                                (not statement-body?) return-type)
            result-value (:result-value state)
            effective-return-type (or return-type (:return-type state))]
        (doseq [[label {:keys [defined?]}] (:labels state)]
          (when-not defined?
            (throw (ex-info (str "Procedure " name " has no label " label)
                            {:procedure name :label label}))))
        (when (and (not (:terminated? state))
                   effective-return-type return-type result-value
                   (not= return-type (:return-type state)))
          (throw (ex-info (str "Procedure " name " declares return type "
                               return-type " but its body produces "
                               (:return-type state))
                          {:procedure name
                           :return-type return-type
                           :body-type (:return-type state)
                           :ast body-forms})))
        ;; A terminated body already ended every path in a terminator, so there
        ;; is nothing left to return from.
        (when-not (:terminated? state)
          (if effective-return-type
            (do (when-not result-value
                  (throw (ex-info (str "Procedure " name " has no value to return")
                                  {:procedure name :return-type effective-return-type})))
                (llvm/build-ret builder result-value))
            (llvm/build-ret-void builder)))
        (llvm/dispose-builder builder)
        (llvm/verify module arena)
        (let [bitcode (llvm/write-bitcode module)]
          {:bitcode bitcode
           :return-type effective-return-type
           :result-value result-value
           :callees (:callees state)
           :globals (:globals state)}))
      (finally
        (llvm/dispose-module module)
        (llvm/dispose-context context)
        (.close arena)))))

;;; ---------------------------------------------------------------------------
;;; Reloadable mode: stubs, body modules, installation
;;;
;;; A reloadable procedure is a stable stub module (a pointer cell plus a
;;; thunk that loads it atomically) and one body module per compilation.
;;; Redefinition adds a body module and calls the stub's setter, so callers
;;; keep calling the same symbol and running native loops see the new body.
;;; ---------------------------------------------------------------------------

(defn- install-writer!
  "Points clodin.core/clodin-write at the JVM upcall stub, so a print from
  native code reaches the calling thread's *out*. Every build has to do this:
  a monolithic rebuild reinitialises global storage from the source initial
  value, and a reset drops it. Offline builds never call it, so the writer
  stays null and write-to-out falls back to write(1, ...).

  The global's storage must already be recorded, which is why the callers run
  this after installing or linking it: writing through a global with no
  address would ask ensure-storage! for one, and in monolithic mode that hook
  compiles the module again while the current build is still in progress."
  [jit]
  (let [qualified (names/qualified-name names/core-namespace "clodin-write")]
    (when-let [entry (globals/entry qualified)]
      ;; Both checks matter: with no recorded address, writing would ask
      ;; ensure-storage! for one and compile the module again.
      (when (and (:address entry) (= jit (:jit entry)))
        (globals/write-value! qualified (print/writer-address)))))
  nil)

(defn- ensure-jit!
  "Returns the long-lived LLJIT, creating it on first use. Reloadable mode
  keeps one JIT for the session; reset-module! disposes it."
  []
  (or @current-jit
      (locking compile-lock
        (or @current-jit
            (let [arena (Arena/ofConfined)]
              (try
                (llvm/init-targets!)
                (let [jit (llvm/create-jit arena)]
                  (reset! current-jit jit)
                  (install-globals! jit)
                  jit)
                (finally
                  (.close arena))))))))

(defn- global-storage-module
  "Builds a module that defines one global variable per spec, with the
  initial value as its initializer. The module owns the storage, so it is
  added to the JIT exactly once per generation and procedure modules only
  declare the symbol."
  [context specs arena]
  (let [module (llvm/new-module context "globals")]
    (doseq [[symbol type initial-value] specs]
      (let [storage (globals/storage-type type)
            global (llvm/add-global module
                                    (llvm/type-for context storage)
                                    (llvm/c-string arena (str symbol)))]
        (llvm/set-alignment global (globals/storage-size type))
        (llvm/set-initializer
         global
         (globals/constant-value context type initial-value))))
    module))

(defn- record-global-address!
  "Records the address of a global's storage in jit, given its native symbol.
  The storage module (and therefore the symbol) must already be loaded."
  [jit symbol]
  (let [arena (Arena/ofConfined)]
    (try
      (let [address (llvm/lookup-address jit (llvm/c-string arena (str symbol)) arena)]
        (when-not address
          (throw (ex-info (str "JIT has no global storage for " symbol)
                          {:global symbol})))
        (let [name (some (fn [[name entry]]
                           (when (= symbol (:symbol entry)) name))
                         @globals/registry)]
          (globals/install! name symbol address jit)))
      (finally
        (.close arena)))))

(defn- record-global-addresses!
  "Records the addresses of every global declared by the given symbols. Used
  after a monolithic build, where the storage is linked into the procedure
  module itself rather than installed separately."
  [jit symbols]
  (doseq [symbol symbols]
    (record-global-address! jit symbol)))

(defn- install-globals!
  "Adds the storage module for every registered global whose symbol has no
  storage in jit, then records each global's address. Globals that are
  already installed in this JIT generation are left alone, so redefining a
  procedure never reinitialises a global. Returns the set of installed native
  symbols.

  This is the reloadable-mode path, where the JIT is long lived and storage
  needs its own stable module. A monolithic build links the storage into the
  procedure module instead and only records the addresses."
  [jit]
  (locking compile-lock
    (let [already (globals/installed-symbols jit)
          pending (into []
                        (remove (fn [[symbol _type _value]]
                                  (contains? already symbol)))
                        (globals/storage-specs))]
      (when (seq pending)
        (let [arena (Arena/ofConfined)]
          (try
            (let [context (llvm/new-context)
                  module (global-storage-module context pending arena)
                  added? (volatile! false)]
              (try
                (llvm/verify module arena)
                (vreset! added? true)
                (llvm/add-module-to-jit! jit module context)
                ;; On success the JIT owns the module and its context, so
                ;; neither may be disposed here.
                (doseq [[symbol _type _initial-value] pending]
                  (record-global-address! jit symbol))
                (finally
                  (when-not @added?
                    (llvm/dispose-module module)
                    (llvm/dispose-context context)))))
            (finally
              (.close arena))))))
    (install-writer! jit)
    (globals/installed-symbols jit)))

(defn- ensure-global-storage!
  "Makes sure the current JIT generation holds storage for every global. This
  is the lazy hook the JVM side of a global calls before its first access, so
  @running? works before any procedure has been invoked.

  In monolithic mode the whole procedure module and the global storage modules
  share one JIT that is replaced on every rebuild, so the build has to run
  first; installing storage into a throwaway JIT would lose it on the next
  compile. In reloadable mode the JIT is long lived, so only the storage
  modules are missing."
  []
  (locking compile-lock
    (if (= @build-mode :monolithic)
      (do (compile-module!)
          (when-let [jit @current-jit]
            (install-globals! jit)))
      (install-globals! (ensure-jit!)))
    nil))

(reset! globals/ensure-storage! ensure-global-storage!)

(defn- downcall-handle
  "Builds a panama downcall handle for a JIT symbol address."
  [address return-type param-types]
  (when-not address
    (throw (ex-info "JIT symbol has no address" {:address address})))
  (.downcallHandle (Linker/nativeLinker)
                   (MemorySegment/ofAddress (long address))
                   (function-descriptor return-type param-types)
                   (make-array Linker$Option 0)))

(defn- install-stub!
  "Builds and adds the stub module for stub-symbol: an atomic pointer cell,
  the stable thunk that loads it, and the setter that stores into it. A stub
  is installed once and never recreated. Returns its addresses and setter
  handle."
  [stub-symbol param-types return-type]
  (let [jit (ensure-jit!)
        arena (Arena/ofConfined)]
    (try
      (let [context (llvm/new-context)
            module (llvm/new-module context stub-symbol)
            pointer (llvm/pointer-type context)
            cell (llvm/add-global module pointer
                                  (llvm/c-string arena (str stub-symbol "$cell")))
            thunk-type (llvm/function-type context arena return-type param-types)
            thunk (llvm/add-function module (llvm/c-string arena stub-symbol) thunk-type)
            builder (llvm/new-builder context)
            _ (llvm/append-entry-block thunk builder context arena "entry")
            code (llvm/build-atomic-load builder pointer cell arena "code" 8)
            arguments (mapv #(llvm/get-param thunk %) (range (count param-types)))
            result (llvm/build-call builder thunk-type code arguments arena)
            _ (if return-type
                (llvm/build-ret builder result)
                (llvm/build-ret-void builder))
            _ (llvm/dispose-builder builder)
            ;; The cell starts at an unbound body rather than null, so a call
            ;; that races an install traps in abort instead of jumping to
            ;; address zero. The unbound body has the stub's signature.
            abort-type (llvm/function-type context arena nil [])
            abort (llvm/add-function module (llvm/c-string arena "abort") abort-type)
            unbound (llvm/add-function module
                                       (llvm/c-string arena (str stub-symbol "$unbound"))
                                       thunk-type)
            unbound-builder (llvm/new-builder context)
            _ (llvm/append-entry-block unbound unbound-builder context arena "entry")
            _ (llvm/build-call unbound-builder abort-type abort [] arena)
            _ (llvm/build-unreachable unbound-builder)
            _ (llvm/dispose-builder unbound-builder)
            _ (llvm/set-initializer cell unbound)
            thunk-type (llvm/function-type context arena return-type param-types)
            thunk (llvm/add-function module (llvm/c-string arena stub-symbol) thunk-type)
            builder (llvm/new-builder context)
            _ (llvm/append-entry-block thunk builder context arena "entry")
            code (llvm/build-atomic-load builder pointer cell arena "code" 8)
            arguments (mapv #(llvm/get-param thunk %) (range (count param-types)))
            result (llvm/build-call builder thunk-type code arguments arena)
            _ (if return-type
                (llvm/build-ret builder result)
                (llvm/build-ret-void builder))
            _ (llvm/dispose-builder builder)
            setter-type (llvm/function-type context arena nil [:ptr])
            setter (llvm/add-function module (llvm/c-string arena (str stub-symbol "$set"))
                                      setter-type)
            setter-builder (llvm/new-builder context)
            _ (llvm/append-entry-block setter setter-builder context arena "entry")
            _ (llvm/build-atomic-store setter-builder (llvm/get-param setter 0) cell arena 8)
            _ (llvm/build-ret-void setter-builder)
            _ (llvm/dispose-builder setter-builder)
            _ (llvm/verify module arena)
            added? (volatile! false)]
        (try
          (vreset! added? true)
          (llvm/add-module-to-jit! jit module context)
          (let [thunk-address (llvm/lookup-address jit (llvm/c-string arena stub-symbol) arena)
                setter-address (llvm/lookup-address
                                jit (llvm/c-string arena (str stub-symbol "$set")) arena)]
            {:thunk-address thunk-address
             :setter-address setter-address
             :setter-handle (downcall-handle setter-address nil [:ptr])})
          (finally
            (when-not @added?
              (llvm/dispose-module module)
              (llvm/dispose-context context)))))
      (finally
        (.close arena)))))

(defn- install-body!
  "Adds body bitcode as a new module and points the stub's cell at it. The
  old body stays mapped, so a native frame executing it is not disturbed."
  [stub-symbol body-symbol bitcode]
  (let [stub (get @installed-stubs stub-symbol)
        _ (when-not stub
            (throw (ex-info (str "No installed stub " stub-symbol)
                            {:stub stub-symbol})))
        jit (ensure-jit!)
        arena (Arena/ofConfined)]
    (try
      (let [context (llvm/new-context)
            module (llvm/parse-bitcode context bitcode arena)
            added? (volatile! false)]
        (try
          (when-not (= :none @optimization-level)
            (llvm/optimize-module! module arena @optimization-level))
          (vreset! added? true)
          (llvm/add-module-to-jit! jit module context)
          (let [body-address (llvm/lookup-address jit (llvm/c-string arena body-symbol) arena)]
            (when-not body-address
              (throw (ex-info (str "JIT has no body symbol " body-symbol)
                              {:body body-symbol})))
            (.invokeWithArguments (:setter-handle stub)
                                  (object-array [(MemorySegment/ofAddress (long body-address))]))
            body-address)
          (finally
            (when-not @added?
              (llvm/dispose-module module)
              (llvm/dispose-context context)))))
      (finally
        (.close arena)))))

(defn- ensure-stub-for-entry!
  "Gives entry a stub symbol for its signature, minting and installing one
  if needed, and keeps the JVM thunk handle in step with the current stub.
  name is the entry's qualified name; the stub symbol is minted from the
  native symbol, so the namespace is part of it."
  [name entry]
  (let [signature (procedure-signature entry)
        stubs (:stubs entry {})
        revision (inc (:sig-counter entry 0))
        base-symbol (procedure-symbol entry)
        stub-symbol (or (get stubs signature)
                        (if (= revision 1)
                          base-symbol
                          (str base-symbol "$sig" revision)))
        entry (assoc entry
                     :stubs (assoc stubs signature stub-symbol)
                     :sig-counter revision
                     :stub-symbol stub-symbol
                     :stub-signature signature)]
    (when-not (contains? @installed-stubs stub-symbol)
      (let [stub (install-stub! stub-symbol (:param-types entry) (:return-type entry))]
        (swap! installed-stubs assoc stub-symbol
               (merge stub {:procedure name :signature signature}))))
    (if (types/boundary-signature? (:param-types entry) (:return-type entry))
      (when (not= stub-symbol (:stub-symbol (get @procedure-handles name)))
        (let [stub (get @installed-stubs stub-symbol)]
          (swap! procedure-handles assoc name
                 {:stub-symbol stub-symbol
                  :handle (downcall-handle (:thunk-address stub)
                                           (:return-type entry)
                                           (:param-types entry))})))
      (swap! procedure-handles dissoc name))
    entry))

(defn- inference-environment
  "The environment form-type resolves names in: the parameters plus the
  namespace the body is written in, which unqualified calls and global
  references resolve against."
  [referring-namespace param-names param-types]
  (into {::namespace referring-namespace}
        (map (fn [param-name param-type] [param-name {:type param-type}])
             param-names param-types)))

(defn- infer-return-type
  "The return type inferred from an entry's AST, or nil for a void body."
  [entry]
  (body-form-type (inference-environment (:namespace entry)
                                         (:param-names entry)
                                         (:param-types entry))
                  (:ast entry)))

(defn- settle-signatures!
  "Recomputes every inferred return type until the registry is consistent.
  A return-type change can change the inferred return type of a caller, so
  a single pass is not enough. Explicit return types are never changed."
  []
  (let [limit (inc (count @procedure-registry))]
    (loop [iteration 0]
      (let [changed? (volatile! false)]
        (doseq [[name entry] @procedure-registry]
          (when-not (:explicit-return-type entry)
            (let [inferred (infer-return-type entry)]
              (when (not= inferred (:return-type entry))
                (swap! procedure-registry assoc-in [name :return-type] inferred)
                (vreset! changed? true)))))
        (when @changed?
          (when (>= iteration limit)
            (throw (ex-info "Inferred procedure return types did not settle" {})))
          (recur (inc iteration))))))
  nil)

(defn- reexpand-all-procedures!
  "Macroexpands and elaborates every procedure from its source forms and
  updates its stored AST and macro dependencies. Re-emitting all procedures
  is the deliberate coarse response to a macro redefinition."
  []
  (doseq [[name entry] @procedure-registry]
    (let [source-forms (or (:source-ast entry) (:ast entry))
          environment (inference-environment (:namespace entry)
                                             (:param-names entry)
                                             (:param-types entry))
          [ast macros] (prepare-body-forms
                        environment source-forms
                        (not= :void (:explicit-return-type entry))
                        (when-not (= :void (:explicit-return-type entry))
                          (:explicit-return-type entry)))]
      (swap! procedure-registry assoc name
             (assoc entry
                    :source-ast source-forms
                    :ast ast
                    :macros macros))))
  nil)

(defn- reemit-all-bodies!
  "Rebuilds every registered procedure from its AST in the current mode.
  Monolithic mode re-emits public names and marks the module dirty for the
  next whole-module build. Reloadable mode assigns a stub to every entry
  first, then builds every body, then installs them, so a codegen failure
  leaves the old bodies playing. Signature changes are handled by a full
  re-emission: return types are inferred, and the fixpoint above needs all
  entries to agree before any body is emitted."
  []
  (reexpand-all-procedures!)
  (settle-signatures!)
  (if (= @build-mode :monolithic)
    (do
      (doseq [[name entry] @procedure-registry]
        (let [{:keys [bitcode callees globals]}
              (binding [*call-target* :public]
                (build-procedure! (:namespace entry) (:name entry)
                                  (procedure-symbol entry)
                                  (:param-names entry) (:param-types entry)
                                  (:return-type entry) (:ast entry)
                                  (void-declared? entry)))]
          (swap! procedure-registry assoc name
                 (assoc entry
                        :bitcode bitcode
                        :callees callees
                        :globals globals
                        :body-symbol (procedure-symbol entry)
                        :stub-symbol nil
                        :stub-signature nil
                        :stubs {}
                        :sig-counter 0))))
      (reset! module-dirty true))
    (let [_ (install-globals! (ensure-jit!))
          entries (into {} (map (fn [[name entry]]
                                  [name (ensure-stub-for-entry! name entry)])
                                @procedure-registry))
          _ (swap! procedure-registry merge entries)
          pending (into {}
                        (map (fn [[name entry]]
                               (let [body-symbol (next-body-symbol (procedure-symbol entry))
                                     {:keys [bitcode callees globals]}
                                     (binding [*call-target* :stub]
                                       (build-procedure! (:namespace entry)
                                                         (:name entry)
                                                         body-symbol
                                                         (:param-names entry)
                                                         (:param-types entry)
                                                         (:return-type entry)
                                                         (:ast entry)
                                                         (void-declared? entry)))]
                                 [name {:body-symbol body-symbol
                                        :bitcode bitcode
                                        :callees callees
                                        :globals globals}]))
                             entries))]
      (doseq [[name {:keys [body-symbol bitcode callees globals]}] pending]
        (let [entry (get @procedure-registry name)]
          (install-body! (:stub-symbol entry) body-symbol bitcode)
          (swap! procedure-registry assoc name
                 (assoc entry
                        :body-symbol body-symbol
                        :bitcode bitcode
                        :callees callees
                        :globals globals
                        :generation (inc (:generation entry 0))))))))
  nil)

(defn define-var!
  "Defines or redefines a global from already parsed parts. The defvar macro
  calls this at macro expansion time; tests call it directly.

  defvar always initialises: a first definition stores initial-value in fresh
  storage. A redefinition with the same type keeps the live value, like
  defonce, and only records the new source initial value. A redefinition with
  a different type mints a new native symbol and reinstalls storage, then
  re-emits every procedure so already-compiled code reads the new layout.

  Returns the new global entry."
  [namespace name type initial-value]
  (locking compile-lock
    (let [[entry type-changed?] (globals/register! namespace name type initial-value)]
      (cond
        type-changed?
        (do
          (when (= @build-mode :reloadable)
            (let [jit (ensure-jit!)]
              (install-globals! jit)
              (reemit-all-bodies!)))
          (when (= @build-mode :monolithic)
            (reemit-all-bodies!))
          entry)

        (= @build-mode :monolithic)
        (do
          (reset! module-dirty true)
          entry)

        :else
        (do
          (when @current-jit
            (install-globals! @current-jit))
          entry)))))

(defn- check-procedure-definition!
  "The checks every procedure definition shares, whether it is concrete or a
  generic template: a valid short name, clodin.core loaded, a warning about an
  extern of the same name, static procedures refused in reloadable mode and a
  macro of the same name refused."
  [namespace name static?]
  (names/valid-short-name! "Procedure" name)
  ;; clodin.core holds the procedures visible unqualified everywhere, such as
  ;; not, so it has to be loaded before a body that may call one is compiled.
  (when-not (= namespace names/core-namespace)
    (require-core!))
  (when (contains? @external-registry name)
    (warn! (str "procedure " (names/qualified-name namespace name)
                " has the same name as the external function " name
                "; an unqualified call from another namespace reaches the"
                " extern")))
  (when (and static? (= @build-mode :reloadable))
    (throw (ex-info "Static procedures are not implemented yet"
                    {:procedure name})))
  (when (get @macro-registry (names/qualified-name namespace name))
    (throw (ex-info (str "Procedure " (names/qualified-name namespace name)
                         " conflicts with a macro of the same name")
                    {:procedure name
                     :macro (names/qualified-name namespace name)}))))

(defn- define-proc-1!
  "Defines or redefines a concrete procedure from already parsed parts. The
  defproc macro calls this at macro expansion time; tests call it directly.

  Procedures are overloaded by parameter types and arity. A definition with
  the same parameter types replaces that overload, even when its return type
  changes; a definition with another parameter list adds an overload. The
  first overload keeps its plain native symbol, later ones get a symbol
  suffix derived from the parameter types.

  In monolithic mode the body is emitted under the public symbol and the
  whole module is rebuilt lazily on the next call. In reloadable mode the
  stub is installed on first definition and a redefinition installs one new
  body. A return type change re-emits every body because inferred return
  types must settle across the whole call graph.

  private? marks the procedure as an implementation detail of its namespace:
  source in another namespace cannot name it, though a macro expansion can.
  It is optional and defaults to false."
  [namespace name param-names param-types body-forms explicit-return-type static?
   & [private?]]
  (check-procedure-definition! namespace name static?)
  (when (some #{:void} param-types)
    (throw (ex-info (str "Procedure " name " cannot take a :void parameter")
                    {:procedure name :param-types (vec param-types)})))
  (doseq [param-type param-types]
    (when-not (types/value-type? param-type)
      (throw (ex-info (str "Procedure " name
                           " has an unsupported parameter type "
                           (pr-str param-type))
                      {:procedure name :param-type param-type}))))
  (when (and explicit-return-type
             (not= :void explicit-return-type)
             (not (types/value-type? explicit-return-type)))
    (throw (ex-info (str "Procedure " name " declares an unsupported return type "
                         (pr-str explicit-return-type))
                    {:procedure name :return-type explicit-return-type})))
  (let [environment (inference-environment namespace param-names param-types)
        ;; Macros expand before let elaboration and inference, so everything
        ;; below reads the expanded, typed forms. The source forms are kept
        ;; so a macro redefinition can expand this procedure again.
        source-forms (vec body-forms)
        [body-forms macro-dependencies] (prepare-body-forms
                                         environment source-forms
                                         (not= :void explicit-return-type)
                                         (when-not (= :void explicit-return-type)
                                           explicit-return-type))
        ;; A declared return type is never inferred, and :void means the body
        ;; is a statement, so there is no value to infer from.
        inferred (when-not explicit-return-type
                   (body-form-type environment body-forms))
        return-type (if (= :void explicit-return-type)
                      nil
                      (or explicit-return-type inferred))
        definition {:namespace namespace
                    :name name
                    :param-names (vec param-names)
                    :param-types (vec param-types)
                    :return-type return-type
                    :explicit-return-type explicit-return-type
                    :source-ast source-forms
                    :ast body-forms
                    :macros macro-dependencies
                    :private (boolean private?)
                    :kind (if static? :static :reloadable)}]
    (locking compile-lock
      (let [qualified (names/qualified-name namespace name)
            [registry-key symbol-suffix existing]
            (procedure-overload-identity qualified (:param-types definition))
            definition (assoc definition
                              :qualified-name qualified
                              :registry-key registry-key
                              :symbol-suffix symbol-suffix)
            return-type-changed? (and existing
                                      (not= return-type (:return-type existing)))]
        (cond
          (= @build-mode :monolithic)
          (if return-type-changed?
            (let [snapshot @procedure-registry]
              (swap! procedure-registry assoc registry-key
                     (merge existing definition))
              (try
                (reemit-all-bodies!)
                (catch Throwable error
                  (reset! procedure-registry snapshot)
                  (throw error))))
            (let [emitted-name (procedure-symbol definition)
                  {:keys [bitcode callees globals]}
                  (binding [*call-target* :public]
                    (build-procedure! namespace name emitted-name
                                      (:param-names definition)
                                      (:param-types definition) return-type body-forms
                                      (void-declared? definition)))]
              (swap! procedure-registry assoc registry-key
                     (assoc (merge existing definition)
                            :body-symbol emitted-name
                            :bitcode bitcode
                            :callees callees
                            :globals globals
                            :stub-symbol nil
                            :stub-signature nil
                            :stubs {}
                            :sig-counter 0
                            :generation (inc (:generation existing 0))))
              (reset! module-dirty true)))

          (nil? existing)
          (let [provisional (assoc definition
                                   :body-symbol nil
                                   :bitcode nil
                                   :callees {}
                                   :stub-symbol nil
                                   :stub-signature nil
                                   :stubs {}
                                   :sig-counter 0
                                   :generation 1)]
            (swap! procedure-registry assoc registry-key provisional)
            (try
              (let [entry (ensure-stub-for-entry! registry-key provisional)]
                (swap! procedure-registry assoc registry-key entry)
                (let [body-symbol (next-body-symbol (procedure-symbol entry))
                      {:keys [bitcode callees globals]}
                      (binding [*call-target* :stub]
                        (build-procedure! namespace name body-symbol
                                          (:param-names entry) (:param-types entry)
                                          (:return-type entry) body-forms
                                          (void-declared? entry)))]
                  (install-body! (:stub-symbol entry) body-symbol bitcode)
                  (swap! procedure-registry assoc registry-key
                         (assoc entry
                                :body-symbol body-symbol
                                :bitcode bitcode
                                :callees callees
                                :globals globals
                                :generation 1))))
              (catch Throwable error
                (swap! procedure-registry dissoc registry-key)
                (swap! procedure-handles dissoc registry-key)
                (throw error))))

          return-type-changed?
          (let [snapshot @procedure-registry
                handles-snapshot @procedure-handles]
            (swap! procedure-registry assoc registry-key
                   (assoc (merge existing definition)
                          :generation (inc (:generation existing 0))))
            (try
              (reemit-all-bodies!)
              (catch Throwable error
                (reset! procedure-registry snapshot)
                (reset! procedure-handles handles-snapshot)
                (throw error))))

          :else
          (let [stub-symbol (:stub-symbol existing)
                _ (when-not stub-symbol
                    (throw (ex-info (str "Procedure " qualified
                                         " has no stub in reloadable mode")
                                    {:procedure qualified})))
                body-symbol (next-body-symbol (procedure-symbol definition))
                {:keys [bitcode callees globals]}
                (binding [*call-target* :stub]
                  (build-procedure! namespace name body-symbol
                                    (:param-names definition)
                                    (:param-types definition) return-type body-forms
                                    (void-declared? definition)))]
            (install-body! stub-symbol body-symbol bitcode)
            (swap! procedure-registry assoc registry-key
                   (assoc (merge existing definition)
                          :body-symbol body-symbol
                          :bitcode bitcode
                          :globals globals
                          :callees callees
                          :generation (inc (:generation existing 0)))))))))
  nil)

;;; ---------------------------------------------------------------------------
;;; Generic procedures
;;;
;;; A generic procedure is a template: a parameter or return pattern may
;;; mention a type parameter keyword such as :T or :N. A call unifies the
;;; actual argument types with the parameter patterns, binds the parameters and
;;; instantiates one specialization. A specialization is an ordinary procedure
;;; registry entry under a synthetic qualified name, so linking, stubs, AOT and
;;; re-emission need no special case; the template records its specializations
;;; so a call with the same binding reuses one.
;;; ---------------------------------------------------------------------------

(defn- generic-templates-for-name
  "Every generic template whose source name is qualified-name."
  [qualified-name]
  (filterv #(= qualified-name (:qualified-name %))
           (vals @generic-procedure-registry)))

(defn- procedure-name?
  "True when qualified-name names a concrete procedure or a generic template."
  [qualified-name]
  (or (seq (procedure-overloads qualified-name))
      (seq (generic-templates-for-name qualified-name))))

(defn- type-pattern-text
  "A symbol-safe text form of a type pattern, used to mint a specialization
  name. A type parameter keyword is its name, a pointer appends -ptr and an
  instantiation joins its head and arguments, so :T becomes T and [Slice :T]
  becomes clodin-core-Slice-T."
  [pattern]
  (cond
    (types/typed-pointer? pattern)
    (str (type-pattern-text (first pattern)) "-ptr")

    (and (vector? pattern) (seq pattern) (symbol? (first pattern)))
    (str (type-pattern-text (first pattern)) "-"
         (string/join "-" (mapv type-pattern-text (rest pattern))))

    (symbol? pattern) (types/type-text pattern)
    (keyword? pattern) (name pattern)
    :else (str pattern)))

(defn- pattern-slot
  [patterns]
  (string/join "$" (mapv type-pattern-text patterns)))

(defn- generic-binding-key
  "A stable text key for one binding of the type parameters."
  [binding]
  (pr-str (into (sorted-map) binding)))

(defn- unify-type-pattern
  "Binds the type parameters in pattern to actual, returning the extended
  binding map or nil when the types do not match. A type parameter must bind
  the same type every time it occurs. adaptable-form is the argument form when
  it is a numeric literal, so a literal can settle on a concrete scalar
  pattern the way it does for a concrete overload."
  [binding pattern actual adaptable-form]
  (cond
    (types/typed-pointer? pattern)
    (when (types/typed-pointer? actual)
      (unify-type-pattern binding (first pattern) (first actual) nil))

    (and (vector? pattern) (seq pattern) (symbol? (first pattern)))
    (when (and (vector? actual) (seq actual)
               (= (first pattern) (first actual))
               (= (count pattern) (count actual)))
      (reduce (fn [binding [pattern-element actual-element]]
                (when binding
                  (unify-type-pattern binding pattern-element actual-element
                                      nil)))
              binding
              (map vector (rest pattern) (rest actual))))

    (contains? types/scalar-types pattern)
    (when (or (= pattern actual)
              (and adaptable-form (literal-fits? adaptable-form pattern)))
      binding)

    (keyword? pattern)
    (if-let [bound (get binding pattern)]
      (when (or (= bound actual)
                (and adaptable-form (literal-fits? adaptable-form bound)))
        binding)
      (assoc binding pattern actual))

    :else
    (when (= pattern actual) binding)))

(defn- unify-type-patterns
  [patterns argument-forms actual-types]
  (when (= (count patterns) (count actual-types))
    (reduce (fn [binding [pattern form actual]]
              (when binding
                (unify-type-pattern binding pattern actual
                                    (when (adaptable-literal? form) form))))
            {}
            (map vector patterns argument-forms actual-types))))

(defn- resolve-generic-template
  "The [template binding] a call with the given argument forms and types
  instantiates, or nil when no template matches. More than one matching
  template is an ambiguity."
  [qualified-name argument-forms argument-types]
  (let [matches (keep (fn [template]
                        (when-let [binding (unify-type-patterns
                                            (:param-patterns template)
                                            argument-forms argument-types)]
                          (when (= (count binding)
                                   (count (:type-parameters template)))
                            [template binding])))
                      (generic-templates-for-name qualified-name))]
    (cond
      (empty? matches) nil
      (= 1 (count matches)) (first matches)
      :else
      (throw (ex-info (str "Ambiguous generic call to " qualified-name
                           "; more than one template matches the argument types")
                      {:procedure qualified-name
                       :argument-types (vec argument-types)
                       :candidates (mapv (comp :param-patterns first) matches)})))))

(defn- substitute-type-parameters-in-form
  "Replaces every type parameter keyword in a source form with its bound type.
  A type parameter is upper case and appears in a type position, and struct
  field names and initializer keywords are lower case, so the walk can treat
  the bound keywords as types wherever they appear."
  [form binding]
  (cond
    (and (keyword? form) (contains? binding form)) (get binding form)
    (seq? form) (apply list
                       (mapv #(substitute-type-parameters-in-form % binding)
                             form))
    (vector? form) (mapv #(substitute-type-parameters-in-form % binding) form)
    (map? form) (into (empty form)
                      (map (fn [[key value]]
                             [(substitute-type-parameters-in-form key binding)
                              (substitute-type-parameters-in-form value binding)]))
                      form)
    :else form))

(defn- inferred-generic-return-type
  "The return type of one specialization inferred from its body, expanded and
  elaborated under the binding without emitting code. A recursive call that
  needs the type it is inferring is refused, because there is no base case to
  start from; such a procedure has to declare its return type."
  [template binding]
  (let [in-progress-id [(:generic-key template) (generic-binding-key binding)]]
    (when (contains? @generic-inference-in-progress in-progress-id)
      (throw (ex-info (str "Cannot infer the return type of the generic procedure "
                           (:qualified-name template) " for " (pr-str binding)
                           "; a recursive call needs an explicit return type")
                      {:procedure (:qualified-name template) :binding binding})))
    (swap! generic-inference-in-progress conj in-progress-id)
    (try
      (let [concrete-params (mapv #(types/substitute-type-parameters % binding)
                                  (:param-patterns template))
            source (substitute-type-parameters-in-form (:source-ast template)
                                                       binding)
            environment (inference-environment (:namespace template)
                                               (:param-names template)
                                               concrete-params)
            [body-forms _macros] (prepare-body-forms environment source
                                                     true nil)]
        (body-form-type environment body-forms))
      (finally
        (swap! generic-inference-in-progress disj in-progress-id)))))

(defn- generic-return-type
  "The return type of one specialization: a declared return pattern is
  substituted and an inferred one comes from the body under the binding. The
  result is cached per template and binding; nil means :void."
  [template binding]
  (let [cache-key [(:generic-key template) (generic-binding-key binding)]]
    (if-let [cached (find @generic-return-type-cache cache-key)]
      (val cached)
      (let [return-type (if-let [pattern (:explicit-return-type template)]
                          (when-not (= :void pattern)
                            (types/substitute-type-parameters pattern binding))
                          (inferred-generic-return-type template binding))]
        (swap! generic-return-type-cache assoc cache-key return-type)
        return-type))))

(defn- generic-call-return-type
  "The type a call to a generic procedure produces, or nil when no template
  matches. Used by form-type, which never creates a specialization."
  [environment qualified-name argument-forms]
  (let [argument-types (mapv #(form-type environment %) argument-forms)]
    (when (every? some? argument-types)
      (when-let [[template binding] (resolve-generic-template
                                     qualified-name argument-forms
                                     argument-types)]
        (generic-return-type template binding)))))

(defn- specialization-key
  [template-key binding-key]
  (str template-key "#" binding-key))

(defn- specialization-symbol-suffix
  [template concrete-params]
  (str "$g$" (pattern-slot (:param-patterns template)) "$"
       (param-types-slot concrete-params)))

(defn- specialize!
  "The specialization entry that a [template binding] instantiates, creating
  and emitting it on first use. The entry is registered before its body is
  built, so a recursive call sees the signature."
  [template binding]
  (let [template-key (:generic-key template)
        binding-key (generic-binding-key binding)]
    (locking compile-lock
      (let [template (or (get @generic-procedure-registry template-key) template)
            registry-key (specialization-key template-key binding-key)
            existing (get @procedure-registry registry-key)]
        (if (and existing (= (:template-version existing) (:version template)))
          existing
          (let [concrete-params (mapv #(types/substitute-type-parameters % binding)
                                      (:param-patterns template))
                return-type (generic-return-type template binding)
                declared-return? (some? (:explicit-return-type template))
                statement? (= :void (:explicit-return-type template))
                definition {:namespace (:namespace template)
                            :name (:name template)
                            :param-names (:param-names template)
                            :param-types concrete-params
                            :return-type return-type
                            :explicit-return-type (cond
                                                    statement? :void
                                                    declared-return? return-type
                                                    :else nil)
                            :source-ast (substitute-type-parameters-in-form
                                         (:source-ast template) binding)
                            :ast nil
                            :macros nil
                            :private (:private template)
                            :kind (:kind template)
                            :qualified-name registry-key
                            :registry-key registry-key
                            :symbol-suffix (specialization-symbol-suffix
                                            template concrete-params)
                            :generic-specialization true
                            :generic-template-key template-key
                            :generic-binding binding
                            :template-version (:version template)}
                provisional (assoc definition
                                   :body-symbol nil :bitcode nil
                                   :callees {} :globals {}
                                   :stub-symbol nil :stub-signature nil
                                   :stubs {} :sig-counter 0 :generation 1)]
            (swap! procedure-registry assoc registry-key provisional)
            (swap! generic-procedure-registry update template-key
                   (fn [current]
                     (assoc-in (or current template)
                               [:specializations binding-key]
                               {:binding binding :registry-key registry-key})))
            (try
              (let [environment (inference-environment (:namespace template)
                                                       (:param-names template)
                                                       concrete-params)
                    [body-forms macros]
                    (prepare-body-forms environment (:source-ast definition)
                                        (not statement?)
                                        (when-not statement?
                                          (:explicit-return-type definition)))
                    definition (assoc definition :ast body-forms :macros macros)
                    entry (if (= @build-mode :monolithic)
                            (let [emitted-name (procedure-symbol definition)
                                  {:keys [bitcode callees globals]}
                                  (binding [*call-target* :public]
                                    (build-procedure! (:namespace definition)
                                                      (:name definition)
                                                      emitted-name
                                                      (:param-names definition)
                                                      (:param-types definition)
                                                      return-type body-forms
                                                      statement?))]
                              (reset! module-dirty true)
                              (assoc definition
                                     :body-symbol emitted-name :bitcode bitcode
                                     :callees callees :globals globals
                                     :stub-symbol nil :stub-signature nil
                                     :stubs {} :sig-counter 0 :generation 1))
                            (let [with-stub (ensure-stub-for-entry!
                                             registry-key definition)
                                  body-symbol
                                  (next-body-symbol (procedure-symbol with-stub))
                                  {:keys [bitcode callees globals]}
                                  (binding [*call-target* :stub]
                                    (build-procedure! (:namespace with-stub)
                                                      (:name with-stub)
                                                      body-symbol
                                                      (:param-names with-stub)
                                                      (:param-types with-stub)
                                                      return-type body-forms
                                                      statement?))]
                              (install-body! (:stub-symbol with-stub)
                                             body-symbol bitcode)
                              (assoc with-stub
                                     :body-symbol body-symbol :bitcode bitcode
                                     :callees callees :globals globals
                                     :generation 1)))]
                (swap! procedure-registry assoc registry-key entry)
                entry)
              (catch Throwable error
                (swap! procedure-registry dissoc registry-key)
                (swap! procedure-handles dissoc registry-key)
                (swap! generic-procedure-registry update template-key
                       (fn [current]
                         (update current :specializations dissoc binding-key)))
                (throw error)))))))))

(defn- register-generic-procedure!
  "Registers a generic procedure template. The template is not emitted; each
  call instantiates and caches one specialization. The parameter patterns
  determine the template identity, so redefining the same patterns updates
  the template and refreshes its specializations, while another pattern list
  adds an overload. Changing a pattern list is not a redefinition: it is a new
  template, and the old specializations keep their old bodies until a reset."
  [namespace name param-names param-patterns explicit-return-type body-forms
   static? private?]
  (check-procedure-definition! namespace name static?)
  (let [param-patterns (vec param-patterns)
        parameters (into (set (mapcat types/type-parameters param-patterns))
                         (when explicit-return-type
                           (types/type-parameters explicit-return-type)))
        inferable (set (mapcat types/type-parameters param-patterns))]
    (doseq [parameter parameters]
      (when-not (contains? inferable parameter)
        (throw (ex-info (str "The type parameter " parameter " of procedure "
                             name " occurs only in the return type and cannot"
                             " be inferred from the arguments")
                        {:procedure name :type-parameter parameter}))))
    (when (some #{:void} param-patterns)
      (throw (ex-info (str "Procedure " name " cannot take a :void parameter")
                      {:procedure name :param-patterns param-patterns})))
    (doseq [pattern (concat param-patterns
                            (when explicit-return-type [explicit-return-type]))]
      (when-not (= :void pattern)
        (when-not (types/value-pattern? parameters pattern)
          (throw (ex-info (str "Procedure " name " has the invalid type pattern "
                               (pr-str pattern))
                          {:procedure name :pattern pattern})))))
    (let [qualified (names/qualified-name namespace name)
          template-key (str qualified "#generic$" (pattern-slot param-patterns))
          existing (get @generic-procedure-registry template-key)]
      (locking compile-lock
        (let [template {:namespace namespace
                        :name name
                        :qualified-name qualified
                        :generic-key template-key
                        :type-parameters (vec parameters)
                        :param-names (vec param-names)
                        :param-patterns param-patterns
                        :explicit-return-type explicit-return-type
                        :source-ast (vec body-forms)
                        :private (boolean private?)
                        :kind (if static? :static :reloadable)
                        :version (inc (or (:version existing) 0))
                        :specializations (or (:specializations existing) {})}]
          (swap! generic-procedure-registry assoc template-key template)
          (swap! generic-return-type-cache
                 (fn [cache]
                   (into {}
                         (remove (fn [[[cached-template _binding]]]
                                   (= cached-template template-key)))
                         cache)))
          (when (seq (:specializations template))
            (doseq [{:keys [binding]} (vals (:specializations template))]
              (specialize! template binding))
            (reemit-all-bodies!))
          template)))))

(defn define-proc!
  "Defines or redefines a procedure from already parsed parts. The defproc
  macro calls this at macro expansion time; tests call it directly.

  The parameter and return types are normalized here, so [:f32 :* :*] and
  [[:f32 :*] :*] name the same overload. define-proc-1! does the work and
  documents the rest."
  [namespace name param-names param-types body-forms explicit-return-type
   static? & [private?]]
  (let [param-types (mapv #(types/resolve-type namespace %) param-types)
        explicit-return-type (when explicit-return-type
                               (types/resolve-type namespace explicit-return-type))
        parameters (into (set (mapcat types/type-parameters param-types))
                         (when explicit-return-type
                           (types/type-parameters explicit-return-type)))]
    (if (seq parameters)
      (register-generic-procedure! namespace name param-names param-types
                                   explicit-return-type body-forms
                                   static? (boolean private?))
      (define-proc-1! namespace name param-names param-types body-forms
        explicit-return-type static? (boolean private?)))))

(defn reset-module!
  "Disposes the JIT, drops every stub, body, handle and global, and rebuilds
  and loads every procedure from its AST in the current mode. This
  invalidates every native function pointer and every JVM downcall handle,
  so it must not run while native code is executing."
  []
  (locking compile-lock
    (let [jit @current-jit]
      (reset! current-jit nil)
      (reset! procedure-handles {})
      (reset! installed-stubs {})
      (reset! module-dirty true)
      (globals/reset-installations!)
      (when jit
        (llvm/dispose-jit jit))
      (reemit-all-bodies!)
      nil)))

(defn set-build-mode!
  "Switches between :monolithic and :reloadable. Switching resets the JIT and
  re-emits every procedure from its AST, so it must not run while native code
  is executing."
  [mode]
  (when-not (#{:monolithic :reloadable} mode)
    (throw (ex-info (str "Unknown build mode: " mode) {:mode mode})))
  (when-not (= mode @build-mode)
    (reset! build-mode mode)
    (reset-module!))
  mode)

(defn current-build-mode
  "The current build mode, :monolithic or :reloadable."
  []
  @build-mode)

;;; ---------------------------------------------------------------------------
;;; Whole module build : linked bitcode -> in-process JIT
;;; ---------------------------------------------------------------------------

(defn- link-procedures
  "Parses the stored bitcode of the given procedures into a single linked
  module in the given context. A procedure module only declares the globals it
  reads and the procedures it calls, so the storage modules of the globals
  those procedures use are linked in too. The print runtime is ordinary
  procedures now, so it arrives through the call graph like everything else."
  [procedures context arena]
  (when (empty? procedures)
    (throw (ex-info "No clodin procedures to link" {})))
  (let [used-globals (into #{} (mapcat :globals) (vals procedures))
        specs (filter (fn [[symbol _type _value]] (contains? used-globals symbol))
                      (globals/storage-specs))
        base (global-storage-module context specs arena)]
    (reduce (fn [merged {:keys [bitcode]}]
              (llvm/link-into! merged (llvm/parse-bitcode context bitcode arena)))
            base
            (vals procedures))))

(defn- link-module
  "Parses every registered procedure's stored bitcode into a single linked
  module in the given context."
  [context arena]
  (when (empty? @procedure-registry)
    (throw (ex-info "No clodin procedures registered to compile" {})))
  (link-procedures @procedure-registry context arena))

(defn- used-global-symbols
  "The native symbols of the globals that the linked module defines. A
  monolithic build links the storage modules into the procedure module, so
  the addresses are recorded from the module that was just loaded instead of
  installing a second copy."
  [module]
  (let [specs (globals/storage-specs)]
    (into []
          (keep (fn [[symbol _type _value]]
                  (let [arena (Arena/ofConfined)]
                    (try
                      (when-not (llvm/null?
                                 (llvm/named-global module
                                                    (llvm/c-string arena (str symbol))))
                        symbol)
                      (finally
                        (.close arena))))))
          specs)))

(defn- build-handles
  "Builds a panama downcall handle for every registered procedure from its
  machine code address in the given JIT. Monolithic mode installs bodies under
  their public names, so the handle points straight at the body."
  [jit arena]
  (into {}
        (keep (fn [[name {:keys [param-types return-type body-symbol]}]]
                (when (types/boundary-signature? param-types return-type)
                  (let [address (llvm/lookup-address
                                 jit (llvm/c-string arena body-symbol) arena)]
                    (when-not address
                      (throw (ex-info (str "JIT has no symbol " body-symbol
                                           " for procedure " name)
                                      {:procedure name :symbol body-symbol})))
                    [name {:stub-symbol nil
                           :handle (downcall-handle address return-type
                                                    param-types)}]))))
        @procedure-registry))

(defn- recompile-module!
  "Links every procedure's stored bitcode into one module, compiles it
  in-process with LLVM's ORC/LLJIT JIT, and rebuilds the panama downcall
  handles for the new addresses. The previous JIT is disposed once the new
  one is live."
  []
  (llvm/init-targets!)
  (let [arena (Arena/ofConfined)]
    (try
      (let [context (llvm/new-context)
            module (try (link-module context arena)
                        (catch Throwable error
                          (llvm/dispose-context context)
                          (throw error)))
            _ (llvm/verify module arena)
            _ (when-not (= :none @optimization-level)
                (llvm/optimize-module! module arena @optimization-level))
            jit (llvm/create-jit arena)
            _ (llvm/add-module-to-jit! jit module context)
            _ (record-global-addresses! jit (used-global-symbols module))
            ;; A global this module does not link keeps the address it had in
            ;; the JIT that is about to be disposed, so forget it: the next
            ;; access installs fresh storage instead of reading freed memory.
            _ (globals/forget-stale-installations! jit)
            _ (install-writer! jit)
            handles (build-handles jit arena)]
        (let [old-jit @current-jit]
          (reset! current-jit jit)
          (reset! procedure-handles handles)
          (when old-jit
            (try (llvm/dispose-jit old-jit) (catch Throwable _error)))))
      (finally
        (try (.close arena) (catch Throwable _error))))))

(defn compile-module!
  "Compiles and loads the accumulated module if a procedure registration
  marked it dirty. This is the monolithic mode build path; reloadable mode
  installs bodies eagerly and never compiles here."
  []
  (locking compile-lock
    (when (and (= @build-mode :monolithic) @module-dirty)
      (recompile-module!)
      (reset! module-dirty false))
    nil))

(defn- procedure-reference-entries
  "The [registry-key entry] pairs a REPL reference names. A base qualified
  name gives every overload; an exact registry key gives that overload; a
  short name matches every procedure entry with that short name."
  [reference]
  (or (seq (procedure-entries-for-name reference))
      (when-let [entry (get @procedure-registry reference)]
        [[reference entry]])
      (when-not (string/includes? reference "/")
        (seq (filter (fn [[_entry-key entry]]
                       (= reference (:name entry)))
                     @procedure-registry)))))

(defn- clojure-argument-type
  "The clodin type a Clojure value most naturally maps to for runtime
  overload selection."
  [value]
  (cond
    (instance? Boolean value) :boolean
    (instance? Long value) :i64
    (instance? Integer value) :i32
    (instance? Double value) :f64
    (instance? Float value) :f32
    (instance? MemorySegment value) :ptr
    (nil? value) :ptr
    (integer? value) :i64
    (float? value) :f64
    :else nil))

(defn- clojure-argument-score
  "A score for value against param-type, or nil when it cannot be coerced.
  An exact type match wins over a widening integer or float match. A
  MemorySegment or nil is an address, so it matches any pointer parameter,
  typed or untyped."
  [value param-type]
  (let [value-type (clojure-argument-type value)]
    (cond
      (= value-type param-type) 2
      (and (= :ptr value-type) (types/pointer? param-type)) 2
      (and (#{:i64 :i32} value-type)
           (#{:i64 :i32} param-type)) 1
      (and (#{:f64 :f32} value-type)
           (#{:f64 :f32} param-type)) 1
      :else nil)))

(defn- resolve-clojure-overload
  "Selects one overload from entries by Clojure argument types. The caller
  has already established that there is more than one entry."
  [reference entries arguments]
  (let [by-arity (filter (fn [[_entry-key entry]]
                           (= (count arguments) (count (:param-types entry))))
                         entries)]
    (when (empty? by-arity)
      (throw (ex-info (str "Procedure " reference " has no overload that takes "
                           (count arguments) " arguments")
                      {:procedure reference
                       :argument-count (count arguments)})))
    (let [scored (keep (fn [[entry-key entry]]
                         (let [scores (map clojure-argument-score
                                           arguments
                                           (:param-types entry))]
                           (when (every? some? scores)
                             [(reduce + scores) entry-key entry])))
                       by-arity)]
      (when (empty? scored)
        (throw (ex-info (str "No overload of " reference
                             " accepts the Clojure arguments")
                        {:procedure reference
                         :arguments (vec arguments)})))
      (let [best-score (reduce max (map first scored))
            winners (filter #(= best-score (first %)) scored)]
        (if (= 1 (count winners))
          (let [[_score entry-key entry] (first winners)]
            [entry-key entry])
          (throw (ex-info (str "Ambiguous procedure name " reference
                               "; more than one overload accepts the arguments")
                          {:procedure reference
                           :candidates (mapv second winners)})))))))

(defn procedure-entry
  "The registry entry for a procedure reference, as [registry-key entry], or
  nil when there is none.

  A qualified name gives all of its overloads; a short name is accepted when
  it names one or more registered procedures. With arguments, the overload is
  selected by arity and runtime Clojure types. Without arguments, a name with
  several overloads is ambiguous."
  ([procedure-name]
   (let [reference (str procedure-name)
         entries (procedure-reference-entries reference)]
     (cond
       (empty? entries) nil
       (= 1 (count entries)) (first entries)
       :else
       (throw (ex-info (str "Ambiguous procedure name " reference
                            "; it names "
                            (string/join ", " (map first entries)))
                       {:procedure reference
                        :candidates (mapv first entries)})))))
  ([procedure-name arguments]
   (let [reference (str procedure-name)
         entries (procedure-reference-entries reference)]
     (cond
       (empty? entries) nil
       (= 1 (count entries)) (first entries)
       :else (resolve-clojure-overload reference entries arguments)))))

(defn invoke-procedure
  "Calls a native procedure through its panama downcall handle, coercing
  the clojure arguments to the declared types. If procedures have been
  registered since the last compile, the module is compiled and loaded
  first."
  [procedure-name arguments]
  (let [[name procedure] (or (procedure-entry procedure-name arguments)
                             (throw (ex-info (str "Unknown clodin procedure: "
                                                  procedure-name)
                                             {:procedure procedure-name})))]
    (when-not (types/boundary-signature? (:param-types procedure)
                                         (:return-type procedure))
      (throw (ex-info (str "Procedure " name " has a struct value in its"
                           " signature; a struct value cannot cross the JVM"
                           " boundary yet, so pass a pointer to the struct or"
                           " call the procedure from native code")
                      {:procedure name
                       :param-types (:param-types procedure)
                       :return-type (:return-type procedure)})))
    (compile-module!)
    (let [handle-entry (get @procedure-handles name)
          handle (:handle handle-entry)]
      (when-not handle
        (throw (ex-info (str "No downcall handle for clodin procedure: " name)
                        {:procedure name})))
      (.invokeWithArguments
       handle
       (into-array Object
                   (map coerce-argument (:param-types procedure) arguments))))))

;;; ---------------------------------------------------------------------------
;;; Standalone executable build
;;; ---------------------------------------------------------------------------

(defn- namespace-closure
  "Returns the set of namespaces reachable from root-namespace by following
  procedure calls. A procedure's callees are recorded when it is compiled, so
  the closure covers exactly the namespaces whose procedures are used."
  [root-namespace]
  (let [registry @procedure-registry
        namespace-of (fn [procedure-name]
                       (:namespace (get registry procedure-name)))
        callee-namespaces (fn [[_procedure-name procedure]]
                            (keep namespace-of (keys (:callees procedure))))]
    (loop [pending [root-namespace]
           seen #{}]
      (if-let [namespace (first pending)]
        (if (contains? seen namespace)
          (recur (rest pending) seen)
          (let [procedures (filter (fn [[_procedure-name procedure]]
                                     (= namespace (:namespace procedure)))
                                   registry)
                next-namespaces (mapcat callee-namespaces procedures)]
            (recur (concat (rest pending) next-namespaces)
                   (conj seen namespace))))
        seen))))

(defn- procedures-in-namespaces
  "Returns the registry entries whose defining namespace is in namespaces."
  [namespaces]
  (into {}
        (filter (fn [[_procedure-name procedure]]
                  (contains? namespaces (:namespace procedure))))
        @procedure-registry))

(defn- main-procedure-name
  "The qualified name of the registered procedure whose short name is main,
  or nil."
  [procedures]
  (some (fn [[name entry]] (when (= "main" (:name entry)) name)) procedures))

(defn- main-namespace
  "The namespace that defines the procedure named main, or nil."
  []
  (some-> (main-procedure-name @procedure-registry)
          (#(:namespace (get @procedure-registry %)))))

(defn- namespace-closure-from
  "The union of the call-graph closures of root-namespace and
  extra-namespaces."
  [root-namespace extra-namespaces]
  (reduce (fn [closure namespace]
            (into closure (namespace-closure (str namespace))))
          (namespace-closure (str root-namespace))
          extra-namespaces))

(defn procedures-for-namespace
  "Returns the procedures that would be linked for root-namespace and the
  namespaces it calls into. Requires root-namespace and any extra namespaces
  first. Unlike build-executable!, this does not require a procedure named
  main, so it also works for library namespaces.

  Options:
    :extra-namespaces  additional namespaces to include"
  ([root-namespace]
   (procedures-for-namespace root-namespace {}))
  ([root-namespace {:keys [extra-namespaces] :or {extra-namespaces []}}]
   (let [root-namespace (symbol (str root-namespace))
         extra-namespaces (mapv #(symbol (str %)) extra-namespaces)]
     (doseq [namespace (cons root-namespace extra-namespaces)]
       (require namespace))
     (procedures-in-namespaces
      (namespace-closure-from root-namespace extra-namespaces)))))

(defn- procedures-for-linking
  "Re-emits the chosen procedures from their AST for an offline link: plain
  symbols, direct calls and no stubs. Returns registry entries with fresh
  bitcode.

  The offline symbols drop the namespace, because the system linker exports
  them and the entry point has to be exactly main. Procedure short names must
  therefore be unique across the linked set."
  [procedures]
  (binding [*call-target* :public
            *symbol-style* :plain]
    (into {}
          (map (fn [[name entry]]
                 (let [emitted-name (procedure-symbol entry)
                       {:keys [bitcode callees globals]}
                       (build-procedure! (:namespace entry) (:name entry)
                                         emitted-name
                                         (:param-names entry) (:param-types entry)
                                         (:return-type entry) (:ast entry)
                                         (void-declared? entry))]
                   [name (assoc entry
                                :bitcode bitcode
                                :callees callees
                                :globals globals
                                :body-symbol emitted-name)])))
          procedures)))

(defn with-linked-module
  "Calls f with a linked module built from procedures and the arena used to
  create it. The module, context and arena are disposed after f returns."
  [procedures f]
  (let [procedures (procedures-for-linking procedures)]
    (llvm/init-targets!)
    (let [arena (Arena/ofConfined)]
      (try
        (let [context (llvm/new-context)
              module (link-procedures procedures context arena)]
          (try
            (f module arena)
            (finally
              (llvm/dispose-module module)
              (llvm/dispose-context context))))
        (finally
          (.close arena))))))

(defn build-executable!
  "Builds a standalone native executable from the procedures defined in
  root-namespace and the namespaces they call into. One of those namespaces
  must define a procedure named main.

  root-namespace is required first, so its defproc forms register their
  bitcode. The procedure call graph then selects the namespaces to link. If
  main lives in a namespace that is loaded but not called from root-namespace,
  its namespace is added so the entry point is always present.

  Options:
    :output              output path (default \"a.out\")
    :optimization-level  :none, :O0, :O1, :O2 or :O3 (defaults to the
                         compiler's current level)
    :linker              linker driver command (default \"cc\")
    :linker-args         extra arguments passed to the linker driver
    :extra-namespaces    additional namespaces to link, for procedures that
                         are not reachable from root-namespace by calls

  Returns the output path. The intermediate object file is removed after a
  successful link."
  ([root-namespace]
   (build-executable! root-namespace {}))
  ([root-namespace {:keys [output linker linker-args extra-namespaces]
                    :or {output "a.out" linker "cc" linker-args []
                         extra-namespaces []}
                    :as options}]
   (let [root-namespace (symbol (str root-namespace))
         extra-namespaces (mapv #(symbol (str %)) extra-namespaces)
         procedures (procedures-for-namespace root-namespace
                                              {:extra-namespaces extra-namespaces})
         entry-namespace (main-namespace)
         has-main? (some? (main-procedure-name procedures))
         procedures (if (and entry-namespace (not has-main?))
                      (merge procedures (procedures-for-namespace entry-namespace))
                      procedures)]
     (when (empty? procedures)
       (throw (ex-info (str "No clodin procedures found in " root-namespace
                            " or the namespaces it calls")
                       {:namespace root-namespace})))
     (when-not (some? (main-procedure-name procedures))
       (throw (ex-info (str "No procedure named main in " root-namespace
                            " or the namespaces it calls")
                       {:namespace root-namespace
                        :namespaces (set (map :namespace (vals procedures)))})))
     (llvm/init-targets!)
     (let [arena (Arena/ofConfined)]
       (try
         (let [context (llvm/new-context)
               module (link-procedures (procedures-for-linking procedures) context arena)
               target-machine (llvm/create-target-machine arena)]
           (try
             (llvm/set-module-target! module target-machine arena)
             (llvm/verify module arena)
             (let [level (or (:optimization-level options) @optimization-level)]
               (when-not (= :none level)
                 (llvm/optimize-module! module arena level)))
             (let [object-path (str output ".o")]
               (io/make-parents output)
               (llvm/emit-object-file! target-machine module object-path arena)
               (let [{:keys [exit err]}
                     (apply shell/sh
                            (concat [linker "-o" output object-path] linker-args))]
                 (when-not (zero? exit)
                   (throw (ex-info (str "Linking failed: " err)
                                   {:exit exit :err err :output output})))
                 (io/delete-file object-path true)
                 output))
             (finally
               (llvm/dispose-target-machine target-machine)
               (llvm/dispose-module module)
               (llvm/dispose-context context))))
         (finally
           (.close arena)))))))

(defn- shared-library-extension
  []
  (if (string/includes? (System/getProperty "os.name") "Mac") "dylib" "so"))

(defn- shared-library-linker-flags
  []
  (if (string/includes? (System/getProperty "os.name") "Mac")
    ["-dynamiclib"]
    ["-shared"]))

(defn build-library!
  "Builds a shared library from the procedures defined in root-namespace and
  the namespaces they call into. Unlike build-executable!, no procedure named
  main is required. The procedures keep external linkage, so the linker
  exports them as dynamic symbols.

  Options:
    :output              output path (default libclodin.so or libclodin.dylib)
    :optimization-level  :none, :O0, :O1, :O2 or :O3 (defaults to the
                         compiler's current level)
    :linker              linker driver command (default \"cc\")
    :linker-args         extra arguments passed to the linker driver
    :extra-namespaces    additional namespaces to link

  Returns the output path. The intermediate object file is removed after a
  successful link."
  ([root-namespace]
   (build-library! root-namespace {}))
  ([root-namespace {:keys [output linker linker-args extra-namespaces]
                    :or {output (str "libclodin." (shared-library-extension))
                         linker "cc"
                         linker-args []
                         extra-namespaces []}
                    :as options}]
   (let [root-namespace (symbol (str root-namespace))
         extra-namespaces (mapv #(symbol (str %)) extra-namespaces)
         procedures (procedures-for-namespace root-namespace
                                              {:extra-namespaces extra-namespaces})]
     (when (empty? procedures)
       (throw (ex-info (str "No clodin procedures found in " root-namespace
                            " or the namespaces it calls")
                       {:namespace root-namespace})))
     (llvm/init-targets!)
     (let [arena (Arena/ofConfined)]
       (try
         (let [context (llvm/new-context)
               module (link-procedures (procedures-for-linking procedures) context arena)
               target-machine (llvm/create-target-machine arena {:pic? true})]
           (try
             (llvm/set-module-target! module target-machine arena)
             (llvm/verify module arena)
             (let [level (or (:optimization-level options) @optimization-level)]
               (when-not (= :none level)
                 (llvm/optimize-module! module arena level)))
             (let [object-path (str output ".o")]
               (io/make-parents output)
               (llvm/emit-object-file! target-machine module object-path arena)
               (let [{:keys [exit err]}
                     (apply shell/sh
                            (concat [linker]
                                    (shared-library-linker-flags)
                                    ["-o" output object-path]
                                    linker-args))]
                 (when-not (zero? exit)
                   (throw (ex-info (str "Linking failed: " err)
                                   {:exit exit :err err :output output})))
                 (io/delete-file object-path true)
                 output))
             (finally
               (llvm/dispose-target-machine target-machine)
               (llvm/dispose-module module)
               (llvm/dispose-context context))))
         (finally
           (.close arena)))))))

;;; ---------------------------------------------------------------------------
;;; Compilation entry point (macro)
;;; ---------------------------------------------------------------------------

(defn- defvar-form
  "Parses a defvar form, registers the global through define-var! and returns
  the clojure def that binds the name to the global's JVM handle. The handle
  implements IDeref and IAtom2, so reset!, swap!, deref and
  compare-and-set! work on it from Clojure.

  The initial value must be a literal, because it is compiled into the
  storage module as an LLVM constant at macroexpansion time."
  [namespace name type initial-value]
  (when-not (symbol? name)
    (throw (ex-info "Global name must be a symbol" {:name name})))
  (when (contains? compiler-forms name)
    (warn! (str "global " (names/qualified-name namespace name)
                " shadows the compiler form " name
                "; an unqualified reference means the form")))
  (when-not (or (number? initial-value) (boolean? initial-value)
                (nil? initial-value))
    (throw (ex-info (str "defvar needs a literal initial value (a number, a"
                         " boolean or nil), got " (pr-str initial-value))
                    {:name name :initial-value initial-value})))
  (define-var! namespace (str name) type initial-value)
  `(def ~name (globals/global-variable ~(names/qualified-name namespace (str name)))))

(defn register-macro!
  "Registers the Clojure macro var namespace/name after the macro form has
  defined it. A procedure with the same qualified name is an error, because
  macros and procedures share the namespace. Redefining a macro re-expands
  and re-emits every procedure, which is the coarse but predictable response
  to a changed expansion."
  [namespace name]
  (names/valid-short-name! "Macro" name)
  (let [qualified (names/qualified-name namespace (str name))
        macro-var (or (ns-resolve (symbol namespace) (symbol name))
                      (throw (ex-info (str "No Clojure macro var for "
                                           qualified)
                                      {:macro qualified})))]
    (locking compile-lock
      (when (or (seq (procedure-entries-for-name qualified))
                (seq (generic-templates-for-name qualified)))
        (throw (ex-info (str "Macro " qualified
                             " conflicts with a procedure of the same name")
                        {:macro qualified})))
      (let [existing (get @macro-registry qualified)
            original-function @macro-var]
        (swap! macro-registry assoc qualified
               {:namespace namespace
                :name (str name)
                :function original-function})
        (alter-var-root
         macro-var
         (constantly (wrap-top-level-macro namespace qualified
                                           original-function)))
        (when existing
          (reevaluate-top-level-expansions! qualified)
          (reemit-all-bodies!))
        nil))))

(defn register-macro-function!
  "Registers a macro function without defining a Clojure macro var. Used
  by (macro ^:no-clojure-wrapper name ...), so a clodin macro can use a
  name that collides with a Clojure special form such as if."
  [namespace name function]
  (names/valid-short-name! "Macro" name)
  (let [qualified (names/qualified-name namespace (str name))]
    (locking compile-lock
      (when (or (seq (procedure-entries-for-name qualified))
                (seq (generic-templates-for-name qualified)))
        (throw (ex-info (str "Macro " qualified
                             " conflicts with a procedure of the same name")
                        {:macro qualified})))
      (let [existing (get @macro-registry qualified)]
        (swap! macro-registry assoc qualified
               {:namespace namespace
                :name (str name)
                :function function})
        (when existing
          (reevaluate-top-level-expansions! qualified)
          (reemit-all-bodies!))
        nil))))

(defmacro macro
  "Defines a compile time macro.

  (macro when [condition & body]
    `(if ~condition (do ~@body)))

  A macro is a Clojure function with the usual &form and &env hidden
  parameters, executed while clodin forms are expanded. Arguments arrive
  unevaluated and the result is macroexpanded and then type-elaborated.

  Macros follow the same namespace rules as procedures and may be called
  qualified from another namespace. A macro and a procedure cannot share a
  qualified name. A top-level macro may expand to a (do ...) block of
  definitions; redefining it re-evaluates the recorded top-level calls and
  re-emits every dependent procedure. Compiler forms keep precedence, so a
  macro whose name is a compiler form is only reachable qualified.

  During expansion &env also carries ::expected-type and ::value-needed?,
  the type and value context of the macro's position. A macro whose name
  has ^:no-clojure-wrapper metadata is registered without defining a
  Clojure macro var, which lets it use a name such as if."
  [name params & body]
  (when-not (symbol? name)
    (throw (ex-info "Macro name must be a symbol" {:name name})))
  (names/valid-short-name! "Macro" name)
  (let [namespace (str *ns*)
        qualified (names/qualified-name namespace (str name))
        no-clojure-wrapper? (boolean (:no-clojure-wrapper (meta name)))]
    (when (or (seq (procedure-entries-for-name qualified))
              (seq (generic-templates-for-name qualified)))
      (throw (ex-info (str "Macro " qualified
                           " conflicts with a procedure of the same name")
                      {:macro qualified})))
    (when (contains? compiler-forms name)
      (warn! (str "macro " qualified " shadows the compiler form " name
                  "; an unqualified reference means the form")))
    (if no-clojure-wrapper?
      `(register-macro-function!
        ~namespace ~(str name)
        (fn [~'&form ~'&env ~@params] ~@body))
      `(do
         (clojure.core/defmacro ~name ~params ~@body)
         (register-macro! ~namespace ~(str name))))))

(defn- split-struct-name
  "Splits the name part of a struct form into [name type-parameters]. The
  generic form is (struct [Name :T ...] ...); a plain struct is a bare name."
  [name-form]
  (if (vector? name-form)
    [(first name-form) (vec (rest name-form))]
    [name-form []]))

(defn- register-struct-type!
  "Registers a struct declared with the struct form. The name is an
  unqualified upper-case symbol, optionally with type parameters in the same
  vector; the fields are keyword, type pairs in layout order, and their types
  resolve in the declaring namespace."
  [defining-namespace name-form field-forms]
  (let [[name type-parameters] (split-struct-name name-form)]
    (when-not (symbol? name)
      (throw (ex-info "Struct name must be a symbol" {:name name})))
    (when (namespace name)
      (throw (ex-info (str "A struct name is unqualified; it is defined in "
                           defining-namespace)
                      {:name name :namespace defining-namespace})))
    (when-not (types/struct-name-form? name)
      (throw (ex-info (str "A struct name must start with an upper-case letter,"
                           " got " name)
                      {:name name})))
    (doseq [parameter type-parameters]
      (when-not (keyword? parameter)
        (throw (ex-info (str "A struct type parameter must be a keyword, got "
                             (pr-str parameter))
                        {:name name :type-parameter parameter})))
      (when (or (contains? types/scalar-types parameter) (= :void parameter))
        (throw (ex-info (str "The struct type parameter " parameter
                             " shadows a built-in type")
                        {:name name :type-parameter parameter}))))
    (when-not (= (count type-parameters) (count (distinct type-parameters)))
      (throw (ex-info (str "Struct " name " repeats a type parameter")
                      {:name name :type-parameters type-parameters})))
    (when (odd? (count field-forms))
      (throw (ex-info "Struct fields must come in keyword, type pairs"
                      {:name name :fields (vec field-forms)})))
    (let [short-name (str name)
          qualified-name (names/qualified-name defining-namespace short-name)
          qualified (symbol defining-namespace short-name)]
      (names/valid-short-name! "Struct" short-name)
      (locking compile-lock
        (when (or (seq (procedure-entries-for-name qualified-name))
                  (seq (generic-templates-for-name qualified-name)))
          (throw (ex-info (str "Struct " qualified-name
                               " conflicts with a procedure of the same name")
                          {:struct qualified})))
        (when (get @macro-registry qualified-name)
          (throw (ex-info (str "Struct " qualified-name
                               " conflicts with a macro of the same name")
                          {:struct qualified})))
        (when (globals/entry qualified-name)
          (throw (ex-info (str "Struct " qualified-name
                               " conflicts with a global of the same name")
                          {:struct qualified})))
        (types/begin-struct! qualified type-parameters)
        (try
          (let [fields (mapv (fn [[field field-type-form]]
                               (when-not (keyword? field)
                                 (throw (ex-info
                                         (str "A struct field name must be a"
                                              " keyword, got " (pr-str field))
                                         {:struct qualified :field field})))
                               [field (types/resolve-type defining-namespace
                                                          field-type-form)])
                             (partition 2 field-forms))
                field-names (mapv first fields)]
            (when-not (= (count field-names) (count (distinct field-names)))
              (throw (ex-info (str "Struct " qualified " repeats a field name")
                              {:struct qualified :fields field-names})))
            (types/register-struct! qualified type-parameters fields))
          (catch Throwable error
            (types/abandon-struct! qualified)
            (throw error))))
      nil)))

(defmacro struct
  "Declares a struct type with a C-compatible layout.

  (struct Person
    :name :ptr
    :age :i32)

  (struct [Slice :T]
    :pointer [:T :*]
    :length :i64)

  Fields are keyword, type pairs in layout order; each field starts at the
  next offset that satisfies its alignment and the size is rounded up to the
  largest field alignment. A struct is a value type: assigning it, passing it
  or returning it copies the bytes, and a typed pointer to a struct is how a
  caller observes a mutation. A struct may refer to itself through a pointer.

  A name vector declares a generic struct: the upper-case keywords after the
  name are type parameters, written as :T, and the type is used as [Slice :f32]
  with one type argument per parameter. Every instantiation is laid out and
  emitted separately.

  The type is named by the upper-case symbol in every type position; an
  unqualified name resolves to the defining namespace first and clodin.core
  second, like a procedure. A struct value does not cross the JVM downcall
  boundary yet, so a procedure called from Clojure takes and returns pointers
  to structs. A redefinition with the same parameters and fields is a no-op;
  changing a layout is refused because already emitted bodies keep the old
  one."
  [name-form & field-forms]
  (register-struct-type! (str *ns*) name-form field-forms)
  nil)

(defn- defproc-form
  "Parses a defproc form, defines the procedure through define-proc! and
  returns the clojure defn form that calls it. namespace is the namespace
  the procedure is defined in, used by build-executable! to select
  procedures. The wrapper has one arity for every registered overload arity
  and dispatches by runtime argument types through invoke-procedure. A
  private procedure gets a private wrapper, so Clojure code cannot reach it
  by its short name either."
  [namespace name params body private?]
  (when-not (symbol? name)
    (throw (ex-info "Procedure name must be a symbol" {:name name})))
  (when (contains? compiler-forms name)
    (warn! (str "procedure " (names/qualified-name namespace name)
                " shadows the compiler form " name
                "; an unqualified reference means the form, so call it as "
                (names/qualified-name namespace name))))
  (when-not (vector? params)
    (throw (ex-info "Procedure parameters must be a vector" {:params params})))
  (when-not (even? (count params))
    (throw (ex-info "Procedure parameters must come in name, type pairs"
                    {:params params})))
  (let [param-pairs (partition 2 params)
        param-names (mapv first param-pairs)
        param-types (mapv second param-pairs)
        explicit-return-type (when (type-form? (first body)) (first body))
        body-forms (if explicit-return-type (next body) body)]
    (define-proc! namespace (str name) param-names param-types body-forms
      explicit-return-type
      (boolean (:static (meta name)))
      private?)
    (let [qualified (names/qualified-name namespace (str name))
          concrete (procedure-overloads qualified)
          templates (when (empty? concrete)
                      (generic-templates-for-name qualified))
          arities (if (seq concrete)
                    (->> concrete
                         (map (comp count :param-types))
                         distinct
                         sort)
                    (->> templates
                         (map (comp count :param-patterns))
                         distinct
                         sort))]
      (cond
        (seq concrete)
        `(defn ~(if private? (vary-meta name assoc :private true) name)
           ~@(for [arity arities
                   :let [arguments (mapv (fn [index]
                                           (gensym (str "argument" index)))
                                         (range arity))]]
               `([~@arguments]
                 (invoke-procedure ~qualified [~@arguments]))))

        (seq templates)
        `(defn ~(if private? (vary-meta name assoc :private true) name)
           ~@(for [arity arities
                   :let [arguments (mapv (fn [index]
                                           (gensym (str "argument" index)))
                                         (range arity))]]
               `([~@arguments]
                 (throw (ex-info ~(str "The generic procedure " qualified
                                       " is specialized at a clodin call site"
                                       " and cannot be called from Clojure yet")
                                 {:procedure ~qualified})))))

        :else
        (throw (ex-info (str "Procedure " qualified " was not registered")
                        {:procedure qualified}))))))

(defmacro defvar
  "Defines a top level mutable variable that native code and Clojure share.

  (defvar running? :boolean true)

  In clodin source the name reads as a value and (set running? false) writes
  it. Every read is an atomic acquire load and every write an atomic release
  store, so a native loop that spins on the name sees a write from another
  thread and the optimizer cannot hoist the load out of the loop:

  (defproc spin-until-stopped [] :i64
    (let [turns :i64 0]
      (while running?
        (set turns (+ turns 1)))
      turns))

  In Clojure the name is bound to a handle that implements
  clojure.lang.IDeref and clojure.lang.IAtom2, so @running?, (reset!
  running? false), (swap! counter inc), (compare-and-set! ...),
  (reset-vals! ...) and (swap-vals! ...) all work.

  The global is registered as namespace/name with the native symbol
  namespace.name, so two namespaces can both define counter.

  defvar always initialises: the first definition stores the initial value in
  the storage module. Re-evaluating a defvar with the same type keeps the live
  value, like defonce, and only records the new source initial value for the
  next reset. Changing the type is handled like a procedure signature change:
  a new native symbol is minted, fresh storage is installed and every
  procedure is re-emitted against the new layout, so existing native code
  never reads the new storage through the old type.

  Supported types are :boolean, :i64, :i32, :f64, :f32 and :ptr. A :boolean
  global is stored as a 32 bit 0/1 slot, because LLVM can only perform atomic
  accesses on byte-sized types. A :ptr global starts as nil and is given an
  address later with reset!.

  The value lives in JIT memory: a full reset or a monolithic rebuild
  reinitialises every global from its source initial value, and globals do not
  survive either."
  [name type initial-value]
  (defvar-form (str *ns*) name type initial-value))

(defmacro defproc
  "Defines a native clodin procedure.

  (defproc twice [number :i64] (* number 2))

  The procedure is registered as namespace/name, where the namespace is the
  namespace the form is evaluated in, and its native symbol is
  namespace.name. Procedures may be overloaded by parameter types and arity.

  A parameter or return type that mentions an upper-case type parameter
  keyword such as :T makes the procedure a generic template instead of a
  concrete overload. Each call binds the parameters from its argument types
  and instantiates one specialization, shared by calls with the same binding;
  every type parameter must occur in a parameter type so it can be inferred.
  A generic procedure is called from clodin code and its Clojure wrapper
  refuses, because specialization is a clodin type decision.
  A definition with the same parameter types replaces that overload; another
  parameter list adds an overload. The first overload keeps the plain native
  symbol, later ones append a suffix derived from their parameter types.
  Calls from the same namespace and from clodin.core may use the short name;
  a call from anywhere else must be written qualified, for example
  (other.ns/name value). Use defproc- instead to keep a procedure out of that
  surface: a private procedure can only be named from its own namespace.

  At macroexpansion time the body is type checked (untyped constant
  integers are 64 bit integers) and rendered as llvm ir through the LLVM C
  API. In the default :monolithic mode the bitcode is stored in the
  registry and the whole module is compiled lazily on the first call. In
  :reloadable mode the stub is installed and the body is loaded eagerly,
  so a redefinition takes effect in native callers on their next call.

  The generated Clojure wrapper has one arity for every registered overload
  arity and calls the procedure through invoke-procedure, which selects the
  overload by runtime argument types. Use (println ...) and (print ...)
  inside the body to write to *out*: the print runtime calls back into the
  JVM on the calling thread, so with-out-str and CIDER work. extern printf
  stays raw libc output and goes to the process stdout.

  An explicit return type can be given by putting a type keyword before
  the body forms; without it the return type is inferred from the last
  body expression. Declaring :void makes the body a statement, so whatever the
  last form produces is discarded:

  (defproc write-bytes [data :ptr length :i64] :void
    (if (is-null clodin-write)
      (write (to-i32 1) data length)
      (pointer-call clodin-write [:ptr :i64] :void data length)))

  Pointers are declared as :ptr. Memory can be read and written with
  (load :i64 pointer) and (store :i64 pointer value).

  Locals are introduced with (let [name value ...] body...) and mutated with
  (set name value); a binding may declare its type as (let [name type value
  ...]), which is then checked instead of inferred. Loops are written with
  (while condition body...)."
  [name params & body]
  (defproc-form (str *ns*) name params body false))

(defmacro defproc-
  "Defines a native clodin procedure that is private to its namespace.

  (defproc- scratch [] :ptr (stack-allocate 64 8))

  A private procedure is an implementation detail rather than part of the
  language: its own namespace calls it by its short or qualified name, and
  every other namespace is refused, whether it writes the short name or the
  qualified one. A macro may still emit a call to one, because only source is
  checked and an expansion is not source. That is how print and sqrt reach
  their helpers.

  Everything else works like defproc: overloads, an inferred or declared
  return type, and the Clojure wrapper, which is marked private too."
  [name params & body]
  (defproc-form (str *ns*) name params body true))

(defmacro evaluate
  "Compiles clodin forms as a new procedure and runs it immediately,
  returning the value of the last form.

  (evaluate (+ 1 2))                               ; => 3
  (evaluate (let [value :i64 4] (* value value)))  ; => 16

  The forms are clodin source, not Clojure code: they are elaborated and
  compiled like a defproc body, so they cannot see Clojure locals. The
  procedure is registered in the calling namespace under a generated name
  and the value crosses the JVM boundary through the same downcall handle
  a defproc call uses. A leading type keyword is the return type, as in
  defproc, so (evaluate :i32 (+ 1 2)) returns a 32 bit value."
  [& body]
  (when (empty? body)
    (throw (ex-info "evaluate needs at least one clodin form"
                    {:form 'evaluate})))
  (let [namespace (str *ns*)
        name (gensym "evaluate")
        qualified (names/qualified-name namespace (str name))]
    (defproc-form namespace name [] body false)
    `(invoke-procedure ~qualified [])))

;;; if and to-f32 support

;;; External C functions
;;;
;;; extern registers a C function signature. The JIT resolves the symbol from
;;; the host process, so libc is available without linking anything. String
;;; literals compile to private constant globals and are passed as :ptr. An
;;; LLVM intrinsic is registered the same way, using its overloaded llvm.
;;; name; LLVM lowers calls to it instead of resolving a host symbol.

(extern printf [:ptr] :i32 :varargs)
(extern sprintf [:ptr :ptr] :i32 :varargs)
(extern strlen [:ptr] :i64)
(extern srand [:i32] :void)

;; not= is not a form; composing not with = gives the same result.

(deftest test-register-external-replaces-signature
  (try
    (register-external! 'clodin-test-extern [:i64] :i64 false)
    (testing "a re-declaration with another signature replaces it"
      (let [warning (with-out-str
                      (binding [*err* *out*]
                        (register-external! 'clodin-test-extern
                                            [:ptr] :i32 true)))]
        (is (= {:param-types [:ptr] :return-type :i32 :varargs? true}
               (get @external-registry "clodin-test-extern")))
        (is (re-find #"redeclared" warning))))
    (testing "declaring the same signature again is silent"
      (is (= "" (with-out-str
                  (binding [*err* *out*]
                    (register-external! 'clodin-test-extern
                                        [:ptr] :i32 true))))))
    (finally
      (swap! external-registry dissoc "clodin-test-extern"))))

(deftest test-evaluate
  (testing "an expression is compiled as a procedure and returns its value"
    (is (= 3 (evaluate (+ 1 2))))
    (is (= 4 (evaluate (+ 2 2))))
    (is (= 7.5 (evaluate (+ 3.0 4.5))))
    (is (= true (evaluate (< 1 2))))
    (is (= 16 (evaluate (let [value :i64 4] (* value value))))))

  (testing "a leading type keyword selects the return type"
    (is (instance? Long (evaluate (+ 1 2))))
    (is (instance? Integer (evaluate :i32 (+ 1 2))))
    (is (= 3 (evaluate :i32 (+ 1 2)))))

  (testing "a runtime expansion registers a fresh procedure"
    (let [before (count @procedure-registry)
          expansion (binding [*ns* (the-ns 'clodin.compiler)]
                      (macroexpand '(evaluate (+ 20 22))))]
      (is (= (inc before) (count @procedure-registry)))
      (is (= 42 (eval expansion))))))

;;; ---------------------------------------------------------------------------
;;; Reloadable mode tests
;;;
;;; These use define-proc! at run time instead of defproc forms, because a
;;; defproc form inside deftest would be expanded (and registered) when the
;;; namespace loads, not when the test runs.
;;; ---------------------------------------------------------------------------

(deftest test-reloadable-caller-calls-the-stub
  (try
    (set-build-mode! :reloadable)
    (define-proc! "clodin.compiler" "reload-test-ir-callee" [] [] [1] nil false)
    (define-proc! "clodin.compiler" "reload-test-ir-caller" [] []
      '[(reload-test-ir-callee)] nil false)
    (let [llvm-ir (requiring-resolve 'clodin.inspect/llvm-ir)
          ir (llvm-ir "reload-test-ir-caller")]
      (is (string/includes? ir "@clodin.compiler.reload-test-ir-callee"))
      (is (not (string/includes? ir "@reload-test-ir-callee$"))))
    (finally
      (set-build-mode! :monolithic))))

;;; ---------------------------------------------------------------------------
;;; Test isolation
;;;
;;; Tests below register procedures and globals at run time with
;;; define-proc! and define-var!, and few of them remove every registration
;;; they make. A leftover makes the suite pass once and fail when CIDER runs
;;; the namespace a second time in the same JVM, because the second run
;;; starts from the first run's definitions instead of from a clean state.
;;;
;;; The fixture below removes what a test added. It never restores removed
;;; entries: a procedure the namespace defines at load time has a live JIT
;;; body, and putting a stale copy back would hand out a body symbol the JIT
;;; no longer has.
;;; ---------------------------------------------------------------------------

(defn registry-keys
  "The registry keys a test can add to, as a snapshot for isolated-registrations."
  []
  {:procedures (set (keys @procedure-registry))
   :externs (set (keys @external-registry))
   :macros (set (keys @macro-registry))
   :globals (set (keys @globals/registry))})

(defn test-namespace?
  "True for the namespaces a test in this project creates registrations in."
  [qualified-name]
  (or (string/starts-with? qualified-name "clodin.compiler/")
      (string/starts-with? qualified-name "clodin.compiler-test/")
      (string/starts-with? qualified-name "clodin.core/test-")
      (string/starts-with? qualified-name "examples.naming/")
      (string/starts-with? qualified-name "examples.other/")))

(defn drop-registrations!
  "Removes every procedure, extern, macro and global that a test registered
  in one of the test namespaces, so the registries end up as they started.
  Registrations a test makes in another namespace are kept, because they
  come from requiring that namespace rather than from the test itself."
  [{before-procedures :procedures before-externs :externs
    before-macros :macros before-globals :globals}
   {now-procedures :procedures now-externs :externs
    now-macros :macros now-globals :globals}]
  (doseq [name (remove before-procedures now-procedures)
          :when (test-namespace? name)]
    (swap! procedure-registry dissoc name)
    (swap! procedure-handles dissoc name))
  (doseq [name (remove before-macros now-macros)
          :when (test-namespace? name)]
    (swap! macro-registry dissoc name))
  (doseq [name (remove before-externs now-externs)
          :when (test-namespace? name)]
    (swap! external-registry dissoc name))
  (doseq [name (remove before-globals now-globals)
          :when (test-namespace? name)]
    (swap! globals/registry dissoc name))
  nil)

(defn isolated-registrations
  "A clojure.test :each fixture that removes the registrations a test adds.
  clodin.compiler-test uses it too, so both test namespaces can run in one
  JVM without seeing each other's leftovers."
  [test-function]
  (let [before (registry-keys)]
    (try
      (test-function)
      (finally
        (drop-registrations! before (registry-keys))))))

(use-fixtures :each isolated-registrations)

;;; ---------------------------------------------------------------------------
;;; Globals
;;;
;;; The defvar macro expands to a Clojure def plus a registration at load
;;; time, so a defvar inside deftest would register when the namespace loads.
;;; These tests define the globals at load time and drive them from the test
;;; bodies. Procedure definitions that read those globals are created at run
;;; time with define-proc!, so a test does not depend on load order.
;;; ---------------------------------------------------------------------------

(defvar globals-test-boolean :boolean true)
(defvar globals-test-counter :i64 7)
(defvar globals-test-integer :i32 11)
(defvar globals-test-float :f64 1.5)
(defvar globals-test-float32 :f32 2.5)
(defvar globals-test-pointer :ptr nil)

(deftest test-globals-registry
  (testing "defvar registers a typed global and binds a handle"
    (is (= :boolean (globals/global-type "clodin.compiler/globals-test-boolean")))
    (is (= :i64 (globals/global-type "clodin.compiler/globals-test-counter")))
    (is (= :ptr (globals/global-type "clodin.compiler/globals-test-pointer")))
    (is (instance? clodin.globals.Global globals-test-counter)))

  (testing "the handle implements the interfaces reset! and swap! need"
    (is (instance? clojure.lang.IDeref globals-test-counter))
    (is (instance? clojure.lang.IAtom globals-test-counter))
    (is (instance? clojure.lang.IAtom2 globals-test-counter)))

  (testing ":boolean storage uses a byte-sized integer slot"
    (is (= :i32 (globals/storage-type :boolean)))
    (is (= :i64 (globals/storage-type :i64)))
    (is (= 4 (globals/storage-size :boolean)))
    (is (= 8 (globals/storage-size :i64))))

  (testing "names with $ collide with generated symbols"
    (is (thrown? clojure.lang.ExceptionInfo
                 (globals/register! "test" "bad$name" :i64 0))))

  (testing "unknown types and bad initial values are rejected"
    (is (thrown? clojure.lang.ExceptionInfo
                 (globals/register! "test" "bad-type" :i8 0)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (globals/register! "test" "bad-value" :i64 "nope")))
    (is (thrown? clojure.lang.ExceptionInfo
                 (globals/register! "test" "bad-pointer" :ptr 42)))))

(deftest test-globals-jvm-access
  (try
    (reset! globals-test-counter 7)
    (is (= 7 @globals-test-counter))

    (testing "reset! returns the new value"
      (is (= 100 (reset! globals-test-counter 100)))
      (is (= 100 @globals-test-counter)))

    (testing "swap! applies a function to the current value"
      (is (= 105 (swap! globals-test-counter + 5)))
      (is (= 210 (swap! globals-test-counter * 2)))
      (is (= 210 @globals-test-counter)))

    (testing "compare-and-set! compares the raw storage representation"
      (is (true? (compare-and-set! globals-test-counter 210 300)))
      (is (false? (compare-and-set! globals-test-counter 210 400)))
      (is (= 300 @globals-test-counter)))

    (testing "reset-vals! and swap-vals! return [old new]"
      (is (= [300 1] (reset-vals! globals-test-counter 1)))
      (is (= [1 2] (swap-vals! globals-test-counter inc)))
      (is (= 2 @globals-test-counter)))

    (testing "a :boolean global derefs to a Boolean and swaps with not"
      (reset! globals-test-boolean true)
      (is (true? @globals-test-boolean))
      (is (false? (swap! globals-test-boolean not)))
      (is (false? @globals-test-boolean))
      (is (true? (compare-and-set! globals-test-boolean false true))))

    (testing "float, i32 and pointer globals round-trip"
      (reset! globals-test-float 2.25)
      (is (= 2.25 @globals-test-float))
      (reset! globals-test-float32 3.5)
      (is (= 3.5 @globals-test-float32))
      (reset! globals-test-integer 70000)
      (is (= 70000 @globals-test-integer)))

    (testing "a :ptr global accepts a segment and derefs back to one"
      (let [arena (Arena/ofShared)
            buffer (.allocate arena 8)]
        (try
          (reset! globals-test-pointer buffer)
          (is (= (.address buffer) (.address ^MemorySegment @globals-test-pointer)))
          (reset! globals-test-pointer nil)
          (is (nil? @globals-test-pointer))
          (finally
            (.close arena)))))
    (finally
      (reset! globals-test-counter 7)
      (reset! globals-test-boolean true))))

(deftest test-globals-in-standalone-build
  (let [output (str (System/getProperty "java.io.tmpdir")
                    "/clodin-globals-test-" (System/nanoTime))
        package "clodin_globals_aot_test"
        file (java.io.File. (str (System/getProperty "java.io.tmpdir")
                                 "/" package ".clj"))
        source (str
                "(ns " package "\n"
                "  (:require [clodin.compiler :refer [defproc defvar extern]]))\n\n"
                "(extern printf [:ptr] :i32 :varargs)\n\n"
                "(defvar aot-counter :i64 41)\n\n"
                "(defproc main [argc :i32 argv :ptr] :i32\n"
                "  (printf \"counter = %ld\\n\" aot-counter)\n"
                "  (set aot-counter (+ aot-counter 1))\n"
                "  (printf \"counter = %ld\\n\" aot-counter)\n"
                "  (to-i32 0))\n")]
    (try
      (spit file source)
      (load-file (.getAbsolutePath file))
      (build-executable! (symbol package) {:output output})
      (testing "a standalone binary links the storage of the globals it uses"
        (let [{:keys [out exit]} (shell/sh output)]
          (is (zero? exit))
          (is (= "counter = 41\ncounter = 42\n" out))))
      (finally
        (io/delete-file file true)
        (io/delete-file output true)))))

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
;;; Stack scratch allocation tests
;;; ---------------------------------------------------------------------------

(defproc stack-scratch-round-trip [value :i64]
  (let [scratch :ptr (stack-allocate 8 8)]
    (store :i64 scratch value)
    (load :i64 scratch)))

;; 5 bytes at alignment 16, so the byte count and the alignment differ. The
;; address is handed back through caller owned memory because the block itself
;; dies with the call.
(defproc stack-scratch-record-address [addresses [:ptr :*]]
  (buffer-set addresses 0 (stack-allocate 5 16)))

;; A stack-allocate inside a loop is hoisted to the entry block, so it is one
;; block reused on every iteration instead of a new one per iteration.
(defproc stack-scratch-record-addresses [addresses [:ptr :*] count :i64]
  (let [index :i64 0]
    (while (< index count)
      (buffer-set addresses index (stack-allocate 32 16))
      (set index (+ index 1)))))

;; The print helper shape: a stack block instead of malloc.
(defproc stack-scratch-format [value :i64]
  (let [scratch :ptr (stack-allocate 32 16)]
    (sprintf scratch "value=%ld" value)))

;; No declared return type, so the :ptr comes from form-type. The block
;; itself is dead once the call returns, so only its type is checked.
(defproc stack-scratch-returned-address []
  (stack-allocate 8 8))

(deftest test-stack-allocate
  (testing "the block is a :ptr that load and store accept"
    (is (= 42 (stack-scratch-round-trip 42)))
    (is (= -1 (stack-scratch-round-trip -1))))

  (testing "the alloca carries the requested byte count and alignment"
    (let [ir (requiring-resolve 'clodin.inspect/llvm-ir)]
      (is (string/includes? (ir "stack-scratch-record-address")
                            "alloca [5 x i8], align 16"))))

  (testing "the returned address is aligned to the requested boundary"
    (let [arena (Arena/ofShared)
          addresses (.allocate arena 8)]
      (try
        (stack-scratch-record-address addresses)
        (is (zero? (mod (.address ^MemorySegment
                         (.getAtIndex addresses ValueLayout/ADDRESS 0))
                        16)))
        (finally
          (.close arena)))))

  (testing "a stack-allocate inside a while is one block, not one per iteration"
    (let [arena (Arena/ofShared)
          address-count 4
          addresses (.allocate arena (* 8 address-count))]
      (try
        (stack-scratch-record-addresses addresses address-count)
        (let [collected (mapv (fn [index]
                                (.address ^MemorySegment
                                 (.getAtIndex addresses ValueLayout/ADDRESS index)))
                              (range address-count))]
          (is (apply = collected)))
        (finally
          (.close arena)))))

  (testing "formatting into stack scratch needs no malloc"
    (is (= 11 (stack-scratch-format 12345))))

  (testing "the form has type :ptr, so it drives return type inference"
    (is (instance? MemorySegment (stack-scratch-returned-address))))

  (testing "both arguments are validated at compile time"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"at least one byte"
                          (define-proc! "clodin.compiler" "stack-allocate-empty" [] []
                            '[(stack-allocate 0 16)] nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"power of two"
                          (define-proc! "clodin.compiler" "stack-allocate-odd-alignment" [] []
                            '[(stack-allocate 16 3)] nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"literal non-negative integer byte-count"
                          (define-proc! "clodin.compiler" "stack-allocate-runtime-size"
                            ['byte-count] [:i64]
                            '[(stack-allocate byte-count 16)] nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"at most 65536"
                          (define-proc! "clodin.compiler" "stack-allocate-huge-alignment"
                            [] []
                            '[(stack-allocate 16 131072)] nil false)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"expects .stack-allocate byte-count"
                          (define-proc! "clodin.compiler" "stack-allocate-arity" [] []
                            '[(stack-allocate 16)] nil false))))

  (testing "a procedure may shadow a compiler form, but stays qualified only"
    (let [namespace "clodin.compiler.shadow"
          warnings (with-out-str
                     (binding [*err* *out*]
                       (defproc-form namespace 'stack-allocate []
                         '[(to-i32 0)] false)))]
      (try
        (is (string/includes? warnings "shadows the compiler form"))
        (is (= :i32 (:return-type (get @procedure-registry
                                       "clodin.compiler.shadow/stack-allocate"))))
        ;; An unqualified name still means the form, so the body below compiles
        ;; a stack block rather than calling the shadowing procedure.
        (define-proc! "clodin.compiler.shadow" "unqualified-is-the-form" [] []
          '[(stack-allocate 8 8)] nil false)
        (is (= :ptr (:return-type (get @procedure-registry
                                       "clodin.compiler.shadow/unqualified-is-the-form"))))
        ;; The qualified name reaches the procedure.
        (define-proc! "clodin.compiler.shadow" "qualified-is-the-procedure" [] []
          '[(clodin.compiler.shadow/stack-allocate)] nil false)
        (is (= :i32 (:return-type (get @procedure-registry
                                       "clodin.compiler.shadow/qualified-is-the-procedure"))))
        (finally
          (doseq [name ["clodin.compiler.shadow/stack-allocate"
                        "clodin.compiler.shadow/unqualified-is-the-form"
                        "clodin.compiler.shadow/qualified-is-the-procedure"]]
            (swap! procedure-registry dissoc name)
            (swap! procedure-handles dissoc name)))))))

;;; ---------------------------------------------------------------------------
;;; Qualified names
;;; ---------------------------------------------------------------------------

(deftest test-qualified-names
  (try
    (testing "a procedure registers under its qualified name and symbol"
      (define-proc! "examples.naming" "helper" [] [] '[41] :i64 false)
      (let [entry (get @procedure-registry "examples.naming/helper")]
        (is (some? entry))
        (is (= "helper" (:name entry)))
        (is (= "examples.naming" (:namespace entry)))
        (is (= "examples.naming.helper" (:body-symbol entry)))))

    (testing "its own namespace reaches it unqualified"
      (define-proc! "examples.naming" "own-caller" [] []
        '[(helper)] :i64 false)
      (is (= :i64 (:return-type (get @procedure-registry
                                     "examples.naming/own-caller")))))

    (testing "another namespace reaches it by qualified name"
      (define-proc! "examples.naming" "qualified-caller" [] []
        '[(examples.naming/helper)] :i64 false)
      (is (= :i64 (:return-type (get @procedure-registry
                                     "examples.naming/qualified-caller")))))

    (testing "overloads are visible by qualified name from another namespace"
      (define-proc! "examples.naming" "overloaded" ['value] [:i64]
        '[(+ value 1)] nil false)
      (define-proc! "examples.naming" "overloaded" ['value] [:f64]
        '[(+ value 0.5)] nil false)
      (define-proc! "examples.other" "overloaded-caller-i64" ['value] [:i64]
        '[(examples.naming/overloaded value)] nil false)
      (define-proc! "examples.other" "overloaded-caller-f64" ['value] [:f64]
        '[(examples.naming/overloaded value)] nil false)
      (is (= :i64 (:return-type (get @procedure-registry
                                     "examples.other/overloaded-caller-i64"))))
      (is (= :f64 (:return-type (get @procedure-registry
                                     "examples.other/overloaded-caller-f64"))))
      (is (= 6 (invoke-procedure "examples.other/overloaded-caller-i64" [5])))
      (is (= 2.0 (invoke-procedure "examples.other/overloaded-caller-f64" [1.5]))))

    (testing "an unqualified name is not visible from another namespace"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Unknown clodin procedure: helper"
                            (define-proc! "examples.other" "caller" [] []
                              '[(helper)] :i64 false))))

    (testing "two namespaces can define the same short name"
      (define-proc! "examples.other" "helper" [] [] '[42] :i64 false)
      (is (= "examples.other.helper"
             (:body-symbol (get @procedure-registry "examples.other/helper"))))
      (is (= "examples.naming.helper"
             (:body-symbol (get @procedure-registry "examples.naming/helper")))))

    (testing "a core procedure is visible unqualified everywhere"
      (define-proc! "clodin.core" "core-helper" [] [] '[7] :i64 false)
      (define-proc! "examples.other" "core-caller" [] []
        '[(core-helper)] :i64 false)
      (is (= :i64 (:return-type (get @procedure-registry
                                     "examples.other/core-caller")))))

    (testing "its own namespace shadows core"
      (define-proc! "clodin.core" "shadowed-helper" [] [] '[1] :i64 false)
      (define-proc! "examples.naming" "shadowed-helper" [] [] '[2] :i64 false)
      (define-proc! "examples.naming" "shadow-caller" [] []
        '[(shadowed-helper)] :i64 false)
      (let [callees (:callees (get @procedure-registry
                                   "examples.naming/shadow-caller"))]
        (is (contains? callees "examples.naming/shadowed-helper"))
        (is (not (contains? callees "clodin.core/shadowed-helper")))))

    (testing "a global is qualified the same way"
      (define-var! "examples.naming" "counter" :i64 5)
      (is (= "examples.naming.counter"
             (:symbol (globals/entry "examples.naming/counter"))))
      (define-proc! "examples.naming" "reads-own-global" [] []
        '[(+ counter 1)] :i64 false)
      (define-proc! "examples.naming" "reads-qualified-global" [] []
        '[(+ examples.naming/counter 1)] :i64 false)
      (is (= #{"examples.naming.counter"}
             (:globals (get @procedure-registry
                            "examples.naming/reads-own-global"))))
      (is (= #{"examples.naming.counter"}
             (:globals (get @procedure-registry
                            "examples.naming/reads-qualified-global"))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown symbol: counter"
                            (define-proc! "examples.other" "reads-naming-global" [] []
                              '[(+ counter 1)] :i64 false))))

    (finally
      (doseq [name ["examples.naming/helper" "examples.naming/own-caller"
                    "examples.naming/qualified-caller"
                    "examples.naming/overloaded"
                    "examples.naming/overloaded#f64"
                    "examples.naming/shadowed-helper"
                    "examples.naming/shadow-caller"
                    "examples.naming/reads-own-global"
                    "examples.naming/reads-qualified-global"
                    "examples.other/helper" "examples.other/core-caller"
                    "examples.other/overloaded-caller-i64"
                    "examples.other/overloaded-caller-f64"
                    "clodin.core/core-helper" "clodin.core/shadowed-helper"]]
        (swap! procedure-registry dissoc name)
        (swap! procedure-handles dissoc name))
      (swap! globals/registry dissoc "examples.naming/counter"))))

(deftest test-runtime-writer-does-not-recompile
  (testing "installing the writer does not trigger a second build"
    (let [original (var-get #'recompile-module!)
          builds (atom 0)]
      (with-redefs [recompile-module! (fn []
                                        (swap! builds inc)
                                        (original))]
        (reset! module-dirty true)
        (compile-module!))
      (is (= 1 @builds)))))

(deftest test-runtime-in-standalone-build
  (testing "an offline binary prints through write(1, ...) with no JVM"
    (let [output (str (System/getProperty "java.io.tmpdir")
                      "/clodin-runtime-test-" (System/nanoTime))
          package "clodin_runtime_aot_test"
          file (java.io.File. (str (System/getProperty "java.io.tmpdir")
                                   "/" package ".clj"))
          source (str
                  "(ns " package "\n"
                  "  (:require [clodin.compiler :refer [defproc]]))\n\n"
                  "(defproc main [argc :i32 argv :ptr] :i32\n"
                  "  (println \"value = \" 42)\n"
                  "  (print \"done\")\n"
                  "  (println)\n"
                  "  (to-i32 0))\n")]
      (try
        (spit file source)
        (load-file (.getAbsolutePath file))
        (build-executable! (symbol package) {:output output})
        (let [{:keys [out exit]} (shell/sh output)]
          (is (zero? exit))
          (is (= "value = 42\ndone\n" out)))
        (finally
          (io/delete-file file true)
          (io/delete-file output true))))))

(defn -main
  [& _]
  (let [summary (run-tests 'clodin.compiler)]
    (when (or (pos? (:fail summary 0)) (pos? (:error summary 0)))
      (System/exit 1))))
