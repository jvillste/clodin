# Clodin

Clodin is a small, statically typed, low-level language hosted in Clojure.
A Clodin program is ordinary Clojure data evaluated in a namespace. The forms
`procedure`, `variable`, `struct` and `alias` register native definitions; the
compiler type-checks them and emits native code through LLVM. Clojure calls a
native procedure through a generated wrapper, while native procedures call one
another directly with the C calling convention.

This document defines the core language and the base library. It deliberately
leaves out user-defined macros and derived control forms. `when`, `for`,
`switch`, `cond` and a variadic `set-fields` will be macros over `if`, `while`
and `let`; they are designed later. Base data structures such as
`DynamicArray` are library work that comes after arrays, structs and the
base-library `Slice` view.

## Scope

The core contains:

- scalar types, pointers, fixed arrays, structs and aliases
- generic procedures and generic structs
- procedures, global variables, locals, `if`, `while` and `trap`
- typed memory access, raw buffers and pointer arithmetic
- C function declarations and string literals

The base library provides `Slice`, `String` and the slice operations.

The core does not contain:

- user-defined macros
- `when`, `for`, `switch`, `cond`, `set-fields`
- exceptions, closures, garbage collection
- optional values, methods, operator overloading
- base data structures

## Source and names

A Clodin module is a Clojure namespace:

```clojure
(ns example
  (:require [clodin :refer :all]))
```

The following naming conventions are part of the language:

- Builtin scalar types and type constructors are lower-case keywords, such as
  `:i64`, `:pointer` and `:procedure`.
- Type parameters are upper-case keywords, such as `:T` and `:N`.
- Type names are symbols whose name part starts with an upper-case letter, such
  as `Person`, `DynamicArray` and `Slice`.
- Procedure and variable names are ordinary symbols, such as `main`,
  `fill-buffer` and `the-number`.
- Struct field names are keywords, such as `:name` and `:length`.

A procedure, variable, struct or alias is defined in the Clojure namespace where
its form is evaluated. Unqualified references resolve to that namespace first,
then to the base library. A definition in another namespace is written with a
qualified name. There is no namespace `require`, `refer` or namespace-alias
form.

Definitions share one namespace. A procedure may be overloaded by its parameter
types; a variable, struct or alias may not share a name with another definition.
The definition forms `procedure`, `variable`, `struct`, `alias` and `extern` are
top-level forms; they are not expressions.

Structs have no methods: `dynamic-array-set` is a free procedure, not
`dynamic-array/set`.

## Types

### Scalar types

| Type       | Meaning                                      | Size |
| ---------- | -------------------------------------------- | ---- |
| `:i8`      | signed 8-bit integer                         | 1    |
| `:i16`     | signed 16-bit integer                        | 2    |
| `:i32`     | signed 32-bit integer                        | 4    |
| `:i64`     | signed 64-bit integer                        | 8    |
| `:u8`      | unsigned 8-bit integer                       | 1    |
| `:u16`     | unsigned 16-bit integer                      | 2    |
| `:u32`     | unsigned 32-bit integer                      | 4    |
| `:u64`     | unsigned 64-bit integer                      | 8    |
| `:f32`     | 32-bit IEEE 754 floating-point number        | 4    |
| `:f64`     | 64-bit IEEE 754 floating-point number        | 8    |
| `:boolean` | `true` or `false`, represented as 0 or 1     | 1    |
| `:pointer` | untyped pointer                              | word |
| `:void`    | no value                                     | none |

Supported targets are currently 64-bit, so a word is 8 bytes. A `:boolean` is
a distinct type, not an integer. It may not be used in arithmetic, and a
condition must be a `:boolean`. `:void` is only a procedure return type and the
type of a form that produces no value. It is never a parameter, local, field,
array element or pointer target. Use `:pointer` for an untyped pointer; there
is no `[:void :*]`.

### Type expressions

```text
type := scalar
      | TypeName
      | [type :*]                    ; pointer
      | [type length]                ; fixed array
      | [:procedure [type ...] type] ; procedure value
      | [GenericName type ...]

length := non-negative-integer | LengthParameter
```

