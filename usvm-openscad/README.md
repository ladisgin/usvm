# OpenSCAD frontend

## Analyze an OpenSCAD program or library

Build the distribution from the USVM root with JDK 11. Source analysis requires Python 3.11+ and OpenSCAD 2021.01 on PATH or an executable selected with the dialect flags below. The distribution includes the pinned PEG parser, Arpeggio and their licenses. You can move the entire distribution to another directory. Set `USVM_OPENSCAD_PYTHON` to select a Python executable.

```sh
./gradlew :usvm-openscad:installDist
cli="$PWD/usvm-openscad/build/install/usvm-openscad/bin/usvm-openscad"
```

For scalar trigonometry, inverse trigonometry, logarithms, exponentials and powers, `analyze` uses the system math library through the selected Python interpreter. One helper process starts on demand within the analysis timeout. It exchanges operation codes and binary64 values. The JVM caches the last 4096 results. Angle reduction, special angles, intervals, path selection and geometry stay in the machine. Communication failures give `unsupported`. For operations beyond sine and cosine the machine checks several sensitive results against the selected OpenSCAD executable. These samples cannot guarantee identical rounding on every input.

The two optional arguments of `search` use native unsigned integer conversion. For values outside the portable range the machine checks that the selected build saturates on representative values. Other conversion profiles give `unsupported` for these arguments. Ordinary vector indexing uses its own rules.

In explicit value lists, both JSON `-0` and `-0.0` denote negative zero. Integer range bounds remain integers. In the ordinary interval and Taylor searches an axis specified as `{"real":[-0.0,-0.0]}` is the binary64 constant negative zero, including during counterexample replay. The corresponding positive singleton uses positive zero. A singleton with opposite endpoint signs is rejected. This rule concerns explicit singleton inputs, without fixing a sign for zero inside a wider real interval.

Standalone `machine` runs use JVM math by default. To reproduce the source frontend's scalar math for a saved IR, set `USVM_OPENSCAD_MATH_PYTHON` to the same Python executable and run under an external timeout. A difference of one unit in the last place can affect predicates and integer rounding.

For a first run, save this model as `bushing.scad`. The integer Customizer annotation supplies the search domain for `hole`.

```openscad
outer = 12;
hole = 8; // [8:2:12]
assert(hole < outer, "hole must be smaller than outer diameter")
    difference() {
        cylinder(d=outer, h=10);
        cylinder(d=hole, h=10);
    }
```

```sh
"$cli" inspect bushing.scad
"$cli" analyze bushing.scad
```

The second command returns `confirmed` and exit code 1. The JSON report gives the failing input `hole=12`, the assertion location, machine metrics and the native OpenSCAD observation. For your own model, pass its path directly. To inspect a directory tree and select the main file of a multi-file project, use:

```sh
"$cli" inspect ./project
"$cli" inspect ./project --entry models/main.scad -I ./libraries
"$cli" analyze ./project --entry models/main.scad -I ./libraries --inputs @domains.json
```

Paths in `include <…>` and `use <…>` are resolved relative to the importing file, then against the supplied library roots and `OPENSCADPATH`. Repeat `-I` for multiple roots. A project directory is also a search root. Inspecting a file lists visible globals, functions and modules with source locations and defaults.

An `include` can supply part of an expression, a modifier, or a module body. The frontend expands the included tokens in the enclosing translation unit before indexing declarations. A `use` still starts its own unit. Analysis and native replay use the original files. For a node spanning multiple files, the reported location covers the first contiguous part of the node in its starting file. Nested assertions and asset references retain their own physical origins. If OpenSCAD reports a different file or line for a split assertion, replay returns `unconfirmed`.

### Check for a top-level model call

```sh
"$cli" inspect part.scad --model-entry
"$cli" analyze part.scad --inputs '{}' --geometry '{"kind":"nonempty","dimension":3}'
```

Use the optional `modelEntry` field to decide whether to check the original
file at its defaults. It requires a file or `--entry` without Customizer or
preset overrides. The inspection follows included statements and resolves
visible modules from `use`. It reports the first call with the strongest
evidence, in the following order.

* `active` identifies a primitive or user module call, even if its body
  produces nothing. Standard grouping and transformation calls are traversed.
  In 2021.01, extrusions with a `file` argument or a positional string
  literal in the first slot supply their own profile.
* `indeterminate` covers unknown modules, uncertain loops and unresolved conditions.
  The check recognizes Boolean literals, logical negation and equality or
  inequality between plain single-line string literals without escapes.
  Unshadowed global literal defaults can supply these operands. String
  comparisons with dynamic variables and local bindings stay unresolved.
  A `for` or `intersection_for` is considered reachable when each iterator
  uses a nonempty literal vector or a demonstrably nonempty numeric literal
  range with fewer than 10,000 elements. OpenSCAD 2021.01 skips larger
  ranges in module loops. The inspector leaves them unresolved on all
  profiles, as it does with empty and computed iterables. Underflowing
  numeric literals stay unresolved in 2021.01. The implicit descending range `[3:1]` is nonempty in 2021.01.
* `disabled` covers calls under `*`, background `%` or an inactive branch.
  A root mark `!` can lift background on its own call or ancestors.
* `absent` means there is no such call. Declarations and standalone
  `echo` and `assert` statements do not count.

The first three statuses include a reason and source position. This is a
syntactic filter. It does not evaluate arguments, assertions or module
bodies, choose among competing roots, infer the dimension or establish
that geometry exists.
Choose the expected dimension when checking `nonempty`. An empty result
can be intentional.

### Choose the OpenSCAD dialect

Both `inspect` and `analyze` accept `--standard 2021.01` (default), `--standard 2026.11-RC1` and `--standard 2026-dev`. Pass `--openscad PATH` to select the native executable used throughout analysis and replay. The CLI checks the binary version even for the default dialect. For 2026 it also probes dialect-specific behavior. With explicit selection, the JSON `profile` records the selected binary, hash, capabilities and settings. A mismatch stops analysis.

```sh
"$cli" inspect bushing.scad --standard 2026.11-RC1 --openscad "$OPENSCAD_RC1"
"$cli" analyze bushing.scad --standard 2026-dev --openscad "$OPENSCAD_DEV" --enable vector-swizzle
```

Repeat `--enable` for experimental options supported by the selected build. The frontend recognizes `vector-swizzle`, `roof`, `lazy-union` and `discretization-by-error`. With `lazy-union` use native geometry. The default geometry backend is CGAL. Select `--backend Manifold` on a compatible 2026 build.

The 2026 dialects accept Unicode identifiers, hexadecimal literals, bitwise operators, object values and methods, JSON `import`, `fragments`, `textmetrics` and `fontmetrics`. Arguments evaluate in source order before binding. A supplied value skips its default. In 2021.01 defaults are evaluated even for overridden parameters. Named functions can reuse a tail-call frame through conditional branches, assertions and local bindings.

Symbolic `import` and `surface` accept a literal filename or a conditional choice between literal filenames. Geometry and font assets are embedded by SHA-256. DXF functions require a named `file` argument. Native measurements need concrete arguments on each diagram leaf. The 2021 profile also recognizes `child`, `assign`, `import_stl`, `import_off`, `import_dxf` and the DXF extrusion aliases.

### Customizer controls and fonts

The 2021.01 preset loader can replace a root assignment such as `x=1+2;`. A native probe checks which assignments take the preset values in the loader's empty evaluation context. The probe evaluates the relevant defaults without instantiating the model. The 2026 profiles use visible Customizer literals. In all profiles, preset replacements stay in the root translation unit. Native replay uses a snapshot of the selected preset. Keys supplied in `--inputs` are removed from that copy so explicit definitions take precedence, including inside `use` libraries.

```sh
"$cli" inspect bushing.scad --customizer
"$cli" analyze bushing.scad --customizer --inputs '{"outer":[12,14]}'
"$cli" analyze bushing.scad -p bushing.json -P Wide
"$cli" inspect bushing.scad --param-file bushing.param
```

Opt in with `--customizer` to search visible literal checkboxes, decimal sliders and choice lists in the main file before its first block. `/* [Hidden] */` hides controls until the next group. For `// [-0.1:0.1:0.35]` the last value is 0.3. The default step is one. A slider also retains its initial value if it falls between grid points. Free text, unbounded numbers and vectors keep their defaults. To use exported control descriptions, pass `--param-file` with an OpenSCAD JSON `.param` file. To check a single configuration, select one `parameterSets` row using `-p FILE -P NAME`. The report lists ignored keys. In these modes `--inputs` replaces only the specified domains and the report lists overrides. Omitting all Customizer options preserves the integer slider behavior described below.

`use <name.ttf>` and `use <name.otf>` resolve relative to the declaring file or library roots. `inspect` lists the resolved font paths. The machine embeds the font bytes alongside geometry assets (16 MiB total) and registers them for native measurements in temporary models. System fallback fonts can still affect results.

The source scanner, bundled parser and witness replay recognize 2021.01 identifiers such as `8020_line_up_and_wait`, `3dtri_draw` and `12ptStar`. Decimal and exponent literals retain their numeric meaning.

Use any of these entry points:

| Invocation after `analyze FILE` | Property checked |
| --- | --- |
| No entry flag | Assertions reached while executing the top level of the model. Inputs override globals. |
| `--function f` | Assertions reached while evaluating `f` with named arguments. |
| `--module m` | Assertions reached while invoking `m` with named arguments and no children. |
| `--contract check` | Assertions reached during evaluation, and the Boolean return value of `check`. A return value of `false` violates the contract. |

For example, a separate harness can contain `use <parts.scad>` and `function check(r) = diameter(r) >= 2;`. Here `r` names an argument of the harness function.

```sh
"$cli" analyze check.scad -I ./libraries --contract check --inputs '{"r":{"min":0,"max":10}}'
```

An input JSON object maps names to nonempty arrays of choices (including vectors, strings and `null` for `undef`), or to integer ranges with inclusive `min`, `max` and an optional positive `step`. With no `--inputs`, model mode uses integer literal assignments annotated in the entry file with `// [min:max]` or `// [min:step:max]`. Other values retain their source defaults. Named entries use their parameter defaults. An explicit object replaces the inferred domains, so `--inputs '{}'` checks a single default configuration.

| Exit code | Result |
| --- | --- |
| 0 | Successful inspection, or `no_violation` for the specified domain and checked assertions or contract. |
| 1 | OpenSCAD independently `confirmed` the machine's witness on the source files. |
| 2 | Invalid invocation, invalid source/input, or a required tool failed. |
| 3 | Inconclusive, including `unsupported`, `budget_exhausted`, `no_assertions_reached` and `unconfirmed`. |

The source pipeline checks assertions and Boolean functions over the machine’s finite value/operation profile. Supply a geometry property to check the rendered part. Set `--max-steps`, `--max-nodes`, `--max-call-depth` and `--timeout` to bound search and replay. Run `./gradlew :usvm-openscad:test :usvm-openscad:sourceTest` for machine, frontend and source-to-native integration tests.

### Capturing later assignments

A local lambda can read a variable before and after its assignment in the
same block or `let`. In `x=1; module m(){ f=function() x; a=f(); x=2; echo(a,f()); } m();`
the calls read 1 and 2. Each activation keeps its own captured values.
In OpenSCAD 2021.01 a lambda from the body of a C-style comprehension
can observe later updates to the loop variables. The 2026 profiles
preserve each iteration's bindings. In all three profiles an update
expression has its own scope.

### Continuing after a rejected witness

When native execution finishes but cannot confirm the prediction, `analyze`
tries the remaining inputs. For example, the first failure below shares a
line with another assertion. OpenSCAD reports only the line number. The
second failure can be confirmed at its own location.

```sh
printf 'p=0;\nassert(p!=0); assert(true);\nassert(p!=1);\n' > retry.scad
usvm-openscad analyze retry.scad --inputs '{"p":[0,1]}'
```

Each retry starts the same program with `excludedInputs` containing complete
input tuples. Duplicate choices with the same value are excluded together.
Boolean and numeric values are distinct, as are the signs of binary64 zero.
Continuous exclusions apply only to concrete probes. The surrounding box
still needs assessment. A timeout or failed native invocation stops the query.
After any rejection the final status is `confirmed` for a later witness or
`unconfirmed` otherwise, even when every remaining input passes.

On retries, `search.attempts` keeps each analysis and its replay, if any.
`search.reason` explains why search stopped and `search.totals` accumulates
work across attempts. The top-level analysis and replay describe the confirmed
witness or the first disagreement. The query shares a single `--timeout`
for machine execution and replays. Steps, search geometry evaluations, boxes,
echo records and interval trace entries also share their respective limits.
Node and call-depth limits are peaks. Each `--series` row starts with its own
budget and empty exclusions.

With `--assertion-coverage`, each attempt reports its own visits relative to
the original domain size. A retry with exclusions always reports partial
coverage. The same applies to a query with a rejected library dependency.

### Diagnosing rejected libraries

Use `analyze model.scad --diagnose-use-errors` to investigate a finite model assertion after a syntax error in a library loaded through `use`. The report lists parser locations and calls to functions lost with the rejected translation unit. An unresolved call to one of these functions returns `undef` and skips its arguments. A syntax error reached through the main file’s own `include` chain remains fatal.

A witness requires a matching parser error in both normal and quiet native replay, a matching missing-function warning before any user output and the predicted assertion at its original location. If no violation is found after losing a library, the command reports `unsupported`. Standard analysis keeps strict source validation.

The same diagnostic mode can investigate one missing nested `use` inside
a used library. An unresolved function in the importing file is tentatively
treated as returning `undef`. The parser probe and normal replay must name the
missing path. Replay must also report the unknown function at its source
location, and quiet replay must reproduce the assertion. This establishes
co-occurrence, not which declarations the missing file should contain.
A missing main-unit dependency or missing `include` remains fatal.

### Ordinary arguments in OpenSCAD 2021.01

The C++ binding map can visit arguments in a different order for different parameter names. When a program uses the random stream or the query requests echo events, the frontend measures this order with one batch of synthetic calls to the selected executable. The probe contains validated names and numbered events only. The machine evaluates defaults first, then the retained arguments in the measured order with symbolic values in the caller's scope. A repeated argument replaces the earlier expression at the original insertion position. For a closure the binding order is selected after resolving its target on each path.

The probe covers up to 256 distinct groups with 2 to 64 ordinary names of at most 128 characters each. A single ordinary argument needs no measurement. An unavailable or incomplete measurement leaves the order guard in place. This mechanism excludes tail repetitions, special variables and built-in modules, which have separate binding rules.

