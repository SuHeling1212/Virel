# Virel / 维瑞尔

Virel is an experimental native systems programming language descended from FCL and CilExec. The ultimate goal is a self-hosted ARM64 operating system with durable execution.

- [Language specification v0.1](docs/specification.zh-CN.md)
- [Compiler and system roadmap](docs/roadmap.zh-CN.md)
- [Supply-chain policy](docs/supply-chain.md)

The specification is a design target, not a claim that every feature is implemented. See the roadmap for actual milestones and tests.

## Bootstrap frontend

Requires Java 21 with `jdk.compiler`. No Maven/Gradle or third-party jars.

```sh
./virelc --self-test
./virelc --tokens examples/language.vir
./virelc --ast examples/language.vir
./virelc --parse examples/language.vir
```

`--parse` validates syntax only, not types or program safety.

## Experimental ARM64 bare-metal bootstrap (P2a)

```sh
mkdir -p build
./virelc --target arm64-virt examples/hello-kernel.vir -o build/kernel.elf
readelf -h -l build/kernel.elf
python3 tests/check_elf.py build/kernel.elf 'Hello from Virel!'
# Run on a machine with QEMU installed:
qemu-system-aarch64 -M virt -nodefaults -cpu cortex-a57 -m 128M -display none -serial stdio -monitor none -kernel build/kernel.elf
```

A deliberately small, dependency-free direct AArch64 encoder emits an ELF64 executable at 0x40080000 and uses QEMU virt PL011 at 0x09000000. LLVM integration remains a roadmap item; the bootstrap does not silently require it. The native subset supports exact compile-time integer/string/boolean values, `const`, compile-time `if`, `io.print`, `io.println`, and `hardware.halt`. All other executed statements and unsupported operations are rejected; the broader grammar is currently parse-only. This is not yet a general kernel compiler. The Python test is an independent instruction-subset tracer—not QEMU or hardware execution.

## P2b: checked native runtime subset

```sh
./virelc --target arm64-virt-runtime examples/runtime-kernel.vir -o build/runtime.elf
./tests/runtime.sh
```

This target adds runtime integer/boolean locals, assignment, if/else, while, C-style for, break/continue, function calls (up to eight integer arguments), return values, recursion, short-circuit boolean expressions, UART decimal formatting, and guarded stack frames. A separate legacy `arm64-virt` target remains for compile-time-only bootstraps. The runtime is **not yet full Virel**: current integers at runtime are checked signed 64-bit, exact out-of-range constants are rejected and overflow/non-integer division trap instead of silently producing incorrect results. P3 must replace this restriction with arbitrary precision; negative modulo, general arrays/maps, class objects and hardware capabilities were pending at P2b; subsequent milestones extend the runtime. The test runner verifies emitted instructions with a small independent tracer and negative cases; it does not substitute for actual QEMU/physical hardware.

`./tests/qemu.sh` requires `qemu-system-aarch64` and performs actual virtual-machine boot/UART acceptance for both native targets. The GitHub workflow uses the exact commit, has read-only permissions, no third-party actions, and records the official Ubuntu QEMU test package/version. A successful instruction trace is not treated as a QEMU pass.

Local genuine boot validation passed with isolated QEMU 10.0.13 on the cloud executor. On Debian trixie amd64 without root, `tools/setup-qemu-debian.sh` installs the pinned test emulator under ignored `build/` via signed APT downloads; the tested package hashes are recorded separately. Then run `PATH="$PWD/build/qemu-bin:$PATH" ./tests/qemu.sh`. The script is optional, not a compiler dependency.


## P2c: static module linking

```sh
./virelc --target arm64-virt-runtime examples/modules/kernel.vir -o build/modules.elf
./tests/modules.sh
```

Local `import` exposes the referenced file's public functions/constants without running its top-level statements. `include` exposes the same definitions and runs top-level statements once per physical file, in source order. Nested namespaces and name/arity overloads are resolved statically. Private definitions are file-local (namespace-private definitions are additionally limited to that namespace and descendants). No implicit re-export, no mutable globals shared across functions, no executable statements in namespaces, no dynamic loader, no arbitrary filesystem or network resolution. Paths are relative to the declaring file, restricted to the entry file directory tree including symlink checks. Duplicate definitions, ambiguous imports and module cycles are errors. Function declarations are linked even if unused; since P3b, concrete function bodies are emitted only for discovered argument shapes, with structural and linked-call checks on unused definitions.