Examples:

```clojure
:i64
[ :i64 :* ]          ; pointer to i64
[ :i64 :* :* ]       ; pointer to pointer to i64, sugar for [[:i64 :*] :*]
[ :i64 10 ]          ; fixed array of 10 i64 values
[ [ :i64 10 ] :* ]   ; pointer to that array
[ Slice :u8 ]        ; slice of bytes, a generic struct from the base library
[ :procedure [ :i64 ] :i64 ] ; procedure value taking and returning i64
[ DynamicArray :i64 ]        ; generic struct instantiation
```

A vector type is read by its second element: a trailing run of `:*` makes a
pointer (`[T :* :*]` is `[[T :*] :*]`), and an integer or length parameter makes
a fixed array. `:procedure` is a reserved constructor. Otherwise a symbol head
is a generic struct instantiation and its remaining elements are types.

A length is a non-negative integer literal or a length parameter. Type
expressions are not evaluated; `[:i64 (+ 2 3)]` is not a type. `size-of` and
`align-of` compute sizes and alignments at compile time.

### Type parameters

Type parameters are upper-case keywords. In a procedure, a type parameter is
implicitly declared by appearing in a parameter or return type. It is a type
parameter when it stands for a type and a length parameter when it stands in a
length position:

```clojure
(procedure fill-buffer [pointer [:T :*] value :T count :i64]
  ...)

(procedure array-length-of [array [:T :N]]
  (array-length array))
```

In `[:T :N]`, `:T` is a type parameter and `:N` is a length parameter. Length
parameters are compile-time non-negative integers; a call binds them from the
actual array length. Every type and length parameter of a procedure must be
inferable from the argument types; there is no explicit specialization syntax.

A struct declares its parameters explicitly:

```clojure
(struct [DynamicArray :T]
  :pointer [:T :*]
  :length :i64
  :capacity :i64)

(struct [Pair :A :B]
  :first :A
  :second :B)
```

Generic struct parameters are types only in the core. Length parameters are
procedure-only for now; generic structs with length parameters are deferred.
A generic struct is instantiated with types:
`[DynamicArray Person]`, `[Pair :i64 :u8]`, `[Slice :u8]`.

### Layout

- Scalars have their natural size and alignment.
- A fixed array `[T N]` contains `N` elements inline; its size is
  `N * (size-of T)`, and its alignment is the alignment of `T`.
- The base-library slice type is the generic struct `[Slice :T]`, whose fields are
  `:pointer` then `:length`. It is two words, pointer first and length second.
- A struct lays its fields out in declaration order with C-compatible alignment
  and padding. Its alignment is the largest field alignment.
- An untyped `:pointer`, a typed pointer and a procedure value are one word.
- `size-of` and `align-of` are compile-time forms returning `:i64`.

### Numeric, boolean and pointer literals

An untyped integer literal has type `:i64` and an untyped float literal has type
`:f64`. In a position with an expected integer type, an integer literal is read
as that type if it is representable; out of range is a compile-time error, never
a truncation. A float literal in an `:f32` position is rounded to `:f32`.
Integer and float literals do not cross implicitly: `(let [x :f64 1])` is an
error, while `1.0` is a float literal. `cast` is the explicit conversion.

`true` and `false` are `:boolean` literals. `nil` is the null pointer literal and
is only valid where a pointer or procedure value is expected.

A literal that has no expected numeric type keeps its default type.

## Values and mutability

Every expression either produces a value, is `:void`, or does not return
(`trap`).

Scalars, structs, arrays, slices and procedure values are values. Structs and
fixed arrays are value types: assignment, argument passing and returning copy
their bytes. Pointers alias the storage they point to. Slices are regular value
structs that alias their backing elements: copying a slice copies the pointer
and length, not the elements.

Mutation is explicit:

