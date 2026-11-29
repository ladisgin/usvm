# OpenSCAD frontend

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
`Unsupported` statement with the source location. The CLI inspects the AST.
Symbolic execution and geometry evaluation are outside this frontend.
