"""Check installed connector journeys and publish only independently verified layout repairs."""
import json
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REPORT = ROOT / "build/health/report.json"
BASELINE = ROOT / "build/health-baseline/pages.json"
LAYOUTS = ROOT / "sources/src/main/kotlin/com/pyramanga/app/data/remote/sources/VerifiedReaderLayouts.kt"
CANDIDATES = (
    ".reading-content .page-break img, .reading-content img.wp-manga-chapter-img",
    "#readerarea img:not([src*=logo]), .reader-area img:not([src*=logo])",
)
GRADLE = str(ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew"))

def probe(ids=()):
    REPORT.unlink(missing_ok=True)
    command = [GRADLE, "smokeSources"]
    if ids:
        command.append("-PsourceIds=" + ",".join(sorted(ids)))
    run = subprocess.run(command, cwd=ROOT)
    if not REPORT.exists():
        raise RuntimeError(f"Source runner failed before it produced results ({run.returncode})")
    rows = json.loads(REPORT.read_text(encoding="utf-8"))
    expected = set(ids) or {row["id"] for row in json.loads((ROOT / "index.json").read_text(encoding="utf-8"))["sources"]}
    if len(rows) != len(expected) or {row["id"] for row in rows} != expected:
        raise ValueError("Source run did not cover the requested catalogue")
    return {row["id"]: row for row in rows}

def write_layouts(template, overrides):
    entries = "".join(f'    "{key}" to "{value}",\n' for key, value in sorted(overrides.items()))
    LAYOUTS.write_text(template + entries + ")\n", encoding="utf-8", newline="\n")

def compare(row, history):
    for chapter, count in row["chapters"].items():
        previous = history.get(row["id"], {}).get(chapter, 0)
        if count < previous:
            row.update(status="failed", stage="pages", kind="PAGE_COUNT",
                       error=f"Chapter lost pages ({count} of {previous})")
    return row

def main():
    history = json.loads(BASELINE.read_text(encoding="utf-8")) if BASELINE.exists() else {}
    rows = {key: compare(row, history) for key, row in probe().items()}
    saved = LAYOUTS.read_text(encoding="utf-8")
    template = saved.split("= mapOf(\n", 1)[0] + "= mapOf(\n"
    accepted = dict(re.findall(r'^    "([a-z0-9_-]+)" to "([^"]+)",$', saved, re.M))
    try:
        for candidate in CANDIDATES:
            pending = {key for key, row in rows.items()
                       if row["configurableLayout"] and (
                           row["stage"] == "pages" and row["kind"] in {"STRUCTURE_CHANGED", "PAGE_COUNT"}
                           or row["stage"] == "images" and "HTTP 404" in row.get("error", "")
                       )
                       and re.fullmatch(r"[a-z0-9_-]+", key) and accepted.get(key) != candidate}
            if not pending:
                break
            write_layouts(template, {**accepted, **dict.fromkeys(pending, candidate)})
            trials = probe(pending)
            for key, row in trials.items():
                compare(row, history)
                if row["status"] == "ok" and len(row["chapters"]) >= 2 and min(row["chapters"].values()) >= 2:
                    accepted[key] = candidate
                    rows[key] = {**row, "repaired": True}
    finally:
        write_layouts(template, accepted)

    for key, row in rows.items():
        if row["status"] == "ok":
            entries = history.setdefault(key, {})
            entries.update(row["chapters"])
            history[key] = dict(list(entries.items())[-120:])
    BASELINE.parent.mkdir(parents=True, exist_ok=True)
    BASELINE.write_text(json.dumps(history, sort_keys=False), encoding="utf-8")
    REPORT.write_text(json.dumps(list(rows.values()), ensure_ascii=False, indent=2), encoding="utf-8")
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(summary, "a", encoding="utf-8") as out:
            out.write("| Source | Status | Stage | Verified pages in complete chapters |\n|---|---|---|---:|\n")
            for key, row in sorted(rows.items()):
                status = "repaired" if row.get("repaired") else row["status"]
                out.write(f"| {key} | {status} | {row['stage']} | {sum(row['chapters'].values())} |\n")
    if not os.environ.get("GITHUB_ACTIONS") and any(r["status"] != "ok" for r in rows.values()):
        return 1
    return 0

if __name__ == "__main__":
    sys.exit(main())