- `(set name value)` writes a local or global variable.
- `(set-field object :field value)` writes one struct field.
- `(array-set array index value)` writes one fixed-array element.
- `(slice-set slice index value)` writes one slice element.
- `(store pointer value)` writes the pointee of a typed pointer.
- `(buffer-set pointer index value)` writes through a typed pointer without a
  bounds check.

All mutating operations return `:void`. Array and slice writes are bounds
checked; `set-field` does not need a check. Raw pointer writes are unchecked.

There is no automatic initialization. A local, global, field or element has the
value written to it. `:zeroed` and `:uninitialized` are typed initializer
keywords:

- `:zeroed` produces zero bytes: numeric zero, `false`, a null pointer, a
  zeroed slice or a recursively zeroed aggregate.
- `:uninitialized` leaves the bytes undefined. Reading them is undefined
  behaviour.

Unspecified fields of a struct literal initializer are zeroed, as described
below.

`nil` is the null pointer literal. It may be assigned to any pointer type and to
a procedure value type. It is not a general absence value; there are no
nullable scalars.

## Procedures

```clojure
(procedure name [parameter type ...] body...)

(procedure name [parameter type ...] return-type body...)
```

A procedure returns the value of its last body form. If a return type is given,
the body is checked against it; `:void` discards the last value. Without an
explicit return type, the return type is inferred from the last form. Earlier
body forms are statements and their values are discarded.

```clojure
;; return type is :void, because println produces no value
(procedure main []
  (println "Hello, world!"))

;; return type is :i64
(procedure a-sum []
  (+ 1 2))

;; an explicit :void discards the value of the last form
(procedure a-sum [] :void
  (+ 1 2))

(procedure sum [x :i64 y :i64]
  (+ x y))
```

A procedure with an explicit non-`:void` return type must produce that type from
its last form. A procedure with an explicit `:void` return type may have any last
form; its value is dropped.

The optional return type is recognized when the first body form is a type
expression. Upper-case type names keep this unambiguous.

### Overloading

A procedure name may be defined more than once with different parameter type
lists. A call is resolved by arity, then by matching argument types against the
parameter types. Literal arguments may adapt to the expected parameter type;
there are no other implicit conversions except the pointer widening described
below. A call must have exactly one matching declaration; otherwise it is a
compile-time error.

Overloading is only by parameter types. Return types are not part of overload
resolution.

### Generic procedures

A procedure with type or length parameters is a template. At each call, the
compiler unifies the actual argument types with the parameter type patterns,
binds the type and length parameters, type-checks the body under that binding,
and emits one specialization. Calls that bind the same parameters share the
specialization.

```clojure
(procedure fill-buffer [pointer [:T :*] value :T count :i64]
  (let [index :i64 0]
    (while (< index count)
      (buffer-set pointer index value)
      (set index (+ index 1)))))
```

The call `(fill-buffer pointer 42 count)` with `pointer` of type `[:i64 :*]`
binds `:T` to `:i64`. A type parameter that occurs only in the return type
cannot be inferred and makes the call an error.

### Procedure values

A procedure value has type

```clojure
[:procedure [parameter-types ...] return-type]
```

A procedure name in value position produces a procedure value. The expected
procedure type selects the overload or generic specialization. A value of
procedure type is called like a procedure:

```clojure
(procedure update [pointer [:T :*]
                   f [:procedure [:T] :T]]
  (store pointer (f (load pointer))))
```

Procedure values are raw code addresses with no captured environment. They are
not closures. A procedure value is pointer-sized and may be explicitly cast to
and from `:pointer` or an integer of pointer width. There is no separate
`pointer-call` form: cast a raw pointer to a procedure type and call it.
Calling a null procedure value traps.

### `main`

A namespace that defines `(procedure main [] ...)` with no parameters and a
`:void` return type can be built into a standalone executable. The same procedure
can be called from Clojure like any other procedure.

## Variables and locals

A global variable is declared with

```clojure
(variable name type value)
```

The type is mandatory and the initial value must be a constant expression of
that type. A global variable is mutable with `set`.

```clojure
(variable the-number :i64 42)
(variable greeting String "Hello")
```

