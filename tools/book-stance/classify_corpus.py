#!/usr/bin/env python3
"""Classify the public corpus with the desktop importer and report per-book evidence."""
import argparse
import os
import subprocess
from pathlib import Path

from run import ROOT, QUESTIONS_PATH, OUT_CACHE_DEFAULT


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--corpus", type=Path, required=True)
    parser.add_argument("--cache", type=Path, default=OUT_CACHE_DEFAULT / "classification")
    args = parser.parse_args()
    gradle = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    subprocess.run([
        str(gradle), ":desktopApp:prepareBookStanceCorpus", "--quiet",
        "-Pstance.entry=classify", f"-Pstance.questions={QUESTIONS_PATH}",
        f"-Pstance.corpus={args.corpus.expanduser().resolve()}", f"-Pstance.cache={args.cache.resolve()}",
    ], cwd=ROOT, check=True)


if __name__ == "__main__":
    main()
