(ns clodin.llvm-api
  "Clojure-friendly wrapper over the jextract-generated LLVM C API
  bindings (clodin.llvm.LLVM). All opaque LLVM values are represented as
  native MemorySegments whose addresses are passed straight to the C API.

  This namespace owns raw LLVM resource handling: creating a context,
  module and builder for a procedure, building instructions through the
  builder, and serialising the finished module to in-memory bitcode. It
  also owns the ORC/LLJIT pipeline that turns a linked module into
  callable machine code in the current process.

  Memory ownership follows the C API. Contexts, modules and builders are
  disposed explicitly. C strings and small output segments are allocated
  in an Arena supplied by the caller and live as long as that arena."
  (:require [clodin.types :as types]
            [clojure.string :as string])
  (:import (clodin.llvm LLVM)
           (java.lang.foreign Arena Linker Linker$Option FunctionDescriptor
                              MemoryLayout MemorySegment ValueLayout)))

;;; ---------------------------------------------------------------------------
;;; Low level helpers
;;; ---------------------------------------------------------------------------

(defn c-string
  "Returns a C string (const char*) containing value, owned by arena."
  ^MemorySegment [^Arena arena ^String value]
  (.allocateFrom arena value))

(defn null?
  "True when an opaque LLVM handle points at nothing. Opaque handles are
  pointer types, not LLVMValueRefs, so compare the native address directly
  instead of calling LLVMIsNull, which must only ever be given a ValueRef."
  [^MemorySegment handle]
  (or (nil? handle) (zero? (.address handle))))

(defn- throw-error
  [context message]
  (throw (ex-info message context)))

;;; ---------------------------------------------------------------------------
;;; Types
;;; ---------------------------------------------------------------------------

(declare pointer-array type-for)