Locals are introduced with `let`:

```clojure
(let [name value
      name type value
      ...]
  body...)
```

Bindings are sequential and a binding name is a symbol; there is no
destructuring. Without a type the binding takes the type of its value;
with a type the value is checked against it. A binding that produces no value,
such as a `:void` call, cannot be bound. `let` with no bindings is the way to
sequence several forms where a single expression is required.

```clojure
(let [number :i64 41]
  ...)

(let [person Person :zeroed]
  ...)

(let [array [:i64 3] [:i64 [1 2 3]]]
  ...)
```

`set` writes a local or global variable and returns `:void`:

```clojure
(set index (+ index 1))
```

It may not change the type of the variable. `set` does not write through
pointers, struct fields or array elements; those have their own forms.
Parameters are locals and may be written with `set`.

Scalar and pointer globals are read and written atomically by default, so a
native loop and the JVM can communicate through one. Aggregate globals are
ordinary storage; access them through one owner or synchronize explicitly.
Locals are not shared.

## Control flow and operators

The only core control forms are `if`, `while` and `let`.

```clojure
(if condition then)
(if condition then else)
(while condition body...)
```

```clojure
(trap)
```

`trap` aborts immediately with a diagnostic. It does not return and is
compatible with every expected type, so it may be used in a value position as
well as a statement position. It is used by base-library bounds checks and can
mark unreachable branches.

The condition must be `:boolean`; there is no implicit truthiness for integers,
pointers or slices. Comparisons produce `:boolean`.

`if` with an `else` may be used in value position; both arms must then produce
the same type. Without an `else`, or when its value is discarded, `if` is a
statement and its arms may produce any types, including `:void`. `while` runs
its body while the condition is true and produces `:void`. The condition is
re-evaluated on every iteration.

Arithmetic and comparison forms are:

```clojure
(+ a b ...)
(- a b ...)
(* a b ...)
(/ a b ...)
(< a b)
(<= a b)
(> a b)
(>= a b)
(= a b)
```

All numeric operands of one form share a numeric type, and the result has that
type. Integer arithmetic wraps in two's complement; integer division truncates
toward zero and division by zero traps. Floating-point arithmetic follows IEEE
754. `=` compares scalars, pointers and procedure values; aggregate equality is
not in the core. There is no `not=` form: write `(not (= a b))`.

`not` and `is-null` are procedures in the base library, not compiler forms.
Short-circuit `and`/`or` are not core forms; they will be macros over `if`.
`when`, `for`, `switch` and `cond` are likewise deferred macros.

## Pointers and raw memory

An untyped pointer has type `:pointer`. A typed pointer has type `[T :*]`.
`nil` is the null pointer. A typed pointer widens implicitly to `:pointer`; an
untyped pointer does not narrow to a typed pointer without `cast`. This
asymmetry keeps C interop convenient while keeping dereferences typed.

```clojure
(pointer variable)              ; [T :*], address of a local or global variable
(pointer-add pointer byte-offset) ; same pointer type, byte offset
(load pointer)                  ; T, from [T :*]
(store pointer value)           ; :void, to [T :*]
(buffer-get pointer index)      ; T, index in elements, unchecked
(buffer-set pointer index value) ; :void, index in elements, unchecked
(cast value type)               ; explicit conversion
(size-of type)                  ; :i64, compile time
(align-of type)                 ; :i64, compile time
(stack-allocate bytes alignment) ; :pointer, uninitialised stack memory
```

`load`, `store`, `buffer-get` and `buffer-set` require a typed pointer. To use
an untyped pointer, cast it first:

```clojure
(let [pointer [:i64 :*] (cast (malloc (* 5 (size-of :i64)))
                              [:i64 :*])]
  (buffer-set pointer 0 42))
```

`pointer-add` counts bytes, not elements. Element addressing is explicit:

```clojure
(pointer-add pointer (* index (size-of :T)))
```