The built-in `lookup(key, table)` reads its arguments by position even when
they have labels. In 2021.01 a finite numeric key causes one evaluation of
the table. For any other key, including NaN and infinity, OpenSCAD evaluates
the key again for its warning, skips the table and returns `undef`. This second
evaluation can trigger assertions, emit echoes or advance the random stream.
With either 2026 profile the machine evaluates each argument once in source order.

For `parent_module(index)` a NaN index can select the current module on some
builds. The machine probes the selected executable on the first such argument.
A clean answer selects either index zero or `undef`. A warning, failed probe or
ambiguous result gives `unsupported`. Ordinary vector, string and range indices
are evaluated separately and return `undef` for NaN.

### Special arguments in OpenSCAD 2021.01

For same-scope named modules and functions without special formal parameters,
a computed group such as `m($a=$a+1, $b=2, $c=f())` can read the caller's
`$a`. A read of `$b` inside `f` can depend on binding order. Such paths
return `unsupported`. The check follows executed branches and nested calls.
It conservatively includes shadowed reads. The existing two-argument rule
for a single literal special value is unchanged. An imported named module
or function without special formals can use the same path check if its
library declares no special globals and the call does not supply
`$children`. For example, `cap(r, $fa=360/$fn)` can read the caller's
`$fn` even when `cap` comes from a `use` library.

The same path check applies to fragment variables on primitives without
asset loading or mixed positional and named dimensions. A single computed
special default can be forwarded to its own parameter (`$fn=$fn`) when the
other arguments are independent of it. The default is evaluated once.

### Calls through special variables

In both 2026 profiles, `$side(x)` can invoke the closure stored in the current dynamic binding of `$side`. A closure keeps its lexical captures and reads special variables from the caller. The frontend reports `unsupported` when the visible binding is not callable or a named `function $side` occurs in an indexed file scope or a compiled block. These cases can require searching outer frames for a callable. In 2021.01 a direct call through a closure in a special variable returns `undef` and skips its arguments.

### Tail calls through identifiers

For OpenSCAD 2021.01 a tail call through the identifier used to enter a
function repeats that function even if a local binding now shadows its name.
For example, `f=let(f=function(n)2) function(n)n==0?1:f(n-1); g=f;`
gives `[1,2]` for `[f(1),g(1)]`. Both 2026 profiles resolve the inner
function again and give `[2,2]`. The compiler keeps both targets for a
legacy closure whose invocation name is only known on the current path.

Repeated calls evaluate actuals in the old frame and cache omitted defaults
per tail site and execution path. Cached handles stay live across frame
reclamation. If an unspecified argument order could initialize a nonconstant
cached default, the analysis reports `unsupported` on that path. The
instruction budget still applies to each iteration. A single legacy call can
repeat at most one million times even with a larger instruction budget.
This name rule covers identifier calls. Calls through expressions such as
an indexed function value use ordinary dispatch.

### Counting inputs that reach an assertion

```sh
# model.scad contains p=0; if (p<=2) assert(p>=0);
"$cli" analyze model.scad --assertion-coverage --inputs '{"p":[0,1,2,3]}'
```

For finite machine queries, `--assertion-coverage` (IR `"assertionCoverage": true`)
adds `analysis.assertionCoverage`. In this example, `totalModels` is 4 and
the single entry in `sites` has `reachedModels` equal to 3. Entries identify
assertions by their `source`. Reached sites appear in first-visit order,
followed by compiled source locations with zero visits. Assertions outside
the compiled IR are absent. Raw IR assertions without a source object have
entries only when reached. A combination of input
indices counts once per site, even across repeated calls or loop iterations.
Repeated choices in a domain have distinct indices. The existing
`metrics.assertionChecks` counts symbolic visits to assertion instructions.

`complete` describes traversal of the machine program. An early stop, including
a candidate for native replay, leaves lower bounds on coverage and sets
`complete` to false. A subprocess timeout can leave no report. A completed
model query with no reached assertion still returns `no_assertions_reached`
under the usual rules. A zero in an incomplete report means the search
has not reached that site so far. Coverage uses additional
decision diagram nodes within `--max-nodes`. Each `--series` entry has its own
counts. Native enumeration and continuous inputs reject this option.

### Observing echo

With continuous inputs an unobserved `echo(str(...))` evaluates the
operands in order without requiring one printed representation over the
whole interval. This also applies to directly nested built-in `str` calls.
User-defined functions, assertions, module children and strings used by
the program still undergo their usual evaluation.

```sh
"$cli" analyze model.scad --observe-echo --inputs '{"x":[0,1]}'
```

For finite inputs, `analysis.echoEvents` records each reached expression or module `echo` after evaluating its arguments and before evaluating its expression body or module children. Each record contains the source file, one-based line and column, source offsets, and the arguments in source order with a nullable name and a typed value. JSON null denotes `undef`, an object with `range` gives the three range components, and an object with `number` represents a nonfinite number. A function with a printable representation appears as an object with a `function` field.

Filter the array by `inputs` for one configuration's execution order. The `choices` array gives zero-based indices in input declaration order, distinguishing repeated domain entries. The default budget is 10000 event/input pairs. Set `--max-echo-records` to change it. A completed observation without an assertion or contract returns `observed` (exit 0), including an empty trace. When checking a property the usual property status applies. An early stop can leave a partial trace. A subprocess timeout can leave no trace.

In 2021.01 the source compiler reports an unsupported observation if an event occurs in a supplied argument where other parameter bindings can affect evaluation order. Calls combining computed arguments with multiple special bindings or a computed special binding can also report unsupported. For named calls with special parameters, observation accepts literals, lexical variables, vectors and operations composed of these values. When the only special formal has a literal default, omitting the argument or passing it to itself (for example, `$fn=$fn`) retains that default. A sibling argument that reads the same parameter directly also sees this default. For user calls and primitive assertions, both normal analysis and echo observation model the second binding first in a two-argument call with a literal special actual, as observed on the tested build. More complex dependencies can produce `unsupported` in either mode. A compound read such as `x=$fn*2` alongside `$fn=$fn` yields `unsupported` with or without echo observation. The same self-binding on a built-in reads the caller’s value. OpenSCAD 2021.01 uses an unordered map during argument binding for ordinary user calls. The arguments of `echo` itself are evaluated in source order.

## Running the symbolic machine

Build with `./gradlew :usvm-openscad:installDist`. The `machine` subcommand reads a JSON program and checks its goal across finite input domains:

```sh
usvm-openscad/build/install/usvm-openscad/bin/usvm-openscad machine program.json
```

For example, this program asks whether every diameter exceeds the hole diameter:

```json
{
  "inputs": {"diameter": [12, 16], "hole": [8, 12]},
  "goal": ["op", ">", ["var", "diameter"], ["var", "hole"]]
}
```

The answer is `candidate` with both inputs equal to 12. The source commands above compile to the same IR and replay symbolic candidates using the OpenSCAD CLI.

The interpreter uses USVM's exploration loop and depth-first path selector. A state holds pending instructions, the value stack, the environment and a path condition. Reduced ordered multi-valued decision diagrams represent values and path conditions. Branches restrict the current diagram to feasible choices. A failed assertion or postcondition supplies a concrete assignment. Metrics include the domain size, completed models, steps, forks, maximum call depth and diagram nodes.

The source frontend supports nested functions and modules, lexical captures, function arguments, dynamic configuration variables and C-style list comprehensions with sequential updates. A file-level variable or vector element can hold a callable closure. The closure retains access to the defining file’s variables after the call returns. Range values with concrete bounds on each path expose `.begin`, `.step` and `.end`. Numeric operations include degree-based trigonometry, logarithms, exponentials, cross products and scalar table interpolation with `lookup`. The machine also models defaults, recursion, short-circuit conditions, binary64 arithmetic, vectors, ranges and selected translations of module children. `no_violation` applies to the supplied finite domain and goal. Execution of an unsupported operation gives `unsupported`. `budget_exhausted` reports an incomplete search. The optional `limits` object accepts positive integers for `maxSteps` (default 1000000), `maxNodes` (150000), and `maxCallDepth` (128).

For finite numeric arguments, `rands(min,max,count,seed)` uses the OpenSCAD 2021.01 seed hash and MT19937 stream. The limit for materializing a vector is 100000 elements. Direct `len`, `is_list` and `is_undef` observations can evaluate the result shape without drawing values. In 2026-dev a count of 1000000 or more produces `undef`. If scaling a draw can change its last bit depending on native multiply-add rounding, the machine checks the installed OpenSCAD executable once to select its rounding behavior. After an explicit seed, unseeded calls continue the stream on each execution path. Shape-only observations advance its position too. Replaying more than 100000 prior draws, a nonconstant draw with no known seed, or a draw in an argument group with unresolved binding order is unsupported.

### Continuous numeric inputs

Use `--trig-mode interval` to analyze a closed interval with binary64 endpoints. Fractional endpoints are rounded to the nearest binary64 value. The report lists the effective bounds in `continuousInputs`. The reader rejects inexact integer bounds, overflow, underflow to zero, reversed bounds and distinct endpoints that collapse to a single value. A finite array or an integer range keeps its existing meaning, including when mixed with a continuous input. For example, integer values 0, 1, 2 and 3 all satisfy `function check(x) = sin(180*x) <= 0.99;`. The continuous query also covers the angles between them.

```sh
"$cli" analyze angles.scad --contract check --trig-mode interval \
  --inputs '{"x":{"real":[0,3]}}'
```

The interpreter propagates interval values through the same machine instructions used for finite choices. It tracks reachable minima and maxima across periodic turns and rounds arithmetic bounds outwards. Before forking on a comparison, it uses ordering constraints from the current path. For example, `a < b` and `b <= c` imply `a < c` for real inputs. When a box needs refinement, the search probes its center before subdivision. At the root it also checks the lower and upper corners and, for exactly two varying axes, both mixed corners. An unresolved comparison can suggest one additional point per box. It uses the midpoint of each narrowed range from the current path and keeps unrelated axes at the box center. For an affine difference, coefficient signs select a corner near the comparison boundary. Strict order constraints on identical ranges can also suggest opposite endpoints. Duplicate probes within the box are skipped. If needed, subdivision favors these axes on alternate cuts while retaining both full children. A point can supply a witness. Only coverage of every box can produce `no_violation`. An unresolved operation, singularity, exhausted box budget or timeout can leave a property inconclusive. The source CLI replays candidate inputs with OpenSCAD.

The interval evaluator recognises the square of a repeated real input and reduces its self-quotient to one only when zero is excluded on the path. Equal ranges on distinct inputs do not justify these identities. It preserves the affine operand of `abs` on strictly one-sided ranges and of `min` and `max` when a nonzero boundary touches a constant. Two overlapping real inputs to an extremum can introduce an order split. Comparisons of a finite, once-rounded difference with zero reuse the known order of the two binary64 inputs.

Comparisons of `sign(x)`, `round(x)` or their unary negations with constants can constrain a direct real input `x`. Round ties go away from zero. The machine retains the discrete origin across assignments, so later guards can narrow the result used by geometry. Compound arguments use monotone interval bounds.

Binary `min` and `max` of overlapping inputs can be nested and combined with scalar addition, subtraction and multiplication. The machine defers up to 64 operations per expression, counting repeated subexpressions each time. Range comparisons and CSG dimensions use the enclosure. If a comparison needs operand identity, the machine resolves the choices with current path constraints.

The default box limit is 1024 (`--interval-max-boxes`). The instruction limit spans both box and point evaluations. Forward trig supports angles up to 2^36 degrees in magnitude. The interval profile includes scalar arithmetic, comparisons, square root, sine, cosine, tangent and inverse trig. For a nonnegative argument interval, square root rounds each endpoint outwards and keeps exact square roots at both boundaries. A box containing negative arguments can require subdivision or concrete evaluation. Operations such as building a solid with a continuous radius can require a concrete input. The metrics distinguish boxes assessed, concrete points probed and finite combinations. The analysis models finite binary64 enclosures of real input domains and includes numerical allowances for degree conversion and frontend arithmetic.

Use `--interval-trace N` to inspect the first N box assessments and concrete probes. The `analysis.intervalTrace` array records the continuous inputs, status, reason, machine steps and source location when available. Its entries follow evaluation order. The aggregate metrics still include every evaluation after the trace limit.

For a supported CSG tree whose native Z bounds remain unresolved, a traced assessment may also contain `idealCsgZ`. Its two intervals enclose the attained minimum and maximum Z in the ideal geometry of that evaluated tree. The supported planar subtraction uses a regularized filled polygon, and the full revolution sweeps that planar set about the axis. The outer operations include unions, convex hulls, translations, diagonal axis reflections and sums of nonempty solids. The `relation` field compares these extrema with that query's Z tolerance. It can be `satisfied`, `violated` or `undetermined`. This observation applies to the first qualifying tree in the assessment. It makes no guarantee about tessellation, native CGAL processing, export precision or other execution paths. It does not affect search decisions or the native result.

#### Dependencies between dimensions

In interval mode, sine and cosine retain a linear dependence on affine degree arguments spanning at most 90 degrees. For example, `sin(30+x) - (0.5 + 0.015114994701951816*x)` can be bounded tightly for small real `x` because the two linear terms cancel. The machine encloses the value at the midpoint and the derivative over the entire argument interval. The mean value theorem bounds the remainder, including the uncertainty of the argument and frontend rounding. The result also stays within the original interval enclosure. Wide arcs, tangent, Taylor mode and custom theory backends keep their existing enclosures.

Division by a finite constant can retain the affine dependence on the numerator. The enclosure accounts for rounding both the reciprocal used in the affine form and the concrete quotient. Repeated expressions can compare equal when both values result from a single binary64 rounding of the same exact linear form.

The interval evaluator preserves strict binary64 remainder bounds and tracks a few short chains on the same input. These include finite doubling followed by halving, positive single-axis norms with a safe intermediate square and rounding up by a positive power of two when the scaling is exact. For other steps it can suggest an adjacent binary64 input near a change of `ceil`. The suggestion only guides a concrete evaluation.

Continuous vectors support negation, dot products and rectangular matrix products. The interval evaluator allows both fused and separate multiply-add rounding. For concrete products and norms, the machine checks the rounding mode of the installed OpenSCAD when the two results first differ. A fixed nonzero `ceil` or `floor` result can determine a loop bound over an entire parameter interval. A varying range operand requests subdivision.

Continuous scalar inputs retain their identities through addition, subtraction and multiplication by a constant. The interpreter keeps exact coefficients and an allowance for binary64 rounding at each arithmetic operation. Thus a contract such as `let(outer=hole+2) outer-hole > 1.99` can pass on the initial box for `hole` from 1 to 100. Comparisons of two input variables, or one input and a constant, can fork the current state with an order assumption. Later comparisons and dimension bounds on that path can reuse it. Other expressions, including products of two unknowns, use interval bounds and may require subdivision. The same rules apply with either continuous trig backend.

