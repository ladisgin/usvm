# OpenSCAD frontend

## Analyze an OpenSCAD program or library

Build the distribution from the USVM root with JDK 11. Source analysis requires Python 3.11+ and the OpenSCAD CLI on your PATH (tested with 2021.01). The distribution includes the pinned PEG parser, Arpeggio and their licenses. You can move the entire distribution to another directory. Set `USVM_OPENSCAD_PYTHON` to select a Python executable.

```sh
./gradlew :usvm-openscad:installDist
cli="$PWD/usvm-openscad/build/install/usvm-openscad/bin/usvm-openscad"
```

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

The source pipeline checks program assertions and Boolean functions over the machine’s finite value/operation profile. For supported geometry constructors and transforms it follows the evaluation relevant to assertions. Mesh validity, collisions and wall thickness require explicit properties and a suitable geometry model. Set `--max-steps`, `--max-nodes`, `--max-call-depth` and `--timeout` to bound search and replay. Run `./gradlew :usvm-openscad:test :usvm-openscad:sourceTest` for machine, frontend and source-to-native integration tests.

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

The source frontend supports nested functions and modules, lexical captures, function arguments, dynamic configuration variables and C-style list comprehensions with sequential updates. Numeric operations include degree-based trigonometry, logarithms, exponentials, cross products and scalar table interpolation with `lookup`. The machine also models defaults, recursion, short-circuit conditions, binary64 arithmetic, vectors, ranges and selected translations of module children. `no_violation` applies to the supplied finite domain and goal. Execution of an unsupported operation gives `unsupported`. `budget_exhausted` reports an incomplete search. The optional `limits` object accepts positive integers for `maxSteps` (default 1000000), `maxNodes` (150000), and `maxCallDepth` (128).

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