`pointer` takes a variable, not an arbitrary expression. To obtain a pointer to
an array element, use `(:pointer (to-slice array))` or explicit pointer
arithmetic. General field-address forms are future work.

`cast` is explicit and does not infer:

- pointer to pointer, including `:pointer` to `[T :*]`
- pointer to integer of pointer width and back
- integer to integer, integer to float, float to float, float to integer
- procedure value to pointer/integer and back

Casts between aggregates are not allowed. A cast may produce a misaligned
pointer; alignment remains the programmer's responsibility.

`stack-allocate` returns uninitialised stack memory with the given byte count
and power-of-two alignment. It is valid until the procedure returns; never
return a stack pointer. `malloc` and `free` are base-library procedures:
`malloc` returns `:pointer` and `free` accepts any pointer and returns
`:void`.

Raw access requires natural alignment. Misaligned `load`, `store`,
`buffer-get` or `buffer-set`, a null dereference, a use after `free` and a read
of uninitialised memory are undefined behaviour. No bounds or validity check
is performed for raw access.

## External C functions

```clojure
(extern name [parameter-types ...] return-type options...)
```

An `extern` declares a C function with the C calling convention and no Clodin
body. The JIT resolves the symbol from the host process, or an offline build
links it. The return type may be `:void`. The only option is a trailing
`:varargs`, which makes the function variadic after its fixed parameters. A call
may then pass extra arguments, which follow C default argument promotions.

```clojure
(extern printf [:pointer] :i32 :varargs)
(extern strlen [:pointer] :i64)
```

Parameter and return types must have a C ABI representation. A `String` slice is
not a C string; use `to-c-string` and pass the resulting `[:u8 :*]`, which widens
to `:pointer`. External functions are called directly by name; they are not
procedure values in the core.

## Fixed arrays

A fixed array has its length in the type:

```clojure
[ :i64 10 ]      ; ten i64 values
[ Person 10 ]    ; ten Person values
```

An array is a value type with inline storage. Assigning it, passing it by value
or returning it copies all elements. Use a slice or pointer to share storage.

Array literals:

```clojure
[ :i64 [1 2 3] ]       ; type [:i64 3]
[ :i64 3 :zeroed ]     ; type [:i64 3], all zero
[ :i64 3 :uninitialized ] ; type [:i64 3], bytes undefined
```

The length of a value literal is the number of elements. An explicit length
form must agree with the expected type. A length mismatch is a compile-time
type error, not a runtime error.

Operations:

```clojure
(array-length array)         ; N, compile time; the argument is used for its type
(array-get array index)      ; element value
(array-set array index value) ; :void, writes an array place
(to-slice array)             ; [Slice T], length N, aliases the array
```

`array-get` accepts any array value. `array-set` and `to-slice` require an array
place: a local or global array variable, an array-valued struct field, or an
array-valued array element. A temporary array literal is not a place. `to-slice`
requires the array to outlive the slice.

A constant index outside the array is a compile-time error. A dynamic index is
checked at runtime; failure traps. `array-length` is static and does not
evaluate its argument.

An array does not decay to a pointer or a slice implicitly. Pass
`(to-slice array)` when the callee expects a slice, or a pointer when it expects
a pointer.

## Slices and strings

`Slice` is a generic struct in the base library:

```clojure
(struct [Slice :T]
  :pointer [:T :*]
  :length :i64)
```

Its fields are ordinary mutable fields:

```clojure
(:pointer slice) ; [:T :*]
(:length slice)  ; :i64
```

The pointer and length are a view into storage owned elsewhere. Copying a slice
copies the view, not the elements. A slice is an ordinary struct, so `set-field`
may change its fields; keeping the pointer and length consistent with valid
storage is the programmer's responsibility.

Creating slices:

```clojure
(to-slice array)                  ; from an array place, length N
(to-slice element-pointer length) ; from [:T :*] and an :i64 length
[Slice :i64 {:pointer pointer :length length}] ; an ordinary struct literal
```

