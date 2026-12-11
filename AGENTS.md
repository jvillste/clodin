This is an implementation of a Clojure hosted low level programming
language called Clodin.

The source code of various other programming languages can be found
under the folder "references"

todo.md keeps track of ongoing work.

## LLVM bindings on macOS and in the Linux container

This workspace is shared between the macOS host and the Linux container.
The jextract bindings are platform-specific and live under
`target/classes/<platform>`; `target/current` is a symlink to the active
one. Activate bindings with `scripts/use-llvm-bindings.sh`, which touches
`deps.edn` so the Clojure classpath cache is recomputed. tools.deps
canonicalises the symlink when it computes a classpath, so without that
step a cached classpath keeps the old platform directory and fails with
"Cannot open library: /usr/lib/llvm-.../libLLVM.so" on the Mac (or the
dylib path in the container). A running REPL must be restarted after a
switch because it keeps its old classpath.

When running in the container, switch `target/current` back to the macOS
bindings when you are done, otherwise the host's next REPL start picks the
Linux bindings.
