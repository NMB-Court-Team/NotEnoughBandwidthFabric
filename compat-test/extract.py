"""Scan mod jars and dump fabric.mod.json metadata + dependency graph.

Reads run-client/mods and run-server/mods, ignores *.jar.disabled, and writes
meta.json next to this script. harness.py consumes that file.

Usage:
    python compat-test/extract.py [--out PATH]
"""
import argparse
import json
import os
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
SIDES = {"client": os.path.join(ROOT, "run-client", "mods"),
         "server": os.path.join(ROOT, "run-server", "mods")}
OUT = os.path.join(HERE, "meta.json")

# Dependency ids that are provided by the platform / project itself, never by a mods/ jar.
PLATFORM = {"minecraft", "java", "fabricloader", "fabric-loader", "fabric", "fabric-api", "fabric-language-kotlin"}

NESTED_PREFIXES = ("META-INF/jars/", "META-INF/jarjar/")


def read_fmj(zf, name="fabric.mod.json"):
    try:
        with zf.open(name) as f:
            return json.loads(f.read().decode("utf-8-sig"))
    except KeyError:
        return None


def dep_keys(meta, field="depends"):
    raw = meta.get(field) or {}
    if isinstance(raw, list):
        return list(raw)
    return list(raw.keys())


def scan_jar(path):
    """Return list of fmj dicts (outer + nested jars) for one top-level jar."""
    out = []
    try:
        with zipfile.ZipFile(path) as zf:
            outer = read_fmj(zf)
            if outer is not None:
                out.append(outer)
            for info in zf.infolist():
                if info.filename.startswith(NESTED_PREFIXES) and info.filename.endswith(".jar"):
                    try:
                        import io
                        data = zf.read(info)
                        with zipfile.ZipFile(io.BytesIO(data)) as nz:
                            nested = read_fmj(nz)
                            if nested is not None:
                                out.append(nested)
                    except Exception as exc:  # noqa: BLE001
                        print(f"  nested scan failed {info.filename}: {exc}", file=sys.stderr)
    except Exception as exc:  # noqa: BLE001
        print(f"  jar scan failed {path}: {exc}", file=sys.stderr)
    return out


def main(out):
    result = {"client": [], "server": []}
    provided = {}  # modid -> list of (side, jarfile)
    for side, directory in SIDES.items():
        if not os.path.isdir(directory):
            continue
        for fn in sorted(os.listdir(directory)):
            if not fn.endswith(".jar"):
                continue  # .jar.disabled ignored: enabled state only
            path = os.path.join(directory, fn)
            metas = scan_jar(path)
            if not metas:
                print(f"WARN no fabric.mod.json: {side}/{fn}", file=sys.stderr)
                result[side].append({"jar": fn, "error": "no fabric.mod.json"})
                continue
            outer = metas[0]
            entry = {
                "jar": fn,
                "id": outer.get("id"),
                "name": outer.get("name"),
                "version": outer.get("version"),
                "environment": outer.get("environment", "*"),
                "depends": dep_keys(outer, "depends"),
                "breaks": dep_keys(outer, "breaks"),
                "provides": list(outer.get("provides") or []),
                "nested_ids": [m.get("id") for m in metas[1:]],
            }
            result[side].append(entry)
            for m in metas:
                mid = m.get("id")
                if mid:
                    provided.setdefault(mid, []).append({"side": side, "jar": fn})
    result["provided"] = provided
    with open(out, "w", encoding="utf-8") as fh:
        json.dump(result, fh, ensure_ascii=False, indent=2)
    print(f"wrote {out}")
    for side in ("client", "server"):
        print(f"== {side}: {len(result[side])} jars ==")
        for e in result[side]:
            deps = [d for d in e.get("depends", []) if d not in PLATFORM]
            print(f"{e.get('id'):<28} env={e.get('environment'):<8} jar={e['jar']}")
            if deps:
                print(f"    deps: {', '.join(deps)}")
            if e.get("breaks"):
                print(f"    breaks: {', '.join(e['breaks'])}")
            if e.get("provides"):
                print(f"    provides: {', '.join(e['provides'])}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description="Scan mod jars and dump fabric.mod.json metadata.")
    ap.add_argument("--out", default=OUT, help="output path (default: %(default)s)")
    main(ap.parse_args().out)