`to-slice` is a compiler form with two arities. With one argument it requires
an array place; the array length is in the type. With two arguments it constructs
a `[Slice T]` value from a pointer and a non-negative `:i64` length; it does not
check that the pointer and length describe valid storage. A slice can also be
built with a struct literal.

Slices have no implicit null value; a zeroed slice has a null pointer and zero
length.

Operations:

```clojure
(slice-get slice index)       ; element value, base-library procedure
(slice-set slice index value) ; :void, base-library procedure
```

Both procedures check that the index is non-negative and less than `:length`.
A failed check calls `trap`. They are ordinary generic procedures, not compiler
forms:

```clojure
(procedure slice-get [slice [Slice :T] index :i64] :T
  (if (< index 0)
    (trap)
    (if (< index (:length slice))
      (buffer-get (:pointer slice) index)
      (trap))))

(procedure slice-set [slice [Slice :T] index :i64 value :T] :void
  (if (< index 0)
    (trap)
    (if (< index (:length slice))
      (buffer-set (:pointer slice) index value)
      (trap))))
```

A slice does not own its storage; using it after the backing array or allocation
is gone is undefined behaviour.

### Strings

`String` is the base-library alias

```clojure
(alias String [Slice :u8])
```

A string literal has type `String`. Its bytes are stored in read-only static
memory, its length excludes a terminating null, and it is not guaranteed to be
null-terminated. Writing through the slice of a string literal is undefined
behaviour.

```clojure
(:length "Hello")       ; 5
(:pointer "Hello")      ; [:u8 :*], read-only bytes
(slice-get "Hello" 0)   ; :u8 72
```

`to-c-string` is a base-library procedure. It copies a `String` into
null-terminated stack storage and returns `[:u8 :*]`; the result is valid until
the procedure returns.

## Structs and aliases

A struct is declared with

```clojure
(struct Name
  :field type
  ...)

(struct [GenericName :T ...]
  :field type
  ...)
```

The field order is the layout order. Field names are keywords and must be unique
within the struct. Layout is C-compatible, with padding inserted for natural
alignment.

```clojure
(struct Person
  :name String
  :age :i8)

(struct [DynamicArray :T]
  :pointer [:T :*]
  :length :i64
  :capacity :i64)
```

A struct may refer to itself through a pointer or slice; a field of its own
value type would have infinite size and is rejected.

### Struct literals

```clojure
[ Person { :name "Jack" :age 50 } ]
[ Person :zeroed ]
[ Person :uninitialized ]
[ DynamicArray :i64 :zeroed ]
```

The literal form is `[Name type-args... initializer]`, where the initializer is a
map, `:zeroed` or `:uninitialized`. A non-generic struct has no type arguments.

- The map form sets the named fields; unspecified fields are zeroed.
- `:zeroed` zeroes the whole struct recursively.
- `:uninitialized` leaves the bytes undefined.
- Field names in the map must exist, and their values must match the field types.

A struct literal is a value. Assigning it copies it.

### Field access and mutation

Field access uses a keyword in function position:

```clojure
(:age person)
(:length dynamic-array)
```

The object may be a struct value or a pointer to a struct; a pointer is
dereferenced for the access. Field access reads the field. Reading a field of a
pointer does not copy the whole struct.

`set-field` writes one field:

```clojure
(set-field person :age 10)
(set-field person-pointer :name "Jack")
```

The object must be a struct place or a pointer to a struct. A struct place is a
local or global struct variable or a struct-valued field. `set-field` mutates
the storage in place and returns `:void`. It is not valid on a temporary struct
literal, because the mutation would be unobservable.

Multiple fields are written with separate `set-field` statements for now. A
variadic `set-fields` macro that returns the struct or pointer will be designed
with the macro system.

```clojure
(procedure create-person [name String age :i8]
  (let [person Person :zeroed]
    (set-field person :name name)
    (set-field person :age age)
    person))

(procedure set-person-name [person [Person :*]] :void
  (set-field person :name "Jack"))
```

### Aliases

```clojure
;; String is provided by the base library
(alias Bytes [Slice :u8])
(alias BytePointer [:u8 :*])
```

