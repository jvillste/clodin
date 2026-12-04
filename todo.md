# Clodin compiler TODOs

Open work only, plus the decisions that constrain it. Anything that describes
what the code already does lives in the code and its docstrings, so this file
cannot drift out of sync with it.

## Type inference

Untyped `let` bindings are elaborated at macroexpansion (`elaborate-form`), so
an inferred type is written into the form once and codegen, return-type
inference and the stored AST agree. `form-type` is the single type rule: a
compiler form cannot be lowered without an entry in `form-type-rules` or
`form-type-specials`, because `form-type` refuses to read one as a procedure
call. What is left:

- [ ] Decide whether a typed HIR is ever needed.

  Only a feature that transforms a tree needs one: `return`/`noreturn`,
  expected-type propagation for literals, inlining, `for` lowering, aggregate
  types. Inference itself does not need a HIR, and a second traversal is
  cheap: measured on 1000 procedures, the whole front end is 180 ms of a
  325 ms registration, and 340 ms of `:O3` and JIT follow on the first call,
  so doubling the walk stays well below the planned speedups. Build it on top
  of `form-type`, never beside it, or there will be two rule sets again.

## SSA values, phi and typed macro expansion

SSA definitions, raw phi, the expected type in the macro environment and
typed local-scope building during expansion are implemented. Remaining:

- [ ] Add full dominance checking for SSA uses.

  Phi operands are checked against their predecessor block, but an ordinary
  use after a branch is currently left to LLVM's verifier. The compiler
  should reject a use whose definition does not dominate it.

- [ ] Add loop-carried SSA values and loop phis.

  Mutable `let` locals stay on the stack. Full SSA locals require discovering
  values assigned in a loop and synthesizing phis at the loop header.

- [ ] Decide whether macro expansion should move out of the whole-body
      prepass into codegen proper. The current typed prepass already supplies
      expected types and let/ssa scopes, but expansion is not demand-driven
      per expression.

## Standing decisions

Constraints for anything new. Changing one is a deliberate step, not a detail.

- Inference is elaboration: an untyped form is rewritten into a typed one at
  macroexpansion, so codegen never infers. Nothing downstream may gain a type
  rule that elaboration does not share.

- Two build modes: `:monolithic` relinks one module per change, `:reloadable`
  gives each procedure a stub so a redefinition reaches callers that are
  already compiled. Switching modes is a full reset plus re-emission.
- Never batch stub and body modules. One module per stub, one per body, one per
  global; a module that defines a stable symbol is added to the JIT exactly
  once and never relinked or unloaded before a reset.
- A signature change re-emits every body, because inferred return types must
  settle across the whole call graph. That is deliberately more work than the
  change needs.
- The stub cell is an atomic acquire/release pointer that starts at an `abort`
  body rather than null, so a call racing an install traps instead of jumping
  to address zero.
- No single procedure is ever removed. A full reset is the only way to drop
  one, and a `defproc` deleted from its source stays registered until then.
- Nothing verifies a callee's real ABI signature. The registry checks the
  written call site, and a call through a `:ptr` cannot be checked at all. A
  mismatch is undefined behaviour by design, not a guarded error.
- Names are qualified: `namespace/name` in the registry, `namespace.name` for
  the native symbol. Only the referring namespace and `clodin.core` are visible
  unqualified. There is no `require`, `refer` or alias form.
- `clodin.core` holds procedures and derived forms written in clodin itself,
  not compiler forms, and they are visible unqualified everywhere. `print` and
  `println` are macros there, not procedures, because they are variadic and
  lowered per operand type.
- Globals are always accessed atomically. A non-atomic variant is a separate
  item below, not a default.
- Offline builds export plain symbols, so short names must be unique across one
  executable or library, and AOT output has no hot reload.

## Keeping the compiler forms few and simple

- [ ] Decide whether raw `goto` may jump into a `let` initializer and skip
      it. The while macro only jumps across scopes, but a user-written goto
      can currently enter one.

- [ ] Add `break` and `continue` as macros over `label` and `goto`, with
      `gensym` labels for the enclosing loop.

## Core library compilation

