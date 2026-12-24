"""Run one source query, excluding only complete inputs rejected by native replay."""
import json
import math
import subprocess
import time


def search_candidates(program, run, confirm, timeout):
    """Keep the selected candidate's analysis and replay together.

    Each machine invocation starts from the same IR. Its path guard removes the
    rejected tuples, not their individual coordinates. Node and stack limits
    are peaks. Instruction, observation, box and wall-clock limits span retries.
    """
    deadline = time.monotonic() + timeout
    continuous = program.get("continuousInputs", {})
    size = (math.prod(map(len, program["inputs"].values()))
            if all(lo == hi for lo, hi in continuous.values()) else None)
    limits = program["limits"]
    attempts, excluded, seen = [], [], set()
    totals = dict(machineRuns=0, replays=0, steps=0, geometryEvaluations=0,
                  echoRecords=0, boxesChecked=0, pointsChecked=0, intervalTraceRecords=0)

    def finish(reason):
        # A later "no_violation" only concerns the remaining domain. It cannot
        # certify any previously rejected witness or erase a failed replay.
        selected = attempts[-1] if attempts[-1].get("replay", {}).get("status") == "confirmed" else attempts[0]
        result = dict(selected, status=selected["replay"]["status"])
        if len(attempts) > 1 or excluded:
            result["search"] = {"attempts": attempts, "totals": totals, "reason": reason}
        return result

    current = program
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            if attempts:
                return finish("Search timed out")
            raise subprocess.TimeoutExpired("machine", timeout)
        totals["machineRuns"] += 1
        try:
            analysis = run(current, remaining)
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            if not attempts:
                raise
            timed_out = isinstance(error, subprocess.TimeoutExpired)
            attempts.append({"analysis": {"status": "budget_exhausted" if timed_out else "error",
                                          "reason": "Symbolic machine timeout" if timed_out else str(error)}})
            return finish("Machine failed during retry")
        metrics = analysis.get("metrics", {})
        for key in ("steps", "geometryEvaluations", "boxesChecked", "pointsChecked"):
            totals[key] += metrics.get(key, 0)
        totals["echoRecords"] += len(analysis.get("echoEvents", []))
        totals["intervalTraceRecords"] += len(analysis.get("intervalTrace", []))
        attempt = {"analysis": analysis}
        attempts.append(attempt)
        if analysis["status"] != "candidate":
            if not excluded:
                return {"analysis": analysis, "status": analysis["status"]}
            return finish("Remaining search ended with " + analysis["status"])

        inputs = analysis["inputs"]
        # Python equality conflates false, 0 and -0.0, including inside vectors.
        # Machine witnesses retain the JSON spelling of each finite choice.
        key = json.dumps(inputs, sort_keys=True, allow_nan=False)
        if key in seen:
            return finish("Machine returned an excluded input")
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            attempt["replay"] = {"status": "unconfirmed", "reason": "Search timed out before native replay"}
            return finish("Search timed out")
        totals["replays"] += 1
        replay = attempt["replay"] = confirm(analysis, remaining)
        if replay["status"] == "confirmed":
            return finish("Confirmed witness")
        if not replay.get("checked"):
            return finish("Native replay could not check the candidate")
        if program.get("observation") == "track_probes":
            # Removing an input would change the reference series and lose a frame.
            return finish("Tracking needs the entire input domain")
        if size == len(excluded) + 1:
            return finish("All inputs rejected by native replay")

        seen.add(key)
        excluded.append(inputs)
        # Never mutate shared series IR, a previous request or its limits.
        budget = dict(limits)
        for name, metric, default in (("maxSteps", "steps", 1_000_000),
                                      ("maxGeometryEvaluations", "geometryEvaluations", 512),
                                      ("maxEchoRecords", "echoRecords", 10_000)):
            if totals[metric]:
                budget[name] = limits.get(name, default) - totals[metric]
                if budget[name] <= 0:
                    return finish("Exhausted " + name)
        if "pathSolver" in program:
            # Only the remaining SMT allowance can cross a native rejection.
            # With zero allowance the next machine run still explores intervals.
            solver = analysis.get("pathSolver", {})
            budget["maxPathChecks"] = solver.get("remainingChecks", 0)
            budget["maxPathMillis"] = solver.get("remainingMillis", 0)
        current = program | {"limits": budget, "excludedInputs": excluded.copy()}
        if continuous:
            current["intervalMaxBoxes"] = program.get("intervalMaxBoxes", 1024) - totals["boxesChecked"]
            if current["intervalMaxBoxes"] <= 0:
                return finish("Exhausted intervalMaxBoxes")
            trace = program.get("intervalTraceLimit", 0) - totals["intervalTraceRecords"]
            if trace > 0:
                current["intervalTraceLimit"] = trace
            else:
                current.pop("intervalTraceLimit", None)