An alias is a transparent name for an existing type. It has no runtime
representation and no constructor of its own. Aliases may name scalars,
pointers, arrays, concrete `Slice` instantiations, structs and procedure types.
Parameterized aliases are not in the core.

## Base library

The base library is written in Clodin where possible and lives in
`clodin.core`. Its procedures and types are visible unqualified everywhere. It is
distinct from compiler forms: a base-library procedure is an ordinary Clodin
procedure, while a compiler form is recognized by the compiler and may be
variadic or type-directed.

Core compiler forms are:

```text
procedure variable struct alias extern
let set if while trap
+ - * / < <= > >= =
pointer pointer-add load store buffer-get buffer-set
cast size-of align-of stack-allocate
array-get array-set array-length to-slice
set-field
print println
```

The initial base library contains:

```text
Slice String
slice-get slice-set
not is-null
malloc free
to-c-string
sqrt abs min max
```

`print` and `println` are macros in the base library because they are variadic
and lower each operand according to its type. They write to the host output
stream: Clojure's `*out*` when called from the JVM, and standard output in a
standalone build. They concatenate operands without separators and produce
`:void`. Strings are written as text; numbers and booleans are formatted.
Printing structs and arrays is future work.

Base data structures are not part of this document. `DynamicArray` above is
only an example of a generic struct declaration; its operations, allocation and
growth policy belong to the later library design.

## Compilation and host model

Clodin definitions are evaluated as Clojure forms. At definition time the
compiler checks types and emits native code for non-generic procedures; a
generic procedure is specialized at each call and the specialization is emitted
then. Native procedures call one another directly. Clojure calls a procedure
through a wrapper that converts arguments and the return value.

Definitions are processed in order. A procedure may call procedures and read
variables defined before it. Forward declarations and mutual recursion are not
in the core yet. Redefining a procedure replaces its native body for subsequent
calls; this is the host's reloading feature, not a language-level guarantee.

Compile-time type errors are host exceptions with source information. Runtime
checks that fail, such as an out-of-bounds slice access, trap the process with a
diagnostic. Clodin has no catchable exceptions.

A namespace with a `main` procedure can be built into a standalone executable.
In that build, native code is linked ahead of time and there is no reloading.

## Examples

### Hello world

```clojure
(procedure main []
  (println "Hello, world!"))
```

### Generic buffer fill

```clojure
(procedure fill-buffer [pointer [:T :*] value :T count :i64]
  (let [index :i64 0]
    (while (< index count)
      (buffer-set pointer index value)
      (set index (+ index 1)))))
```

### Slice fill

```clojure
(procedure fill-slice [slice [Slice :T] value :T]
  (let [index :i64 0]
    (while (< index (:length slice))
      (slice-set slice index value)
      (set index (+ index 1)))))
```

```clojure
(let [array [:i64 10] :zeroed]
  (fill-slice (to-slice array) 42)
  (slice-get (to-slice array) 0))
```

### Pointer mutation

```clojure
(procedure bump [number [:i64 :*]]
  (store number (+ (load number) 1)))

(let [number :i64 41]
  (bump (pointer number))
  number) ; 42
```

### Struct value and struct pointer

```clojure
(struct Person
  :name String
  :age :i8)

(procedure create-person [name String age :i8]
  (let [person Person :zeroed]
    (set-field person :name name)
    (set-field person :age age)
    person))

(procedure set-person-name [person [Person :*]] :void
  (set-field person :name "Jack"))
```

### Overloaded update

```clojure
(procedure update [pointer [:T :*]
                   f [:procedure [:T] :T]]
  (store pointer (f (load pointer))))

(procedure update [slice [Slice :T]
                   index :i64
                   f [:procedure [:T] :T]]
  (slice-set slice index (f (slice-get slice index))))
```

### Heap buffer

```clojure
(let [pointer [:i64 :*] (cast (malloc (* 5 (size-of :i64)))
                              [:i64 :*])]
  (buffer-set pointer 0 42)
  (print (buffer-get pointer 0))
  (free pointer))
```