#### SMT checks before a path split

Use `--path-solver cvc5`, `--path-solver z3` or `--path-solver dreal` with
`--trig-mode interval` and at least one continuous input. Set `USVM_CVC5`,
`USVM_Z3` or `USVM_DREAL` to select the executable. The option is off by default.
For example, from the repository root run the following command with the installed CLI.

```sh
"$cli" analyze usvm-openscad/src/test/resources/path-solver.scad \
  --contract conditioned --inputs '{"x":{"real":[0,1]}}' \
  --trig-mode interval --interval-max-boxes 1 --path-solver z3
```

When interval bounds, affine forms and ordering facts leave a scalar comparison
undecided, the interpreter checks the input domain, preceding guards and the
negated comparison together. If necessary it also checks the positive branch.
It removes a branch only after local Z3 verifies the external UNSAT result on
the same KSMT terms. A missing solver, an unverified response or a timeout
leaves the branch open. The ordinary order split or interval refinement then
applies. Both feasible branches carry their own guards. In the example the
machine can discharge both return expressions in one box.

`RealPathOracle.checkPath` in `usvm-core` encodes binary64 literals exactly
and bounds intermediate rounding for addition, subtraction, multiplication
and division by a nonzero constant. Degree sine and cosine use their interval
bounds and a relaxed unit circle constraint for identical arguments. This
retains a relation between the two results while leaving the precise dependence
on the angle unspecified. Wave tracking requires the built-in interval backend.
Other instructions can lose the expression and fall back to interval analysis.

For an ordinary interval search a SAT model or a dReal delta box can suggest
one extra point. The machine runs the program again at that point. The source
CLI also requires an OpenSCAD replay to report `confirmed`. In `ideal-csg`
the option checks numeric guards before building a tree. It never promotes a
tree from one of several remaining paths to coverage of the whole input box.
The separate `--ideal-solver` option still controls geometry queries.

The machine IR field is `pathSolver`. The report in `analysis.pathSolver`
counts logical attempts (`checks`), verified exclusions (`pruned`), `sat`,
`deltaSat` and `unknown`. One logical check can involve multiple processes.
The limit is 48 expression nodes per operand and 32 comparisons per query.
Up to 64 attempts share a five-second solver budget per analysis, with up to
two seconds per attempt. `budgetExhausted` records skipped attempts under
the time or attempt limit. The CLI carries `remainingChecks` and
`remainingMillis` over to retries after rejected candidates. The CLI timeout
still applies to the entire analysis.

#### Searching several columns

When the column parameter of `search` spans multiple indices, the interval
and Taylor modes check up to eight possible columns, including interior
indices. A common result requires identical ordered lists for every column.
Larger scans (over 8192 needle, row and column combinations) or changing
results require refinement. With a string needle, 2021.01 checks the first
character of a cell's printed value. Legacy builds disagree on long cells,
so the check accepts at most 15 UTF-8 bytes and limits aggregate cells to
short lists of small integers. The two 2026 profiles skip nonstrings.

#### Taylor series bounds

Use `--trig-mode taylor` with the same continuous inputs and box budget to compare Taylor series with the endpoint evaluations used by `--trig-mode interval`. Select 1 to 12 nonzero terms with `--taylor-terms` (default 5). The JSON report records the effective term count. For example:

```sh
"$cli" analyze angles.scad --contract check --inputs '{"x":{"real":[0,3]}}' \
  --trig-mode taylor --taylor-terms 3
```

The backend reduces endpoint arguments to within 45 degrees of a quadrant boundary and bounds sine or cosine by its Maclaurin polynomial plus a symmetric Lagrange remainder. With `N` terms and reduced argument `r` in radians, the absolute remainder is at most `|r|^(2N+1)/(2N+1)!` for sine and `|r|^(2N)/(2N)!` for cosine. Interval arithmetic rounds the polynomial, remainder and degree conversion outwards. Interior extrema are included separately. Tangent uses the quotient of the two enclosures and requests subdivision if the denominator can vanish. Inverse trig functions retain their existing interval implementation. Kotlin clients can pass `TaylorRealTheory(terms)` to the same backend interface. Both continuous modes support the solver checks below.

#### Independent solver checks