## P3a: checked integer arrays

```sh
./virelc --target arm64-virt-runtime examples/array-kernel.vir -o build/array.elf
./tests/arrays.sh
```

Native homogeneous integer arrays support literal construction, `array.fill(length, integer)`, zero-based indexing, checked index assignment/compound assignment, `#array`, structural equality, foreach snapshot iteration and printing actual contents. Array assignment uses value semantics: a mutation copies the immutable backing allocation before publishing the new value. No source-visible pointer or integer-to-reference conversion exists. Allocation checks length, overflow and remaining capacity; negative/out-of-bounds indexing and exhausted allocation trap. The initial private array arena is 16 MiB, separate from code and stack, without reclamation yet. This is a deliberately bounded bootstrap, **not** an MMU/process isolation or garbage-collection implementation. P3a initially restricted function arguments/returns to i64; P3b expands those signatures. Heterogeneous/nested arrays, maps, reference objects, arbitrary precision and automatic heap reclamation are still pending.


## P3b: inferred native function specializations

```sh
./virelc --target arm64-virt-runtime examples/generics/kernel.vir -o build/generics.elf
./tests/generics.sh
```

A function has no required parameter/return type annotations. A concrete signature is instantiated once for each discovered argument type vector (integer, boolean, integer array). The compiler propagates return types across a dependency worklist, including direct/mutual recursion when a concrete return type can be determined. Each specialization uses the existing eight-register integer-class calling convention; array arguments and returns preserve value semantics through immutable backing arrays. Void functions may return without a value or fall through; a void result cannot be used as a value. Returning functions require a consistent concrete return type and explicit returns on all paths (conservative). Recursion with no inferable type is rejected. Uncalled definitions receive structural and linked-call validation, not fabricated type instantiations. Each concrete specialization is checked at code generation, including definite initialization, operator types and parameter/result representation.

The compiler has deterministic work budgets of 512 concrete signatures per overload, 4096 total, and 500,000 inference AST visits. Exceeding a budget is a compilation error, not permission to skip safety checks. This is a limited, closed-world specialization system, not full language type inference; function values, dynamic dispatch and arbitrary precision are not yet implemented; object types are extended in P3d.


## P3c: native Unicode strings

```sh
./virelc --target arm64-virt-runtime examples/string-kernel.vir -o build/strings.elf
./tests/strings.sh
```

Immutable strings are first-class values in locals, function specialization and returns. Their internal scalar sequence is distinct from arrays in the type system; no address is visible to source code. Length and indexing count Unicode code points (not bytes or grapheme clusters); an index returns a one-scalar string. `+` and `+=` concatenate strings and convert integers/booleans when either operand is a string. `string(value)` explicitly converts integer/boolean/string. Content equality is checked between matching types. The initial library includes `string.length`, `string.codePointAt`, `string.fromCodePoint`, `string.slice(s,start,end)`, `string.indexOf` and `string.contains`. Index/slice bounds and invalid Unicode scalar values trap; UTF-8 output supports embedded NUL and all valid scalar ranges. Iteration returns single-scalar strings. The implementation uses the same checked 16MiB bump arena as arrays and currently does not reclaim allocations. Normalization, grapheme indexing, split/join/replace, encoding/decoding APIs and other general string library features remain pending.


## P3d: native reference objects

```sh
./virelc --target arm64-virt-runtime examples/objects/kernel.vir -o build/objects.elf
./tests/objects.sh
```

Classes support initialized fields (integers, booleans, strings, integer arrays and acyclic nested object defaults), constructor overloads, methods, public/private members and qualified module names. Field/method types are resolved against a nominal class identity. Methods can specialize for concrete argument types, with the receiver in the first argument register. Objects have identity: copying a reference aliases the same instance; equality of two references of the same class compares identity. Assignments and returns never expose the backing address. `destroy()` marks the instance dead for all references, `exists()` reports liveness, and `type()` returns the qualified class name. Destruction is idempotent; metadata remains accessible, while field access, field mutation, normal method calls and printing a dead object trap. A new instance receives new identity; destruction does not recursively destroy referenced objects.

Printing an object emits its actual public field values and distinct public method names, not method bodies, private fields or pointers. No user method is invoked by printing. The bootstrap limits nested object output to eight levels and string/array fields to 256 scalar/element values. Initialization cycles in object field defaults are rejected. The class layout uses the checked bump arena, so destroyed references remain safe but storage is not reclaimed. Inheritance and cyclic object printing are extended in P3e; nullable object fields and generalized collection contents are still pending. Array elements inside object fields are read through the field; to mutate a value array, assign the resulting array back to the field (nested lvalue mutation is pending).

