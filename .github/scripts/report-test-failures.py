#!/usr/bin/env python3
"""
Turns the failing tests of a CI job into something short enough to read: GitHub annotations (::error), the step
summary, and a markdown file that report-test-failures.sh posts as a PR comment.

Why: the Nx / Gradle console logs of a failing job are tens of thousands of lines long, the log API truncates them,
and the check run only says "Process completed with exit code 1". This reads the machine-readable results instead:
  - jest   : the JSON files written by tools/ci/jest-failure-reporter.cjs (one per Nx project)
  - junit  : the XML files Gradle writes under build/test-results (Kotest runs on the JUnit platform)

It never fails the job (exit 0 whatever happens): the test step has already decided the verdict.

Usage: report-test-failures.py <label> <jest|junit> <path> <markdown-out>
  jest : <path> is the directory CI_TEST_REPORT_DIR (the files are in <path>/jest/*.json)
  junit: <path> is the workspace root; agentos/ and factory/ are searched
"""
import glob
import json
import os
import re
import sys
import xml.etree.ElementTree as ET

MAX_FAILURES_SHOWN = 30
MAX_ANNOTATIONS = 10  # GitHub shows at most 10 error annotations per step
MAX_MESSAGE_LINES = 25
MAX_MESSAGE_CHARS = 2500
MAX_COMMENT_CHARS = 60000  # a comment is limited to 65536

ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")


def clean(text):
    """No colour codes, no stack frames of node_modules / the JDK, and a bounded size."""
    lines = []
    for line in ANSI.sub("", text or "").splitlines():
        stripped = line.strip()
        if stripped.startswith("at ") and ("node_modules" in stripped or stripped.startswith(("at java.", "at jdk.", "at org.junit", "at org.gradle", "at io.kotest"))):
            continue
        lines.append(line.rstrip())
    out = "\n".join(lines[:MAX_MESSAGE_LINES])
    if len(lines) > MAX_MESSAGE_LINES:
        out += "\n..."
    return out[:MAX_MESSAGE_CHARS]


def read_jest(directory):
    failures, totals = [], {"tests": 0, "failed": 0, "suitesFailed": 0}
    for path in sorted(glob.glob(os.path.join(directory, "jest", "*.json"))):
        try:
            with open(path, encoding="utf-8") as handle:
                data = json.load(handle)
        except (OSError, ValueError) as error:
            print(f"::warning::could not read {path}: {error}")
            continue
        for key in totals:
            totals[key] += int(data.get("totals", {}).get(key, 0) or 0)
        for failure in data.get("failures", []):
            failures.append(
                {
                    "project": data.get("project", ""),
                    "name": failure.get("name", ""),
                    "file": failure.get("file", ""),
                    "message": clean(failure.get("message", "")),
                }
            )
    return failures, totals


def read_junit(root):
    failures, totals = [], {"tests": 0, "failed": 0, "suitesFailed": 0}
    files = []
    for module in ("agentos", "factory"):
        files += glob.glob(os.path.join(root, module, "**", "build", "test-results", "**", "*.xml"), recursive=True)
    for path in sorted(set(files)):
        try:
            suite_root = ET.parse(path).getroot()
        except (OSError, ET.ParseError) as error:
            print(f"::warning::could not read {path}: {error}")
            continue
        project = os.path.relpath(path, root).split(os.sep)[1] if os.sep in os.path.relpath(path, root) else ""
        for case in suite_root.iter("testcase"):
            totals["tests"] += 1
            problem = case.find("failure")
            if problem is None:
                problem = case.find("error")
            if problem is None:
                continue
            totals["failed"] += 1
            message = (problem.get("message") or "") + "\n" + (problem.text or "")
            failures.append(
                {
                    "project": project,
                    "name": f"{case.get('classname', '')} > {case.get('name', '')}",
                    "file": "",
                    "message": clean(message),
                }
            )
    return failures, totals


def annotation_escape(text):
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def main():
    if len(sys.argv) != 5:
        print(__doc__)
        return 0
    label, kind, path, markdown_out = sys.argv[1:5]
    try:
        failures, totals = read_jest(path) if kind == "jest" else read_junit(path)
    except Exception as error:  # a reporting problem must never hide the real failure
        print(f"::warning::the test report could not be built: {error}")
        return 0

    sha = os.environ.get("PR_HEAD_SHA") or os.environ.get("GITHUB_SHA", "")
    if not failures:
        if os.path.exists(markdown_out):
            os.remove(markdown_out)
        print(f"{label}: no failing test was reported ({totals['tests']} tests read).")
        return 0

    shown = failures[:MAX_FAILURES_SHOWN]
    lines = [
        f"### {label}: {len(failures)} failing test(s) on `{sha[:9]}`",
        "",
        f"Read from the test reports, not the console log. {totals['tests']} tests read, "
        f"{totals['suitesFailed']} suite(s) failed to run.",
        "",
    ]
    for failure in shown:
        where = f" (`{failure['file']}`)" if failure["file"] else ""
        project = f"[{failure['project']}] " if failure["project"] else ""
        lines += [f"<details><summary>{project}{failure['name']}{where}</summary>", "", "```", failure["message"], "```", "", "</details>", ""]
    if len(failures) > len(shown):
        lines.append(f"... and {len(failures) - len(shown)} more failing test(s), not shown.")
    body = "\n".join(lines)[:MAX_COMMENT_CHARS]

    with open(markdown_out, "w", encoding="utf-8") as handle:
        handle.write(body)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write(body + "\n")

    for failure in failures[:MAX_ANNOTATIONS]:
        first = next((line for line in failure["message"].splitlines() if line.strip()), "")
        file_part = f"file={failure['file']}," if failure["file"] else ""
        title = annotation_escape(failure["name"])[:200]
        print(f"::error {file_part}title={title}::{annotation_escape(first[:900])}")
    print(f"{label}: {len(failures)} failing test(s).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
