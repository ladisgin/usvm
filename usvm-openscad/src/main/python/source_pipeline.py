"""Inspect OpenSCAD sources or search a finite input domain and confirm violations."""
import argparse
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile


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


def slider_domains(source):
    """Integer literal assignments with OpenSCAD Customizer [min:step:max] comments."""
    from peg_machine import declarations

    text = source.read_text(encoding="utf-8")
    domains = {}
    if "//" not in text:
        return domains
    for kind, name, span in declarations(text, str(source)):
        if kind != "global":
            continue
        domains.pop(name, None)
        if not re.fullmatch(r"[A-Za-z_]\w*\s*=\s*-?\d+\s*;", text[span.start:span.end].strip()):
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
    analyze = commands.add_parser("analyze", help="execute a model, or check a library entry")
    for cmd in (inspect, analyze):
        cmd.add_argument("source", type=Path, help=".scad file or project directory")
        cmd.add_argument("--entry", help="entry .scad file relative to a project directory")
        cmd.add_argument("-I", "--library", action="append", type=Path, default=[], metavar="DIR",
                         help="extra include/use search directory (repeatable)")
    mode = analyze.add_mutually_exclusive_group()
    mode.add_argument("--function", metavar="NAME", help="check assertions while evaluating a function")
    mode.add_argument("--module", metavar="NAME", help="check assertions while invoking a module")
    mode.add_argument("--contract", metavar="NAME", help="require a named function to return true")
    analyze.add_argument("--inputs", metavar="JSON|@FILE",
                         help='finite choices, e.g. \'{"x":[1,2],"y":{"min":1,"max":10}}\'')
    analyze.add_argument("--max-steps", type=positive_int)
    analyze.add_argument("--max-nodes", type=positive_int)
    analyze.add_argument("--max-call-depth", type=positive_int)
    analyze.add_argument("--timeout", type=positive_int, default=60,
                         help="seconds for each machine or replay subprocess (default: 60)")
    return parser


def run_machine(program, timeout):
    exe = os.environ.get("USVM_OPENSCAD_MACHINE")
    if not exe:
        raise InputError("Invoke the installed usvm-openscad launcher")
    with tempfile.TemporaryDirectory(prefix="usvm-scad-") as tmp:
        file = Path(tmp) / "model.json"
        file.write_text(json.dumps(program, allow_nan=False, separators=(",", ":")), encoding="utf-8")
        result = subprocess.run([exe, "machine", file], capture_output=True, text=True, timeout=timeout)
    if result.returncode:
        raise InputError("Machine rejected the program: " + (result.stderr.strip() or str(result.returncode)))
    return json.loads(result.stdout)


def execute(args):
    from peg_machine import compile_source, discover
    from source_replay import replay

    source, info = choose_source(args)
    if source is None:
        return info, 0
    roots = info
    if args.command == "inspect":
        declarations = discover(source, libraries=roots)
        return {"status": "inspected", "source": str(source), "integerSliders": slider_domains(source),
                **declarations}, 0
    target = {key: getattr(args, key) for key in ("function", "module", "contract")}
    mode = next((key for key, value in target.items() if value is not None), "model")
    if args.inputs is None:
        specs = slider_domains(source) if mode == "model" else {}
        domain_source = "customizer" if specs else "defaults"
    else:
        text = Path(args.inputs[1:]).read_text(encoding="utf-8") if args.inputs.startswith("@") else args.inputs
        specs = json.loads(text, object_pairs_hook=distinct_keys)
        domain_source = "explicit"
    domains = finite_domains(specs, args.max_nodes or 150_000)
    report = {"source": str(source), "mode": mode, "entry": target.get(mode),
              "inputDomains": specs, "domainSource": domain_source}
    program = compile_source(source, domains, libraries=roots, **target)
    program["limits"] = {key: value for key, value in (("maxSteps", args.max_steps),
                         ("maxNodes", args.max_nodes), ("maxCallDepth", args.max_call_depth)) if value is not None}
    try:
        analysis = run_machine(program, args.timeout)
    except subprocess.TimeoutExpired:
        return {**report, "status": "budget_exhausted", "reason": "Symbolic machine timeout"}, 3
    status = analysis["status"]
    report.update(status=status, analysis=analysis)
    if status == "candidate":
        concrete = replay(source, analysis["inputs"], analysis, libraries=roots, timeout=args.timeout, **target)
        report.update(status=concrete["status"], replay=concrete)
        return report, 1 if concrete["status"] == "confirmed" else 3
    if status == "no_violation":
        if mode != "contract" and analysis["metrics"]["assertionChecks"] == 0:
            report.update(status="no_assertions_reached",
                          reason="No assertion was reached. Inspect library entries or select a Boolean contract.")
            return report, 3
        return report, 0
    return report, 3


def main():
    args = make_parser().parse_args()
    if sys.version_info < (3, 11):
        print("OpenSCAD source analysis requires Python 3.11+ (USVM_OPENSCAD_PYTHON).", file=sys.stderr)
        return 2
    try:
        report, code = execute(args)
    except (OSError, ValueError, ImportError, RecursionError, subprocess.SubprocessError) as error:
        report, code = {"status": "error", "reason": str(error)}, 2
    print(json.dumps(report, ensure_ascii=False, allow_nan=False, indent=2))
    return code


if __name__ == "__main__":
    raise SystemExit(main())