- [ ] Compile clodin.core as one permanent module with direct symbols rather
      than giving its procedures reloadable stubs; only user-defined
      procedures need stubs.

- [ ] Link a private copy of the core bitcode into every procedure body module
      before optimization. Internalize the copied core definitions so the
      permanent core module remains the only definition of the stable public
      core symbols, then run :O3 and dead-code elimination so calls to small
      core procedures inline into the body. A separate core module alone still
      leaves ordinary calls across the optimization boundary.

  Settle the consequences before implementing it: an inlined or private copy
  means a core change must re-emit the bodies that used it (a full reset is
  acceptable while core is not hot-reloadable), and a core procedure's
  address is not stable across body modules. The latter does not matter before
  procedure-address support exists, but it constrains that feature.

## Aggregate layer: removing raw pointers from the spring layout

`examples.clodin-spring-layout` takes its buffers from a Clojure arena as an
address. Structs, generic structs, generic procedures, typed pointers, `cast`,
`size-of`/`align-of`, `trap`, `to-slice` and checked `slice-get`/`slice-set`
are implemented, so a node is one `Position`, the positions and displacements
are `[Slice Position]`, the CSR buffers are `[Slice :i64]` and the physics no
longer carries a count. The CSR geometry itself and the arena seam remain. In
this order, each step usable on its own:

- [ ] Length parameters.

  A generic procedure may only take type parameters. A length parameter is the
  `:N` of a fixed array `[T :N]`, bound at the call from an array argument and
  used by `array-length` and by `to-slice`'s one-argument form, which both wait
  for fixed arrays.

- [ ] Fixed arrays and the one-argument `to-slice`.

  `[T N]` is an inline value type with a compile-time length, so `(to-slice
  array)` needs no count and `array-length` is static. That also unlocks a
  `Slice` over a local buffer without an arena pointer.

- [ ] Alias and `String`.

  `(alias String [Slice :u8])` is a transparent type name. The base-library
  string layer needs it plus a string literal type that carries its bytes and
  length instead of a bare `:ptr`.

- [ ] Variable fields and field pointers.

  `set-field` writes one field of a struct local, a typed pointer or a nested
  field, but a struct that is a slice element is read, updated and written
  whole. `(:field place)` as a place and an `offset-of` would avoid the copy,
  and the same form decides how a field is passed to slice accessors.

- [ ] Struct and slice values at the JVM glue.

  A procedure may take or return a struct value natively, but no downcall
  handle is built for such a signature and `invoke-procedure` refuses it. A
  slice is a struct value, so the spring layout builds its slices at the entry
  point from the arena pointer. Marshalling needs a `MemoryLayout` for a
  struct (size, alignment, field offsets) so panama can pass and return a
  `MemorySegment`; then the public signatures could take slices directly.

- [ ] Generic procedures from Clojure.

  A generic template is specialized by clodin types, and its Clojure wrapper
  refuses. Calling one from the REPL would have to infer the type parameters
  from the runtime Java values, which can say that a `MemorySegment` is an
  address but not what it points at; only scalar arguments could bind a
  parameter, and the rest would have to be supplied explicitly.

- [ ] Mixing a concrete overload with a generic template of the same name.

  A name with concrete overloads resolves those first, so a template of the
  same name is unreachable for a call those overloads do not match. Either
  fall back to the template after a failed concrete match, or make the mix an
  error at definition.

- [ ] `shape` and `interface` from clodin-example.clj, if polymorphism over
  `Slice` and `DynamicArray` is wanted.

  Not part of design.md's core. `slice-get`/`slice-set` are generic
  procedures over the concrete `Slice`, so another struct with `:pointer` and
  `:length` fields needs a shape before one accessor accepts both. A concrete
  slice carries the physics loop, so this is a language-surface question, not
  a blocker.

`DynamicArray`, `assert` and the `pointer` form are not needed for this
rewrite.

## Correctness gaps

- [ ] Give raw memory access explicit alignment rules.

  `load`, `store`, `buffer-get` and `buffer-set` perform unchecked access and
  rely on LLVM's default ABI alignment, so an unaligned pointer is undefined
  behaviour with no diagnostic. Either add an alignment argument to those
  forms, or state that pointers must be naturally aligned and check what can be
  checked.

