"""Per-invocation state for finite OpenSCAD query series."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
import signal
import subprocess
import time


class SourceSnapshot:
    """Remember the bytes the compiler saw, including how each import resolved."""

    def __init__(self):
        self.files = {}
        self.paths = {}
        self.entry = None

    def record(self, path, contents):
        digest = hashlib.sha256(contents).digest()
        if self.files.setdefault(path, digest) != digest:
            raise ValueError(f"Source changed during series: {path}")

    def lookup(self, candidates, target):
        if self.paths.setdefault(candidates, target) != target:
            raise ValueError(f"Library resolution changed during series: {candidates[0]}")

    def check(self):
        for paths, expected in self.paths.items():
            actual = next((path.resolve() for path in paths if path.is_file()), None)
            if actual != expected:
                raise ValueError(f"Library resolution changed during series: {paths[0]}")
        for path, expected in self.files.items():
            with path.open("rb") as stream:
                if hashlib.file_digest(stream, "sha256").digest() != expected:
                    raise ValueError(f"Source changed during series: {path}")

    def replay_owner(self, source, libraries):
        """Reuse resolution of a compiled entry, never the result of its execution."""
        if self.entry is None:
            return None
        from peg_machine import library_paths

        search, owner = self.entry
        self.check()
        if library_paths(source, libraries) != search:
            raise ValueError("Library search path changed before replay")
        return owner


def kill_machine(process):
    if os.name == "posix":
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        except PermissionError:
            # macOS can return EPERM while the last member exits, before poll()
            # exposes its status. Give it time to become waitable.
            try:
                process.wait(timeout=0.5)
            except subprocess.TimeoutExpired:
                process.kill()
    else:
        process.kill()


class MachineWorker:
    """One outstanding request. The deadline covers writing the IR and reading the reply."""

    def __init__(self, env):
        exe = env.get("USVM_OPENSCAD_MACHINE")
        if not exe:
            raise ValueError("Invoke the installed usvm-openscad launcher")
        self.command = [exe, "machine-series"]
        self.env = env
        self.process = None
        self.starts = 0

    @staticmethod
    def exchange(process, request):
        process.stdin.write(request)
        process.stdin.flush()
        return process.stdout.readline()

    def run(self, program, timeout):
        deadline = time.monotonic() + timeout
        request = json.dumps(program, allow_nan=False, separators=(",", ":")).encode() + b"\n"
        if self.process is None:
            self.process = subprocess.Popen(self.command, env=self.env, start_new_session=os.name == "posix",
                                            stdin=subprocess.PIPE, stdout=subprocess.PIPE)
            self.starts += 1
        process = self.process
        # A full pipe can block a write as well as a read. Stop the whole process group
        # before waiting for the I/O thread, including any geometry or libm children.
        with ThreadPoolExecutor(max_workers=1) as io:
            try:
                line = io.submit(self.exchange, process, request).result(timeout=max(0, deadline - time.monotonic()))
                if not line.endswith(b"\n"):
                    raise ValueError("Incomplete machine response")
                answer = json.loads(line)
                if not isinstance(answer, dict) or not isinstance(answer.get("status"), str):
                    raise ValueError("Invalid machine response")
                if answer.pop("restartWorker", False) or answer["status"] == "error":
                    self.close()
                return answer
            except TimeoutError as error:
                self.close(abort=True)
                raise subprocess.TimeoutExpired(self.command, timeout) from error
            except (OSError, ValueError) as error:
                self.close(abort=True)
                # Keep the error visible for this input. Start a clean JVM for the next one.
                return {"status": "error", "reason": str(error)}
            except BaseException:
                # Interrupts must not wait for a blocked I/O thread in the pool's __exit__.
                self.close(abort=True)
                raise

    def close(self, *, abort=False):
        if self.process is None:
            return
        process, self.process = self.process, None
        if not abort:
            try:
                process.stdin.close()
                process.wait(timeout=2)
            except (BrokenPipeError, subprocess.TimeoutExpired):
                abort = True
        if abort:
            kill_machine(process)
            process.wait()
            try:
                process.stdin.close()
            except BrokenPipeError:
                pass
        process.stdout.close()


class InputSeries:
    def __init__(self, reuse_ir, worker):
        self.worker = worker
        self.snapshot = SourceSnapshot() if reuse_ir else None
        self.program = None
        self.compilations = 0
        self.identity = None

    def compile(self, source, domains, **options):
        from peg_machine import compile_source, library_paths

        if self.snapshot is None:
            self.compilations += 1
            return compile_source(source, domains, **options)
        identity = source, library_paths(source, options["libraries"]), tuple(domains), options
        if self.program is None:
            self.identity = identity
            # A directory with one SCAD file may select a symlink to another directory.
            root = source.resolve(strict=True)
            self.snapshot.lookup((source,), root)
            self.program = compile_source(root, domains, snapshot=self.snapshot, **options)
            self.compilations += 1
        elif self.identity != identity:
            raise ValueError("Series requires the same source, libraries, contract and ordered input names")
        self.snapshot.check()
        # The pipeline may attach options and remove diagnostics from the top-level dictionary.
        return self.program | {"inputs": domains}