(defn struct-type
  "The literal LLVM struct type for the given clodin field types. LLVM gives a
  literal struct the same C-compatible layout the compiler computes, so
  padding needs no special case. A self-referential field is a pointer, which
  is opaque and needs no recursion."
  ^MemorySegment [^MemorySegment context field-types]
  (with-open [arena (Arena/ofConfined)]
    (LLVM/LLVMStructTypeInContext
     context
     (pointer-array arena (mapv #(type-for context %) field-types))
     (int (count field-types))
     0)))

(defn get-undef
  "The undef value of the given clodin type, which is what :uninitialized
  starts from."
  ^MemorySegment [^MemorySegment context type]
  (LLVM/LLVMGetUndef (type-for context type)))

(defn type-for
  "Returns the LLVMTypeRef for a clodin type in the given context. Every
  pointer, typed or untyped, is the opaque pointer type: the pointee is a
  compiler fact that types the accesses, not part of the generated code. A
  struct type is a literal LLVM struct of its field types."
  ^MemorySegment [^MemorySegment context type]
  (cond
    (and (vector? type) (seq type) (= :* (peek type)))
    (LLVM/LLVMPointerTypeInContext context 0)

    (types/struct-type? type)
    (struct-type context (mapv second (types/struct-fields type)))

    :else
    (case type
      :boolean (LLVM/LLVMInt1TypeInContext context)
      :i64 (LLVM/LLVMInt64TypeInContext context)
      :i32 (LLVM/LLVMInt32TypeInContext context)
      :f64 (LLVM/LLVMDoubleTypeInContext context)
      :f32 (LLVM/LLVMFloatTypeInContext context)
      :ptr (LLVM/LLVMPointerTypeInContext context 0)
      (throw (ex-info (str "Unsupported clodin type: " (pr-str type))
                      {:type type})))))

(defn void-type
  ^MemorySegment [^MemorySegment context]
  (LLVM/LLVMVoidTypeInContext context))

(defn i1-type
  ^MemorySegment [^MemorySegment context]
  (LLVM/LLVMInt1TypeInContext context))

(defn i8-type
  ^MemorySegment [^MemorySegment context]
  (LLVM/LLVMInt8TypeInContext context))

(defn pointer-array
  "Allocates a native array of pointers in the arena, fills it with the given segments, and returns the array as a single MemorySegment (LLVM C pointer-array parameters are not Java arrays)."
  ^MemorySegment [^Arena arena segments]
  (let [length (count segments)
        allocate-count (if (zero? length) 1 length)
        layout ValueLayout/ADDRESS
        array (.allocate arena (* (long allocate-count) (.byteSize layout)))]
    (dotimes [index length]
      (.set array layout (* index (.byteSize layout)) (nth segments index)))
    array))

(defn function-type
  "Builds the LLVMFunctionType for a signature. A vararg? of true marks the
  function as C variadic, so calls may pass extra arguments after the fixed
  param-types."
  (^MemorySegment [^MemorySegment context ^Arena arena return-type param-types]
   (function-type context arena return-type param-types false))
  (^MemorySegment [^MemorySegment context ^Arena arena return-type param-types vararg?]
   (let [return-t (if return-type
                    (type-for context return-type)
                    (void-type context))
         param-count (count param-types)]
     (LLVM/LLVMFunctionType
      return-t
      (pointer-array arena (map #(type-for context %) param-types))
      param-count
      (if vararg? 1 0)))))

;;; ---------------------------------------------------------------------------
;;; Context, module, builder lifecycle
;;; ---------------------------------------------------------------------------

(defn new-context
  ^MemorySegment []
  (LLVM/LLVMContextCreate))

(defn dispose-context
  [^MemorySegment context]
  (LLVM/LLVMContextDispose context))

(defn new-module
  ^MemorySegment [^MemorySegment context ^String name]
  (LLVM/LLVMModuleCreateWithNameInContext (c-string (Arena/global) name) context))

(defn dispose-module
  [^MemorySegment module]
  (LLVM/LLVMDisposeModule module))

(defn new-builder
  ^MemorySegment [^MemorySegment context]
  (LLVM/LLVMCreateBuilderInContext context))

(defn dispose-builder
  [^MemorySegment builder]
  (LLVM/LLVMDisposeBuilder builder))

(defn append-entry-block
  "Creates a basic block, appends it to the function, positions the builder
  at it, and returns the block."
  ^MemorySegment [^MemorySegment function ^MemorySegment builder ^MemorySegment context
                  ^Arena arena ^String name]
  (let [block (LLVM/LLVMCreateBasicBlockInContext context (c-string arena name))]
    (LLVM/LLVMAppendExistingBasicBlock function block)
    (LLVM/LLVMPositionBuilderAtEnd builder block)
    block))

(defn- first-instruction
  ^MemorySegment [^MemorySegment block]
  (LLVM/LLVMGetFirstInstruction block))

(defn- entry-basic-block
  ^MemorySegment [^MemorySegment function]
  (LLVM/LLVMGetEntryBasicBlock function))

;;; ---------------------------------------------------------------------------
;;; Constants
;;; ---------------------------------------------------------------------------

(defn const-int
  "A constant integer. Untyped integer literals are 64 bit."
  ^MemorySegment [^MemorySegment context long-value]
  (LLVM/LLVMConstInt (LLVM/LLVMInt64TypeInContext context) (long long-value) 0))

(defn const-int-of-type
  "A constant integer of the given clodin type. :boolean values are
  normalized to 0 or 1 so any truthy integer can be used as a boolean
  constant."
  ^MemorySegment [^MemorySegment context type long-value]
  (LLVM/LLVMConstInt (type-for context type)
                     (long (if (= :boolean type)
                             (if (zero? long-value) 0 1)
                             long-value))
                     0))

(defn const-real
  "A constant floating point value of the given clodin type, so that a
  32 bit global can be initialised without a separate truncation."
  ^MemorySegment [^MemorySegment context type double-value]
  (LLVM/LLVMConstReal (type-for context type) (double double-value)))

(defn pointer-type
  "The opaque pointer type, used for cells and globals."
  ^MemorySegment [^MemorySegment context]
  (LLVM/LLVMPointerTypeInContext context 0))

(defn const-null
  "The null constant of the given LLVM type."
  ^MemorySegment [^MemorySegment type]
  (LLVM/LLVMConstNull type))

(defn const-int-to-ptr
  "A constant pointer with the given integer address."
  ^MemorySegment [^MemorySegment context ^long address]
  (LLVM/LLVMConstIntToPtr (const-int context address)
                          (pointer-type context)))

(defn array-type
  "An LLVM array type of count elements of the given LLVM element type."
  ^MemorySegment [^MemorySegment element-type ^long count]
  (LLVM/LLVMArrayType2 element-type (long count)))

(defn named-global
  "Finds a global variable in the module by name, or nil when the module
  does not declare it. A procedure module uses this to reference a global
  that owns its storage elsewhere."
  ^MemorySegment [^MemorySegment module ^MemorySegment name]
  (LLVM/LLVMGetNamedGlobal module name))

(defn add-global
  "Adds a global variable of the given type and name to module and returns
  it. Its initializer is set separately. The linkage defaults to external, so
  a procedure module that names the same global references the storage owned
  by the global's own module instead of defining a private copy."
  ^MemorySegment [^MemorySegment module ^MemorySegment type ^MemorySegment name]
  (LLVM/LLVMAddGlobal module type name))

(defn set-alignment
  "Sets the alignment of a global or alloca in bytes. LLVM needs an explicit
  alignment on an external global declaration that is accessed atomically:
  without one it cannot prove the access is naturally aligned and lowers it to
  an out-of-line __atomic_load/__atomic_store call, which the JIT cannot
  resolve."
  [^MemorySegment value alignment]
  (LLVM/LLVMSetAlignment value (int alignment)))

(defn global-declaration
  "Declares a global with the given type and name in module without
  defining it, so the module can load and store through it. The definition
  (and therefore the storage and initial value) lives in another module that
  is added to the JIT separately. alignment is the declared alignment in
  bytes; it must be given for atomic accesses to lower inline."
  ^MemorySegment [^MemorySegment module ^MemorySegment type ^MemorySegment name
                  ^long alignment]
  (let [global (LLVM/LLVMAddGlobal module type name)]
    (set-alignment global alignment)
    global))

(defn set-initializer
  "Sets the initializer of a global variable."
  [^MemorySegment global ^MemorySegment value]
  (LLVM/LLVMSetInitializer global value))

(defn build-global-string
  "Creates a private constant global holding value as a null terminated UTF-8
  C string and returns the global value. With opaque pointers the global's
  pointer type is :ptr, so it can be passed directly to a function expecting
  a char pointer."
  ^MemorySegment [^MemorySegment context ^MemorySegment module ^Arena arena
                  ^String value ^String name]
  (let [bytes (.getBytes value java.nio.charset.StandardCharsets/UTF_8)
        length (alength bytes)
        native-bytes (.allocate arena (max 1 (long length)))
        _ (when (pos? length)
            (.copyFrom native-bytes (MemorySegment/ofArray bytes)))
        constant (LLVM/LLVMConstStringInContext2 context native-bytes
                                                 (long length) 0)
        global (LLVM/LLVMAddGlobal module (LLVM/LLVMTypeOf constant)
                                   (c-string arena name))]
    (LLVM/LLVMSetInitializer global constant)
    (LLVM/LLVMSetGlobalConstant global 1)
    (LLVM/LLVMSetLinkage global (LLVM/LLVMPrivateLinkage))
    global))

;;; ---------------------------------------------------------------------------
;;; Instruction builders (all insert at the builder's current position)
;;; ---------------------------------------------------------------------------

(defn- name-token
  "Returns a C string name. NULL names crash the panama downcall for a char* parameter, so always pass a real, possibly empty, string."
  ^MemorySegment [^MemorySegment builder ^Arena arena ^String name]
  (c-string arena (if (and name (not (empty? name))) name "")))

(defn build-alloca
  ^MemorySegment [^MemorySegment builder ^MemorySegment element-type ^Arena arena ^String name]
  (LLVM/LLVMBuildAlloca builder element-type (name-token builder arena name)))

(defn build-load
  ^MemorySegment [^MemorySegment builder ^MemorySegment element-type
                  ^MemorySegment pointer ^Arena arena ^String name]
  (LLVM/LLVMBuildLoad2 builder element-type pointer (name-token builder arena name)))

(defn build-store
  ^MemorySegment [^MemorySegment builder ^MemorySegment value ^MemorySegment pointer]
  (LLVM/LLVMBuildStore builder value pointer))

;; LLVMAtomicOrdering values. The jextract bindings do not generate the
;; enum constants, and LLVMSetOrdering takes the ordering as an int.
(def ^:private +atomic-acquire+ 4)
(def ^:private +atomic-release+ 5)

(defn build-atomic-load
  "Builds an atomic load with acquire ordering. Setting the ordering also
  marks the instruction atomic, so optimizers cannot hoist or remove it.

  alignment is the access alignment in bytes and must be the natural alignment
  of element-type. A module without a data layout defaults i64 to ABI
  alignment 4, so without an explicit alignment LLVM cannot prove the access
  is naturally aligned and lowers it to an out-of-line __atomic_load call,
  which the JIT cannot resolve."
  ^MemorySegment [^MemorySegment builder ^MemorySegment element-type
                  ^MemorySegment pointer ^Arena arena ^String name
                  alignment]
  (let [instruction (LLVM/LLVMBuildLoad2 builder element-type pointer
                                         (name-token builder arena name))]
    (LLVM/LLVMSetOrdering instruction +atomic-acquire+)
    (set-alignment instruction alignment)
    instruction))

(defn build-atomic-store
  "Builds an atomic store with release ordering. Setting the ordering also
  marks the instruction atomic. alignment must be the natural alignment of the
  stored value; see build-atomic-load."
  ^MemorySegment [^MemorySegment builder ^MemorySegment value
                  ^MemorySegment pointer ^Arena arena
                  alignment]
  (let [instruction (LLVM/LLVMBuildStore builder value pointer)]
    (LLVM/LLVMSetOrdering instruction +atomic-release+)
    (set-alignment instruction alignment)
    instruction))

(defn- build-binary
  [build-fn builder lhs rhs name arena]
  (build-fn builder lhs rhs (name-token builder arena name)))

(defn build-int-add  [b l r n a] (build-binary LLVM/LLVMBuildAdd b l r n a))
(defn build-int-sub  [b l r n a] (build-binary LLVM/LLVMBuildSub b l r n a))
(defn build-int-mul  [b l r n a] (build-binary LLVM/LLVMBuildMul b l r n a))
(defn build-int-sdiv [b l r n a] (build-binary LLVM/LLVMBuildSDiv b l r n a))
(defn build-float-add [b l r n a] (build-binary LLVM/LLVMBuildFAdd b l r n a))
(defn build-float-sub [b l r n a] (build-binary LLVM/LLVMBuildFSub b l r n a))
(defn build-float-mul [b l r n a] (build-binary LLVM/LLVMBuildFMul b l r n a))
(defn build-float-div [b l r n a] (build-binary LLVM/LLVMBuildFDiv b l r n a))

(defn build-sitofp
  ^MemorySegment [^MemorySegment builder ^MemorySegment value
                  ^MemorySegment dest-type ^Arena arena ^String name]
  (LLVM/LLVMBuildSIToFP builder value dest-type (name-token builder arena name)))

(defn build-fptrunc
  "Truncates a wider floating point value (e.g. f64) to a narrower one
  (e.g. f32)."
  ^MemorySegment [^MemorySegment builder ^MemorySegment value
                  ^MemorySegment dest-type ^Arena arena ^String name]
  (LLVM/LLVMBuildFPTrunc builder value dest-type (name-token builder arena name)))

(defn build-fpext
  "Extends a narrower floating point value (e.g. f32) to a wider one
  (e.g. f64). Used for C default argument promotions in variadic calls."
  ^MemorySegment [^MemorySegment builder ^MemorySegment value
                  ^MemorySegment dest-type ^Arena arena ^String name]
  (LLVM/LLVMBuildFPExt builder value dest-type (name-token builder arena name)))

(defn build-trunc
  "Truncates a wider integer value (e.g. i64) to a narrower one (e.g. i32)."
  ^MemorySegment [^MemorySegment builder ^MemorySegment value
                  ^MemorySegment dest-type ^Arena arena ^String name]
  (LLVM/LLVMBuildTrunc builder value dest-type (name-token builder arena name)))

(defn build-sext
  "Sign-extends a narrower integer value (e.g. i32) to a wider one (e.g. i64)."
  ^MemorySegment [^MemorySegment builder ^MemorySegment value
                  ^MemorySegment dest-type ^Arena arena ^String name]
  (LLVM/LLVMBuildSExt builder value dest-type (name-token builder arena name)))

(defn build-zext
  "Zero-extends a narrower integer value (e.g. :boolean) to a wider one
  (e.g. i32)."
  ^MemorySegment [^MemorySegment builder ^MemorySegment value
                  ^MemorySegment dest-type ^Arena arena ^String name]
  (LLVM/LLVMBuildZExt builder value dest-type (name-token builder arena name)))

(defn build-inttoptr
  ^MemorySegment [^MemorySegment builder ^MemorySegment value
                  ^MemorySegment dest-type ^Arena arena ^String name]
  (LLVM/LLVMBuildIntToPtr builder value dest-type (name-token builder arena name)))

(defn build-ptrtoint
  "Converts a pointer value to an integer of pointer width."
  ^MemorySegment [^MemorySegment builder ^MemorySegment value
                  ^MemorySegment dest-type ^Arena arena ^String name]
  (LLVM/LLVMBuildPtrToInt builder value dest-type (name-token builder arena name)))

(defn build-fptosi
  "Converts a floating point value to a signed integer, truncating toward
  zero."
  ^MemorySegment [^MemorySegment builder ^MemorySegment value
                  ^MemorySegment dest-type ^Arena arena ^String name]
  (LLVM/LLVMBuildFPToSI builder value dest-type (name-token builder arena name)))

(defn- bytes-gep
  "Builds getelementptr with a byte offset, matching the text IR getelementptr inbounds i8, ptr P, T O."
  ^MemorySegment [^MemorySegment builder ^MemorySegment context ^MemorySegment pointer
                  ^MemorySegment offset ^Arena arena]
  (LLVM/LLVMBuildInBoundsGEP2
   builder
   (i8-type context)
   pointer
   (pointer-array arena [offset])
   1
   (name-token builder arena "")))

(defn build-bytes-gep
  ^MemorySegment [state ^MemorySegment pointer ^MemorySegment offset]
  (bytes-gep (:builder state) (:context state) pointer offset (:arena state)))

;;; --- comparisons -----------------------------------------------------------

(defn- int-predicate
  [operator]
  (case operator
    <  (LLVM/LLVMIntSLT)
    <= (LLVM/LLVMIntSLE)
    >  (LLVM/LLVMIntSGT)
    >= (LLVM/LLVMIntSGE)
    =  (LLVM/LLVMIntEQ)
    not= (LLVM/LLVMIntNE)))

(defn- real-predicate
  [operator]
  (case operator
    <  (LLVM/LLVMRealOLT)
    <= (LLVM/LLVMRealOLE)
    >  (LLVM/LLVMRealOGT)
    >= (LLVM/LLVMRealOGE)
    =  (LLVM/LLVMRealOEQ)
    not= (LLVM/LLVMRealUNE)))

(defn build-icmp
  ^MemorySegment [^MemorySegment builder operator lhs rhs arena]
  (LLVM/LLVMBuildICmp builder (int-predicate operator) lhs rhs (name-token builder arena "")))

(defn build-fcmp
  ^MemorySegment [^MemorySegment builder operator lhs rhs arena]
  (LLVM/LLVMBuildFCmp builder (real-predicate operator) lhs rhs (name-token builder arena "")))

(defn build-select
  "Builds an llvm.select instruction: condition ? then-value : else-value."
  ^MemorySegment [^MemorySegment builder ^MemorySegment condition
                  ^MemorySegment then-value ^MemorySegment else-value ^Arena arena]
  (LLVM/LLVMBuildSelect builder condition then-value else-value
                        (name-token builder arena "")))

;;; --- aggregates -------------------------------------------------------------

(defn build-insert-value
  "Builds an insertvalue instruction, which returns the aggregate with one
  field replaced."
  ^MemorySegment [^MemorySegment builder ^MemorySegment aggregate
                  ^MemorySegment element index ^Arena arena]
  (LLVM/LLVMBuildInsertValue builder aggregate element (int index)
                             (name-token builder arena "")))

(defn build-extract-value
  "Builds an extractvalue instruction, which reads one field of an aggregate."
  ^MemorySegment [^MemorySegment builder ^MemorySegment aggregate
                  index ^Arena arena]
  (LLVM/LLVMBuildExtractValue builder aggregate (int index)
                              (name-token builder arena "")))

(defn build-struct-gep
  "Builds a getelementptr to one field of a struct through a pointer to it.
  The struct LLVM type is needed because LLVM pointers are opaque."
  ^MemorySegment [^MemorySegment builder ^MemorySegment struct-llvm-type
                  ^MemorySegment pointer index ^Arena arena]
  (LLVM/LLVMBuildStructGEP2 builder struct-llvm-type pointer (int index)
                            (name-token builder arena "")))

;;; --- control flow -----------------------------------------------------------

(defn build-br
  ^MemorySegment [^MemorySegment builder ^MemorySegment dest]
  (LLVM/LLVMBuildBr builder dest))

(defn build-cond-br
  [^MemorySegment builder ^MemorySegment condition ^MemorySegment then-block ^MemorySegment else-block]
  (LLVM/LLVMBuildCondBr builder condition then-block else-block))

(defn build-ret
  [^MemorySegment builder ^MemorySegment value]
  (LLVM/LLVMBuildRet builder value))

(defn build-ret-void
  [^MemorySegment builder]
  (LLVM/LLVMBuildRetVoid builder))

(defn build-unreachable
  "Terminates the current block with unreachable. Used by the unbound stub
  body after a call to abort."
  ^MemorySegment [^MemorySegment builder]
  (LLVM/LLVMBuildUnreachable builder))

(defn block-terminator
  "The terminating instruction of a basic block, or nil when the block has no
  terminator yet. A block must end in exactly one terminator, so anything that
  appends to a block has to check this first."
  ^MemorySegment [^MemorySegment block]
  (LLVM/LLVMGetBasicBlockTerminator block))

(defn block-terminated?
  "True when the basic block already ends in a terminator, such as ret, br or
  unreachable. A branched arm that returns early is terminated, so the code
  joining the arms must not append another branch to it."
  [^MemorySegment block]
  (not (null? (block-terminator block))))

(defn first-basic-block
  "The first basic block of a function, or nil for a function with none."
  ^MemorySegment [^MemorySegment function]
  (LLVM/LLVMGetFirstBasicBlock function))

(defn next-basic-block
  "The next basic block in the function, or nil at the end."
  ^MemorySegment [^MemorySegment block]
  (LLVM/LLVMGetNextBasicBlock block))

(defn predecessor-blocks
  "Every block whose terminator branches to the given block."
  [^MemorySegment function ^MemorySegment block]
  (loop [candidate (first-basic-block function)
         predecessors []]
    (if (null? candidate)
      predecessors
      (let [terminator (block-terminator candidate)
            branches-to-target?
            (when-not (null? terminator)
              (some (fn [index]
                      (= (.address (LLVM/LLVMGetSuccessor terminator (int index)))
                         (.address block)))
                    (range (LLVM/LLVMGetNumSuccessors terminator))))]
        (recur (next-basic-block candidate)
               (if branches-to-target?
                 (conj predecessors candidate)
                 predecessors))))))

(defn build-phi
  "Builds a phi node of the given LLVM type. A phi must be the first
  instruction of its block, so the block has to be empty when this is called."
  ^MemorySegment [^MemorySegment builder ^MemorySegment value-type ^Arena arena]
  (LLVM/LLVMBuildPhi builder value-type (name-token builder arena "")))

(defn add-incoming
  "Adds one incoming value and its predecessor block to a phi node. Values and
  blocks are parallel sequences: the value at index i arrives from the block at
  index i."
  [^MemorySegment phi ^Arena arena values blocks]
  (when-not (= (count values) (count blocks))
    (throw (ex-info "Phi incoming values and blocks must have the same length"
                    {:values (count values) :blocks (count blocks)})))
  (when (pos? (count values))
    (LLVM/LLVMAddIncoming phi
                          (pointer-array arena values)
                          (pointer-array arena blocks)
                          (int (count values))))
  phi)

(defn position-at-end
  [^MemorySegment builder ^MemorySegment block]
  (LLVM/LLVMPositionBuilderAtEnd builder block))

;;; --- calls -----------------------------------------------------------------

(defn get-or-add-function
  "Finds a function in the module by name, or declares it. Used for calls
  to other procedures."
  ^MemorySegment [^MemorySegment module ^MemorySegment name ^MemorySegment function-type]
  (let [existing (LLVM/LLVMGetNamedFunction module name)]
    (if (null? existing)
      (LLVM/LLVMAddFunction module name function-type)
      existing)))

(defn build-call
  "Builds a call instruction. Returns the result value, or nil for a void
  call."
  [^MemorySegment builder ^MemorySegment function-type ^MemorySegment callee
   argument-values ^Arena arena]
  (let [count (count argument-values)]
    (LLVM/LLVMBuildCall2
     builder function-type callee
     (pointer-array arena argument-values)
     count
     (name-token builder arena ""))))

;;; --- function parameters -----------------------------------------------------

(defn get-param
  ^MemorySegment [^MemorySegment function index]
  (LLVM/LLVMGetParam function (int index)))

(defn add-function
  "Adds a function to the module."
  ^MemorySegment [^MemorySegment module ^MemorySegment name ^MemorySegment function-type]
  (LLVM/LLVMAddFunction module name function-type))

(defn new-block
  "Creates an unattached basic block in the given context."
  ^MemorySegment [^MemorySegment context ^Arena arena ^String name]
  (LLVM/LLVMCreateBasicBlockInContext context (c-string arena name)))

(defn append-block
  "Attaches an existing basic block to the end of a function."
  [^MemorySegment function ^MemorySegment block]
  (LLVM/LLVMAppendExistingBasicBlock function block))

(defn position-before
  "Positions the builder so new instructions are inserted before an existing instruction."
  [^MemorySegment builder ^MemorySegment instruction]
  (LLVM/LLVMPositionBuilderBefore builder instruction))

(defn hoisted-alloca
  "Builds an alloca of element-type at the front of the entry block, then restores the
  builder to the current block and returns the alloca value; hoisting means an alloca
  inside a loop does not grow the stack on every iteration. alignment is the required
  alignment in bytes as a power of two, or nil to keep the type's ABI alignment; LLVM
  only guarantees that the returned pointer is aligned to at least that boundary, not
  that the block is sized to it."
  ([^MemorySegment builder ^MemorySegment context ^Arena arena
    ^MemorySegment entry-block ^MemorySegment current-block
    ^MemorySegment element-type]
   (hoisted-alloca builder context arena entry-block current-block element-type nil))
  ([^MemorySegment builder ^MemorySegment context ^Arena arena
    ^MemorySegment entry-block ^MemorySegment current-block
    ^MemorySegment element-type alignment]
   (let [first-instruction (first-instruction entry-block)]
     (if (null? first-instruction)
       (position-at-end builder entry-block)
       (position-before builder first-instruction))
     (let [alloca (LLVM/LLVMBuildAlloca builder element-type
                                        (name-token builder arena nil))]
       (when alignment
         (set-alignment alloca (long alignment)))
       (position-at-end builder current-block)
       alloca))))

;;; ---------------------------------------------------------------------------
;;; Serialisation : module -> bitcode
;;; ---------------------------------------------------------------------------

(defn write-bitcode
  "Serialises a module to an in-memory bitcode byte array."
  [^MemorySegment module]
  (let [buffer (LLVM/LLVMWriteBitcodeToMemoryBuffer module)
        size (int (LLVM/LLVMGetBufferSize buffer))
        start (LLVM/LLVMGetBufferStart buffer)
        bytes (byte-array size)]
    (try
      (let [view (.reinterpret start size)]
        (dotimes [index size]
          (aset-byte bytes index (.get view ValueLayout/JAVA_BYTE index))))
      (finally
        (LLVM/LLVMDisposeMemoryBuffer buffer)))
    bytes))

(defn module-to-string
  "Returns the module's textual LLVM IR."
  ^String [^MemorySegment module]
  (let [pointer (LLVM/LLVMPrintModuleToString module)
        text (.getString pointer 0)]
    (LLVM/LLVMDisposeMessage pointer)
    text))

;;; ---------------------------------------------------------------------------
;;; Verification and linking
;;; ---------------------------------------------------------------------------

(defn verify
  "Verifies a module. Throws with the verifier message on failure."
  [^MemorySegment module ^Arena arena]
  (let [out (.allocate arena ValueLayout/ADDRESS)
        failed (LLVM/LLVMVerifyModule module (int 1) out)]
    (when-not (zero? failed)
      (let [message-pointer (.get out ValueLayout/ADDRESS 0)]
        (throw-error
         {:module module}
         (if (null? message-pointer)
           "LLVM module failed verification"
           (.getString (.reinterpret message-pointer 4096) 0)))))))

(defn- optimization-pipeline
  "The new-pass-manager pass pipeline string for an optimization level; nil
  for :none (no optimization)."
  [level]
  (case level
    :none nil
    :O0 "default<O0>"
    :O1 "default<O1>"
    :O2 "default<O2>"
    :O3 "default<O3>"
    (throw (ex-info (str "Unknown optimization level: " level) {:level level}))))

(defn target-triple
  "The default target triple of the host."
  ^String []
  (let [triple-pointer (LLVM/LLVMGetDefaultTargetTriple)
        triple (.getString triple-pointer 0)]
    (LLVM/LLVMDisposeMessage triple-pointer)
    triple))

(defn- host-target-machine
  "Creates a TargetMachine for the host at the given LLVM codegen optimization
  level and relocation model. LLVMRunPasses needs a target machine to run its
  IR optimization pipeline. The caller must dispose it with
  LLVMDisposeTargetMachine."
  ([^Arena arena codegen-level]
   (host-target-machine arena codegen-level 0))
  ([^Arena arena codegen-level relocation-model]
   (let [triple-ptr (LLVM/LLVMGetDefaultTargetTriple)
         triple (.getString triple-ptr 0)
         target-slot (.allocate arena ValueLayout/ADDRESS)
         error-slot (.allocate arena ValueLayout/ADDRESS)
         ok (LLVM/LLVMGetTargetFromTriple (c-string arena triple)
                                          target-slot error-slot)]
     (when-not (zero? ok)
       (throw-error {:triple triple} "unknown host target triple"))
     (LLVM/LLVMCreateTargetMachine
      (.get target-slot ValueLayout/ADDRESS 0)
      (c-string arena triple)
      (c-string arena "")  ; CPU (must be a real, possibly empty, string)
      (c-string arena "")  ; features
      codegen-level
      (int relocation-model)
      (int 0))))) ; code model: default

(defn create-target-machine
  "Creates a host TargetMachine for object emission. pic? selects the PIC
  relocation model, which shared libraries need. The caller must dispose it
  with dispose-target-machine."
  (^MemorySegment [^Arena arena]
   (create-target-machine arena {}))
  (^MemorySegment [^Arena arena {:keys [pic?] :or {pic? false}}]
   (host-target-machine arena 2 (if pic? 2 0)))) ; CodeGenOpt::Default, LLVMRelocPIC

(defn dispose-target-machine
  [^MemorySegment target-machine]
  (LLVM/LLVMDisposeTargetMachine target-machine))

(defn set-module-target!
  "Sets the module's target triple and data layout to the host target machine's.
  Required before emitting a native object file."
  [^MemorySegment module ^MemorySegment target-machine ^Arena arena]
  (LLVM/LLVMSetTarget module (c-string arena (target-triple)))
  (let [target-data (LLVM/LLVMCreateTargetDataLayout target-machine)
        layout-pointer (LLVM/LLVMCopyStringRepOfTargetData target-data)
        layout (.getString layout-pointer 0)]
    (LLVM/LLVMDisposeMessage layout-pointer)
    (LLVM/LLVMDisposeTargetData target-data)
    (LLVM/LLVMSetDataLayout module (c-string arena layout))))

(defn emit-object-file!
  "Emits the module as a native object file at path."
  [^MemorySegment target-machine ^MemorySegment module ^String path ^Arena arena]
  (let [error-slot (.allocate arena ValueLayout/ADDRESS)
        failed (LLVM/LLVMTargetMachineEmitToFile
                target-machine module (c-string arena path)
                (LLVM/LLVMObjectFile) error-slot)]
    (when-not (zero? failed)
      (let [message-pointer (.get error-slot ValueLayout/ADDRESS 0)]
        (throw-error
         {:path path}
         (if (null? message-pointer)
           "LLVM object emission failed"
           (.getString (.reinterpret message-pointer 4096) 0)))))))

(defn emit-to-memory-buffer
  "Emits the module to an in-memory buffer using the given codegen file type
  (LLVMAssemblyFile or LLVMObjectFile) and returns the bytes."
  [^MemorySegment target-machine ^MemorySegment module ^long codegen-type
   ^Arena arena]
  (let [error-slot (.allocate arena ValueLayout/ADDRESS)
        out-slot (.allocate arena ValueLayout/ADDRESS)
        failed (LLVM/LLVMTargetMachineEmitToMemoryBuffer
                target-machine module (int codegen-type) error-slot out-slot)]
    (when-not (zero? failed)
      (let [message-pointer (.get error-slot ValueLayout/ADDRESS 0)]
        (throw-error
         {:codegen-type codegen-type}
         (if (null? message-pointer)
           "LLVM code emission failed"
           (.getString (.reinterpret message-pointer 4096) 0)))))
    (let [buffer (.get out-slot ValueLayout/ADDRESS 0)
          size (int (LLVM/LLVMGetBufferSize buffer))
          start (LLVM/LLVMGetBufferStart buffer)
          bytes (byte-array size)]
      (try
        (let [view (.reinterpret start size)]
          (dotimes [index size]
            (aset-byte bytes index (.get view ValueLayout/JAVA_BYTE index))))
        (finally
          (LLVM/LLVMDisposeMemoryBuffer buffer)))
      bytes)))

(defn optimize-module!
  "Runs the LLVM new-pass-manager IR optimization pipeline for the given
  level (:O0 :O1 :O2 :O3) over the module, in place. :none does nothing.
  Optimizing preserves IEEE floating point semantics, so results are
  unchanged, only faster. Requires the PassBuilderOptions handle that
  LLVMRunPasses expects; it is created here via LLVMCreatePassBuilderOptions
  and disposed afterwards."
  [^MemorySegment module ^Arena arena level]
  (let [pipeline (optimization-pipeline level)]
    (when pipeline
      (let [target-machine (host-target-machine arena 2) ; CodeGenOpt::Default
            options (LLVM/LLVMCreatePassBuilderOptions)
            error (LLVM/LLVMRunPasses module (c-string arena pipeline)
                                      target-machine options)]
        (LLVM/LLVMDisposeTargetMachine target-machine)
        (LLVM/LLVMDisposePassBuilderOptions options)
        (when-not (null? error)
          (throw-error
           {:module module :level level :pipeline pipeline}
           (str "LLVM optimization pass " pipeline " failed")))))))

(defn link-into!
  "Links the source module into the destination module, destroying the
  source. Returns the destination."
  ^MemorySegment [^MemorySegment dest ^MemorySegment src]
  (let [error (int (LLVM/LLVMLinkModules2 dest src))]
    (when-not (zero? error)
      (throw-error {:destination dest} "LLVM failed to link module")))
  dest)

;;; ---------------------------------------------------------------------------
;;; Bitcode parsing
;;;
;;; The memory buffer is copied, so it may be disposed after parsing. The
;;; returned module is owned by the caller.
;;; ---------------------------------------------------------------------------

(defn parse-bitcode
  "Parses a bitcode byte array into a module in the given context."
  ^MemorySegment [^MemorySegment context bytes ^Arena arena]
  (let [native-bytes (.allocate arena (alength bytes))
        _ (.copyFrom native-bytes (MemorySegment/ofArray bytes))
        buffer (LLVM/LLVMCreateMemoryBufferWithMemoryRangeCopy
                native-bytes
                (long (alength bytes))
                (c-string arena "clodin-module"))
        out (.allocate arena ValueLayout/ADDRESS)
        failed (LLVM/LLVMParseBitcodeInContext2 context buffer out)]
    (try
      (when-not (zero? failed)
        (throw-error {} "LLVM failed to parse bitcode"))
      (.get out ValueLayout/ADDRESS 0)
      (finally
        (LLVM/LLVMDisposeMemoryBuffer buffer)))))

;;; ---------------------------------------------------------------------------
;;; Target initialisation (once)
;;; ---------------------------------------------------------------------------

(defonce ^:private initialised? (atom false))

(defn init-targets!
  "Initialises the native target codegen used by the JIT, if not already
  done."
  []
  (when-not @initialised?
    (let [arch (System/getProperty "os.arch")
          target (case arch
                   "aarch64" "AArch64"
                   ("amd64" "x86_64") "X86"
                   (throw (ex-info (str "Unsupported host architecture: " arch)
                                   {:arch arch})))]
      (doseq [suffix ["TargetInfo" "Target" "TargetMC" "AsmPrinter"]]
        (case (str "LLVMInitialize" target suffix)
          "LLVMInitializeAArch64TargetInfo" (LLVM/LLVMInitializeAArch64TargetInfo)
          "LLVMInitializeAArch64Target" (LLVM/LLVMInitializeAArch64Target)
          "LLVMInitializeAArch64TargetMC" (LLVM/LLVMInitializeAArch64TargetMC)
          "LLVMInitializeAArch64AsmPrinter" (LLVM/LLVMInitializeAArch64AsmPrinter)
          "LLVMInitializeX86TargetInfo" (LLVM/LLVMInitializeX86TargetInfo)
          "LLVMInitializeX86Target" (LLVM/LLVMInitializeX86Target)
          "LLVMInitializeX86TargetMC" (LLVM/LLVMInitializeX86TargetMC)
          "LLVMInitializeX86AsmPrinter" (LLVM/LLVMInitializeX86AsmPrinter)))
      (reset! initialised? true)))
  nil)

;;; ---------------------------------------------------------------------------
;;; ORC / LLJIT
;;; ---------------------------------------------------------------------------

(def ^:private error-message-limit
  "How much of an LLVM error message is searched for the terminating zero.
  A JIT link error lists every symbol it could not find, so it is several
  kilobytes long, and the buffer must be longer than the message."
  (* 1024 1024))

(defn- error-message
  "Reads and frees an LLVMErrorRef message, returning it as a string or
  nil when the error handle is null."
  [^MemorySegment error-ref]
  (when-not (null? error-ref)
    (let [message-pointer (LLVM/LLVMGetErrorMessage error-ref)
          ;; LLVM owns an unterminated-at-a-known-length C string here, so
          ;; give the segment room for the longest message it can produce.
          ;; A segment shorter than the message makes getString throw
          ;; "No null terminator found" and hides the real failure.
          message (some-> message-pointer
                          (.reinterpret error-message-limit)
                          (.getString 0))]
      (LLVM/LLVMDisposeErrorMessage message-pointer)
      message)))

(defn- check-error
  "Throws when error-ref is non-null, including the LLVM error message."
  [^MemorySegment error-ref ^String context]
  (when-let [message (error-message error-ref)]
    (throw-error {:context context} (str context ": " message)))
  error-ref)

(defn create-jit
  "Creates an LLJIT instance with LLVM's defaults. The optimization level is
  applied earlier, by running the IR pass pipeline over the module (see
  optimize-module!), not via the codegen level. Returns the JIT handle."
  ^MemorySegment [^Arena arena]
  (let [out (.allocate arena ValueLayout/ADDRESS)]
    (check-error (LLVM/LLVMOrcCreateLLJIT out (MemorySegment/NULL))
                 "create LLJIT")
    (.get out ValueLayout/ADDRESS 0)))

(defn jit-main-dylib
  ^MemorySegment [^MemorySegment jit]
  (LLVM/LLVMOrcLLJITGetMainJITDylib jit))

(defn add-module-to-jit!
  "Adds a bitcode module to the JIT, taking ownership of it."
  [^MemorySegment jit ^MemorySegment module ^MemorySegment context]
  (let [thread-safe-context (LLVM/LLVMOrcCreateNewThreadSafeContextFromLLVMContext context)
        thread-safe-module (LLVM/LLVMOrcCreateNewThreadSafeModule module thread-safe-context)]
    (LLVM/LLVMOrcDisposeThreadSafeContext thread-safe-context)
    (try
      (check-error (LLVM/LLVMOrcLLJITAddLLVMIRModule jit (jit-main-dylib jit) thread-safe-module)
                   "add module to LLJIT")
      (catch Throwable _error
        ;; On failure the JIT did not take ownership, so dispose it ourselves.
        (LLVM/LLVMOrcDisposeThreadSafeModule thread-safe-module)
        (throw _error)))))

(defn lookup-address
  "Returns the machine code address of a symbol in the JIT, or nil if the
  symbol is not present."
  [^MemorySegment jit ^MemorySegment name ^Arena arena]
  (let [out (.allocate arena ValueLayout/JAVA_LONG)
        error (LLVM/LLVMOrcLLJITLookup jit out name)]
    (if (null? error)
      (.get out ValueLayout/JAVA_LONG 0)
      (do
        (error-message error)  ;; consume the message
        nil))))

(defn dispose-jit
  [^MemorySegment jit]
  (check-error (LLVM/LLVMOrcDisposeLLJIT jit) "dispose LLJIT"))