- [ ] Make module state namespace-aware.

  Names are qualified, but the state is not: `module-dirty`, the current JIT
  and the handle table are global to `clodin.compiler`, and every namespace
  compiles into one module. Editing one namespace still rebuilds unrelated
  procedures.

- [ ] Support forward references and mutual recursion with `declare-proc`.

  A body can only call procedures registered before it, because bodies are
  compiled at macroexpansion time. `(declare-proc name [param type ...]
  return-type)` would register the signature and install the stub, whose cell
  starts at the unbound body, so later definitions and mutual recursion
  compile. Declarations are registry entries without a body and are skipped by
  offline builds.

## Reloading

- [ ] Add static stubless procedures.

  A `^:static` `defproc` emits a direct symbol with no stub and no cell, so
  calls are direct and can be inlined, and redefining one is an error. The
  default kind stays `:reloadable` until this exists.

## Globals

- [ ] Native compare-and-set and atomic read-modify-write.

  `(compare-and-set-var name expected new)` and `(atomic-add name value)` as
  `cmpxchg`/`atomicrmw`, so a native loop can do a lock-free update. Until then
  a native `(set name (+ name 1))` is a load, add and store, which can lose an
  increment against a concurrent native writer. The storage is already atomic,
  so only the instruction is missing.

- [ ] `defvaronce`.

  `defvar` always initialises, so re-evaluating one re-runs registration. A
  `defvaronce` would leave an already-bound global untouched, like `defonce`,
  for a global that a reload must never reset.

- [ ] `declare-var`.

  A global must be registered before the `defproc` that reads it.
  `(declare-var name type)` would register the type and storage without an
  initial value, so a global can be forward declared below its first user.

- [ ] Aggregate global types.

  Buffers, structs and arrays as global storage. Needs the aggregate array type
  first, then a constant-expression form for the initializer.

- [ ] Ownership and freeing.

  A `:ptr` global can hold allocated memory but nothing frees it, and a reset
  loses the pointer. Needs a designated owner or a finalizer convention.

- [ ] Watches and validators.

  Requires implementing `IRef`. A native write can never notify a JVM watch, so
  this is only meaningful for a global that native code never writes, and
  validators would apply to JVM writes only.

- [ ] Private globals.

  `defproc-` hides a procedure from every other namespace, so `clodin-write`
  should be hideable the same way. The check cannot live in the source prepass
  that procedures use, because a bare symbol is a local or a global depending
  on the scope, so it belongs where the scope is known: the global branch of
  compile-local-reference, compile-set and form-type.

## Language

- [ ] Add a `return` statement.

  `(return value)` and `(return)` are statements: they emit `ret` and mark the
  rest of the body unreachable. Clojure has no return, so this is
  clodin-specific.

  It is ergonomics, not speed, and the measurements behind that are worth not
  repeating: a flag-driven find loop compiles at `:O3` to one extra `add`, GCC
  vectorises both spellings of the search, and LLVM vectorises neither, so the
  rewrite that helps is the explicit one. Odin offers `return`, labelled
  `break`/`continue`, `defer` and `#must_tail`; Zig adds labelled blocks,
  `defer`/`errdefer` and `noreturn`. Neither has `goto`.

  Interactions to settle: a `return` inside `while` must be allowed, a
  procedure with no declared return type must accept `(return)` and reject
  `(return value)`, and inference must not see a terminated body as one that
  forgot its value. `noreturn` assertions (`unreachable`, non-null promises)
  are the same family and are the second real performance case after tail
  calls.

- [ ] Add `for` as a macro that lowers to `let` + `while`.

- [ ] Private macros.

  `defproc-` hides a procedure from every other namespace. `def-min-max-overloads`
  is the same kind of implementation detail but any namespace can call it. A
  private macro needs only a flag in the macro registry and a check in
  resolve-macro-name, because a macro is resolved before codegen and never
  reaches it.

- [ ] Allow variadic pointer calls.

  `pointer-call` takes a fixed signature only, so a `:ptr` to `printf` cannot
  be called. A trailing `:varargs` marker, matching `extern`, plus the C
  default argument promotions would cover it.