Use `--trig-check cvc5`, `--trig-check z3` or `--trig-check dreal` to require
a solver check of each interval-dependent forward-trig enclosure. The check
asks whether any ideal real function value in the current argument interval
falls outside the proposed bounds. Only UNSAT certifies the enclosure. See
`analysis.theoryAnswers` and, for cvc5 and Z3, `analysis.theoryUnknownReasons`.
A separate concrete run can still find a witness. Each query gets up to five
seconds within the overall machine timeout. The dReal range checker uses
rational bounds on π and treats `delta-sat` as inconclusive. The
[cvc5 and Z3 adapters](#checking-real-formulas-through-ksmt-with-cvc5-or-z3)
use exact π.

Other USVM frontends can use the `org.usvm.approximation` package in `usvm-core`. `RealTheoryBackend.enclose(function, unit, argument)` accepts radian or degree intervals. `IntervalRealTheory` implements the numeric enclosures. `SolverCheckedRealTheory` can wrap a backend with a `TrigRangeOracle`. `TrigRangeQuery.toSmtLib` and `SmtLibTrigOracle` provide SMT-LIB export and optional process transport. The OpenSCAD Kotlin entry point accepts an injected backend via `CorpusMachine.analyze(program, backend)`.

### Checking primitive argument conversions

```sh
"$cli" analyze model.scad --check-primitive-arguments --inputs '{"height":[1,null]}'
```

For finite model and `--module` queries, the machine checks each reached built-in
`translate(v)`, `cube(size)` and `square(size)` on the current symbolic path before
descending into children. A translation requires two or three finite numbers.
OpenSCAD 2021.01 and RC1 silently use the identity transform for a two-element
vector containing a non-number. Only 2026-dev warns in that case.
Sizes accept an omitted or undefined default, a number or a numeric vector of the
corresponding dimension. This tests conversion at construction time. It gives no
guarantee of positive dimensions, a nonempty solid or successful rendering.

The report counts dynamic checks in `analysis.metrics.primitiveChecks`. An ordinary
source assertion may still fail first. If no checked primitive is reached and
no other failure occurs, the status is `no_primitive_checks_reached` (exit 3).
For a `primitive_argument` candidate, replay exports CSG from the original source
and requires the matching conversion warning, including the printed argument,
loaded file and physical line. Ambiguous calls on one line, spelling differences
and diagnostics after echo or other free-form output can leave a candidate `unconfirmed`.
This option is separate from geometry queries and `--diagnose-use-errors`.

### Suggesting fixed probe locations

```sh
usvm-openscad analyze part.scad --inputs '{}' --suggest-probes
usvm-openscad analyze parts.scad --module plate --inputs '{"depth":[6]}' --suggest-probes
```

A model or module with a single finite configuration can return `observed`
and `analysis.probeSuggestions`. The machine evaluates the selected final CSG
(`$preview=false`) without meshing. Specify `--inputs '{}'` to use defaults
even when a file has Customizer ranges. Assertions still run.

Each entry in `pairs` includes the primitive `operator`, its zero-based
`path` through roots and children, the local `cap` (lower or upper), and
two boxes in model coordinates. Try `{"kind":"disjoint_box", ...inner}`
and `{"kind":"intersects_box", ...outer}` by merging the corresponding
`min` and `max` fields into each property. Check both on the original
model at the reference input before reusing the fixed boxes on a domain.
An empty pair list is possible. A suggestion alone says nothing about
material or the intended function of the part.

Traversal follows the signs of Boolean operands in depth-first order.
Each noninitial operand of a difference reverses the sign. For a negative
cube or cylinder, the local half-side a is 1/16 of the minimum of the
height and both horizontal half-widths or end radii. Each box center lies
2a from the end along local Z, inward or outward. Axis-aligned mappings
include translation, nonzero scale, axial reflections and quarter turns.
For `multmatrix` the linear part must have one nonzero entry per row
and per column. The finite matrix must be 3×4 or 4×4 with affine last
row [0,0,0,1]. Shears and arbitrary rotations are skipped. Wrappers may
forward an undefined optional rotation axis or unused cylinder radii
and diameters. The observation skips background geometry. `skipped`
counts unsupported subtrees, including unsupported transforms, once
each. `skippedByOperator` groups these counts by the first unsupported
operator of each such subtree. `truncated` means
more than 16 pairs were available. A moved part can invalidate a fixed
probe even if its shape is unchanged.

Both `--suggest-probes` and `--track-probes` follow `render()` when the
evaluated CSG node has one child and no arguments. The wrapper remains
in the path and preserves the operand sign and probe coordinates.
Material checks still evaluate the original model with `render()` intact.

Both observations traverse the selected CSG
iteratively. Each configuration allows up to `--max-nodes` node occurrences,
including repeated uses of shared subtrees, background geometry and skipped
branches. There is no separate depth limit on this traversal. For each
valid negative cutter, the machine applies the transforms from the cutter
out to the root in order. The sum of these chain lengths, including cutters
beyond the output limit, may reach 128 times `--max-nodes`. This bounds
the cost of long chains shared by many cutters. A diagnostic distinguishes
excess occurrences from excess transformation work. Each frame reports
`visited` occurrences and `maxDepth` before filtering, with roots at depth
one. To bound JSON size across frames, the sum of all reported path lengths
may reach the larger of 32,768 and twice `--max-nodes`. The source evaluator's
`--max-call-depth` remains independent.

### Sampling cylinder walls

```sh
usvm-openscad analyze part.scad --inputs '{}' --suggest-probes --radial-probes
usvm-openscad analyze part.scad --inputs '{"diameter":[4,3,5]}' --track-probes --radial-probes
```

Use `--radial-probes` with either probe observation to sample the side of
a straight cylindrical cutter. At a through hole both end probes can
lie outside the part. The radial mode reports only negative cylinders
with equal positive radii. Each contributes four pairs at mid-height by default
in local `cap` order `x-`, `x+`, `y-`, `y+`. Tracking uses these directions
as labels and retains the two nominal end rectangles in `faces`.
The 16-pair output limit accommodates four such cylinders.

For radius r and height h, each local box initially has half-side min(r,h)/16.
The outer center lies at 9r/8. For integer `$fn` from 10 to 256 and
r ≥ 2⁻²⁰ the inner center lies at 7r/8. Otherwise it lies at 3r/8
to allow even triangular cross sections. Check both boxes against
the final part before interpreting a change. A nearby slot can leave
the outer probe empty. Four samples cannot certify a complete wall.

Long cutters can put the midpoint far outside the workpiece.
With `--radial-probes`, set `--radial-position lower` or
`--radial-position upper` to place both centers min(r,h)/8 inward from
that local end before applying transformations. Reflections may reverse
the direction in model coordinates. `middle` retains the default behavior.

For a thin wall, repeat the observation with a smaller outer box.

```sh
usvm-openscad analyze part.scad --inputs '{}' --suggest-probes --radial-probes --radial-scale 0.25
usvm-openscad analyze part.scad --inputs '{"r":[8,6,10]}' --track-probes --radial-probes --radial-wall-thickness 0.6
```

`--radial-scale S` (0 < S ≤ 1, default 1) scales the outer box about
the point at the nominal cutter radius at the selected local height. This scales its
gap and all three dimensions together. The inner box stays fixed.
With `--radial-wall-thickness T`, supply a positive nominal thickness
in model units. For each direction the scale is capped at (T/2)/f,
where f is the distance along the transformed normal to the original
far face. Both options require `--radial-probes`. If rounding collapses
a scaled box or closes its gap, the whole cutter group is skipped.
The thickness is a placement hint. Verify each box against material
using `intersects_box` for contact with positive volume and
`contains_box` for complete coverage.

With `--radial-probes --radial-auto`, each straight cylindrical cutter
gets the same four directions and a quarter-scale outer box. The sampling
height is min(r,h)/8 from the local start for a non-centered cylinder
with h ≥ 16r. All other cylinders use mid-height. The rule uses local
dimensions before transforms and does not inspect the material or try
alternative heights. It can miss the part. Each pair records the local
`radius`, `height`, `centered`, `position` and `scale` in `radialChoice`.
Omit the manual position, scale and wall thickness options in this mode.

### Tracking probes when one parameter varies

```sh
usvm-openscad inspect part.scad --probe-parameters
usvm-openscad analyze part.scad --track-probes --inputs '{"depth":[6,5,7]}'
```

The optional inspection field `probeParameters` lists `candidates` and
`excluded` declarations with reasons. Visible numeric literals in the main
file above the line of its first block are considered in declaration order.
Ambiguous annotations are skipped. Numeric
Customizer controls with an initial value on their grid come first. The
suggested values are the nearest available neighbours of the default.
Without a control, dimension-like names suggest trial values of ±25%.
The filter uses name tokens to skip constants, counts, angles and display or
tessellation settings. These heuristics can miss dimensions or select other
quantities. The range for all proposals is 0.1 to 1000 model units.

For a model or module, vary exactly one parameter over 2–16 distinct finite
numbers or Booleans. The first value is the reference. On complete execution,
`analysis.probeTracking` contains the `parameter`, a table of `keys`,
`frames` in input order and `comparisons` against the first frame. Tracking
uses the symbolic paths and the selected final CSG without rendering. Each
pair adds a zero-based `key`, the number of `occurrences` in the selected
tree before filtering or truncation, and `faces`, the nominal bounding
rectangles of the two local ends in model coordinates.

Keys record the expanded and physical call sites, including module calls
and loop bindings with their evaluated values. Reordering a loop can change
the CSG path while preserving its key. A match needs a unique occurrence
on each side, the same operator and the same local end or radial direction.
`position_changed` marks a unique correspondence where the automatic
rule switched between mid-height and the local start. It carries no
motion claim. `ambiguous` marks duplicates. `unobserved` means no corresponding proposal is visible, which
can also result from skipping a subtree or reaching the output limit.
Unsupported loop values can prevent tracking. On a match, `cutterChanged`
compares the two end rectangles and `probeChanged` compares the boxes for
this end. Unchanged coordinates say nothing about untested inputs, facets
or material. Check material separately with both the reference boxes and
the corresponding boxes at the new input.

For a moving cut generated by a loop such as `for (ox=[-d,d])`, enable
a second matching rule explicitly.

```sh
usvm-openscad analyze part.scad --track-probes --track-signed-slots --inputs '{"d":[6,5,7]}'
```

Exact keys and counts stay in the report. With `trackSignedSlots` enabled
each match also states its `basis`. An `exact` match takes priority, even
when the loop order changes. A `signed_slot` match can bridge a changed
iterator value in one frame. Only a single named iterator over a direct
two-expression vector is eligible. Both coordinates must be finite,
nonzero and of opposite signs. For a unique eligible frame, `slot` records
the zero-based `frame` in the key, the source vector `index`, both
evaluated `values` and the alternative key's `occurrences` before filtering
and truncation.

The additional rule requires the same index and signs, exact surrounding
frames, the same cutter site, side and section, and one visible proposal
for that side at every input. Both keys must be unique in the full selected
tree. An exact key of another member of this series in the same tree,
even hidden, blocks the fallback. A duplicate or conflict makes the entire
fallback series `ambiguous`. Missing proposals and changes of section also
prevent fallback across the series. Only neighbours with a changed section
get `position_changed`, the rest stay `unobserved` unless matched exactly.
The result describes correspondence at
the sampled inputs. It does not imply a persistent physical feature.

### Inspecting the faces of a polyhedron

Use `--geometry '{"kind":"polyhedron_edges","identity":"csg6"}'` to search a finite
domain for inconsistent edges in one local polyhedron. The symbolic machine
checks the selected tree before transformations and Boolean operations.
Each face must contain at least three distinct vertices without repetitions.
The set of edges must be nonempty and each edge must occur twice in opposite
directions. With `index`, vertex identity is the original point index. With
`csg6`, equal coordinate triples merge after rounding each binary64 component
to six significant decimal digits (ties away from zero, OpenSCAD 2021.01 CSG precision).
The latter can expose precision loss. Neither mode checks vertex links,
self-intersections, outward orientation or the final solid.

The standalone query uses no renderer during symbolic search. A failing input
is replayed by exporting the original source to CSG with `$preview=false`.
Native replay checks the printed coordinates and face indices independently
and reports edge multiplicities. Replay requires one readable polyhedron and
rejects CSG containing strings. A different native serialization may leave
a candidate unconfirmed. Continuous domains and nesting under `all` are unsupported.

The standalone finite-domain query `--geometry '{"kind":"polyhedron_simple","identity":"csg6"}'`
checks one nonempty local triangle mesh for self-intersections before transforms
and Boolean operations. Each coordinate is rounded as in `csg6`, then read back as
binary64. Equal points are welded. Zero-area triangles, duplicate faces and
contacts beyond a shared vertex or a complete shared edge fail the query.
Open surfaces are allowed. Use the edge query separately to check closure
and relative winding. Faces with other arities are unsupported.

The JVM sweeps triangle bounding boxes, then uses exact integer predicates on
the resulting binary64 coordinates. On the JVM each mesh is limited to `--max-nodes`
vertices, faces and overlapping box pairs and 64 times that many sweep comparisons.
The symbolic search does not render. Replay uses the timeout and tests the original CSG export
independently and returns zero-based face indices for a defect. As with edge
checks, differences in printed precision can affect whether a defect is observed.

Use a finite-domain `polyhedron_planar` query to find a polygon whose
vertices do not lie in one plane. For example, on an input with a Boolean
parameter named `bend` run

```sh
"$cli" analyze panel.scad --inputs '{"bend":[false,true]}' \\
  --geometry '{"kind":"polyhedron_planar","identity":"csg6"}'
```

The JVM checks one local polyhedron in the selected CSG before transforms
and Boolean operations. It uses the same six-significant-digit CSG coordinates
as `polyhedron_simple`. Each face is scanned linearly using exact integer
cross and dot products on the resulting binary64 values. The first nonzero
direction and the first nonzero normal define a plane. A line or a single
point also lies in a plane. Use separate checks for degeneracy and closure.
Printing the CSG can both hide and introduce small departures from a plane.
Inspect the original arguments separately when this matters.

Native replay reads the original program's CSG with `$preview=false` and
reports all failing zero-based `faceIndices`, total `vertices` (including
coincident positions) and `faces`. Search and replay require a nonempty
face list, at least three distinct indices per face and no repeated index
within a face. The limits are 65,536 indices per face, one million points
and one million indices overall. The JVM additionally caps points and faces
at `--max-nodes` each and total indices at eight times that budget.
This standalone query cannot be nested under `all`.

`analyze part.scad --polyhedron-faces` reports the evaluated point coordinates and ordered face indices in `analysis.polyhedron.points` and `analysis.polyhedron.faces` before transforms, Boolean operations or triangulation. For example, inspect a named module at one finite input configuration:

```sh
"$cli" analyze parts.scad --module bracket --inputs '{"size":[5]}' --polyhedron-faces
```

A successful observation returns `observed` (exit 0). The query traverses the selected CSG subtree, including operands of a difference and background nodes, and requires exactly one occurrence of a `polyhedron`. Use a named module to isolate one operand. The supported primitive takes a list of finite 3D points and explicit faces with integer indices. Indices are zero-based in the primitive's local coordinates. Source assertions still run.

### Checking rendered geometry

The following property checks whether any material obstructs a rectangular passage in a 3D part. The same invocation accepts a project directory, library paths, or a named module via `--module`.

```sh
"$cli" analyze bushing.scad --inputs '{"hole":[4,8]}' \
  --geometry '{"kind":"disjoint_box","min":[-2,-2,0],"max":[2,2,10]}'
```

The symbolic engine represents the ordered CSG tree as a value of the finite-domain machine. Parameters, branches, module calls and loops can change both the dimensions and the structure of the tree. The interpreter shares identical nodes. At the property check it uses OpenSCAD's final render and caches the result for each distinct tree and property. A failing input is checked again by rendering the original source or its named library module. The report includes both the witness and the measured result.

| Query kind | Parameters and meaning |
| --- | --- |
| `empty`, `nonempty` | `dimension` of 2 or 3. Checks the rendered region or solid. |
| `bounds` | Expected lower and upper coordinates in `min` and `max`. Use `null` to ignore individual coordinates. `tolerance` is absolute in model units and defaults to zero. |
| `ascii_stl_nondegenerate` | Standalone finite-domain query with no parameters. Tests each triangle of the final OpenSCAD ASCII STL for zero area using exact arithmetic on the printed decimal coordinates. The symbolic engine caches native exports by CSG tree. Empty or invalid exports yield `unsupported` in symbolic search, `inconclusive` in native search or `unconfirmed` during candidate replay. |
| `volume` | Inclusive lower and upper limits in cubic model units. Measured from a closed oriented binary STL triangle mesh. |
| `genus` | `value` is the expected genus of one solid's exterior boundary, an integer from 0 to 2147483647. A handle or independent tunnel adds one. Sealed cavities are counted separately. |
| `intersects_box` | Positive-volume intersection of the model with the 3D box between `min` and `max`. A partial overlap passes. Face contact and an empty model fail. Use this to find a missing wall across a probe that extends beyond the wall. |
| `disjoint_box`, `contains_box` | 3D axis-aligned box given by positive side lengths between `min` and `max`. Tests whether the intersection or the uncovered part of the box has interior. Contact at a face, edge or point alone has zero volume. |
| `all` | Nonempty array `checks` of properties of the same dimension. Each measurement appears in the witness report. |

Pass `--geometry @property.json` for a compound check. The result describes OpenSCAD's faceted geometry at the model's `$fn`, `$fa` and `$fs`. The backend measures OpenSCAD's exported DXF coordinates for planar boundaries and by default uses CGAL Nef for 3D Booleans. Manifold uses the exported binary STL with float32 vertices, supports finite domains and measures geometry natively even in hybrid mode. For a single PolySet, OpenSCAD 2021.01 can require a binary STL intermediate with float32 vertices. Allow for export precision when choosing thresholds.

For example, `{"kind":"intersects_box","min":[-1,-1,-0.5],"max":[1,1,8]}` requires material somewhere along a 2 by 2 column. Failure shows a clear column through the specified height. A pass alone cannot establish minimum thickness or watertightness.

For CGAL box checks, the native kernel renders the model and validates each
probe for a nonempty solid. It can skip the Boolean if their Nef vertex bounds are
strictly separated along an axis after expanding both rounded intervals by
one binary64 step at each end. The intersection then has no interior and
subtracting the model leaves the entire probe. Touching or overlapping
bounds still require the native operation.

For 3D `empty` and `nonempty` checks, a marked bounded CGAL Nef volume
establishes nonempty interior even when the boundary is nonmanifold.
For example, two cubes sharing only one edge have material. The same
non-simple result with material remains unsupported for bounds, volume
and box probes. A successful interior check makes no claim about mesh validity.

Symbolic geometry includes 2D and 3D primitives, union, difference, intersection, hull, Minkowski sum, affine transforms, projection, offsets and extrusions. OpenSCAD 2021.01 resolves relative paths in geometry modules against the current translation unit. An `include` shares that directory and `use` starts a new unit. The 2026 profiles resolve the path relative to the file containing the closing parenthesis of the argument list.

For `import(use_a ? "a.dxf" : "b.dxf")`, the compiler captures both available files and the machine selects one on each execution path. A missing file stops analysis only if that branch is selected. The compiler snapshots regular files within the model or library directories and embeds their content in the machine IR under a SHA-256 digest. The total distinct asset content is limited to 16 MiB. Each kernel invocation renders the staged assets with the active fragment settings. In OpenSCAD 2021.01 the optional SVG `center` argument centers the path bounds. The default is false. The 2021.01 importer ignores `id` for SVG and `center` for STL. The 2026 profiles support SVG element selection by `id` and centering STL meshes. The old `layername` spelling maps to `layer` in 2021.01 and RC1. The development profile evaluates and ignores this removed argument.

For computed binary STL names such as `import(str("face_", i, ".stl"))`, use
`--geometry-engine ideal-csg --standard 2021.01 --backend CGAL` and repeat
`--stl-asset FILE` for each candidate (up to 256, within the shared 16 MiB
limit). Specify files from the command's working directory and add library
roots with `-I`. For each translation unit the compiler records the relative
path to each file and the same spelling with a leading `./`. Evaluation
uses exact matches in this table. Unlisted computed names remain in
`deferredImports`, even if a file with that name exists on disk.

The box classifier checks binary32 vertices and oriented triangles directly.
In additive groups with multiple assets, it can exclude distant computed
meshes by their vertex bounds after checking connectivity, orientation and
nondegeneracy. Before using a mesh interior or a Boolean operand it also
checks for self-intersections. For computed meshes `stlAssets` reports
`shellVerified` for this full check and `columns` for attempted ray tests,
including retries along another axis when separation is inconclusive.

For other computed filenames and source constructs outside the supported language profile, `--geometry-engine native` renders the original file separately for each finite configuration. This engine stops at the first failed geometric property and reports the number of configurations measured. An OpenSCAD evaluation error, including a source assertion, makes a native geometry run inconclusive. The symbolic engine also checks reachable source assertions.

The show-only modifier (`!`) selects the first marked instantiation in depth-first source order on each execution path. The geometry query applies to that subtree in its own coordinates. For example, `translate([10,0,0]) !cube(2);` selects a cube at the origin. All reachable source assertions still execute. A loop or a repeated module call can reach the same mark several times. If a path reaches two distinct marks, OpenSCAD issues a warning. Both engines retain the first mark, visiting a parent before its children.

The geometry kernel accepts specific warnings with a known fallback for the active profile. These include an ignored named argument, the priority of diameter over radius, unit scale for an undefined DXF extrusion scale in 2021.01, and the identity transform for certain invalid two-component translations on the development build. Other diagnostics, including missing assets or CGAL errors, can prevent a verdict even if OpenSCAD writes a file.

The symbolic backend accepts `--max-geometry-evaluations` (default 512 distinct observations). In native mode `--max-steps` limits the number of configurations. `--timeout` limits the complete enumeration after entry preparation. The reports distinguish `no_violation` on the specified finite domain (exit 0), a confirmed witness (1), invalid configuration (2), and incomplete analysis (3).

#### Continuous dimensions in a box query

Supply a real domain and use `--trig-mode interval` or `taylor` with the default symbolic geometry engine.

```sh
"$cli" analyze continuous-bushing.scad --module sleeve --trig-mode interval \
  --inputs '{"hole":{"real":[4,8]},"depth":[13]}' \
  --geometry '{"kind":"disjoint_box","min":[-1,-1,0],"max":[1,1,10]}'
```

The interpreter bounds the position of the entire 3D probe relative to each solid over the current parameter box. It supports `cube`, `cylinder`, three-coordinate `translate`, fixed quarter-turn `rotate`, `union`, `intersection` and ordered `difference` for `contains_box`, `disjoint_box`, `intersects_box` and their conjunction (`all`). For spatial probes, a scalar angle rotates about Z and a vector supplies up to three Euler angles in X, Y, Z order. Each angle must be a multiple of 90 degrees within ±4096 degrees. Explicit rotation axes (`v`) and variable angles are outside this profile. Cylinder bounds enclose the faceted polygon and require a fixed integer `$fn` from 3 to 256. For positive end radii (`r1` and `r2`, or `d1` and `d2`), the interpreter encloses the radius over the guarded probe height and tests the polygon edge normals. This also handles equal radii. A zero-radius apex remains outside this profile. The numeric profile limits dimensions, probe coordinates and accumulated translation to 4096 model units and leaves a guard band around facets. Contact, small features and operations outside the profile may leave a check unresolved. A passing box discharges all parameter values inside it. An undecided box can be subdivided or probed at concrete values. A witness is replayed on the original source. The continuous report counts analytic geometry queries in `geometryBoxChecks` and concrete kernel evaluations in `geometryEvaluations`. The separate witness replay appears under `replay`.

The cylinder check also tests separation along the probe's X and Y axes
using the extreme vertices of the two end rings. For example, a triangle
with radius 10 reaches Y = 5√3, so a wide probe starting at Y = 9 can
be excluded even when no single facet separates it from the triangle.

For 2021.01 with CGAL the probe classifier also handles a `minkowski`
sum of a direct cube and a direct faceted cylinder, in either order.
It adds the Z spans and tests the supporting lines of the rectangle and
the regular polygon. For a taper, the smaller and larger end radii give
inner and outer prisms. The compact path requires a fixed integer `$fn`
from 3 to 256, positive dimensions, sufficient facet length, unit
distortion and a combined coordinate budget of 256 model units. A guard
of 5/128 model units leaves uncertain contacts open.

In the same profile, probe checks recognize an empty cylinder with
nonpositive height and positive radii, or positive height and a single
exactly zero `r` or `d`. This does not apply to a Minkowski operand.
The interval classifier tightens cap guards on compact cubes and cylinders
within 64 model units under up to 16 translations and Boolean operations.
It allows 0.0005 units per translation and per cap. Other transforms
discard this tighter enclosure. For a `disjoint_box` query on a tree with
subtraction and no extrusion, up to 32 additional traversals can cover
the probe with adjacent closed Z intervals, subject to the node budget.
Every interval has to be outside for every parameter value. An unresolved
slice leaves the proof incomplete.

For `contains_box` on a union of two cubes, each optionally translated
once, the interpreter can split the probe inside their overlap. It tries
up to eight cuts per axis within the remaining traversal budget. Both
closed parts must be covered, including the cut. If this fails the usual
refinement or native fallback applies.

When a continuous search checks a concrete input, a terminal `contains_box`
or `disjoint_box` contract can be refuted by proving the opposite relation
on a whole positive-volume strip of the probe. Up to six strips are tried
from 1/16 to 1/4 of the corresponding axis length inwards from each face.
For `intersects_box`, a single fully covered strip proves positive overlap,
including on a parameter interval. When the six strips miss a thin wall,
the interpreter can also try the middle quarter between adjacent coordinates
from the probe limits, translated cube faces and cylinder caps under Boolean
operations. At most 16 coordinates per axis are retained. These boundaries
only suggest a location. For a short web that misses all six face strips,
the interpreter can combine undecided strips from different axes into up to
64 interior boxes within the same traversal budget. The entire CSG must
cover a strip or box of positive volume uniformly over the parameter
interval. Additional strips are skipped
for extrusion sections and when traversal budget runs out. Failure to find
a covered strip leaves overlap undecided. An unresolved concrete point uses the full native
kernel. `geometryPointDecisions` counts distinct terminal point checks
resolved without a new geometry observation. Source replay is still
required before reporting a violation.

For `sphere` with a fixed integer `$fn` from 3 to 64 and radius above
`$fn/32`, spatial probes use the actual latitude caps and supporting planes
of the faceted OpenSCAD 2021.01 solid. Radius plus accumulated translation
must fit within 64 model units. A box strictly inside all planes is
contained, and a separating face certifies disjointness. A guard of
3/128 model units on each plane leaves contact and ambiguous cases open.
Absence of a separating face alone cannot certify an intersection.

For a single `square` under a straight `linear_extrude` with explicit
height, both edge lengths and the height may vary continuously. The
classifier compares the probe to all six attained planes with a guard
around each face. Independent centering of the square and extrusion is
supported. This path requires no native section measurement. Omit
`twist`, `scale`, `slices` and `convexity` even for neutral values to use
this classifier. Probes within 0.0083125 model units of a face may be
inconclusive even for a fixed rectangle, before further translation guards.

The same bounds and probe checks cover a rectangular frame expressed as
`linear_extrude(height=h) difference() { square(outer,center=true); square(inner,center=true); }`.
The opening must remain strictly inside the outer section with at least
0.03125 units of wall after the numerical guards. The six attained outer
planes suffice for bounds. Probe checks also classify the opening.

For a single embedded DXF import with default coordinates, the backend
can classify a whole XY probe using crossing parity on a closed chain of
3–1024 ordered LINE entities (layer 0, tags 8/10/11/20/21). This limited
ASCII subset accepts at most three decimal places and coordinates within
±512. It checks grid separation, nonadjacent edges and the clearance for
polygon cleanup. Probe rectangles near an edge or drawings outside this
subset use the fixed section path in continuous mode or full-tree evaluation
in hybrid mode.

A second restricted reader accepts ASCII AC1015 drawings with LINE, ARC
and CIRCLE entities in the supported layer-0 record layout. It reconstructs
closed loops from endpoints snapped on the OpenSCAD 2021.01 grid. Multiple
loops, including holes, use even-odd parity. The fragment settings must be
explicit in the IR, with `$fa=12`, `$fs=2` and either integer `$fn` from
3 to 256 or `$fn=0` for radii up to 1.5. The reader refuses ambiguous grid
rounding, segment counts near a rounding boundary, touching or intersecting
loops, unsupported DXF records and more than 1024 generated edges.
The cache separates drawings by fragment count.

For other straight extrusions of a fixed planar profile, height may vary over a real interval. This profile requires positive height above the vertex guard, zero twist, unit scale and one slice. OpenSCAD measures the bounded nonempty cross-section on an auxiliary extrusion of height 2. USVM caches the XY classification and combines it with the Z bounds for the entire height interval, including centered extrusions. `geometrySectionEvaluations` is the subset of `geometryEvaluations` spent on fixed-section measurements. Both kinds of evaluation consume the native geometry budget.

#### Attained coordinate bounds on a continuous domain

For a group under a shared translation the analyzer checks gaps between
children in local coordinates before shifting the group's extrema. An
uncertain offset then widens the outer bounds once. The entire transform
chain still contributes to the coordinate and depth limits.

Use a three-dimensional `bounds` contract, setting coordinates that you wish to omit to `null`. For example, this query checks the left face, top and bottom of `cube([width, 4, 12]);` for every width between 1 and 3. Declare `width = 1;` at file scope in `part.scad`.

```sh
"$cli" analyze part.scad --trig-mode interval --inputs '{"width":{"real":[1,3]}}' \
  --geometry '{"kind":"bounds","min":[0,null,0],"max":[null,null,12],"tolerance":0.001}'
```

The analysis encloses the lowest and highest **attained** coordinates of a nonempty solid. It supports X, Y and Z for cubes and bounded translations, including copies with a continuously varying separation. To certify a union, the interpreter first looks for a common axis separating all component envelopes. Otherwise each pair must have a strictly positive gap on some axis throughout the parameter box. Different pairs may use different axes. Nested unions share a budget of 4096 such pair checks per requested coordinate. Contact or an exhausted budget leaves this proof inconclusive. Fixed-facet cylinders and spheres and straight rectangular extrusions
support all three axes under the same limits as hybrid mode below.
These solids also support the fixed quarter turns described for probes.
A reversed axis exchanges the two attained ends and negates both coordinates.
Translations and rotations share a limit of eight nested transforms.
Supported solids of revolution have analytical bounds along Z. For a full revolution, it propagates guaranteed material and possible material through a supported planar profile. This includes rectangles, axis-aligned transforms, Boolean clipping, convex hull and matched inward/outward offsets on a rectangular profile. Guards on coordinates, feature sizes and rounding limit which shapes admit a proof. A coarse enclosure that overlaps the tolerance can leave the search inconclusive.

A full revolution also supports a single ordered trapezoid supplied directly as a four-vertex `polygon`. One side lies on the axis, both horizontal edges have positive radial width, and their axial levels are constant on the OpenSCAD 2021.01 planar grid. The widths may vary continuously. This proof requires a fixed integer `$fn` from 3 to 256 and enough clearance for the vertices to survive native contour cleanup. The same proof can follow grid-preserving translations, positive integer scales and zero-radius offsets while checking feature clearance at each operation. It handles a difference with a provably empty square mask and an intersection with an exact rectangular window whose right edge stays inside the common radial width of the trapezoid. The final profile must meet the axis.

Another transfer handles two copies of an axial trapezoid enlarged by the same positive integer factor about opposite ends of its sloped edge. The union of the trimmed copies is intersected with the source trapezoid before the convex hull is taken. The lower copy has an empty rectangular subtraction. The upper copy has a rectangular side notch ending at the lower axial level. The checker verifies the shared profile and scale centres, grid alignment, clearance at both caps, and the ordering of the sloped edges after native rounding. These conditions let it establish the attained Z bounds of the full revolution over a range of upper radii.

The trimmed copies can also have a matched pair of inward and outward round offsets on the upper copy and a reflected rectangular notch on the lower copy. The transfer bounds how far a notch edge can turn as OpenSCAD 2021.01 cleans the planar union and its intersection with the source. It checks clearance near the rotation axis at both ends. A narrow notch or excessive accumulated error leaves the bounds unresolved. The supported opening has a constant grid-aligned radius and 8 to 32 facets on the outward offset.

`geometryBoundsChecks` counts analytical evaluations by axis, `pointsChecked` counts concrete parameter probes, and `geometryEvaluations` counts native geometry evaluations during the search. A confirmed witness has a separate native replay on the original program. A region that passes the bounds check covers its full parameter interval.

When attained Z bounds remain unresolved, a concrete probe in a continuous search can also use an outer box around the selected geometry. For example, the box of a 3D Minkowski sum can exclude the requested top plane. The interpreter records `candidateBasis: "outer_geometry_bounds"` for such a root postcondition candidate. The source CLI checks the original OpenSCAD model before reporting `confirmed`. A box that reaches the plane leaves the attained bound unresolved.

### Counting exterior handles

Check a blind bore without specifying a probe or choosing an axis.

```sh
usvm-openscad analyze bushing.scad --inputs '{"depth":[10.5,12]}' \
  --geometry '{"kind":"genus","value":0}'
```

For a model or module on finite inputs, `symbolic` measures each distinct
CSG result and replays a violation on the original source. `native` checks
the source directly. Both inspect the rendered binary STL boundary. They
check oriented edge incidence, vertex links, triangle intersections and
shell nesting using the exported coordinates. The observation reports
`vertices`, `edges`, `faces`, `euler` and `genus` for the exterior only,
plus the number of `cavities`. Genus is (2 − Euler characteristic) / 2.
A mug handle counts even when no hole was drilled. Genus alone cannot
distinguish the location or dimensions of a channel.

Empty, disconnected, nonmanifold and ambiguous boundaries do not establish
a genus violation. They stop symbolic search as unsupported, native search
as inconclusive, or leave a candidate unconfirmed. Facet resolution and
binary32 STL rounding can change topology. A failed or ambiguous shell
check cannot certify the original solid.

### Checking ideal spatial geometry

For a single finite configuration (including an unmodified model with no
overrides), use `--geometry-engine ideal-csg` with a 2D or 3D `empty`, `nonempty`,
`contains_box`, `intersects_box` or `disjoint_box` query. For example,
save `difference(){cube(8); translate([6,0,0]) cube(10);}`
as `stock.scad` and run

```sh
usvm-openscad analyze stock.scad --inputs '{}' --geometry-engine ideal-csg \
  --geometry '{"kind":"nonempty","dimension":3}'
```

The finite result is in `analysis.idealCsg`. A failed assertion, unsupported
tree or missing proof leaves the question open. No replay or mesh is requested.

For coverage use `--geometry-engine ideal-csg --trig-mode interval` with one or two real parameters,
singleton finite parameters and a model or module. This mode checks the CSG
tree returned by the program before native meshing. The ordinary symbolic
engine retains its checks for degenerate facets. Taylor mode and external
trigonometric checks are unavailable for the internal rotation enclosures.

```sh
# cut.scad contains the following model
# d = 0;
# difference() { cube(4,center=true); cylinder(h=d,r=1,$fn=16); }
usvm-openscad analyze cut.scad --inputs '{"d":{"real":[-0.01,0.01]}}' \
  --geometry-engine ideal-csg --trig-mode interval \
  --geometry '{"kind":"contains_box","min":[-0.1,-0.1,1],"max":[0.1,0.1,1.2]}'
```

Two continuous inputs describe a Cartesian product. In this example the
solid contains the probe box exactly when `x >= 2` and `y >= 4`.

```sh
# plate.scad contains x=1; y=3; cube([x,y,2]);
usvm-openscad analyze plate.scad --inputs '{"x":{"real":[1,3]},"y":{"real":[3,5]}}' \
  --geometry-engine ideal-csg --trig-mode interval \
  --geometry '{"kind":"contains_box","min":[0.25,0.5,0.5],"max":[2,4,1.5]}'
```

The result is `ideal_mixed`. Each leaf records both input intervals and
the relation proved on that region. A guard or contact may suggest a cut along one
axis. Otherwise the machine bisects the axis with the largest remaining
fraction of its initial width. Every child starts a fresh execution.
A cut at `t` places `t` on the left and begins the right interval at the
next greater binary64 value. The external solver checks and `ideal-csg-z`
currently require a single real parameter.

### Checking unresolved geometry during interval coverage

By default `--ideal-solver` runs after the interval traversal. Add
`--ideal-solver-early` with cvc5, Z3 or dReal to check an unresolved box
as soon as a single execution path supplies its CSG tree. For example,
put `module part(x) { if (x < 1.5) square(1); else square([3-x,1]); }`
in `part.scad` and run

```sh
usvm-openscad analyze part.scad --module part --inputs '{"x":{"real":[1,2]}}' \
  --geometry-engine ideal-csg --trig-mode interval --interval-max-boxes 1 \
  --geometry '{"kind":"disjoint_box","min":[1.25,0.25],"max":[2.25,0.75]}' \
  --ideal-solver z3 --ideal-solver-early --ideal-solver-timing
```

On a direct comparison between the input and a constant the machine can
re-execute guarded spans before the next coverage box. The upper bound
of the left span for `x < 1.5` is the binary64 predecessor of 1.5. Each
span must independently return a single tree. Other unresolved expressions
can still require normal subdivision. Only an undetermined probe needs
a solver call. If encoding fails the interval walk continues.

Auxiliary executions to isolate paths or recover trigonometric expressions
count in `solverBoxChecks`, separately from the coverage limit. They share
the total step and node limits with ordinary coverage and point replays.
The early search allows up to 32 auxiliary executions and 16 region
attempts. A shared five-second window starts at the first attempt.
The machine checks the remaining time before starting a recording, a
query or a replay. An execution already in progress can finish later
within the CLI timeout and step limit. The first confirmed witness ends
solver search. Coverage continues while
the remaining budget permits. With a tight step limit a replay can leave
more boxes unresolved. Always check `idealCoverage` separately from
`idealSolver.witness`. Neither a local UNSAT nor a point confirms a whole box.

In early mode `analysis.idealSolver.timing` is `early`, and each entry of
`regions` includes the guarded `domain` and the one-based coverage
`boxIndex`. A search without a confirmed violation reports `unknown`.
Use `--ideal-solver-timing` with either schedule to measure elapsed JVM
time from the start of interval analysis to the first KSMT check
(`firstQueryMillis`, `boxesAtFirstQuery`) and a confirmed ideal replay
(`witnessMillis`, `boxesAtWitness`, `stepsAtWitness`). Unreached events
have no timing fields. Native OpenSCAD confirmation is a separate operation.
The optional machine IR flags are `idealSolverEarly` and `idealSolverTiming`.

### Querying a continuous box through KSMT and dReal

Add `--ideal-solver dreal` to seek a violation of a box property.
Set `USVM_DREAL` to an executable path or put `dreal` on PATH.
The optional `--dreal-precision` defaults to `1e-6`.

```sh
# height.scad contains module part(x) { cube([2, 2, x*x]); }
usvm-openscad analyze height.scad --module part --inputs '{"x":{"real":[1,2]}}' \
  --geometry-engine ideal-csg --trig-mode interval --interval-max-boxes 1 \
  --ideal-solver dreal --geometry '{"kind":"disjoint_box","min":[0.25,0.25,2],"max":[1,1,2.5]}'
```

The box query supports positive cubes or squares, centering, translations,
multiple roots and nested `union`, `intersection` and `difference`. Coordinates
can include the parameter, its square, representable affine terms and recorded
scalar operations. The encoder checks for positive area or volume inside
the probe. Contact alone does not count. For `contains_box` it looks for
an uncovered region, including in the space between operands of a union.
Known bounds on the real coordinates allow it to discard irrelevant faces.
Unsupported shapes and lost dependencies stop encoding of the entire tree.

The encoder admits up to 4096 nodes and depth 48 (root at depth zero).
Expansion stops at 512 regions, 8192 face copies in conjunction products
or 2048 face comparisons. Exceeding a limit returns `unsupported` for
that tree. No partial formula is submitted.

In the default schedule the first choice is a single tree for the whole
input interval. If execution requires subdivision, USVM reuses the spans
where coverage found one execution path. Each such tree is rebuilt and
queried with the exact bounds of its own span. The first confirmed witness
stops the search. `analysis.idealSolver.regionsAvailable` counts eligible
spans and `regions` holds the attempted queries with their `domain`.
The searches share a five-second budget and the remaining execution steps.
Without a confirmed witness the aggregate result is `unknown`, even if
every local query is UNSAT. Adjacent binary64 spans can leave gaps over
the reals. The original coverage result remains independent.

The reported interval is a candidate for the delta-weakened real formula.
USVM intersects it with the input domain and re-executes the program at the
midpoint. Only a violated ideal CSG observation supplies `idealSolver.witness`.
This point is counted in `pointsChecked`. A five-second solver budget includes
independent confirmation of a negative dReal answer with Z3 on the original
KSMT terms. A disagreement or unavailable solver gives `unknown`.
The real formula omits intermediate binary64 rounding. For a completed run
the solver report leaves `idealCoverage` and the coverage exit code unchanged.
The overall `--timeout` includes the solver and may interrupt the machine
before it returns either report. The example can return a verified violating
point alongside incomplete coverage.

The standalone build includes the source of [ksmt-dreal](vendor/ksmt-dreal/README.md).
Use `-PksmtDrealJar=/absolute/path/to/ksmt-dreal-0.6.7.jar` to build with the
module from a separate KSMT checkout. Set `USVM_TEST_DREAL` to run the native
integration test with the installed CLI.

### Checking real formulas through KSMT with cvc5 or Z3

Both solvers are opt-in. Put the chosen executable on PATH or set
`USVM_CVC5` or `USVM_Z3` to its path. Use a standalone Z3 that supports
`smt.arith.nl.transcendental` (tested with Z3 5.3.2). The JNI dependency
used for ordinary Z3 queries in USVM stays unchanged. cvc5 1.4.0 accepts
`QF_NRAT` with `real.pi`. Neither binary is bundled.

```sh
# angle.scad contains module part(a) { translate([sin(a),0]) square(1); }
usvm-openscad analyze angle.scad --module part --inputs '{"a":{"real":[0,180]}}' \
  --geometry-engine ideal-csg --trig-mode interval --interval-max-boxes 1 \
  --ideal-solver cvc5 --geometry '{"kind":"disjoint_box","min":[1.5,0.25],"max":[2.5,0.75]}'

# bounds.scad contains function ok(a) = sin(a) <= 1;
usvm-openscad analyze bounds.scad --contract ok --inputs '{"a":{"real":[-180,180]}}' \
  --trig-mode taylor --taylor-terms 3 --trig-check z3
```

* Scalar `--trig-check` works in interval and Taylor modes. Each query
  quantifies over a radian interval with exact binary64 endpoints scaled by
  π/180 for degrees. Tangent checks both signs of the cosine and rejects
  potential poles. Certifying individual enclosures may still leave a sum
  of dependent terms unresolved.
* `--ideal-solver` checks an ideal CSG box property over one continuous
  input with `--trig-mode interval`. It accepts the dReal fragment above
  plus sine and cosine of a parameter transformed by up to 16 scalar steps,
  sums and differences of waves, and operations with constants (up to 32
  nodes). Nested waves, tangent in geometry and arbitrary rotations are
  outside this fragment. Additional executions after coverage record these
  expressions and the operands of sums of dependent offsets. Each execution
  consumes steps and increments `metrics.solverBoxChecks`.

For a single tree or a region, `status` and `domainStatus` preserve the initial
degree query's result. `rawDomainStatus` records the response before KSMT
applies its trust policy. A transcendental SAT from Z3 becomes UNKNOWN.
USVM may request one rational candidate using `get-value`. After a timeout
or explicit UNKNOWN, if every input occurrence is inside `sin(a)` or
`cos(a)`, it can retry with a single radian variable and exact bounds.
The radian model is converted to degrees only for replay. Without a model
the machine can ask separate equalities at the midpoint and endpoints.
The budget is five seconds total, up to two for the domain query, one
for its model, 600 ms per radian query and 500 ms per equality.

`candidateSource` identifies `model`, `radian_model` or `equality`.
`radianStatus` and `pointStatus` are separate from the domain result.
A `witness` requires an in-domain point and a violated `observation` on
the original ideal program. The example can yield a witness alongside
`budget_exhausted` for the interval coverage. No mesh or external render
is needed. UNSAT applies only to the real formula, which omits intermediate
binary64 rounding. All solver answers leave `idealCoverage` unchanged.

Standalone builds include [the KSMT sources](vendor/ksmt-real-smtlib/README.md).
To test a separate KSMT build containing both adapters, pass
`-PksmtRealSmtlibJar=/absolute/path/to/ksmt-real-smtlib-0.6.7.jar` to Gradle.
This option and `-PksmtDrealJar` can be used together.

### Checking symbolic angles through KSMT and MathSAT 5

Set `USVM_MATHSAT` to a MathSAT 5 executable or put `mathsat` on PATH. The
[adapter](vendor/ksmt-mathsat/README.md) uses SMT-LIB over stdin. The binary
is a separate dependency under the MathSAT research and evaluation license.
Use `-PksmtMathSatJar=/absolute/path/to/ksmt-mathsat-0.5.26.jar` to build
against a local KSMT module. Set `USVM_TEST_MATHSAT` for native CLI tests.

* For continuous assertions, `--trig-check mathsat` checks each interval
  or Taylor enclosure. It quantifies over the corresponding radian interval
  with exact rational endpoints scaled by π/180 for degrees. The query uses
  `sin` and `pi`, represents cos(t) as sin(π/2 − t), and tests both signs
  of the denominator for tangent. A pole prevents certification. As with
  the other oracles, only UNSAT certifies the real enclosure. See
  `analysis.theoryUnknownReasons` for counts by diagnostic, including timeouts.
* For ideal CSG box properties, use `--ideal-solver mathsat`. The solver
  checks existence of a violation over the original real parameter domain.
  The same box primitives as for dReal are available, with additional
  support for sine and cosine of a parameter transformed by up to 16 scalar
  operations. The waves may be added, subtracted and transformed by constants
  (up to 32 expression nodes). Nested trigonometry, tangent in the geometry
  formula and arbitrary rotations are outside this fragment.

```sh
# angle.scad contains module part(a) { translate([sin(a),0]) square(1); }
usvm-openscad analyze angle.scad --module part --inputs '{"a":{"real":[0,180]}}' \
  --geometry-engine ideal-csg --trig-mode interval --ideal-solver mathsat \
  --geometry '{"kind":"disjoint_box","min":[1.5,0.25],"max":[2.5,0.75]}'
```

The additional interval execution records trigonometric expressions after
the coverage pass. It consumes the remaining step budget and is counted by
`solverBoxChecks` and traced as `solver_box`. The original coverage and exit
code retain their meaning. The overall `--timeout` includes this work.

`analysis.idealSolver.domainStatus` records the initial two-second query.
MathSAT 5.6.20 cannot extract transcendental models. After SAT the adapter
checks point equalities and narrows the parameter interval using satisfiable
subqueries. After a domain timeout it tries one independent equality at the
midpoint. Other errors yield unknown. Each subquery gets up to 400 ms with
a total budget of five seconds and 24 checks including the domain query.
A satisfiable equality establishes existence for the real formula, recorded
in `status`. A `witness` additionally requires a violated observation on the
original program at the same point. Neither a real answer nor an individual
point classifies the full binary64 domain.

### Supported ideal CSG queries

* For a planar model, `{"kind":"nonempty","dimension":2}` asks for
  positive area. A two-axis `witnessBox` proves the claim and refutes
  `empty`. Use two coordinates per endpoint for a planar probe, e.g.
  `{"kind":"contains_box","min":[1,2],"max":[2,4]}`. Each observation
  includes `dimension: 2`. Both finite inputs and real intervals use
  the returned profile directly, without extrusion or rendering.
  Supported interiors include squares, inscribed regions of faceted
  circles, fixed single polygons with a verified fan, and the embedded
  SVG subset described below. Boolean operations and planar transforms
  use the same inclusion and exclusion rules as solids. Four strips,
  four corner rectangles and up to five further rectangles near the
  midpoints of one or both axes can establish partial overlap. Contact alone
  never proves positive area. A dimension mismatch is inconclusive.
* For a positive-area probe the final planar pass can compare a moving
  rectangle's sides with the open interior of the probe. It follows
  translations, nonzero fixed axis scales, quarter turns and reflections
  with a normal along one axis. A shared sequence of rounded scalar
  operations can preserve the correlation between position and size.
  The search can isolate entire input ranges where either edge coincides
  with a probe boundary. Each range still needs a proof through the
  Boolean tree. A strict result at a corner proves a neighbourhood
  of positive area even if no binary64 coordinate fits in the sliver.
  Profile checks inside an extrusion keep their strict planar margins.
* `{"kind":"genus","value":2}` checks a straight, positive-height
  `linear_extrude` of a rectangular plate with rectangular or circular
  cuts. For example, move a centered square cut of side 2 at [x,5] across
  x in [3,7] inside a 20 by 10 plate with a fixed circular cut of radius
  1 at [15,5] and `$fn=16`. Each cutter must have positive size throughout,
  a circle needs a fixed integer `$fn` from 3 to 256, and the enclosing
  rectangles must remain strictly inside the plate and pairwise separated.
  The interpreter counts these holes without rendering. Contact, overlapping
  enclosures and unsupported profiles may leave the result unresolved.
* On axis-aligned trees of `square` or `cube`, translations, unions,
  intersections and differences, the box queries first try a pair of
  rectangular covers. One contains only guaranteed material and the
  other encloses all possible material. The machine uses exact face
  arithmetic on the binary64 input bounds. It can prove coverage
  across a shared face, even when no single operand covers the probe.
  A gap one binary64 step wide can refute containment. For example,
  `cube(1); translate([1,0,0]) cube(1);` contains the box from
  `[0.75,0.25,0.25]` to `[1.25,0.75,0.75]`. Moving the second cube to
  `[1.0000000000000002,0,0]` leaves a gap. For positive-area and positive-volume
  probes the inner cover can fill the entire open interior up to its
  boundary. Contact with the outer cover alone has zero area or volume.
  A moving dimension under fixed translations can suggest cuts at both
  probe faces. Every resulting interval must pass the full tree check.
  Profile checks still require a neighbourhood of the closed probe.
  This proof assumes regularized Boolean operations
  before meshing. Unsupported operators, excessive fragmentation and
  inconclusive covers fall back to the general ideal checks.
* For a 3D probe against an untransformed `cube`, the ideal classifier
  can settle exact face contact on all three axes, including centered
  cubes. This also works inside an intersection when every other operand
  strictly contains the whole probe. For example, `cube([4,4,h])` covers
  the box from `[1,1,2]` to `[2,2,3]` at `h=3`. At `h=2` the shared face
  has no volume, so `disjoint_box` passes and `intersects_box` fails.
  A dimension supplied directly by a real input can guide subdivision
  at the last binary64 value on the left. Both children are checked
  independently. The rule applies only to the original positive-volume
  probe and supplies no interior witness on the contact face. On simple
  trees the earlier vertex guard can still stop analysis if a cube
  dimension can be at most 1/32 model unit.
* The general classifier for `contains_box`, `intersects_box` and `disjoint_box`
  on cubes, faceted cylinders, translations, rotations, unions, differences
  and intersections retains conservative spatial margins. A fully covered positive-volume
  strip inside the probe proves `intersects_box` and refutes `disjoint_box`.
  A strictly exterior face strip refutes `contains_box`. If the classifier cannot
  prove overlap or separation, the ideal result remains undetermined. A positive-radius
  cylinder with nonpositive height is empty. If its height can vanish or
  become very small, strict Z separation from its entire possible extent
  still excludes it. This gives no assurance about native mesh validity.
* If a cube's height and translation depend on the same input, the ideal
  volume proof can compare its translated Z faces directly with the probe.
  For example, `translate([0,0,t/2]) cube([4,4,t],center=true);` has a
  stationary bottom for positive `t`. The proof combines affine forms with
  their rounding errors through translations and rotations about Z. It
  discards this relation at other transforms. Both other axes and the
  surrounding Boolean operations still have to pass. To preserve the
  original search order, the affine proof uses only visits left after
  the ordinary volume search or the guarded checks on simple trees.
* A final pass can settle exact Z contact for the open interior of the
  original positive-volume probe. For a translated cube it checks both
  faces over the input interval, preserving the shared rounded expression
  for height and shifts. For a hull of upright cylinders it can prove
  separation if both ends of every cylinder stay on the same side of
  the probe, including its boundary plane. For example, a hull entirely
  above the probe that just touches its top removes no volume from it
  in a difference. For a straight unscaled `linear_extrude` the same
  axial test uses exact centering and fixed translations. A supported
  height expression with at most one rounding can guide splits where
  the cap crosses either face. Only strict face tests can witness a
  thin overlap or gap between consecutive binary64 coordinates.
  The proof follows all required operands in Boolean
  order and keeps strict XY tests. It uses only the remaining traversal
  budget. Face neighbourhoods, support points for hull containment and
  point witnesses in Minkowski sums still require strict clearance.
* A straight, unscaled extrusion of one fixed strictly convex polygon
  has an extra test for moving oblique faces. The proof follows fixed
  nonzero axis scales, signed quarter turns and translations back to
  the profile. Exact edge determinants retain the denominators of the
  inverse scales. Moving translations keep the binary64 instructions
  from the source. A shared monotone expression can suggest splits
  on either side of a crossing. Each subinterval still needs a proof
  through the complete CSG tree, including the axial extent. A strict
  result at a probe corner certifies a positive-volume neighbourhood
  even where no binary64 strip fits. Contact alone supplies no such
  witness. Unverified shapes and motions retain the interval checks.
* A short edge on a straight cylinder can trigger the volume proof even
  on these simple trees. For an explicit `r` or `d`, integer `$fn` from
  3 to 256, radius at least 0.001 and height above 1/32, this avoids the
  native minimum edge length check in `ideal-csg`. The volume proof
  tests the supporting planes of the regular polygon using outward
  intervals for each normal and the apothem. Each tested plane costs one
  traversal unit. The `symbolic` engine keeps its native facet guard.
* For these cylinders with `$fn` divisible by four, an additional proof
  checks the two facets meeting at an axis vertex. It follows fixed
  translations, quarter turns and nonzero axis scales. Within the verified
  sector, exact integer comparisons with a Chebyshev root distinguish
  contact from penetration. A monotone radius or diameter can suggest
  splits at both ends of a contact plateau, with each source operation
  rounded separately. Every resulting interval is checked afresh. Strict
  tests through the entire CSG tree at corners and face centres can
  certify a positive-volume neighbourhood. Touching alone cannot.
* On trees with additional operators the same three box queries use the
  volume proof below. Every required inclusion or exclusion must hold for
  the entire parameter interval. If the whole box cannot be classified,
  the checker tries six face strips and eight small corner boxes, then up
  to 19 more boxes near the midpoints of one or more axes. A strictly
  exterior sub-box refutes containment. A strictly interior one proves
  intersection and refutes disjointness. A failed search is inconclusive.
  For straight extrusions of a fixed polygon, an edge separates the probe
  only if all other vertices lie strictly on the opposite side of its line.
* For solids built from cubes, spheres, cylinders, cones and supported
  extrusions and hulls, `nonempty` can be
  established by a `witnessBox` with strict positive width on each axis.
  The same box refutes `empty`. The search tries cells between envelope
  faces on small trees and locations derived from positive primitive
  occurrences. It checks the entire box against the returned tree with
  outward interval arithmetic, including every necessary exclusion in
  a difference. One box must work for all inputs of the current interval.
  A search miss never establishes emptiness.
* For the same contracts, `emptyProof` records an independent sufficient
  condition for emptiness. `empty_groups` requires a selected tree of empty
  unions, optionally under supported transforms. An absent tree (for
  example, a library with only declarations), a mismatched dimension and a lone
  background object are inconclusive. `empty_operands` starts from a
  provably empty 3D primitive. A difference with empty stock is empty,
  as is an intersection with any empty member. A union, convex hull or
  Minkowski sum requires all participating operands to be empty.
  A proof satisfies `empty` and violates `nonempty`. It concerns only the
  evaluated path and says nothing about whether empty output was intended.
* The proof pulls boxes back through translations, Euler rotations, diagonal
  scales, diagonal affine matrices and reflections with an explicit nonzero
  normal. In 3D a scalar angle may also specify a fixed, nonzero axis
  parallel to a coordinate axis. Its direction determines the sign of
  the angle. Upper triangular affine transforms use back substitution,
  with each diagonal interval excluding zero. Other 3D affine matrices
  use an outward enclosure of the inverse after removing the translation.
  The determinant interval must exclude zero. With a fixed zero scale factor only the forward enclosure is
  available. A probe strictly separated from that enclosure is outside.
  The collapse itself certifies neither volume nor emptiness. Cones interpolate their
  two radii between the cap planes. Inscribed regions account for faceting.
  A definitely empty primitive retains its position in a Boolean operation.
  Undefined dimensions cannot establish that a cutter is empty.
* For box probes, a Minkowski sum of a box and a straight cylinder or
  sphere can certify both material and free space in a rounded corner.
  Both operands must have positive dimensions. The rounding solid needs
  a fixed even `$fn` in [4,256] and a radius of at least 0.001 throughout
  the input interval. Each operand may be translated or rotated by Euler
  quarter turns. The checker projects the probe onto the box along each
  axis and tests the remaining displacement against the actual facet
  planes. A sphere uses latitude rings offset by half a step. Its rounding
  can differ from that of a cylinder even at identical radius and `$fn`.
  When the last translation of the box uses the same direct real input
  as the radius `r`, the checker can divide the face distances by that
  radius before testing the facet planes. In particular, a moving face
  at `L + r` contributes `1 + (L - x) / r`. Independent inputs with
  equal bounds and computed expressions keep their interval enclosures.
  The axial test of a cylinder keeps the original length units.
  For rounded sums, after the usual probes the search also tries
  corner boxes measuring 1/4096 of the probe along each axis. They
  must retain positive volume and fit within the traversal budget.
  If this optional pass runs out of visits the box stays undecided
  and can still be subdivided.
  When `$fn` is a multiple of eight the checker can also locate an
  exact diagonal transition between consecutive binary64 radii. Two
  lower box faces must advance by the same radius input. The probe
  must lie before both faces, with its third coordinate strictly in
  the stock after subtracting the kernel centre. For a cylinder this
  third direction must be axial. The farthest corner controls coverage,
  the nearest one controls overlap. If the two active displacements
  there are equal to `r-t` for a fixed `0 < t < r`, their diagonal
  length is compared to `r` for a cylinder and `r*cos(pi/$fn)` for a
  sphere using integer arithmetic. This test applies to the original
  probe against the sum alone or clipped by other operands proven to
  strictly contain the probe. Each suggested split requires a separate
  proof of the full tree on both sides.
  The proof relies on reflection symmetry along every axis. Other sums
  keep the existing sufficient inclusion test using interior points.
* A straight, unscaled extrusion can certify material inside a square,
  faceted disk or single polygon with a verified fan, including supported
  planar transforms and Boolean combinations. Inside a union, adjacent
  translated squares can jointly cover a probe even if the profile also
  has rounded ends. The checker tests the union in local coordinates
  before a shared transform. Only guaranteed rectangles count towards
  this interior proof. Exclusion still accounts for the entire profile,
  including curved parts and masks. A twisted sweep uses separate
  outer bounds for union members. Extruded text can be excluded by height
  even without glyph extents. A circle with a numeric diameter can also
  carry a single Boolean or undefined positional radius after named
  arguments. Projections supply only outer bounds. A hull contains its
  operands. For a polyhedron made of two
  strictly convex horizontal faces, a box between the two planes and
  strictly inside both projected faces is inside the hull.
* For `text` and its straight unscaled extrusion, the source frontend
  can prove material in a rectangular glyph of the default face. This
  requires the measured Darwin arm64 Nix build of OpenSCAD 2021.01 with
  CGAL. A separate Fontconfig check verifies the executable, libraries,
  configuration and selected Liberation Sans Regular face at index zero.
  It receives no model and performs no rendering. Registered project
  fonts, explicit font names, overrides or an unverified installation
  leave the glyphs opaque. The height exclusion still applies.
  The supported run has 1 to 256 printable ASCII characters, including a
  Latin letter, left-to-right English layout, unit spacing and size in
  [0.1, 256]. All three horizontal and four vertical alignments are
  supported. The machine uses advances, pair kerning and grid-fitted
  vertical extents of the whole run. It admits isolated rectangles in
  `I`, `l`, `-`, `.`, `_` and `|` only after checking the other glyphs'
  control boxes. A rectangle must contain the probe for every size
  before the surrounding Boolean tree can use it. It gives no exterior
  bound for the string. The observation records `fontSha256` when a
  glyph supplies an inclusion proof. To reproduce the bundled metrics,
  run `python3 tools/measure_font.py --font FILE --freetype LIB --harfbuzz LIB
  --output src/main/resources/org/usvm/openscad/liberation-sans.json --verify`
  from the module directory with the TTF and dylibs from the measured build.
* A nonpositive `offset(delta=...)` preserves the original outer
  envelope. For a straight extrusion of a rectangle, an inward miter
  leaves a provable core if the probe expanded by the largest inset
  fits strictly inside the original rectangle. An outward
  `offset(r=...)` retains that core and may extend beyond it. Its
  whole outer envelope is used for separation. A positive miter can
  extend beyond the original envelope by more
  than the specified distance. In that case no general XY bound is used.
* In the 2021.01 CGAL profile a structurally recognized embedded ASCII
  DXF drawing (layer 0 lines, arcs and circles) can accompany a proof
  about other geometry. Its planar shape is unknown. For an extrusion
  the height can still exclude a probe above or below both caps.
  The drawing cannot supply a witness or prove emptiness. Since a path
  can be open, this rule is disabled under intersections and in the
  first operand of a difference.
* The 2021.01 CGAL profile supports planar imports and straight extrusions
  of one SVG `polygon` or one `path` with closed subpaths, optionally in
  untransformed groups. Use `import("part.svg", center=true)` or omit centering.
  Without a `viewBox`, both dimensions must use millimetres. A whitespace-separated
  `viewBox` starting at zero with the same aspect ratio as the viewport
  admits matching units of `mm`, `px` (96 per inch) or unitless dimensions
  (72 per inch). The proof scales coordinates and reverses Y.
  The bounded XML reader takes ASCII input up to 64 KiB, 32 elements and 512
  segments across all subpaths. It accepts moves, lines and cubic curves
  (`M L C Z`, including lowercase). Polygon coordinates need separators.
  In path data a minus can start a new coordinate and a second decimal
  point can follow a fractional digit, as in `35.97.2`. Ambiguous forms
  such as `9+1`, `9..1`, `9e0.1` and `90E-1` leave the import unsupported.
  DTDs, references, transforms, open paths and unrecognized styles are
  unsupported. The importer fills closed paths even with `fill="none"`.
  Bounds on control points and endpoints enclose possible centering.
  Each enclosing loop toggles fill regardless of orientation. Signed ray
  crossings can use a cubic's chord only after strict separation from
  the control hull. Inconclusive separation leaves the probe undecided.
  A nonnegative `offset(delta=...)` preserves
  known interior points. The original bounds cannot exclude an expanded mask.
  Straight, unscaled SVG extrusions also support exact contact at the caps.
  The proof tracks each cap through translations, fixed nonzero axis scales
  and quarter turns. It keeps the source rounding of height and shift and
  applies centering exactly. When their sum cannot be proven monotone, it
  can still use independent bounds. Cap contact may decide the open interior
  of a positive-volume probe. Point witnesses and the planar contour test
  still require strict separation. Every interval is checked against the
  whole CSG tree, including any cuts.
* The 2021.01 profile warns on `mirror()` and reflects across X=0. By default
  a missing normal prevents a volume proof. For this profile only, use
  `--ideal-default-mirror` to accept that reflection and keep the diagnostic
  in `analysis.idealWarnings` for evaluated calls. This option does not cover
  `mirror(undef)` or change native replay. Raw IR requires `idealDefaultMirror: true`
  with an ideal CSG contract and a matching `nativeProfileId`.
* For sums of two to eight solids the checker fixes a verified point in
  every summand except one and checks the translated box in that summand.
  The outer bound allows dropped empty terms. A nested difference can
  exclude a cutter wherever a further cut provably removes the entire probe.
  These rules assume well-defined ideal sets. Mesh validity and native
  diagnostics are separate checks. Tree visits, profile vertices and probe
  work are bounded by `--max-nodes`.
* `{"kind":"empty","dimension":3}` and `nonempty` also check the intersection of
  two unions of straight polygonal prisms. Each prism has the form
  `translate([x,y,z]) rotate(a) linear_extrude(height=h) polygon(points)`.
  Either transform can be omitted. Translation, scalar Z rotation in degrees
  and positive height can depend on the input. Each fixed profile consists
  of 3 to 128 vertices. Rays from the first to the remaining vertices must
  be strictly ordered within a half-turn, in either winding. This allows
  concave fans and excludes self-crossings. The product of the two groups'
  vertex totals must fit `--max-nodes`.
* The machine tests strict separation of vertex enclosures and signed edge
  distances. A vertex strictly inside every oriented edge half-plane of
  the other profile plus positive Z overlap proves positive volume.
  Tangency and some edge crossings remain undecided. Each leaf records
  total, separated and penetrating pair counts and, when present, the
  first penetrating pair's zero-based indices in union order. One proven
  penetration suffices to refute emptiness, even if other pairs are undecided.

On a continuous input the status applies to the entire binary64 domain. Inspect
`analysis.idealCoverage.leaves[].idealCsg` for the relation on each proved
region. Complete results are `ideal_satisfied` (exit 0), `ideal_violated`
or `ideal_mixed` (exit 1). No native mesh or witness replay is used.
Supply `--ideal-resolution WIDTH` to continue beyond uncertain regions
when locating contacts. An undecided region is retained in `unresolved`
once its width on every axis is at most `WIDTH`, in each input's own units.
Any remaining gap prevents a complete result
(exit 3). A budget limit can leave larger regions unassessed.

### Checking ideal Z bounds over a binary64 domain

Use `--geometry-engine ideal-csg-z` to ask whether the mathematical solid reaches
the requested Z coordinates throughout one real input interval. Any other input
parameters must have a single fixed value. For example, given
`size=2; cube([size,size,5]);` in `part.scad`:

```sh
usvm-openscad analyze part.scad --trig-mode interval \
  --inputs '{"size":{"real":[1,4]}}' --geometry-engine ideal-csg-z \
  --geometry '{"kind":"bounds","min":[null,null,0],"max":[null,null,5],"tolerance":0.001}'
```

The engine starts with the supplied domain. When a loop bound changes because
of a supported scalar expression with `floor` or `ceil`, it can locate a
binary64 transition in that expression. Each resulting subdomain is executed
independently. Other unresolved interval comparisons can require bisection.
Use `--interval-max-boxes` and `--max-steps` to bound the work.

The statuses `ideal_satisfied` and `ideal_violated` mean that every represented
input satisfies or violates the Z bounds, respectively. `ideal_mixed` means
both outcomes occur and the domain is fully classified. All three require a
complete cover. Inspect `analysis.idealCoverage.leaves` for the input bounds,
attained Z enclosures and classification of each certified region.
An incomplete analysis does not establish a verdict for the whole domain.
The result concerns the supported ideal CSG operations before CGAL processing
and STL export. This mode performs no native geometry evaluations or witness replays.

### Inspecting a PEG export

`PegAstReader.read(json, parserRevision)` imports a positional AST from
[BelfrySCAD's PEG parser](https://github.com/BelfrySCAD/openscad_parser/tree/086f3463b7a870f6a7d53bee79a5f4eef119b374).
The raw JSON has no schema version, so pass the revision of the checkout that produced it.

With JDK 11, build the frontend and inspect the bundled bushing fixture from the USVM root:

```sh
./gradlew :usvm-openscad:test :usvm-openscad:installDist
usvm-openscad/build/install/usvm-openscad/bin/usvm-openscad \
  086f3463b7a870f6a7d53bee79a5f4eef119b374 usvm-openscad/src/test/resources/bushing.peg.json
```

To read a new source file, use a checkout of the linked revision with Python 3.11+
and Arpeggio. Set `PEG_DIR` to the checkout directory and run:

```sh
PYTHONPATH="$PEG_DIR/src" python3 -m openscad_parser.cli --no-includes model.scad > model.peg.json &&
  usvm-openscad/build/install/usvm-openscad/bin/usvm-openscad \
    "$(git -C "$PEG_DIR" rev-parse HEAD)" model.peg.json
```

On a syntax error the parser exits with a failure status and writes its diagnostic
to the redirected output. On success the frontend prints one Kotlin AST statement
per line. The bushing yields three assignments and an assertion. Its condition
and message are decoded, and its child geometry is represented by an
`Unsupported` statement with the source location.

## Finding the YAPP getMinRad regression

The `check-equal-return` command checks a two-argument function over two inclusive
integer ranges. Its contract is `a == b implies f(a, b) == b`. The input AST is a
single function declaration. Parameters are bound by position. The analyzer
translates its body to KSMT expressions and asks Z3 for a violation of the contract.

From the USVM root, run the installed CLI against the two test fixtures:

```sh
cli=usvm-openscad/build/install/usvm-openscad/bin/usvm-openscad
revision=086f3463b7a870f6a7d53bee79a5f4eef119b374
for variant in buggy fixed; do
  "$cli" check-equal-return "$revision" \
    "usvm-openscad/src/test/resources/getMinRad.$variant.peg.json" getMinRad 1 96 9 64
done
```

The buggy result has status `candidate` and includes positional arguments,
the predicted return value and the source position of the function body.
The fixed result has status `no_violation` for this contract and domain.
An unsupported expression or a range that cannot guarantee exact integer
subtraction gives `unsupported`. The translation checks both branches of each
conditional. Solver timeouts and other inconclusive solver checks give `unknown`.
Each completed check prints a JSON object. Invalid CLI syntax, unreadable files
and invalid PEG documents give a nonzero exit code.

### Formal preview complexity

Run `usvm-openscad analyze model.scad --csg-complexity` on a model or module
with one finite configuration. This selects the preview path (`$preview=true`).
The observed `analysis.csgComplexity` contains product and literal occurrence
counts in fully distributed disjunctive normal form before simplification.
For example, subtracting B minus C from A gives two products with four literal
occurrences. Shared nodes count once per use. The machine computes sizes on
the DAG without expanding products or rendering. Results over 1024 bits
exhaust the budget.

The metric skips background and absent children, respects root selection,
and treats ordinary transforms and color as groups. Primitives and opaque
operations such as hull, render, resize and extrusion each count as one atom
even if their eventual geometry is empty. The empty root counts as zero.
There is no spatial pruning or cancellation of identical literals. Compare
revisions under identical inputs. Actual OpenCSG preview size and rendering
time require separate measurements.

To search finite inputs for a threshold violation use
`--geometry '{"kind":"csg_complexity","maxLiterals":8}'`. The inclusive limit
is an integer in [0, 2^53−1]. The symbolic engine reuses counts across paths.
Here `geometryEvaluations` counts structural checks on distinct roots.
Only witness replay exports the original source to native preview CSG.
The native engine exports each configuration up to the first failure.
Neither engine needs PNG, STL or SVG for this query.

### Analytical checks on finite paths

Select `--geometry-engine hybrid` with finite inputs and a 3D `bounds`,
`contains_box`, `intersects_box`, `disjoint_box` or an `all` combination of those contracts.
Each distinct evaluated tree is checked first with the interval backend's
attained extrema and spatial classifiers. A uniform opposite relation can
identify a counterexample. Unresolved extrema, boundary cases and unsupported
shapes use the regular full-tree geometry kernel. The hybrid probe classifier
never renders individual extrusion sections. The usual source replay is
required for any reported violation. Both hybrid and continuous
bounds account for the actual longitudes of faceted
cylinders and the standard OpenSCAD 2021.01 latitude rings of spheres.
These require fixed integral `$fn` (3–256 for cylinders, 3–64 for spheres)
and nondegenerate radii.

For 2021.01 with CGAL, hybrid bounds can also project a single straight
cylinder through translations and Euler rotations. This path projects all
polygon vertices and both end planes, including automatic facet counts
from `$fa` and `$fs` when `$fn=0`. It allows empty union branches and
requires 3–256 facets, at most eight transforms, and a combined height,
radius and translation budget of 64 model units. Near the uncertainty
margin of 0.0005 model units an undecided comparison uses the kernel.

A straight, unscaled `linear_extrude` with explicit
height and one `square` also provides all three bounds. These primitives
use a 0.0005 end-plane guard and a 64-unit extent and translation budget.
In 2021.01 a first positional height can be evaluated again after child
assignments. A named `height=` avoids that second evaluation. For
order-sensitive legacy calls with three or more bindings, the compiler
checks the argument order with a synthetic `linear_extrude` call on the
selected build. An unresolved order gives `unsupported`. Analytical satisfaction
of a spatial property alone does not establish manifoldness or successful
export of the complete part.

For finite 2021.01 CGAL models, the hybrid engine can also prove that
portions of extremal faces of boxes survive a subtraction. It uses
enclosing boxes for the cutters, a 0.02 clearance and a 0.002 end-plane
guard within 64 units. Detected edge contacts between boxes and possible
tangencies between a bore and a box face trigger native evaluation.
For disjoint box probes, compact cylinders within
a difference can use a smaller facet-size guard. The clearance required
between the probe and a surface is unchanged. A hull of translated
primitives remains unresolved unless another operand settles the check.

In `analysis.metrics`, `analyticalDecisions` counts resolved tree/contract
pairs and `geometryFallbacks` counts fallback attempts. The geometry evaluation
budget applies to calls of the native kernel. Cache hits and native replay
are separate from those counts. The default engine is unchanged.

On Unix, `inspect` and `analyze` start the Python frontend directly.
The machine still runs in the JVM. The frontend shares the parser grammar
within a project and overlaps strict native validation of dependencies
with compilation. A failed validation discards the compilation. Replaying
a named entry verifies the original source snapshot and its library
resolution before using the compiled choice of translation unit.
Only the auxiliary CGAL probe box is shared across observations in a CLI
invocation. Candidate replay still renders the original model.

### Reclaiming temporary nodes across calls and list iterations

For finite inputs, `analyze --reclaim-call-nodes` lets the symbolic machine
reuse the decision diagram budget across function calls and ordinary list
comprehension iterations. For example, use `--inputs '{"width":[2,1]}'`
to explore both widths in one execution. The machine IR setting is
`"reclaimCallNodes": true`. The option is off by default and incompatible
with continuous domains and the native geometry engine. The step budget
still applies to the entire run.

At frame exit the machine can discard temporary nodes and rebuild only
the new part of the result diagram. It preserves shared branches and
older handles. New leaves must contain numbers, Booleans, strings, undef
or lists of those values. A closure can retain local handles even inside
a list. Inspection stops after 65,536 branch edges and list elements
combined. An inconclusive inspection keeps the entire frame.

A frame also stays live if fewer than eight nodes were allocated, execution
forked inside it, a file slot or the tail-default cache changed, or a local
handle may be needed by the current path, assertion coverage or random
generator. Frames entered inside one branch can still release their nodes.
The accumulator and sequence remain live between iterations. C-style loops
keep their increment bindings and do not use this iteration optimization.

`diagramNodes` counts retained nodes at exit, `peakDiagramNodes` reports
the high-water mark and `reclaimedNodes` counts net releases across frames.
The latter can exceed the node budget, which limits simultaneous nodes.

For a fixed `--inputs '{}'` query in the 2021.01 `ideal-csg` profile,
`--reclaim-call-nodes` also allows reuse of expensive module bodies.
The machine evaluates defaults and arguments at every call. Reuse
requires the same call depth, complete bindings (including dynamic
variables, children and parent modules) and unchanged file slots.
Recycling a diagram handle does not preserve its binding identity.
Assertions, observed effects, random draws and guarded argument reads
can prevent reuse. Only successful bodies taking at least 100,000 steps
and returning up to 128 shapes qualify. Each execution retains at most
128 entries, each with at most 256 bindings. A nonzero
`reusedModuleCalls` reports how often an existing result was used.
The caller still applies each placement separately.

### Sharing lexical bindings

`analyze --share-bindings` (machine IR `"shareBindings": true`) uses persistent
hash maps to share unchanged entries between lexical scopes, call frames
and forked states. This is useful for long computations with many bindings.
Both modes assemble each group of call bindings in one pass. The flag
preserves default evaluation, closure capture and instruction accounting.

### Finding a witness on a small branch

`analyze --small-branch-first` (IR `"smallBranchFirst": true`) explores the
smaller set of input assignments first at each finite fork. Ties retain
the default false-first DFS order. Both paths remain scheduled. Counting
assignments costs time and a failing input can be on the larger path.
This option can change the first witness, including whether native replay
confirms it and how many retries are needed. Use
finite machine queries without echo observation.

### Selecting numeric literals on a diagram

`analyze --merge-literal-if` (IR `"mergeLiteralIf": true`) evaluates
`condition ? 5 : 2` on the reachable diagram leaves without forking.
Both arms must be numeric literals. The condition runs once and all
other conditionals retain lazy branching. Only finite machine queries
without echo observation support this mode. The first candidate can
change from DFS order to input order. Native replay and retries apply
in either order. The option is off by default.

### Pairing related finite inputs

Use `analyze --pair-axes` or set `"pairAxes": true` in the machine IR
to place two input axes next to each other when both occur as direct
`var` operands of a binary operation. For example, a sum of terms
`abs(x[i] - y[i])` written with separate parameters `x0`, `y0`, etc.
can use levels `x0, y0, x1, y1` even when the input keys start with
`x0, x1, y0, y1`. The validator greedily picks disjoint pairs by name.
It skips singleton axes and leaves unpaired inputs in relative order.
Unused functions or shadowed names may suggest a worse order. The
heuristic is opt-in and disabled during echo observation to preserve
event order. Continuous queries and native enumeration reject the flag.

The machine keeps the original input and choice order for reports and
selects the lexicographically first choice indices within each path,
including duplicate values. On a reordered diagram it minimizes one
input at a time over the reachable graph with the previous choices
fixed. Skipped inputs default to choice zero. The product of relevant
axes and reachable nodes per witness query is bounded by `maxNodes`.
Exceeding this bound reports `budget_exhausted`. Both diagram shape
and the cost of finding a witness can change, so compare both modes
with the same limits on the target model.

### Batching loop range splits for ideal Z coverage

Use `analyze --geometry-engine ideal-csg-z --batch-splits` or set
`"batchSplits": true` in machine IR with `idealZContract`. By default the
engine locates one change in a loop bound at a time. With this option it
can replay a supported scalar expression containing `floor` or `ceil` to
suggest up to eight changes during one refinement. For example, on
`[1,5]` the range `[1:floor(r)]` has five distinct lengths. The engine
can assess all five subdomains after a single refinement.

Each child still needs an independent interval assessment. A different
execution path or a nonmonotone expression can require further subdivision.
The step and box limits still apply. Unassessed intervals remain in
`analysis.idealCoverage.unresolved`. With `--interval-trace N`, inspect
`intervalSplit.leftUpper` and the optional `additionalLeftUppers` array
for the inclusive binary64 endpoints of the proposed splits.

### Finite input series

Pass an array of finite `--inputs` objects with the same parameter names in the same order.
Each object is an independent query. The following command checks three domains, including
a repeat of the first one.

```sh
printf 'x = 1; assert(x > 0);\n' > series-example.scad
usvm-openscad analyze series-example.scad \
  --series '[{"x":[1]},{"x":[0,2]},{"x":[1]}]' --reuse-ir --reuse-jvm
```

The example returns exit code 1. The three entries of `results` have statuses
`no_violation`, `confirmed` and `no_violation`. Use `--series @domains.json` for a file.
Every entry has the normal analysis budget and native confirmation. The top-level status
`complete` means every query returned a report. Check the individual statuses for findings
or incomplete searches. The exit code is 3 if any search was incomplete, otherwise 1 if
any witness was confirmed, otherwise 0. Invalid input aborts the series with code 2.

The two switches are independent. With neither switch, the Python frontend compiles each
query and starts a separate machine JVM. `--reuse-ir` compiles once and replaces only the
input domains. Keep sources, library paths, imported DXF files and tools unchanged during
the series. Changed dependency contents or import resolution detected during reuse abort
the series. The compiled program is discarded on exit. `--reuse-jvm` sends a full IR per
query to one JVM. It runs a new executor for each query and restarts the worker after a
timeout, broken connection, invalid IR or failed native rounding probe. A failed probe
forces a restart even if another path produced a witness. Supported rounding decisions
are reused while the worker lives. Other unsupported operations leave it running.
The counters `compilations` and `machineStarts` describe the
work for this invocation. Series support finite symbolic and hybrid queries.

### Checking operands on finite paths

Use `analyze part.scad --check-operands all --inputs '{"p":[1,2]}'` to search
for the following warnings in expressions reached by a model or library entry.
Select a single family to narrow the search.

* `len` checks calls of the built-in `len` with one argument whose type cannot
  be converted. Objects, strings and vectors have a length.
* `arithmetic` checks for a top-level `undef` operand of binary `+`, `-`, `*`, `/`, `%` and `^`.
* `ordering` checks the same condition for `<`, `<=`, `>` and `>=`.

The machine checks the actual values once, under the current path condition.
It counts reached operations in `analysis.metrics.operandChecks`. A query that
reaches none returns `no_operand_checks_reached` (exit 3), unless another failure
takes precedence. Other source assertions can fail first. This mode excludes
geometry, primitive checks, continuous domains and `--diagnose-use-errors`.

For `operand_warning`, confirmation requires the predicted diagnostic on the
same physical line in the same loaded file. `replay.precision` is `line`.
Repeated operators on that line cannot be distinguished by native replay.
For binary operators the diagnostic includes both operand types. The legacy
`len` warning gives neither a type nor a value. The 2026 profiles must also
match the type and printed argument. Differences in native location reporting
and warnings after free-form output can leave a candidate `unconfirmed`.
