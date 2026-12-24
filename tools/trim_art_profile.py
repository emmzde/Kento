"""Turn ART text dumps from local Kento fixtures into stable app-only Baseline Profile rules."""
from pathlib import Path
import argparse
import re

RULE = re.compile(r"([HSP]*)(Ldev/kento/[A-Za-z0-9_/-]+;(?:->[^\s+]+)?)")
EXCLUDE = re.compile(
    r"(?:Test(?:App|Runner)?;|/R;|/BuildConfig;|/KentoTest|/TestApp|/ComposableSingletons|/fixture|/Fake"
    r"|/QaPcmEngine;|/LocalDownloads;|/RefuselessSse;|/SearchQualityBenchmark;)"
)


def collect(paths):
    flags = {}
    for path in paths:
        for raw in path.read_text("utf-8-sig").splitlines():
            line = raw.strip().split("+", 1)[0]
            # Compiler-generated names and anonymous lambdas are not reproducible between debug and R8.
            if "$" in line or EXCLUDE.search(line):
                continue
            match = RULE.fullmatch(line)
            if not match:
                continue
            marks, descriptor = match.groups()
            if "->" in descriptor and not marks:
                continue
            flags.setdefault(descriptor, set()).update(marks)
    if len(flags) < 100:
        raise SystemExit("Too few stable app rules. Check the input and exercise the app before dumping.")
    return ["".join(f for f in "HSP" if f in flags[d]) + d for d in sorted(flags)]


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("dumps", type=Path, nargs="+")
    args = parser.parse_args()
    rules = collect(args.dumps)
    output = Path(__file__).resolve().parents[1] / "app/src/main/baseline-prof.txt"
    output.write_text("\n".join(rules) + "\n", encoding="utf-8", newline="\n")
    print(f"{len(rules)} class and method rules")