- [ ] Add an aggregate array type.

  `stack-allocate` names the operation and yields a plain `:ptr`, so both words
  are free: `array` for an element-typed block and `buffer` for a region of
  memory. Decide separately whether a block carries a length header: Odin's
  fixed arrays keep the length in the type, its slices pass a pointer and a
  length as a fat value, and its dynamic arrays keep a separate
  `{data, len, cap, allocator}` header, so "length in the first memory slot" is
  nobody's design and has to earn its keep.

- [ ] Add an address-of form for procedures.

  Native code can only call JVM upcalls and resolved C symbols, because clodin
  source cannot take a procedure's address. `(procedure-address foo)` would
  make callbacks native-to-native and close the loop with `pointer-call`. It
  has to respect the reloading promise: a stub address is stable until a
  signature change or a reset, a body address is not.

- [ ] Optional values, if they are ever wanted.

  Clodin has no runtime nil for scalar types: a nil *type* means the form
  produces no value, and the only runtime null is a `:ptr` holding zero. Absence
  is therefore unrepresentable for a scalar, and defaulting to zero would make
  absent indistinguishable from a real zero. A real option type (`(option
  :i64)`, `some`/`none`, `orelse`, an unwrapping that traps) is the only way to
  add absence without making every scalar nullable, and a bare `nil` literal
  must not be added before it exists.

## Printing

- [ ] Width, precision and padding.

  Floats use `%g`. A format option, for example `(println (format "%.2f"
  value))`, would allow fixed decimals and column alignment.

- [ ] Print aggregate values.

  Structs, arrays and the aggregate array type, once those types exist.

- [ ] A `format` function returning a string.

  Useful for building a message before printing it, and for tests that want the
  formatted text without touching `*out*`.

## Performance

- [ ] A non-atomic global variant.

  Atomic access is the right default, but it forbids hoisting and
  vectorisation. A `^:relaxed` or single-threaded global would let a hot loop
  read a global directly. Measure before adding: hoisting the global into a
  `let` before the loop already covers the common case, and that is the
  guidance until then.

- [ ] A `noalias` marker for pointer parameters.

  Removes LLVM's runtime alias guard from two-pointer loops. Opt-in, because it
  is an assertion the caller has to keep.

- [ ] Explicit SIMD.

  A library-level feature, not compiler assistance. It earns its keep in five
  shapes the auto-vectoriser will not cover: no loop at all (a branch-free
  polynomial over a vector), semantics barriers (an `f64` reduction, where
  reassociation needs the language's permission), data dependent exits,
  operations with no scalar counterpart (horizontal reductions, lane masks,
  unaligned loads, shuffles), and width or feature policy chosen by the library
  rather than the cost model. Even so it is a scalpel; audio DSP is the first
  real candidate in clodin.

- Auto-vectorisation needs no work: `:O3` already vectorises integer loops,
  with or without an alias guard. Two facts to remember before optimising:
  reading a global inside a hot loop blocks it (an atomic load may not be
  hoisted), and `f64` reduction stays scalar because reordering it would change
  IEEE results, so the portable route is four independent accumulators over a
  four-way unrolled loop.

## Speedups

- [ ] Use a faster optimization level during development.

  Every build uses one level. A lower level during REPL iteration, with the
  default reserved for final builds, would make editing cheaper.

- [ ] Skip the JIT rebuild when the linked module bitcode is unchanged.

  The dirty flag avoids repeated compiles without new registrations, but a
  reload of identical code still rebuilds everything. Hash the linked bitcode
  and reuse the current JIT and handles when the hash matches.

- [ ] Cache compiled JIT modules by module bitcode hash.

  Even when the bitcode differs, a previously compiled module could be reused
  when the code returns to an earlier version.

- [ ] Build per-namespace modules and handles.

  Requires the namespace-aware module state above.

- [ ] Add incremental compilation for monolithic mode.

  Re-emit only the procedures whose body or callee signatures changed. In
  reloadable mode this is superseded by the stubs; re-emitting callers is still
  needed on a signature change.

- [ ] Compile asynchronously or on demand in the background.

  Lazy compilation blocks the first call while LLVM compiles. A background
  compile started at registration and joined on first call would hide it.
