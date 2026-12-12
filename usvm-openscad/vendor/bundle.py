"""Regenerate python-dependencies.zip from the two upstream source distributions.

Pass a Git checkout of https://github.com/BelfrySCAD/openscad_parser followed by
https://files.pythonhosted.org/packages/source/A/Arpeggio/Arpeggio-2.0.3.tar.gz .
The bundle applies versioned OpenSCAD token rules and support for positional loop iterators.
"""
import argparse
import hashlib
import io
from pathlib import Path, PurePosixPath
import subprocess
import tarfile
import tempfile
import zipfile

PEG_REV = "086f3463b7a870f6a7d53bee79a5f4eef119b374"
ARPEGGIO_SHA256 = "9e85ad35cfc6c938676817c7ae9a1000a7c72a34c71db0c687136c460d12b85e"


def apply_lexer(files):
    for name in ("tokens_2021.py", "unicode_16.py", "UNICODE-LICENSE"):
        files["openscad_parser/" + name] = Path(__file__).with_name(name).read_bytes()

    path = "openscad_parser/grammar.py"
    grammar = files[path].decode()
    start, end = grammar.index("def TOK_ID():"), grammar.index("def TOK_DQUOTE():")
    files[path] = (grammar[:start] + """from .tokens_2021 import identifier_pattern, keyword_pattern, modern, number_pattern


def _keyword(name):
    return _(keyword_pattern(name), str_repr=name) if modern() else Kwd(name)


def TOK_ID():
    return _(identifier_pattern(), str_repr='string')


def TOK_NUMBER():
    return _(number_pattern())


""" + grammar[end:].replace("return Kwd(", "return _keyword(")).encode()

    path = "openscad_parser/__init__.py"
    files[path] = files[path].replace(
        b"from arpeggio import ParserPython", b"from arpeggio import ParserPython\nfrom .tokens_2021 import whitespace"
    ).replace(b"memoization=True,", b"ws=whitespace(), memoization=True,")
    path = "openscad_parser/ast/builder.py"
    files[path] = files[path].replace(
        b"from .nodes import *", b"from .nodes import *\nfrom ..tokens_2021 import identifier_name, number_value"
    ).replace(b"name=str(node.value),", b"name=identifier_name(str(node.value)),").replace(
        b"val=float(value),", b"val=number_value(str(value)),"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("peg_checkout", type=Path)
    parser.add_argument("arpeggio_archive", type=Path)
    parser.add_argument("--output", type=Path, default=Path(__file__).with_name("python-dependencies.zip"))
    args = parser.parse_args()
    archive = subprocess.check_output([
        "git", "-C", args.peg_checkout, "archive", "--format=zip", PEG_REV, "src/openscad_parser", "LICENSE",
    ])
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        with zipfile.ZipFile(io.BytesIO(archive)) as source:
            source.extractall(root)
        patch = Path(__file__).with_name("loop-iterators.patch").resolve()
        # TMPDIR may be inside another checkout. Apply paths from the archive root.
        subprocess.run(["git", "--git-dir=.git", "--work-tree=.", "apply", str(patch)], cwd=root, check=True)
        files = {
            path.relative_to(root / "src").as_posix(): path.read_bytes()
            for path in (root / "src").rglob("*.py")
        }
        files["openscad_parser/LICENSE"] = (root / "LICENSE").read_bytes()

    apply_lexer(files)

    data = args.arpeggio_archive.read_bytes()
    if hashlib.sha256(data).hexdigest() != ARPEGGIO_SHA256:
        parser.error("unexpected SHA-256 for Arpeggio 2.0.3")
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as source:
        for member in source.getmembers():
            name = PurePosixPath(member.name).relative_to("Arpeggio-2.0.3")
            if name.parent == PurePosixPath("arpeggio") and name.suffix == ".py":
                files[str(name)] = source.extractfile(member).read()
        files["arpeggio/LICENSE"] = source.extractfile("Arpeggio-2.0.3/LICENSE").read()

    with zipfile.ZipFile(args.output, "w") as bundle:
        for name, content in sorted(files.items()):
            entry = zipfile.ZipInfo(name)
            entry.create_system = 3
            entry.external_attr = 0o100644 << 16
            bundle.writestr(entry, content, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)


if __name__ == "__main__":
    main()
