"""Rebuild Kento's offline directory. A license change must be reviewed before any new snapshot can ship."""
import argparse
import datetime
import gzip
import hashlib
import json
from pathlib import Path
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "data/src/main/assets"
SOURCES = {
    "models.dev.license": ("https://raw.githubusercontent.com/anomalyco/models.dev/dev/LICENSE",
                          "dc2dc41c9fea2fd3c41c21c6f484844cab367800b88ff24781f980ad3a9d160a"),
    "litellm.license": ("https://raw.githubusercontent.com/BerriAI/litellm/main/LICENSE",
                        "4a5f5d029fb0fa6410cc3d416093d1f41571f0911f04b518088a54ea335bab30"),
    "api.json": ("https://models.dev/api.json", None),
    "model_prices_and_context_window.json": (
        "https://raw.githubusercontent.com/BerriAI/litellm/main/model_prices_and_context_window.json", None),
}


def fetch(directory: Path, online: bool) -> dict:
    inputs = {}
    for name, (url, pinned) in SOURCES.items():
        file = directory / name
        if online:
            with urllib.request.urlopen(url, timeout=45) as response:
                raw = response.read(16_777_217)
            if len(raw) > 16_777_216:
                raise ValueError(f"Unexpectedly large download: {name}")
            file.write_bytes(raw)
        raw = file.read_bytes()
        if pinned and hashlib.sha256(raw).hexdigest() != pinned:
            raise ValueError(f"Review upstream {name} before bundling")
        inputs[name] = raw
    return inputs


def build(inputs: dict) -> None:
    rows = {}
    for provider, spec in json.loads(inputs["api.json"]).items():
        for key, m in spec.get("models", {}).items():
            limit = m.get("limit") or {}
            modalities = (m.get("modalities") or {}).get("input")
            cost = m.get("cost") or {}
            rows[f"{provider}/{key}"] = [
                limit.get("context"), limit.get("output"), m.get("tool_call"),
                "image" in modalities if modalities else None,
                "pdf" in modalities if modalities else None,
                m.get("reasoning"), cost.get("input"), cost.get("output"), cost.get("cache_read"),
                "models.dev", m.get("family"), m.get("temperature"),
            ]
    for key, m in json.loads(inputs["model_prices_and_context_window.json"]).items():
        provider = m.get("litellm_provider")
        if not provider or m.get("mode") not in ("chat", "responses"):
            continue
        model = key.removeprefix(provider + "/")

        def rate(field):
            value = m.get(field)
            return round(value * 1_000_000, 10) if isinstance(value, (int, float)) and value >= 0 else None

        rows.setdefault(f"{provider}/{model}", [
            m.get("max_input_tokens"), m.get("max_output_tokens"), m.get("supports_function_calling"),
            m.get("supports_vision"), m.get("supports_pdf_input"), m.get("supports_reasoning"),
            rate("input_cost_per_token"), rate("output_cost_per_token"),
            rate("cache_read_input_token_cost"), "LiteLLM", None, None,
        ])
    if len(rows) < 500:
        raise ValueError("Empty or incompatible directory")
    output = ASSETS / "knowledge"
    output.mkdir(parents=True, exist_ok=True)
    licenses = ASSETS / "licenses"
    licenses.mkdir(parents=True, exist_ok=True)
    for name, (_, digest) in SOURCES.items():
        if digest:
            (licenses / (name + ".txt")).write_bytes(inputs[name])
    payload = {"date": datetime.datetime.now(datetime.timezone.utc).date().isoformat(), "models": rows}
    packed = json.dumps(payload, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()
    (output / "models.json.gz").write_bytes(gzip.compress(packed, mtime=0))
    print(f"Wrote {len(rows)} records, excluding enterprise content and unneeded metadata.")


if __name__ == "__main__":
    arguments = argparse.ArgumentParser()
    arguments.add_argument("--offline", type=Path, help="previously downloaded license files and catalogs")
    args = arguments.parse_args()
    with tempfile.TemporaryDirectory() as temp:
        build(fetch(args.offline or Path(temp), online=not args.offline))