### Faster bootstrap compilation

The launcher builds the compiler on demand using Java 21. The cache key covers src/*.java, stdlib/arm64/*.java, stdlib/*.vir and tools/BuildBootstrap.java. Delete build/bootstrap to force a clean rebuild. The generated ARM64 program requires no Java runtime.


## P3e: single inheritance and runtime method dispatch

```sh
./virelc --target arm64-virt-runtime examples/inheritance/kernel.vir -o build/inheritance.elf
./tests/inheritance.sh
```

A derivative can extend a qualified public base class, inherits the base field layout, and may override public methods at the same name/arity. Base fields retain their original declaring-class privacy; inherited field shadowing and overriding private methods or reducing public visibility are rejected. Constructors are not inherited: an explicit `super(args)` must be first and unique in a derived constructor; otherwise `super()` is inserted, including a default derived constructor when no constructor is declared. The base constructor acts on the same instance. `super.method(...)` and `super.field` access the base implementation/layout directly. All default fields initialize before constructor execution.

A variable or field whose static class is a base may receive a descendant reference, without losing its declared type or changing object identity. Method dispatch branches on a private runtime class ID, including calls made from inherited methods; applicable concrete methods are specialized and overrides must return an assignable type. No unchecked downcasts or access to subclass-only fields/methods through a base-typed variable. Related-class references compare identity. `.type()` and object printing display the actual runtime class even when the variable has a base type. Printed live object graphs use a checked stack path to detect cycles and retain depth/field limits. Destruction invalidates every alias but does not reclaim storage yet.

The initial dispatch implementation is closed-world: all declared descendants reachable through a static class are considered for each concrete method argument shape. Ordinary function returns of different nominal class types still need an explicit common base binding; generalized type joins and nullable references remain pending.

## P3f: automatic heap reclamation

```sh
./virelc --target arm64-virt-runtime examples/gc/kernel.vir -o build/gc.elf --heap-bytes 4096
./tests/gc.sh
```

Arrays, strings and reference objects now share an automatically reclaimed, bounded heap. Allocation attempts the bump fast path, then free-list reuse and finally a stop-the-world, non-moving mark-and-sweep collection. The collector conservatively scans stack slots, saved registers and reachable payload words; only a validated allocated block's exact payload start can be marked. It handles cyclic graphs, coalesces adjacent freed blocks and reuses reclaimed memory. Existing live references keep their identity. A destroyed object remains invalid while any old reference survives, and its allocation is reclaimable only when unreachable. No source-visible pointer or manual free is introduced.

The default allocation region is 16 MiB including block metadata. For small-heap tests, `--heap-bytes N` accepts 1024 through 16777216 bytes in multiples of eight; collector metadata occupies separate reserved memory. The collector is conservative: numeric words coinciding with valid allocation starts and stale stack slots can retain unused blocks. Exhaustion/fragmentation still traps. This is single-threaded, bounded bare-metal runtime memory management; not a precise collector, MMU, process isolation or kernel virtual-memory allocator. Earlier sections describe their historical milestones.

## P3g: generalized typed arrays

```sh
./virelc --target arm64-virt-runtime examples/typed-arrays/kernel.vir -o build/typed-arrays.elf
./tests/typed_arrays.sh
```

Array element shapes are inferred, including booleans, strings, class references and nested arrays (up to 32 type nesting levels). An empty literal `[]` retains its integer-array type; use `array.fill(0, value)` for another typed empty array. Arrays are homogeneous and invariant; compatible descendants can occupy base-class element slots. Arrays can be passed/returned by specialized functions, iterated, compared structurally, and printed with actual elements (object elements compare identity). Generic representations quote strings, reuse object cycle detection and bound individual nested collections to 256 elements and generic depth to eight.

Index assignments to local variables and object fields now support arbitrary nested array paths: indices are evaluated once, left to right, bounds are checked before the new value is evaluated, and the changed leaf and every containing array are copied before the result is published. Field receivers are checked again before publication. Arrays retain value semantics while contained class references preserve object identity. The automatic collector handles mixed reference payloads including unreachable object/array cycles. Heterogeneous arrays, array transformations beyond fill, first-class functions, Map, and arbitrary-precision arithmetic remain pending.

## P3h: native value maps

```sh
./virelc --target arm64-virt-runtime examples/maps/kernel.vir -o build/maps.elf --heap-bytes 4096
./tests/maps.sh
```

Map literals use `{"key": value}`. This first map implementation uses immutable Unicode string keys and homogeneous inferred value shapes (including objects and nested collections). Duplicate keys update the existing entry's value; iteration and `map.keys` / `map.values` preserve insertion order. `#m` gives the entry count. `m[key]` and `map.get(m,key)` trap for a missing key; `map.contains` tests membership without trapping. Assignment inserts/replaces the entry; compound or intermediate indexed updates require the key to exist. `map.put`, `map.remove` and `map.merge` return new value maps, with the right-hand map taking precedence in merge. Removing an absent key returns the unchanged value. `{}` defaults to integer values; `map.empty(sample)` constructs a typed empty map (the sample expression is evaluated). Foreach iterates a snapshot of keys. Equality is independent of insertion order, compares values recursively and compares contained class references by identity.

Maps and arrays can be mixed in nested lvalue paths within the collection nesting budget; updates publish copied values from the leaf outward. Printing hides pointers and applies the existing recursion/collection bounds and cycle checks. The shared GC handles map allocations and cycles; the temporary source of string slices is now explicitly rooted across allocating operations. The implementation uses linear search and full-copy updates, not a hash table or balanced tree. Non-string keys, heterogeneous values, and general nullable values remain pending.

## P3i1: unified numeric representation foundation

The runtime's source-level integer type now uses a tagged signed 63-bit immediate for the common case, and a hidden GC-managed signed magnitude with base-2^32 limbs for larger signed i64 values. Number storage, calls, fields and collection values use this representation transparently. Indexing, lengths, code-point conversion, numeric comparisons, decimal conversion and printing cross the representation boundary through checked compiler-generated helpers. Numeric collection equality compares values, not backing allocation addresses. No pointer or width annotation is exposed.

**Arithmetic still enforces signed i64 overflow and exact integer division at this milestone.** Multi-limb arithmetic beyond i64, rational numbers, fractional literals, and automatic representation optimization remain pending; the changed storage representation alone does not implement arbitrary precision. This is an incremental, tested foundation, not completion of P3.

## P3i2: native multi-limb integer arithmetic

```sh
./virelc --target arm64-virt-runtime examples/numbers/wide.vir -o build/wide.elf
./tests/wide.sh
```

Integer literals, addition, subtraction, multiplication, negation, ordering, equality and decimal string conversion now work across an arbitrary number of base-2^32 limbs, within configured heap and executable-size limits. Compact numbers keep a native fast path; results normalize back into a compact immediate when representable. Multiplication uses schoolbook limb products and carry; decimal conversion divides a temporary magnitude by ten, preserving source values. Arrays, maps and objects compare numeric values and retain big-number references through automatic reclamation. Bounds and Unicode conversions reject large values before addressing memory.

The independent Python integer oracle checks 23 seeded boundary and random operand pairs; QEMU additionally executes the generated native arithmetic test image. This milestone still limits division and remainder to signed i64 inputs and integer-exact division; rational and fractional values, arbitrary-precision division/remainder, powers and runtime bitwise operators are not yet implemented.

## P3i3: native arbitrary integer division and power

```sh
./virelc --target arm64-virt-runtime examples/numbers/division.vir -o build/division.elf
./tests/division.sh
```

Division and remainder now use compact integer fast paths or private multi-limb binary long division. Exact division of arbitrary signed integers returns a normalized integer, including the former i64 overflow case `-9223372036854775808 / -1`. Remainder accepts nonnegative operands; zero divisors and non-integral quotient requests still trap at this milestone. Integer `**` uses exponentiation by squaring for nonnegative exponents, with resource checks and exact handling of the trivial bases 0, 1, and -1. Negative exponents are deferred until rationals. The runtime's initial long-division implementation is correct for the tested cases but does not yet use asymptotically faster algorithms. Tests compare against independent Python integer results and include a 4 KiB heap GC workload. Fractional literals and rational division are still pending.

## P3i4: canonical exact rational numbers

```sh
./virelc --target arm64-virt-runtime examples/numbers/rational.vir -o build/rational.elf
./tests/rational.sh
```

Integer and finite decimal/scientific literals share a single exact number type. Non-integral division returns a canonical signed numerator and positive denominator reduced by the Euclidean algorithm. A denominator of one collapses to the existing integer representation. Addition, subtraction, multiplication, division, negation, comparisons, equality, and integer powers (including negative powers for nonzero bases) preserve exact values. `1 == 1.0` and `0.1 + 0.2 == 0.3` are true in both compile-time and native runtime execution. `string(number)` and printing use exact reduced fraction notation for non-integral values (e.g. `3/10`), not approximate floating point. Fractional indexes and code points trap; remainder and exponents require integer operands, remainder still requires nonnegative operands. Division by zero and zero raised to a negative exponent trap.

The native implementation stores rational numerator and denominator as hidden tagged/boxed numbers in a GC-managed immutable payload. Allocation roots during comparison, printing and arithmetic are preserved. The independent Python Fraction oracle tests 14 operand quadruples, and a 4 KiB heap exercises repeated rational operations through collections and objects. Current arithmetic uses cross-products and ordinary Euclidean gcd, not optimized cancellation/large-number algorithms. Compiler constant folding has a 1,000,000-bit value budget and bounded decimal scale/exponent work. Approximate transcendental arithmetic, runtime bitwise operations and the full math/library surface remain pending.

## P3i5: arbitrary precision integer bit operations

```sh
./virelc --target arm64-virt-runtime examples/numbers/bitwise.vir -o build/bitwise.elf
./tests/bitwise.sh
```

The integer portion of the unified number type now implements `& | ^ ~ << >>` both in constant evaluation and native runtime. Compact operands use machine operations; wide operands use sign-extended two's-complement limbs and normalize back to the hidden signed-magnitude layout. Right shift is arithmetic (rounds toward negative infinity for negative values); left shift extends precision rather than discarding high bits. Shift amounts must be nonnegative integers; rational operands and negative amounts trap. A sufficiently large right shift returns 0 or -1, while an impossible nonzero left shift traps before exceeding heap capacity. Tests include 23 signed bitwise operand pairs, 56 signed shifts, GC pressure and actual QEMU native execution.

## P3j: bounded memory region capabilities

```sh
./virelc --target arm64-virt-runtime examples/memory/kernel.vir -o build/memory.elf --heap-bytes 4096
./tests/memory.sh
```

`Memory.allocate(size[,alignment])` creates a zero-initialized, independent mutable byte region with a hidden backing address. The size is in bytes; default alignment is eight bytes, and explicit alignment must be a power of two from 1 to 4096. Region handles have reference identity and share lifecycle state. `read(offset[,width])` reads an unsigned little-endian value, `write(offset,value)` writes one byte, and `write(offset,width,value)` accepts 1, 2, 4 or 8 byte widths and checks the unsigned range exactly. Access may be unaligned because the implementation accesses bytes; bounds are checked without offset arithmetic overflow. `size()` / `Memory.sizeOf(region)` return byte length; `Memory.pageSize()` reports the target's planned 4 KiB page granule. `destroy()`, `exists()`, and `type()` have the same safe lifecycle semantics as ordinary reference objects. A second allocation receives distinct identity and zeroed storage. Region printing exposes size and method names, never an address. Regions can appear in class fields, functions, arrays and maps.

This is a source-level memory capability within the bounded single-core bare-metal heap, **not a hardware-enforced per-process virtual address space, DMA allocator or page-table implementation**. The conservative collector may retain objects if raw region bytes resemble valid allocation starts, but cannot use these bytes as source-level references. MMIO, device discovery, register capabilities, and virtual-memory mapping follow in subsequent steps.

## P3k: restricted ARM64 hardware objects

```sh
./virelc --target arm64-virt-runtime examples/hardware/kernel.vir -o build/hardware.elf --allow-hardware uart0,counter --heap-bytes 4096
./tests/hardware.sh
```

Explicit compile-time permission is required to acquire an allowlisted device or system register. `device.get("uart0")` provides a PL011 object on QEMU virt: `read(24)` reads the 32-bit flag register and `write(0, byte)` uses the transmit FIFO, checking the value and polling until space is available. Other offsets and out-of-range values trap. `hardware.register("CNTVCT_EL0")` and `hardware.register("CNTFRQ_EL0")` supply read-only numeric register objects under the `counter` permission. The counter read uses ISB; each MMIO operation is ordered with DMB SY. Acquisition accepts literal names only. The same active device/register returns the same identity, including across functions and GC. Destroying the object unregisters its identity without resetting the hardware; reacquisition creates a fresh object. Repeated destruction of a stale alias cannot unregister its successor.

This board-specific, single-core model is a starting point for drivers. It does not yet grant per-process device rights, map arbitrary MMIO, configure interrupts or implement hardware-enforced page permissions. Standard console I/O is still supplied by the native runtime independently of this opt-in driver interface.

## P4a: budgeted expression-tree rules and constant DAG

```sh
./virelc --target arm64-virt-runtime examples/optimization/kernel.vir -o build/opt.elf --opt-level 2 --opt-budget 100000
./tests/optimization.sh
```

Optional optimization is controlled by `--opt-level 0..3` and a deterministic work budget `--opt-budget 0..1000000` (default 100000). O0 disables this optional pass, O1 enables a local operator/literal-slot rule index, and O2 adds bounded structural interning of compact integer literal trees. O3 currently uses the O2 implementation, pending deeper analysis. Rules cover numeric identity operations and squaring, with the already-evaluated left operand used once; string concatenation, calls and field access retain their original evaluation behavior. The constant DAG uses exact structural keys (operator and canonical child IDs), not hash equality alone. Only compact integer literals and +, -, * with compact intermediate results participate, avoiding expensive unbounded constant arithmetic. A depth limit and deterministic work budget fall back to ordinary native code; all necessary checks still apply. The compiler reports rule hits, constant folds, DAG reuse and remaining budget.

This pass does not yet perform general taint/impact analysis, alias-based common subexpression elimination, cross-function optimization, a persistent incrementality cache or an E-graph. Existing mandatory static evaluation remains part of the baseline even at O0. Optimization may change temporary allocation pressure and execution time.

## P4b: inspectable impact/dependency graph

```sh
./virelc --target arm64-virt-runtime examples/impact/kernel.vir -o build/impact.elf --allow-hardware counter --impact-report build/impact.tsv --impact-budget 100000
./tests/impact.sh
```

The optional report is a deterministic tab-separated directed graph of source-level variable dependencies, expression nodes, direct function parameters/returns, external or unknown calls, observable effects and explicit control dependencies. A worklist propagates affectedness along graph edges, including recursion and cyclic assignments. For example, a function that ignores an affected input and returns a literal may have an unmarked return, while branches controlled by that input mark their assignments. Dynamic dispatch and unknown calls conservatively use a shared object-state node and are marked as possible sources. Separate effect summaries preserve dependencies even when return values do not depend on external input.

The report is flow-insensitive and context-insensitive. It does not prove that unmarked nodes are safe to move or remove, does not fully model implicit control transfer, traps, memory aliasing or concurrency, and is not yet used to authorize rewrites. It is optional and does not change emitted native code. The independent graph budget (default 100000, maximum 1000000) bounds node/edge visits and reachability work; exhaustion emits an explicit unknown/incomplete report, never a partial classification presented as complete.

## P3l: exact core and math builtins

```sh
./virelc --target arm64-virt-runtime examples/core/kernel.vir -o build/core.elf --heap-bytes 16384
./tests/core.sh
```

Core functions now include `number(value)`, `boolean(value)`, `type(value)`, `is(value, name)`, and `assert(condition)`. Numeric conversion accepts numbers, booleans and signed integer, decimal or numerator/denominator strings with ASCII digits. String input requires digits on both sides of the decimal point or fraction separator; whitespace, scientific notation and zero denominator are rejected. Boolean conversion accepts numbers (nonzero), strings (nonempty) and booleans. Type queries return canonical scalar/collection names and the actual class name or capability type; `is` checks exact type-name equality, not inheritance. Assertions require a boolean and trap on false.

Exact math functions include abs, min, max, floor, ceil, round (ties away from zero), pow (integer exponent), gcd, lcm (integer arguments), sum (number array), and sqrt of nonnegative exact rational squares. The latter uses integer Newton iteration with a limb-based initial estimate and verifies the square; irrational answers trap until an explicitly specified approximate-number model is implemented. GCD/LCM return nonnegative results; gcd(0,0) and lcm with either zero return zero. All functions use checked native arithmetic, GC roots and bounded heap allocation. No JVM math library executes in the generated image. Transcendental functions and scientific-notation string conversion are still pending.

Existing explicitly linked `math.*` declarations keep their names and overloads; the built-in is used only when that qualified name and arity has no linked user definition.

## P3m: typed array standard library

```sh
./virelc --target arm64-virt-runtime examples/array-library/kernel.vir -o build/array-library.elf --heap-bytes 16384
./tests/array_library.sh
```

The native array library now supports append, insert (index 0..length), remove (index 0..length-1), half-open slice, concat, reverse, contains, indexOf (first match or -1), and sort of number arrays. Array transformations preserve value semantics and return new array values (trivial sorts may reuse immutable storage). Nested collection equality and reference identity use the same rules as the language's equality operator. Type checks enforce homogeneous elements and compatible concatenation. Numeric sort is a stable bottom-up merge sort with O(n log n) comparisons and two checked work buffers; all original array contents remain unchanged. Callback-based map/filter require the pending function-value implementation.

## P3n: Unicode text and UTF-8 standard library

```sh
./virelc --target arm64-virt-runtime examples/text-library/kernel.vir -o build/text-library.elf --heap-bytes 16384
./tests/text_library.sh
```

Native string split/join/replace use literal scalar-sequence delimiters and retain empty pieces, including trailing ones; split and replace reject an empty delimiter. Replace processes non-overlapping matches. Trim removes Unicode White_Space at both ends. Upper/lower implement locale-independent **simple** Unicode one-code-point case mapping from the bootstrap Java Character tables, compiled into native decision trees only when case conversion is referenced. They do not perform expansions such as full uppercase sharp-s or contextual/locale-specific casing. This mapping uses the bootstrap JDK's Unicode database version.

`string.encode(s)` produces an array of unsigned UTF-8 byte numbers; `string.decode(bytes)` validates exact 0..255 integer elements and strict UTF-8, rejecting overlong, truncated, surrogate, out-of-range and malformed sequences. Both preserve embedded NUL and supplementary scalars. No text library in the host OS or JVM is needed when the generated image executes.

## P5a: hardware MMU-protected ARM64 boot address space

```sh
./virelc --target arm64-virt-runtime examples/mmu/kernel.vir -o build/mmu.elf --mmu on --heap-bytes 32768
VIREL_QEMU_MMU=on ./tests/qemu.sh
```

The optional `--mmu on` target startup configures a real EL1 stage-1 4 KiB translation granule on QEMU virt, using identity mappings and an EL1 exception vector. Code-block mappings are read-only and privileged-executable, stack pages, arena, collector metadata and page-table storage are read/write and execute-never, and only the PL011 device page is mapped as device memory. The lower stack guard and the gaps between mapped regions are invalid. WXN prevents execution from writable mappings. All normal Virel bounds, type and lifecycle checks still operate. The native test suite runs with MMU on as well as off; it verifies an 80-frame recursive stack crossing many hardware pages and four fixed compiler-only fault probes (guard, code-write, unmapped, heap-execute). The exception vector reports ESR exception class and fault status, then halts without disclosing addresses.

This is an optional board-specific privileged boot configuration, not a general VM manager. It expects EL1 with MMU initially disabled, a single CPU, the QEMU virt 128 MiB memory map and 4 KiB granule support. Some code/arena/metadata mappings intentionally use coarse 2 MiB blocks. There is no EL0 user mode, per-process TTBR, context switching, page allocator, interrupt dispatch or dynamic page mapping yet. Default remains `--mmu off` while hardware support matures; the source-level memory safety model remains active regardless.

## P3o: named function values and higher-order arrays

```sh
./virelc --target arm64-virt-runtime examples/functions/kernel.vir -o build/functions.elf --heap-bytes 16384
./tests/function_values.sh
```

A visible unambiguous named function can be used as a value (`f=inc`); an overload can be selected with `function(name, arity)`. Values can be passed, returned, stored in class fields and homogeneous collections, compared by declaration identity, printed as `func name`, and called through a local or other callable expression. Argument type specialization remains static and native. `type(f)` returns `function`. No source-level machine address is exposed.

`array.map(a,f)` applies a unary named function once per source element, in order, producing an inferred homogeneous result array; `array.filter(a,f)` requires a boolean callback and preserves matching elements and order. Both use a snapshot of the array value and preserve referenced object identity, GC roots and lifecycle checks.

Current function-value types carry one statically known declaration; bindings and homogeneous collections cannot mix different target declarations. There are no capturing closures, dynamic target unions, method-reference syntax or first-class built-in references yet. Overload selection syntax is a bootstrap design choice while these features evolve.

## P3p: native console input and byte output

```sh
./virelc --target arm64-virt-runtime examples/console/kernel.vir -o build/console.elf --allow-hardware uart0
./tests/console.sh
```

`io.readKey()` blocks for one UTF-8 Unicode scalar and returns a string; an escape key is a single scalar, not an interpreted terminal key sequence. `io.readLine()` reads without echo up to LF or CR, treating a following LF as part of CRLF on the next line read. Its checked byte buffer grows dynamically within the heap limit. `io.read(n)` returns exactly n raw byte numbers (zero is valid). `io.write(s)` writes UTF-8 text, and `io.write(bytes)` validates the complete number array before sending any raw bytes, without appending a newline. Raw input and readKey clear the pending CRLF state; they read the next physical byte(s). UART objects additionally expose `.receive()` for one raw byte, with normal capability and lifetime checks.

The ordinary console uses the board's PL011 without requiring a driver capability; direct UART object access still requires `--allow-hardware uart0`. There is no EOF, timeout, line editing, echo, interrupt-driven input, or process-local terminal yet. Hardware receive errors, invalid UTF-8 and out-of-bounds sizes trap. The tracer and interactive QEMU test send actual byte sequences and verify Unicode, long lines, CRLF, and raw input/output.

## P5b UART polling

Use `port.readable()` to sample the UART receive FIFO without consuming input. The boolean result is a snapshot. See `examples/console/poll.vir` for a single-reader example that distinguishes a NUL byte from an empty queue. The sample spins while waiting. Kernels can perform other work between polls.

## Boot the Virel serial shell

With Java 21 and qemu-system-aarch64 on PATH, run from the repository root.

```sh
mkdir -p build
./virelc --target arm64-virt-runtime examples/boot/kernel.vir -o build/shell.elf --mmu on --allow-hardware uart0,counter
qemu-system-aarch64 -machine virt,gic-version=3 -nodefaults -cpu cortex-a57 -smp 1 -m 128M -display none -monitor none -serial mon:stdio -no-reboot -kernel build/shell.elf
```

Try `help`, `echo hello`, `uptime`, `page` and `halt`. The last command parks the CPU. Use Ctrl-A then X to exit the QEMU multiplexer. Uptime counts milliseconds from timer object creation. Page reports the configured page granule, not free RAM.

The shell executes built-ins at EL1. It uses a blocking polled UART, printable ASCII, CR/LF/CRLF, backspace or DEL and Ctrl-U to clear a line. Input outside the accepted range or over 128 characters invalidates the whole command until Enter or Ctrl-U. Spaces at both ends are trimmed. There is no terminal escape parser, interrupt handler for input, application loader, scheduling, storage or user-mode isolation yet. The board uses a GICv3 configuration but this example does not program it.

## Virel Edit

Start the Java 21 host line editor with `./vireledit main.vir`. Type `help` to see commands. Try the following in a new file.

```text
append io.println("Hello")
list
save
parse
build
quit
```

Use `open lib.vir`, `files` and `use 1` to navigate documents. Lines start at 1. Each document has independent undo and redo. Save each modified document before compiling. Build writes a new .vir.elf beside the source, adding a number on collision. Quit refuses dirty buffers unless forced with quit!. EOF does not save buffers. This host editor has no fullscreen mode or crash recovery yet.

## Incremental compiler session

Run `./virelc --incremental main.vir -o build/main.elf` with the output directory already present. Send `build` on a separate line for each rebuild and `quit` to stop. Every request rechecks module paths, reads their contents and relinks. Unchanged modules reuse parsed syntax trees. If all input trees match the previous successful build, the session also reuses its generated image. A changed module triggers whole-program inference and code generation. This session uses the default runtime target options only. The last successful ELF remains on disk after a failed request. Check the response before using it.

## Sustained ARM64 performance and standard library

See [reproduction, results and kernel readiness](docs/performance-arm64.zh-CN.md) and the [standard library source map](stdlib/README.md). O3 can use LLVM 19 opt as a host-side polynomial optimizer. Set VIREL_LLVM_OPT to a trusted opt path or off. The compiler still emits its own ARM64 code. Timing results use emulated guest counter ticks.

Object access views are documented in [the language specification](docs/specification.zh-CN.md). Run python3 tests/access.py to check public methods, private calls and view propagation. The current [LLVM middle end](docs/performance-arm64.zh-CN.md) runs default<O3> on eligible regions and checks candidate results before lowering with the Virel ARM64 backend.
