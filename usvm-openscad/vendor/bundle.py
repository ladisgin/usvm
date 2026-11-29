"""Regenerate python-dependencies.zip from the two upstream source distributions.

Pass a Git checkout of https://github.com/BelfrySCAD/openscad_parser followed by
https://files.pythonhosted.org/packages/source/A/Arpeggio/Arpeggio-2.0.3.tar.gz .
The zip contains unmodified Python sources and their upstream MIT licenses.
"""
import argparse
import hashlib
import io
from pathlib import Path, PurePosixPath
import subprocess
import tarfile
import zipfile

PEG_REV = "086f3463b7a870f6a7d53bee79a5f4eef119b374"
ARPEGGIO_SHA256 = "9e85ad35cfc6c938676817c7ae9a1000a7c72a34c71db0c687136c460d12b85e"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("peg_checkout", type=Path)
    parser.add_argument("arpeggio_archive", type=Path)
    parser.add_argument("--output", type=Path, default=Path(__file__).with_name("python-dependencies.zip"))
    args = parser.parse_args()
    archive = subprocess.check_output([
        "git", "-C", args.peg_checkout, "archive", "--format=zip", PEG_REV, "src/openscad_parser", "LICENSE",
    ])
    with zipfile.ZipFile(io.BytesIO(archive)) as source:
        files = {name.removeprefix("src/"): source.read(name) for name in source.namelist() if name.endswith(".py")}
        files["openscad_parser/LICENSE"] = source.read("LICENSE")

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