### C string

```clojure
(extern printf [:pointer] :i32 :varargs)

(procedure hello-c [] :void
  (printf (to-c-string "Hello, C!\n")))
```

## Deferred work and current status

The following are intentionally outside the core for now:

- user-defined macros
- `when`, `for`, `switch`, `cond`
- variadic `set-fields`
- `return`, `break`, `continue`
- explicit alignment for raw loads and stores
- general field pointers and `offset-of`
- aggregate equality and aggregate printing
- optional values
- base data structures such as `DynamicArray`
- forward declarations and mutual recursion
- stable procedure addresses across reloads
- generic structs with length parameters

The current compiler provides scalar types, pointers, typed pointers, structs
and generic structs with a C-compatible layout, procedures, variables, `let`,
`set`, `if`, `while`, `extern`, printing, raw memory access, JIT execution,
`to-slice` and the checked `Slice` accessors `slice-get`/`slice-set` (macros
until generic procedures exist). The next implementation work is the rest of
the aggregate layer: aliases, fixed arrays and the one-argument `to-slice`,
then the base-library `String` layer. Generic procedures, overloading and the
remaining integer widths belong to the same stage because the examples use
generic buffer and slice procedures. A struct value, and therefore a slice, is
emitted and passed natively, but it does not cross the JVM boundary yet: the
compiler skips the downcall handle for a signature that contains one and
`invoke-procedure` refuses it.

## Notes on choices and current compiler differences

- `[:i64 10]` is a fixed array, not a slice. A slice is `[Slice T]`, the
  base-library generic struct: a pointer-plus-length view with a runtime length.
- Fixed arrays are values. A procedure that mutates an array takes a slice or a
  pointer, not the array by value. The example's array-filling procedure
  therefore takes `[Slice T]`. Structs are values too; return them by value and
  pass a pointer when the caller must observe mutation.
- The example's `Slice` struct is restored as a base-library generic struct.
  `String` is `(alias String [Slice :u8])`. Slices expose ordinary mutable
  `:pointer` and `:length` fields, so `slice-length` is written `(:length ...)`
  and `(:length "Hello")` returns 5. `slice-get` and `slice-set` are
  base-library generic procedures, not compiler forms.
- `trap` is a core noreturn form. It lets bounds checks and other unreachable
  branches be written in the library without a special compiler form.
- `load`, `store`, `buffer-get` and `buffer-set` take no separate type argument.
  The element type comes from the typed pointer. An untyped `:pointer` must be
  cast before it can be dereferenced.
- The example's `buffer-set` procedure is now a core form, so the illustrative
  definition is unnecessary.
- `set-field` replaces the unfinished `set-fields` macro for now. It writes one
  field and returns `:void`; a variadic macro can return the object later.
- The `:64` and `[:64 :*]` typos become `:i64` and `[:i64 :*]`.
- `(let [pointer :i8 200])` is out of range for a signed byte. Use `:u8` for a
  byte value such as 200, or an explicit `cast` where truncation is intended.
- Array length mismatches and constant out-of-range array indexes are
  compile-time errors. Slice indexes are checked at runtime by the base-library
  `slice-get` and `slice-set` procedures; dynamic array indexes are also checked
  at runtime. Failure traps.
- `dynamic-array/set` is not method syntax. Structs have no methods; the free
  procedure is named `dynamic-array-set`.
- `procedure` and `variable` are the canonical definition forms. The current
  compiler still spells them `defproc` and `defvar`, and calls the untyped
  pointer `:ptr`; those are naming differences, not semantic ones.
- `when` is not a core form. Use `if` with no `else` for a conditional
  statement; the `when` macro comes later.
- The example's `assert` is not a core form. `slice-set` already performs the
  bounds check.
- The current `pointer-call` form is replaced by casting a raw pointer to a
  `:procedure` type and calling it.
- The current `to-i32`, `to-i64`, `to-float` and `to-f32` forms are sugar for
  the core `cast` form.
