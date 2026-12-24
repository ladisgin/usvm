"""Inspect OpenSCAD sources, analyze parameter domains and confirm violations."""
import argparse
from decimal import Decimal, InvalidOperation
import itertools
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time

import scad_profile


class InputError(ValueError):
    """An invalid source, input domain or entry selection."""


def distinct_keys(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise InputError(f"Duplicate JSON key: {key}")
        result[key] = value
    return result


def finite_literal(value):
    if isinstance(value, list):
        return all(finite_literal(item) for item in value)
    if value is None or isinstance(value, (bool, str)):
        return True
    if isinstance(value, (float, int)):
        try:
            return math.isfinite(value)
        except OverflowError:
            return False
    return False


def finite_domains(specs, max_nodes):
    if not isinstance(specs, dict):
        raise InputError("--inputs expects a JSON object")
    domains = {}
    for name, spec in specs.items():
        if not name:
            raise InputError("Empty input name")
        if isinstance(spec, dict):
            if not {"min", "max"} <= spec.keys() <= {"min", "max", "step"}:
                raise InputError(f"{name}: a range takes min, max and an optional step")
            low, high, step = spec["min"], spec["max"], spec.get("step", 1)
            if any(type(v) is not int for v in (low, high, step)) or not (-2**53 <= low <= high <= 2**53) or step <= 0:
                raise InputError(f"{name}: expected ordered exact-integer bounds and a positive integer step")
            count = (high - low) // step + 1
            if count > max_nodes:
                raise InputError(f"{name}: {count} distinct input values exceed --max-nodes {max_nodes}")
            domains[name] = list(range(low, high + 1, step))
        elif not isinstance(spec, list) or not spec or not finite_literal(spec):
            raise InputError(f"{name}: expected a nonempty list of finite OpenSCAD values")
        else:
            domains[name] = spec
    return domains


def analysis_domains(specs, max_nodes, trig_mode):
    if not isinstance(specs, dict):
        raise InputError("--inputs expects a JSON object")
    continuous = {}
    choices = dict(specs)
    for name, spec in specs.items():
        if not isinstance(spec, dict) or "real" not in spec:
            continue
        if trig_mode == "point":
            raise InputError(f"{name}: a real domain requires --trig-mode interval or taylor")
        ends = spec["real"]
        if (set(spec) != {"real"} or not isinstance(ends, list) or len(ends) != 2
                or any(type(x) not in (int, float) or not finite_literal(x) for x in ends)
                or ends[0] > ends[1] or any(type(x) is int and int(float(x)) != x for x in ends)):
            raise InputError(f"{name}: real expects two ordered finite binary64 endpoints")
        # Write a whole-valued double as its exact integer. A shortest exponential
        # spelling can denote a different mathematical integer to the IR reader.
        if ends[0] == ends[1] == 0 and math.copysign(1, ends[0]) != math.copysign(1, ends[1]):
            raise InputError(f"{name}: a zero singleton must have matching endpoint signs")
        continuous[name] = [int(x) if isinstance(x, float) and x != 0 and x.is_integer() else x for x in ends]
        # The source compiler needs the name for its formal/global bindings.
        # The interval machine replaces this single IR choice with the current box.
        choices[name] = [ends[0]]
    if trig_mode != "point" and not continuous:
        raise InputError("--trig-mode " + trig_mode + ' requires a domain such as {"a":{"real":[0,90]}}')
    return finite_domains(choices, max_nodes), continuous


def slider_domains(source):
    """Integer literal assignments with OpenSCAD Customizer [min:step:max] comments."""
    from openscad_parser.tokens_2021 import modern
    from peg_machine import declarations, is_identifier, read_source

    text = read_source(source, allow_invalid_strings=True)
    domains = {}
    if "//" not in text:
        return domains
    integer = r"-?(?:[0-9]+|0x[0-9A-Fa-f]+)" if modern() else r"-?[0-9]+"
    for kind, name, span in declarations(text, str(source)):
        if kind != "global":
            continue
        domains.pop(name, None)
        if (not is_identifier(name) or name.startswith("$")
                or not re.fullmatch(r"\s*" + integer + r"\s*;", text[span.start:span.end].partition("=")[2])):
            continue
        end = text.find("\n", span.end)
        comment = text[span.end:end if end >= 0 else len(text)]
        match = re.fullmatch(r"\s*//\s*\[\s*(-?\d+)\s*:\s*(?:(\d+)\s*:\s*)?(-?\d+)\s*\]\s*", comment)
        if match:
            low, step, high = match.groups()
            domains[name] = {"min": int(low), "max": int(high), "step": int(step or 1)}
    return domains


def choose_source(args):
    path = args.source.resolve(strict=True)
    if path.is_file():
        if args.entry:
            raise InputError("--entry selects a file inside a project directory")
        source = path
    elif path.is_dir() and args.entry:
        source = (path / args.entry).resolve(strict=True)
        if not source.is_relative_to(path):
            raise InputError("--entry must be inside the supplied project directory")
    elif path.is_dir():
        files = sorted(p.relative_to(path).as_posix() for p in path.rglob("*.scad") if p.is_file())
        if args.command == "inspect":
            return None, {"status": "inspected", "project": str(path), "files": files}
        if len(files) != 1:
            raise InputError("Select a .scad file with --entry (inspect the directory to list files)")
        source = path / files[0]
    else:
        raise InputError(f"Expected a .scad file or project directory: {path}")
    if not source.is_file() or source.suffix.lower() != ".scad":
        raise InputError(f"Expected an OpenSCAD source file: {source}")
    roots = list(args.library)
    if path.is_dir():
        roots.append(path)
    for root in roots:
        if not root.is_dir():
            raise InputError(f"Library directory does not exist: {root}")
    return source, roots


def positive_int(text):
    n = int(text)
    if not 1 <= n <= 2**31 - 1:
        raise argparse.ArgumentTypeError("expected an integer between 1 and 2147483647")
    return n


def make_parser():
    parser = argparse.ArgumentParser(prog="usvm-openscad", description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    inspect = commands.add_parser("inspect", help="list source files or inspect declarations and parameters")
    inspect.add_argument("--model-entry", action="store_true",
                         help="classify top-level model calls at source defaults without executing their bodies")
    inspect.add_argument("--probe-parameters", action="store_true",
                         help="suggest visible size parameters and nearby values for cutter tracking")
    analyze = commands.add_parser("analyze", help="execute a model, or check a library entry")
    for cmd in (inspect, analyze):
        cmd.add_argument("source", type=Path, help=".scad file or project directory")
        cmd.add_argument("--standard", choices=scad_profile.STANDARDS,
                         help="OpenSCAD dialect (default: 2021.01)")
        cmd.add_argument("--openscad", metavar="PATH", help="OpenSCAD executable for the selected dialect")
        cmd.add_argument("--backend", choices=scad_profile.BACKENDS,
                         help="solid geometry backend (default: CGAL, Manifold requires OpenSCAD 2026)")
        cmd.add_argument("--enable", action="append", choices=scad_profile.EXPERIMENTS,
                         help="enable one experimental feature supported by the selected CLI (repeatable)")
        cmd.add_argument("--customizer", action="store_true",
                         help="use visible checkboxes, choices and decimal sliders")
        cmd.add_argument("--param-file", type=Path, help="read Customizer metadata from an OpenSCAD .param file")
        cmd.add_argument("-p", "--preset-file", type=Path, help="Customizer parameterSets JSON file")
        cmd.add_argument("-P", "--preset", help="select a single parameter set from -p")
        cmd.add_argument("--entry", help="entry .scad file relative to a project directory")
        cmd.add_argument("-I", "--library", action="append", type=Path, default=[], metavar="DIR",
                         help="extra include/use search directory (repeatable)")
    mode = analyze.add_mutually_exclusive_group()
    mode.add_argument("--function", metavar="NAME", help="check assertions while evaluating a function")
    mode.add_argument("--module", metavar="NAME", help="check assertions while invoking a module")
    mode.add_argument("--contract", metavar="NAME", help="require a named function to return true")
    analyze.add_argument("--diagnose-use-errors", action="store_true",
                         help="look for assertion failures after syntax errors in used libraries")
    analyze.add_argument("--reclaim-call-nodes", action="store_true",
                         help="release temporary decision nodes on calls and list iterations for finite domains")
    analyze.add_argument("--share-bindings", action="store_true",
                         help="share immutable environment entries across bindings and calls")
    analyze.add_argument("--small-branch-first", action="store_true",
                         help="visit the smaller finite branch first (can change the first witness)")
    analyze.add_argument("--merge-literal-if", action="store_true",
                         help="select between numeric literals on the finite diagram (can change the first witness)")
    analyze.add_argument("--pair-axes", action="store_true",
                         help="pair related finite inputs in decision diagrams (disabled during echo observation)")
    analyze.add_argument("--assertion-coverage", action="store_true",
                         help="count distinct finite input combinations reaching each executed assertion")
    analyze.add_argument("--observe-echo", action="store_true", help="record ordered echo events for finite inputs")
    analyze.add_argument("--max-echo-records", type=positive_int, help="maximum event/input records (default: 10000)")
    query = analyze.add_mutually_exclusive_group()
    query.add_argument("--check-operands", choices=("len", "arithmetic", "ordering", "all"),
                       help="check invalid single-argument len calls or undefined binary operands")
    query.add_argument("--check-primitive-arguments", action="store_true",
                       help="check reached translate(v), cube(size) and square(size) conversions")
    query.add_argument("--csg-complexity", action="store_true",
                       help="count formal preview DNF products and literals for one configuration without rendering")
    query.add_argument("--polyhedron-faces", action="store_true",
                       help="inspect local points and faces of one polyhedron in a single configuration")
    query.add_argument("--suggest-probes", action="store_true",
                       help="suggest box pairs at cutter ends in one finite configuration without rendering")
    query.add_argument("--track-probes", action="store_true",
                       help="match cutter ends across finite choices of one input without rendering")
    analyze.add_argument("--track-signed-slots", action="store_true",
                         help="with --track-probes, match slots of two-element vectors by index and stable opposite signs")
    analyze.add_argument("--radial-probes", action="store_true",
                         help="with --suggest-probes or --track-probes, sample cylinder walls instead of cutter ends")
    analyze.add_argument("--radial-auto", action="store_true",
                         help="choose radial height from local cylinder proportions and use quarter-scale outer boxes")
    analyze.add_argument("--radial-position", choices=("lower", "middle", "upper"),
                         help="sample cylinder walls near either local end or at mid-height (default)")
    analyze.add_argument("--radial-scale", type=float, metavar="S",
                         help="scale outer radial boxes and their distance from the cutter by 0 < S <= 1")
    analyze.add_argument("--radial-wall-thickness", type=float, metavar="T",
                         help="keep outer radial boxes within half of T model units from the nominal cutter wall")
    query.add_argument("--geometry", metavar="JSON|@FILE",
                       help="check a property of the model geometry (2D box checks require ideal-csg)")
    analyze.add_argument("--geometry-engine", choices=("symbolic", "hybrid", "native", "ideal-csg-z", "ideal-csg"),
                         help="symbolic CSG (default), finite analytical checks with render fallback, native rendering, or ideal CSG without rendering")
    analyze.add_argument("--trig-mode", choices=("point", "interval", "taylor"), default="point",
                         help="use finite choices, interval bounds or Taylor series bounds")
    analyze.add_argument("--taylor-terms", type=int,
                         help="nonzero terms in each sine/cosine series, from 1 to 12 (default: 5)")
    analyze.add_argument("--trig-check", choices=("cvc5", "dreal", "mathsat", "z3"),
                         help="require an external solver to certify forward-trigonometric intervals")
    analyze.add_argument("--path-solver", choices=("cvc5", "dreal", "z3"),
                         help="check unresolved numeric path conditions through KSMT in interval mode")
    analyze.add_argument("--interval-max-boxes", type=positive_int,
                         help="maximum number of boxes assessed over continuous inputs")
    analyze.add_argument("--interval-trace", type=positive_int, metavar="N",
                         help="report the first N interval assessments and point probes in execution order")
    analyze.add_argument("--ideal-solver", choices=("cvc5", "dreal", "mathsat", "z3"),
                         help="seek and recheck a violation of an ideal-csg box with one real input through KSMT")
    analyze.add_argument("--ideal-solver-early", action="store_true",
                         help="check unresolved ideal-csg box probes during interval traversal with cvc5, dReal or Z3")
    analyze.add_argument("--ideal-solver-timing", action="store_true",
                         help="measure solver timing for ideal-csg box queries with cvc5, dReal or Z3")
    analyze.add_argument("--dreal-precision", type=float, metavar="DELTA",
                         help="positive precision for --ideal-solver dreal (default: 1e-6)")
    analyze.add_argument("--ideal-resolution", type=float, metavar="WIDTH",
                         help="retain unresolved ideal-csg boxes once every input interval is at most WIDTH wide")
    analyze.add_argument("--stl-asset", action="append", type=Path, default=[], metavar="FILE",
                         help="embed a file for computed import names in ideal-csg with 2021.01 CGAL (repeatable)")
    analyze.add_argument("--ideal-default-mirror", action="store_true",
                         help="model mirror() as reflection across X=0 in ideal-csg for 2021.01 and report its warning")
    analyze.add_argument("--batch-splits", action="store_true",
                         help="suggest up to eight loop range transitions per ideal-csg-z refinement")
    inputs = analyze.add_mutually_exclusive_group()
    inputs.add_argument("--inputs", metavar="JSON|@FILE",
                         help='finite choices such as \'{"x":[1,2],"y":{"min":1,"max":10}}\' or intervals such as '
                              '\'{"x":{"real":[1,2]}}\' (ideal-csg accepts one or two real inputs)')
    inputs.add_argument("--series", metavar="JSON|@FILE", help="array of finite input domain objects")
    analyze.add_argument("--reuse-ir", action="store_true", help="compile the source once per series")
    analyze.add_argument("--reuse-jvm", action="store_true", help="keep the machine JVM alive during a series")
    analyze.add_argument("--max-geometry-evaluations", type=positive_int,
                         help="maximum distinct symbolic geometry observations (default: 512)")
    analyze.add_argument("--max-steps", type=positive_int)
    analyze.add_argument("--max-nodes", type=positive_int)
    analyze.add_argument("--max-call-depth", type=positive_int)
    analyze.add_argument("--timeout", type=positive_int, default=60,
                         help="seconds for machine execution and native replays per query (default: 60)")
    return parser


def machine_environment(timeout):
    return os.environ | {"USVM_OPENSCAD_GEOMETRY_KERNEL": str(Path(__file__).with_name("geometry_kernel.py").resolve()),
                         "USVM_OPENSCAD_FONT_MATCHER": str(Path(__file__).with_name("ideal_font.py").resolve()),
                         "USVM_OPENSCAD_PYTHON": sys.executable, "USVM_OPENSCAD_MATH_PYTHON": sys.executable,
                         "USVM_OPENSCAD_GEOMETRY_TIMEOUT": str(math.ceil(timeout))}


def run_machine(program, timeout):
    deadline = time.monotonic() + timeout
    exe = os.environ.get("USVM_OPENSCAD_MACHINE")
    if not exe:
        raise InputError("Invoke the installed usvm-openscad launcher")
    with tempfile.TemporaryDirectory(prefix="usvm-scad-") as tmp:
        file = Path(tmp) / "model.json"
        file.write_text(json.dumps(program, allow_nan=False, separators=(",", ":")), encoding="utf-8")
        env = machine_environment(timeout)
        with subprocess.Popen([exe, "machine", file], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                              text=True, env=env, start_new_session=os.name == "posix") as result:
            try:
                stdout, stderr = result.communicate(timeout=max(0, deadline - time.monotonic()))
            except subprocess.TimeoutExpired:
                from source_series import kill_machine
                kill_machine(result)
                result.communicate()
                raise
    if result.returncode:
        raise InputError("Machine rejected the program: " + (stderr.strip() or str(result.returncode)))
    return json.loads(stdout)


def read_json_argument(value, *, trig_mode=None):
    text = Path(value[1:]).read_text(encoding="utf-8") if value.startswith("@") else value
    if trig_mode in ("interval", "taylor"):
        # Inspect the original decimal spelling before the ordinary binary64 JSON decoder
        # erases underflow, the ordering of adjacent endpoints, or an integer precision loss.
        try:
            exact = json.loads(text, object_pairs_hook=distinct_keys, parse_float=Decimal)
        except InvalidOperation as error:
            raise InputError("Invalid numeric input domain") from error
        for name, spec in (exact.items() if isinstance(exact, dict) else ()):
            ends = spec.get("real") if isinstance(spec, dict) else None
            if not isinstance(ends, list) or len(ends) != 2 or not all(type(x) in (Decimal, int) for x in ends):
                continue
            if ends[0] > ends[1]:
                raise InputError(f"{name}: reversed real interval")
            for x in ends:
                try:
                    binary = float(x)
                except OverflowError as error:
                    raise InputError(f"{name}: real endpoint out of binary64 range") from error
                if (not math.isfinite(binary) or (binary == 0 and x != 0) or
                        (x == Decimal(x).to_integral_value() and Decimal.from_float(binary) != x)):
                    raise InputError(f"{name}: real endpoint out of binary64 range or inexact integer")
            if ends[0] < ends[1] and float(ends[0]) == float(ends[1]):
                raise InputError(f"{name}: distinct real endpoints collapse to one binary64 value")
    result = json.loads(text, object_pairs_hook=distinct_keys)
    if trig_mode and isinstance(result, (dict, list)) and "-0" in text:
        # Preserve JSON -0 in value lists and real bounds. Integer range
        # specifications retain their usual int types, including min=-0.
        signed = json.loads(text, parse_int=lambda token: -0.0 if token == "-0" else int(token))
        pairs = zip(result, signed) if isinstance(result, list) else [(result, signed)]
        for row, signed_row in pairs:
            if isinstance(row, dict):
                for name, spec in row.items():
                    if isinstance(spec, list) or (isinstance(spec, dict) and "real" in spec):
                        row[name] = signed_row[name]
    return result


class GeometryEntry:
    """Render the original translation unit, or call one exported module in isolation."""

    def __init__(self, source, libraries, module, domains, *, deadline=None, preset=None, entry_owner=None):
        from peg_machine import SourceProject, library_paths
        from source_replay import _identifier

        self.source = source
        self.preset = preset
        self.libraries = library_paths(source, libraries)
        self.module = _identifier(module) if module is not None else None
        for name in domains:
            if _identifier(name).startswith("$"):
                raise InputError("Input names must be ordinary OpenSCAD parameter names")
        if entry_owner is not None:
            # compile_source has already resolved the module and checked the
            # argument names against the same snapshot.
            self.source = entry_owner
        elif module is not None:
            project = SourceProject(source, libraries, deadline=deadline)
            owner = project.scope(project.root).resolve("module", module)
            if owner is None:
                raise InputError(f"No visible module {module} in {source}")
            node = project.node(owner.symbols["module", module])
            unknown = domains.keys() - {p.name.name for p in node.parameters}
            if unknown:
                raise InputError(f"Unknown parameter(s) for {module}: {', '.join(sorted(unknown))}")
            self.source = owner.path
        if module is not None:
            if any(c in str(self.source) for c in ">\r\n"):
                raise InputError("Source path cannot be represented in a use directive")

    def observe(self, inputs, query, timeout):
        from geometry_kernel import observe
        from source_replay import _literal

        bindings = [f"{key}={_literal(value)}" for key, value in inputs.items()
                    if self.preset is None or key in self.preset.explicit]
        if self.module is None:
            return observe(self.source, query, libraries=self.libraries, definitions=bindings,
                           timeout=timeout, preset=self.preset)
        with tempfile.TemporaryDirectory(prefix="usvm-scad-entry-") as tmp:
            wrapper = Path(tmp) / "entry.scad"
            wrapper.write_text(f"use <{self.source}>\n{self.module}({','.join(bindings)});\n", encoding="utf-8")
            return observe(wrapper, query, libraries=self.libraries, timeout=timeout)


def enumerate_geometry(report, entry, domains, query, limit, timeout):
    deadline = time.monotonic() + timeout
    metrics = {"configurationsChecked": 0, "domainSize": math.prod(map(len, domains.values()))}
    report["metrics"] = metrics
    for index, values in enumerate(itertools.product(*domains.values())):
        inputs = dict(zip(domains, values))
        remaining = deadline - time.monotonic()
        if index >= limit or remaining <= 0:
            return {**report, "status": "budget_exhausted", "reason": "Native geometry search limit"}, 3
        try:
            measurement = entry.observe(inputs, query, remaining)
        except subprocess.TimeoutExpired:
            return {**report, "status": "budget_exhausted", "inputs": inputs, "reason": "Native geometry timeout"}, 3
        except (OSError, ValueError, RuntimeError, OverflowError, subprocess.SubprocessError) as error:
            return {**report, "status": "inconclusive", "inputs": inputs, "reason": str(error)}, 3
        metrics["configurationsChecked"] += 1
        if not measurement["passed"]:
            return {**report, "status": "confirmed", "inputs": inputs, "observation": measurement}, 1
    return {**report, "status": "no_violation"}, 0


def execute(args, *, series=None, specs=None):
    if series is None and args.command == "analyze":
        if args.series is not None:
            return execute_series(args)
        if args.reuse_ir or args.reuse_jvm:
            raise InputError("--reuse-ir and --reuse-jvm require --series")

    from peg_machine import compile_source, discover
    from scad_customizer import UnsupportedPreset, customizer_domains
    from source_replay import _identifier, replay
    from source_candidates import search_candidates

    controls = args.customizer or args.param_file is not None or args.preset_file is not None or args.preset is not None
    source, info = choose_source(args)
    if source is None:
        if args.model_entry:
            raise InputError("Select --entry to inspect top-level model calls")
        if controls or args.probe_parameters:
            raise InputError("Select --entry to inspect parameters")
        return info, 0
    roots = info
    if args.command == "inspect":
        if controls and args.model_entry:
            raise InputError("--model-entry inspects source defaults without Customizer overrides")
        declarations = discover(source, libraries=roots, model_entry=args.model_entry)
        if args.probe_parameters:
            if controls:
                raise InputError("--probe-parameters inspects source defaults without Customizer overrides")
            from probe_parameters import probe_parameters
            declarations["probeParameters"] = probe_parameters(source, declarations)
        if controls:
            specs, detail, _ = customizer_domains(source, args, {}, roots)
            return {"status": "inspected", "source": str(source), "inputDomains": specs,
                    "customizer": detail, **declarations}, 0
        return {"status": "inspected", "source": str(source), "integerSliders": slider_domains(source),
                **declarations}, 0
    # Only identifiers are NFC-normalized. Leave string arguments and file paths intact.
    target = {key: _identifier(value) if (value := getattr(args, key)) is not None else None
              for key in ("function", "module", "contract")}
    mode = next((key for key, value in target.items() if value is not None), "model")
    if controls and mode != "model":
        raise InputError("Customizer controls require model analysis")
    if args.inputs is None and series is None:
        specs = slider_domains(source) if not controls and mode == "model" else {}
        domain_source = "customizer" if specs else "defaults"
    else:
        if series is None:
            specs = read_json_argument(args.inputs, trig_mode=args.trig_mode)
        if isinstance(specs, dict):
            specs = distinct_keys((_identifier(name), value) for name, value in specs.items())
        domain_source = "explicit"
    preset = None
    if controls:
        if not isinstance(specs, dict):
            raise InputError("--inputs expects a JSON object")
        try:
            specs, detail, preset = customizer_domains(source, args, specs, roots)
        except UnsupportedPreset as error:
            return {"status": "unsupported", "source": str(source), "reason": str(error)}, 3
        domain_source = "preset" if args.preset is not None else "customizer"
        if args.inputs is not None or series is not None:
            domain_source += "+explicit"
    domains, continuous = analysis_domains(specs, args.max_nodes or 150_000, args.trig_mode)
    if args.taylor_terms is not None and (args.trig_mode != "taylor" or not 1 <= args.taylor_terms <= 12):
        raise InputError("--taylor-terms requires --trig-mode taylor and an integer from 1 to 12")
    if args.trig_check and not continuous:
        raise InputError("--trig-check requires --trig-mode interval or taylor")
    if args.path_solver and (not continuous or args.trig_mode != "interval"):
        raise InputError("--path-solver requires --trig-mode interval and a real input")
    if args.interval_max_boxes and not continuous:
        raise InputError("--interval-max-boxes requires --trig-mode interval or taylor")
    if args.interval_trace and not continuous:
        raise InputError("--interval-trace requires continuous inputs")
    inspect_csg = args.polyhedron_faces or args.csg_complexity or args.suggest_probes or args.track_probes
    # lazy-union flattens several control nodes and suppresses the root union.
    # Preserve the original source for native geometry rather than inserting groups.
    if "lazy-union" in scad_profile.enabled_features():
        if inspect_csg or args.geometry_engine not in (None, "native"):
            raise InputError("lazy-union requires native geometry without symbolic CSG observations")
        if args.geometry is not None:
            args.geometry_engine = "native"
    if args.geometry is not None and continuous and scad_profile.backend() == "Manifold":
        raise InputError("Manifold geometry requires finite inputs")
    if series is not None and args.geometry_engine == "native":
        raise InputError("--series requires finite symbolic execution")
    if args.diagnose_use_errors and (mode != "model" or continuous or args.geometry or inspect_csg):
        raise InputError("--diagnose-use-errors requires a finite model assertion query")
    if args.reclaim_call_nodes and (continuous or args.geometry_engine == "native"):
        raise InputError("--reclaim-call-nodes requires finite inputs and machine execution")
    if args.share_bindings and args.geometry_engine == "native":
        raise InputError("--share-bindings requires machine execution")
    if continuous or args.geometry_engine == "native" or args.observe_echo:
        for flag in ("small_branch_first", "merge_literal_if"):
            if getattr(args, flag):
                raise InputError(f"--{flag.replace('_', '-')} requires finite machine execution without echo observation")
    if args.pair_axes and (continuous or args.geometry_engine == "native"):
        raise InputError("--pair-axes requires finite symbolic execution")
    if args.assertion_coverage and (continuous or args.geometry_engine == "native"):
        raise InputError("--assertion-coverage requires finite symbolic execution")
    if args.max_echo_records and not args.observe_echo:
        raise InputError("--max-echo-records requires --observe-echo")
    if args.observe_echo and (continuous or args.geometry_engine == "native"):
        raise InputError("--observe-echo requires finite symbolic execution")
    if continuous and args.geometry_engine == "native":
        raise InputError("Native enumeration requires finite domains")
    report = {"source": str(source), "mode": mode, "entry": target.get(mode),
              "inputDomains": specs, "domainSource": domain_source}
    if controls:
        report["customizer"] = detail
    if continuous:
        report["trigMode"] = args.trig_mode
        report["continuousInputs"] = continuous
        if args.trig_mode == "taylor":
            report["taylorTerms"] = args.taylor_terms if args.taylor_terms is not None else 5
        if args.trig_check:
            report["trigCheck"] = args.trig_check
        if args.path_solver:
            report["pathSolver"] = args.path_solver
    if args.check_operands:
        if continuous or args.diagnose_use_errors:
            raise InputError("--check-operands requires finite inputs without --diagnose-use-errors")
        report["checkOperands"] = args.check_operands
    if args.check_primitive_arguments:
        if continuous or mode not in ("module", "model") or args.diagnose_use_errors:
            raise InputError("--check-primitive-arguments requires a finite model or module without --diagnose-use-errors")
        report["checkPrimitiveArguments"] = True
    if args.track_signed_slots:
        if not args.track_probes:
            raise InputError("--track-signed-slots requires --track-probes")
        report["trackSignedSlots"] = True
    if args.radial_probes:
        if not (args.suggest_probes or args.track_probes):
            raise InputError("--radial-probes requires --suggest-probes or --track-probes")
        report["radialProbes"] = True
    if args.radial_auto:
        if not args.radial_probes:
            raise InputError("--radial-auto requires --radial-probes")
        if any(v is not None for v in (args.radial_position, args.radial_scale, args.radial_wall_thickness)):
            raise InputError("--radial-auto conflicts with manual radial position, scale or wall thickness")
        report["radialAuto"] = True
    if args.radial_position is not None:
        if not args.radial_probes:
            raise InputError("--radial-position requires --radial-probes")
        report["radialPosition"] = args.radial_position
    for flag, field, value in (("--radial-scale", "radialScale", args.radial_scale),
                               ("--radial-wall-thickness", "radialWallThickness", args.radial_wall_thickness)):
        if value is not None:
            if not args.radial_probes or not math.isfinite(value) or value <= 0:
                raise InputError(f"{flag} requires --radial-probes and a positive finite number")
            if field == "radialScale" and value > 1:
                raise InputError("--radial-scale must not exceed 1")
            report[field] = value
    if args.track_probes:
        axes = [values for values in domains.values() if len(values) > 1]
        if (mode not in ("model", "module") or continuous or len(axes) != 1 or len(axes[0]) > 16
                or not (all(type(v) is bool for v in axes[0]) or all(type(v) in (int, float) for v in axes[0]))
                or len(set(map(float, axes[0]))) != len(axes[0])):
            raise InputError("--track-probes requires a model or module and one varying parameter "
                             "with 2 to 16 distinct finite numbers or Booleans")
    elif inspect_csg and (mode not in ("model", "module") or continuous or
                          any(len(values) != 1 for values in domains.values())):
        raise InputError("CSG observation requires a model or module and one finite input configuration")
    geometry = None
    ideal_z = args.geometry_engine == "ideal-csg-z"
    ideal_csg = args.geometry_engine == "ideal-csg"
    finite_ideal = ideal_csg and not continuous
    if args.stl_asset and not ideal_csg:
        raise InputError("--stl-asset requires --geometry-engine ideal-csg")
    if args.ideal_default_mirror:
        if not ideal_csg or scad_profile.standard() != "2021.01" or scad_profile.backend() != "CGAL":
            raise InputError("--ideal-default-mirror requires ideal-csg and OpenSCAD 2021.01 with CGAL")
        report["idealDefaultMirror"] = True
    if args.dreal_precision is not None and (args.ideal_solver != "dreal"
            or not math.isfinite(args.dreal_precision) or args.dreal_precision <= 0):
        raise InputError("--dreal-precision requires --ideal-solver dreal and a positive finite value")
    if args.ideal_solver not in ("cvc5", "dreal", "z3"):
        for enabled, flag in ((args.ideal_solver_early, "--ideal-solver-early"),
                              (args.ideal_solver_timing, "--ideal-solver-timing")):
            if enabled:
                raise InputError(f"{flag} requires --ideal-solver cvc5, dreal or z3")
    if args.ideal_solver and not (ideal_csg and len(continuous) == 1 and args.geometry is not None):
        raise InputError("--ideal-solver requires ideal-csg with one real input and a box probe")
    if args.ideal_resolution is not None:
        if not ideal_csg or not continuous or not math.isfinite(args.ideal_resolution) or args.ideal_resolution <= 0:
            raise InputError("--ideal-resolution requires continuous ideal-csg and a positive finite input width")
        report["idealResolution"] = args.ideal_resolution
    if args.batch_splits and not ideal_z:
        raise InputError("--batch-splits requires --geometry-engine ideal-csg-z")
    if finite_ideal:
        if args.geometry is None or any(len(v) != 1 for v in domains.values()):
            raise InputError("Finite ideal-csg requires --geometry and one input configuration")
    elif ideal_z or ideal_csg:
        max_real = 2 if ideal_csg else 1
        if args.geometry is None or not 1 <= len(continuous) <= max_real or any(len(v) != 1 for v in domains.values()):
            count = "one or two real inputs" if ideal_csg else "one real input"
            raise InputError(f"{args.geometry_engine} requires --geometry, {count}, and singleton finite inputs")
    hybrid = args.geometry_engine == "hybrid"
    if hybrid and (args.geometry is None or continuous):
        raise InputError("hybrid requires --geometry and finite inputs")
    if args.max_geometry_evaluations and (args.geometry is None or args.geometry_engine == "native"):
        raise InputError("--max-geometry-evaluations requires symbolic geometry")
    if inspect_csg and args.geometry_engine == "native":
        raise InputError("CSG observation requires the symbolic geometry engine")
    if args.geometry_engine and args.geometry is None and not inspect_csg:
        raise InputError("--geometry-engine requires --geometry")
    if args.geometry is not None:
        from geometry_kernel import validate_query
        if mode not in ("model", "module"):
            raise InputError("--geometry requires a model or --module")
        geometry = validate_query(read_json_argument(args.geometry), allow_planar_probe=ideal_csg)
        if args.ideal_solver and geometry["kind"] not in ("contains_box", "disjoint_box", "intersects_box"):
            raise InputError("--ideal-solver requires a box probe")
        def contains_genus(check):
            return check["kind"] == "genus" or any(map(contains_genus, check.get("checks", ())))
        if continuous and not ideal_csg and contains_genus(geometry):
            raise InputError("genus requires finite inputs or ideal-csg")
        if continuous and geometry["kind"] in ("polyhedron_edges", "polyhedron_simple", "polyhedron_planar",
                                               "ascii_stl_nondegenerate", "csg_complexity"):
            raise InputError(f"{geometry['kind']} requires finite inputs")
        if finite_ideal:
            if geometry["kind"] not in ("empty", "nonempty", "contains_box", "intersects_box", "disjoint_box"):
                raise InputError("Finite ideal-csg requires a 2D or 3D box, empty or nonempty check")
        elif ideal_csg:
            if args.trig_mode != "interval" or args.trig_check:
                raise InputError("ideal-csg uses interval rotations and requires --trig-mode interval without --trig-check")
            if geometry["kind"] not in ("contains_box", "disjoint_box", "intersects_box", "empty", "nonempty", "genus"):
                raise InputError("ideal-csg requires one 2D or 3D box, empty, nonempty or genus check")
        if ideal_z and (geometry["kind"] != "bounds" or len(geometry["min"]) != 3 or
                       any(v is not None for k in ("min", "max") for v in geometry[k][:2])):
            raise InputError("ideal-csg-z requires one 3D bounds contract on the Z axis only")
        if hybrid:
            def supported(check):
                if check["kind"] == "all":
                    return all(map(supported, check["checks"]))
                return check["kind"] in ("bounds", "contains_box", "disjoint_box", "intersects_box") and len(check["min"]) == 3
            if not supported(geometry):
                raise InputError("hybrid requires 3D bounds, contains_box, disjoint_box, intersects_box or their conjunction")
        engine = args.geometry_engine or "symbolic"
        report.update(geometry=geometry, geometryEngine=engine)
        if args.profile:
            report["geometryProfile"] = args.profile["id"]
        if engine == "native":
            if args.max_call_depth is not None:
                raise InputError("--max-call-depth applies to symbolic execution")
            entry = GeometryEntry(source, roots, args.module, domains, preset=preset)
            return enumerate_geometry(report, entry, domains, geometry, args.max_steps or 1_000_000, args.timeout)
    compiler = series.compile if series is not None else compile_source
    snapshot = series.snapshot if series is not None else None
    extra = {}
    if snapshot is None and mode != "model" and not args.diagnose_use_errors:
        from source_series import SourceSnapshot
        snapshot = SourceSnapshot()
        extra["snapshot"] = snapshot
    program = compiler(source, domains, libraries=roots, geometry=geometry, **extra,
                       continuous=bool(continuous),
                       preset_keys=domains.keys() - preset.explicit if preset else (),
                       diagnose_use_errors=args.diagnose_use_errors,
                       check_primitive_arguments=args.check_primitive_arguments, check_operands=args.check_operands,
                       observe_echo=args.observe_echo, inspect_faces=args.polyhedron_faces,
                       inspect_complexity=args.csg_complexity, suggest_probes=args.suggest_probes,
                       track_probes=args.track_probes, track_signed_slots=args.track_signed_slots,
                       radial_probes=args.radial_probes,
                       ideal_z=ideal_z, ideal_csg=ideal_csg, stl_assets=tuple(args.stl_asset), **target)
    for field in ("radialScale", "radialWallThickness", "radialPosition", "radialAuto"):
        if field in report:
            program[field] = report[field]
    if args.profile:
        program["nativeProfileId"] = args.profile["id"]
    if args.ideal_default_mirror:
        program["idealDefaultMirror"] = True
        program["nativeProfileId"] = os.environ["USVM_OPENSCAD_PROFILE_ID"]
    if hybrid:
        program["hybridGeometry"] = True
    if args.ideal_solver:
        program["idealSolver"] = dict(solver=args.ideal_solver)
        if args.ideal_solver_early:
            program["idealSolverEarly"] = True
        if args.ideal_solver_timing:
            program["idealSolverTiming"] = True
        if args.ideal_solver == "dreal":
            program["idealSolver"]["precision"] = args.dreal_precision or 1e-6
    if args.ideal_resolution is not None:
        program["idealResolution"] = args.ideal_resolution
    if args.batch_splits:
        program["batchSplits"] = True
        report["batchSplits"] = True
    use_diagnostics = program.pop("useDiagnostics", None)
    if use_diagnostics:
        report["useDiagnostics"] = use_diagnostics
    if continuous:
        program["continuousInputs"] = continuous
        if args.trig_mode == "taylor":
            program["trigMode"] = "taylor"
            program["taylorTerms"] = report["taylorTerms"]
        if args.trig_check:
            program["trigCheck"] = args.trig_check
        if args.path_solver:
            program["pathSolver"] = args.path_solver
        if args.interval_max_boxes:
            program["intervalMaxBoxes"] = args.interval_max_boxes
        if args.interval_trace:
            program["intervalTraceLimit"] = args.interval_trace
    if args.share_bindings:
        program["shareBindings"] = True
    if args.small_branch_first:
        program["smallBranchFirst"] = True
    if args.merge_literal_if:
        program["mergeLiteralIf"] = True
    if args.pair_axes:
        program["pairAxes"] = True
    if args.assertion_coverage:
        program["assertionCoverage"] = True
    if args.reclaim_call_nodes:
        program["reclaimCallNodes"] = True
    program["limits"] = {key: value for key, value in (("maxSteps", args.max_steps),
                         ("maxGeometryEvaluations", args.max_geometry_evaluations),
                         ("maxEchoRecords", args.max_echo_records), ("maxNodes", args.max_nodes), ("maxCallDepth", args.max_call_depth)) if value is not None}

    def confirm(analysis, remaining):
        deadline = time.monotonic() + remaining
        scad_profile.verify_profile(args.profile)
        owner = snapshot.replay_owner(source, roots) if snapshot else None
        if geometry is not None and analysis.get("reason") == "postcondition":
            try:
                entry = GeometryEntry(source, roots, args.module, domains, deadline=deadline, preset=preset, entry_owner=owner)
                measurement = entry.observe(analysis["inputs"], geometry, max(0, deadline - time.monotonic()))
                concrete = {"status": "unconfirmed" if measurement["passed"] else "confirmed",
                            "reason": "geometry", "observation": measurement}
                if measurement["passed"]:
                    concrete["checked"] = True
            except (OSError, ValueError, RuntimeError, OverflowError, subprocess.SubprocessError) as error:
                concrete = {"status": "unconfirmed", "reason": str(error)}
        else:
            concrete = replay(source, analysis["inputs"], analysis, libraries=roots,
                              timeout=max(0, deadline - time.monotonic()),
                              final_render=args.polyhedron_faces or args.suggest_probes or args.track_probes or
                              (geometry is not None and geometry["kind"] != "csg_complexity"),
                              use_diagnostics=use_diagnostics, preset=preset, entry_owner=owner, **target)
        if args.profile:
            concrete["profileId"] = args.profile["id"]
        return concrete

    run = series.worker.run if series is not None and series.worker else run_machine
    try:
        report.update(search_candidates(program, run, confirm, args.timeout))
    except subprocess.TimeoutExpired:
        return {**report, "status": "budget_exhausted", "reason": "Symbolic machine timeout"}, 3
    status = report["status"]
    analysis = report["analysis"]
    if ideal_z or ideal_csg:
        return report, {"ideal_satisfied": 0, "ideal_violated": 1, "ideal_mixed": 1}.get(status, 3)
    if use_diagnostics and status in ("no_violation", "observed"):
        if "assertionCoverage" in analysis:
            analysis["assertionCoverage"]["complete"] = False
        return {**report, "status": "unsupported",
                "reason": "Cannot certify a model with a rejected use dependency"}, 3
    if "replay" in report:
        return report, 1 if status == "confirmed" else 3
    if status == "observed":
        return report, 0
    if status == "no_violation":
        if args.check_operands:
            if analysis["metrics"].get("operandChecks", 0) == 0:
                return {**report, "status": "no_operand_checks_reached",
                        "reason": "No selected operation was reached."}, 3
            return report, 0
        if args.check_primitive_arguments:
            if analysis["metrics"].setdefault("primitiveChecks", 0) == 0:
                return {**report, "status": "no_primitive_checks_reached",
                        "reason": "No checked primitive was reached."}, 3
            return report, 0
        if geometry is None and mode != "contract" and analysis["metrics"]["assertionChecks"] == 0:
            if args.observe_echo:
                return {**report, "status": "observed"}, 0
            report.update(status="no_assertions_reached",
                          reason="No assertion was reached. Inspect library entries or select a Boolean contract.")
            return report, 3
        return report, 0
    return report, 3


def execute_series(args):
    from source_series import InputSeries, MachineWorker

    if args.trig_mode != "point" or args.geometry_engine in ("ideal-csg-z", "ideal-csg"):
        raise InputError("--series requires finite symbolic execution")
    rows = read_json_argument(args.series, trig_mode="point")
    if not isinstance(rows, list) or not rows or not all(isinstance(row, dict) for row in rows):
        raise InputError("--series expects a nonempty JSON array of input objects")
    if any(tuple(row) != tuple(rows[0]) for row in rows):
        raise InputError("--series requires the same ordered input names in every row")
    if args.geometry and args.geometry.startswith("@"):
        args.geometry = json.dumps(read_json_argument(args.geometry), allow_nan=False)
    worker = MachineWorker(machine_environment(args.timeout)) if args.reuse_jvm else None
    series = InputSeries(args.reuse_ir, worker)
    results = []
    code = 0
    try:
        for row in rows:
            report, rc = execute(args, series=series, specs=row)
            if series.snapshot:
                series.snapshot.check()
            results.append(report)
            code = max(code, rc)
    finally:
        if worker:
            worker.close()
    starts = worker.starts if worker else sum(
        row["search"]["totals"]["machineRuns"] if "search" in row else 1 for row in results)
    return {"status": "complete", "results": results, "compilations": series.compilations,
            "machineStarts": starts}, code


def main():
    args = make_parser().parse_args()
    if sys.version_info < (3, 11):
        print("OpenSCAD source analysis requires Python 3.11+ (USVM_OPENSCAD_PYTHON).", file=sys.stderr)
        return 2
    profile = None
    try:
        if args.standard or args.enable or args.backend or args.openscad is not None or any(
                key in os.environ for key in ("USVM_OPENSCAD_STANDARD", "USVM_OPENSCAD_EXECUTABLE", "USVM_OPENSCAD_ENABLE", "USVM_OPENSCAD_BACKEND")):
            profile = scad_profile.select_profile(args.standard or scad_profile.standard(), args.openscad, args.enable, args.backend)
        # Preserve the legacy report shape, but reject an incompatible binary
        # on PATH even when no selection flags were supplied.
        active = profile or scad_profile.select_profile(scad_profile.DEFAULT_STANDARD)
        args.profile = profile
        if getattr(args, "geometry", None) is not None and active["backend"] == "CGAL":
            # Only the generated probe is reusable. All machine workers and
            # native replays in this invocation see the same private directory.
            with tempfile.TemporaryDirectory(prefix="usvm-probes-") as tmp:
                key = "USVM_OPENSCAD_PROBE_CACHE"
                previous = os.environ.get(key)
                os.environ[key] = str(Path(tmp).resolve())
                try:
                    report, code = execute(args)
                finally:
                    if previous is None:
                        os.environ.pop(key, None)
                    else:
                        os.environ[key] = previous
        else:
            report, code = execute(args)
        scad_profile.verify_profile(active)
    except (OSError, ValueError, ImportError, RecursionError, subprocess.SubprocessError) as error:
        report, code = {"status": "error", "reason": str(error)}, 2
    if profile is not None:
        report["profile"] = profile
    print(json.dumps(report, ensure_ascii=False, allow_nan=False, indent=2))
    return code


if __name__ == "__main__":
    raise SystemExit(main())
