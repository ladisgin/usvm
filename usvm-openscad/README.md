# OpenSCAD frontend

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

The answer is `candidate` with both inputs equal to 12. For real sources, the PEG compiler in the companion thesis repository builds the same IR from OpenSCAD functions, modules and their dependencies. Its corpus runner checks candidates using the native OpenSCAD CLI.

The interpreter uses USVM's exploration loop and depth-first path selector. A state holds pending instructions, the value stack, the environment and a path condition. Reduced ordered multi-valued decision diagrams represent values and path conditions. Branches restrict the current diagram to feasible choices. A failed assertion or postcondition supplies a concrete assignment. Metrics include the domain size, completed models, steps, forks, maximum call depth and diagram nodes.

The supported profile covers function calls, defaults, recursion, lexical bindings, conditional expressions, short-circuit logic, comprehensions, binary64 arithmetic, vectors, ranges and the observed translations of module children. `no_violation` applies to the supplied finite domain and goal. Execution of an unsupported operation gives `unsupported`. `budget_exhausted` reports an incomplete search. The optional `limits` object accepts positive integers for `maxSteps` (default 1000000), `maxNodes` (150000), and `maxCallDepth` (128).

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
