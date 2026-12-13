#!/usr/bin/env python3
"""Require the full JDT build, native tests and no new compiler/API diagnostics.

Reads the same ECJ XML and Tycho API Tools XML formats as Jenkins Warnings NG.
Diagnostic fingerprints omit line numbers so moving unchanged code is harmless;
counts are retained so adding a second occurrence cannot hide behind an old one.
"""

import argparse
from collections import Counter
import json
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET


COMPILER_MODULES = (
    "org.eclipse.jdt.core.manipulation", "org.eclipse.jdt.ui",
    "org.eclipse.jdt.ui.tests", "org.eclipse.jdt.text.tests",
    "org.eclipse.jdt.ui.tests.refactoring",
)
API_MODULES = ("org.eclipse.jdt.core.manipulation", "org.eclipse.jdt.ui")
TEST_MODULES = COMPILER_MODULES[2:]
SIGNATURE_FIELDS = ("tool", "module", "file", "severity", "category", "kind", "message", "identity")
ADDED_TEST_CLASSES = (
    "MultiFileCleanUpScopeExpansionTest", "CleanUpCategoryPreservationTest",
    "CoordinatedCleanUpChangeTest", "CoordinatedCleanUpPreviewTest",
    "CoordinatedCleanUpPreviewViewerTest", "StaticInnerClassMultifileCleanUpTest",
)
ADDED_IMPORT_TESTS = (
    "testGeneratedModuleChangeJoinsSourceOnlyPreviewAndUndoesEveryFile",
    "testSharedDescriptorConnectsCandidatesAndContributorsButNotIndependentImports",
    "testExistingModuleEditsAndUnchangedSourceRemainCoordinated",
)


def manifest(path):
    data = json.loads(Path(path).read_text())
    candidates = data.get("candidates", [])
    if not 1 <= len(candidates) <= 4:
        raise ValueError("Exactly one to four candidate commits are required")
    entries = [{"name": "baseline", "sha": data["baseline"], "skip_tests": True}]
    for candidate in candidates:
        name = candidate.get("name", "")
        if not re.fullmatch(r"[a-z][a-z0-9-]{0,40}", name) or name == "baseline":
            raise ValueError(f"Invalid candidate name: {name!r}")
        entries.append({"name": name, "sha": candidate["sha"], "skip_tests": False})
    if len({entry["name"] for entry in entries}) != len(entries):
        raise ValueError("Candidate names must be distinct")
    if any(not re.fullmatch(r"[0-9a-f]{40}", entry["sha"]) for entry in entries):
        raise ValueError("Every source must be a complete Git commit SHA")
    return entries


def normalized(value, root):
    return value.replace("\\", "/").replace(root.as_posix() + "/", "")


def compiler_reports(root):
    records, reports = [], []
    for path in sorted(root.glob("*/target/compilelogs/*.xml")):
        xml = ET.parse(path).getroot()
        if xml.tag != "compiler":
            raise ValueError(f"Unexpected compiler report format: {path}")
        module = path.relative_to(root).parts[0]
        reports.append(module)
        for source in xml.findall("./sources/source"):
            for problem in source.findall("./problems/problem"):
                message = problem.find("message")
                if message is None or not message.get("value") or not problem.get("severity"):
                    raise ValueError(f"Incomplete compiler diagnostic: {path}")
                records.append({
                    "tool": "compiler", "module": module,
                    "file": normalized(source.get("path", ""), root),
                    "severity": problem.get("severity", "").upper(),
                    "category": problem.get("categoryID", ""),
                    "kind": problem.get("id", ""),
                    "message": normalized(message.get("value"), root),
                    "identity": "", "line": problem.get("line", ""),
                })
    missing = set(COMPILER_MODULES) - set(reports)
    if missing:
        raise ValueError(f"Compiler reports missing for: {sorted(missing)}")
    return records, sorted(set(reports))


def api_reports(root):
    records, reports = [], []
    for path in sorted(root.glob("*/target/apianalysis/*.xml")):
        xml = ET.parse(path).getroot()
        if xml.tag != "report":
            raise ValueError(f"Unexpected API Tools report format: {path}")
        module = path.relative_to(root).parts[0]
        reports.append(module)
        for issue in xml.findall("./issue"):
            message = issue.findtext("message", "")
            if not message:
                raise ValueError(f"Incomplete API diagnostic: {path}")
            records.append({
                "tool": "api", "module": issue.findtext("moduleName", module),
                "file": normalized(issue.findtext("fileName", ""), root),
                "severity": issue.findtext("severity", "ERROR"),
                "category": issue.findtext("category", ""),
                "kind": issue.findtext("type", ""),
                "message": normalized(message, root),
                "identity": issue.findtext("additionalAttributes", ""),
                "line": issue.findtext("lineStart", ""),
            })
    missing = set(API_MODULES) - set(reports)
    if missing:
        raise ValueError(f"API analysis did not produce reports for: {sorted(missing)}")
    return records, sorted(set(reports))


def native_tests(root, skip):
    totals = {"executed": 0, "failures": 0, "errors": 0, "skipped": 0}
    modules = Counter()
    executed, skipped = set(), set()
    for path in sorted(root.glob("*/target/surefire-reports/TEST-*.xml")):
        xml = ET.parse(path).getroot()
        module = path.relative_to(root).parts[0]
        for case in xml.iter("testcase"):
            totals["executed"] += 1
            modules[module] += 1
            identity = (case.get("classname", ""), case.get("name", "").split("[", 1)[0])
            executed.add(identity)
            if case.find("skipped") is not None:
                skipped.add(identity)
            for kind in ("failure", "error", "skipped"):
                if case.find(kind) is not None:
                    totals[{"failure": "failures", "error": "errors", "skipped": "skipped"}[kind]] += 1
        for suite in xml.iter("testsuite"):
            # Some initialization failures do not have a testcase element.
            if any(int(suite.get(kind, "0")) for kind in ("failures", "errors")):
                totals["failed_reports"] = totals.get("failed_reports", 0) + 1
    if not skip:
        missing = set(TEST_MODULES) - set(modules)
        if missing:
            raise ValueError(f"No native test executions recorded for: {sorted(missing)}")
        required = set()
        tests_root = root / "org.eclipse.jdt.ui.tests/ui/org/eclipse/jdt/ui/tests"
        for name in ADDED_TEST_CLASSES:
            source = tests_root / "quickfix" / (name + ".java")
            if source.is_file():
                methods = re.findall(r"^\tpublic void (test\w+)\s*\(", source.read_text(), re.MULTILINE)
                if not methods:
                    raise ValueError(f"No declared regression methods in {source}")
                required.update(("org.eclipse.jdt.ui.tests.quickfix." + name, method) for method in methods)
        imports = (tests_root / "core/ImportOrganizeTest25.java").read_text()
        for method in ADDED_IMPORT_TESTS:
            if re.search(r"^\tpublic void " + method + r"\s*\(", imports, re.MULTILINE):
                required.add(("org.eclipse.jdt.ui.tests.core.ImportOrganizeTest25", method))
        missing = required - executed
        if missing or required & skipped:
            raise ValueError(f"Added regressions missing or skipped: {sorted(missing | (required & skipped))}")
        totals["required_regressions"] = len(required)
    totals["modules"] = dict(modules)
    return totals


def collect(args):
    root = Path(args.source).resolve()
    output = Path(args.output)
    data = {"name": args.name, "sha": args.sha, "build_outcome": args.build_outcome,
            "skip_tests": args.skip_tests, "diagnostics": [], "problems": []}
    actual = subprocess.check_output(["git", "-C", str(root), "rev-parse", "HEAD"], text=True).strip()
    if actual != args.sha:
        data["problems"].append(f"Built source {actual} differs from requested source {args.sha}")
    for tool, reader in (("compiler", compiler_reports), ("api", api_reports)):
        try:
            records, reports = reader(root)
            data["diagnostics"].extend(records)
            data[tool + "_reports"] = reports
        except (ValueError, ET.ParseError) as error:
            data["problems"].append(str(error))
    try:
        data["tests"] = native_tests(root, args.skip_tests)
    except (ValueError, ET.ParseError) as error:
        data["problems"].append(str(error))
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(data, indent=2) + "\n")
    print(json.dumps({key: value for key, value in data.items() if key != "diagnostics"}, indent=2))
    print(f"Compiler/API diagnostics recorded: {len(data['diagnostics'])}")


def counts(data):
    return Counter(tuple(item.get(key, "") for key in SIGNATURE_FIELDS) for item in data["diagnostics"])


def compare(args):
    entries = manifest(args.manifest)
    reports = Path(args.reports)
    failures, loaded = [], {}
    for entry in entries:
        path = reports / (entry["name"] + ".json")
        if not path.is_file():
            failures.append(f"Missing completed report: {entry['name']}")
            continue
        data = json.loads(path.read_text())
        loaded[entry["name"]] = data
        if any(data.get(key) != entry[key] for key in ("name", "sha", "skip_tests")):
            failures.append(f"Report identity does not match manifest: {entry['name']}")
        if data.get("build_outcome") != "success":
            failures.append(f"Build did not succeed: {entry['name']}")
        failures.extend(f"{entry['name']}: {error}" for error in data.get("problems", []))
        tests = data.get("tests", {})
        if any(tests.get(key, 0) for key in ("failures", "errors", "failed_reports")):
            failures.append(f"Native test failures: {entry['name']}: {tests}")
        for issue in data["diagnostics"]:
            if issue["severity"] == "ERROR" or issue["category"] == "RESOLVER_ERROR":
                failures.append(f"{entry['name']}: {issue['tool']} error: {issue['message']}")
    baseline = loaded.get("baseline")
    if baseline:
        for entry in entries[1:]:
            candidate = loaded.get(entry["name"])
            if not candidate:
                continue
            for kind in ("compiler_reports", "api_reports"):
                missing = set(baseline.get(kind, [])) - set(candidate.get(kind, []))
                if missing:
                    failures.append(f"{entry['name']}: reports missing relative to baseline: {sorted(missing)}")
            added = counts(candidate) - counts(baseline)
            for signature, count in sorted(added.items()):
                issue = dict(zip(SIGNATURE_FIELDS, signature))
                failures.append(f"{entry['name']}: {count} new {issue['tool']} diagnostic(s): "
                                f"{issue['file']} {issue['kind']}: {issue['message']}")
            tests = candidate.get("tests", {})
            print(f"{entry['name']} {entry['sha']}: {tests.get('executed', 0)} test executions; "
                  f"{tests.get('skipped', 0)} skipped; {sum(added.values())} new compiler/API diagnostics")
    if failures:
        for failure in failures:
            print(f"ERROR: {failure}", file=sys.stderr)
        return 1
    print("All candidate builds, native tests and compiler/API diagnostic comparisons passed.")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    plan = commands.add_parser("plan")
    plan.add_argument("--manifest", required=True)
    record = commands.add_parser("collect")
    for name in ("source", "name", "sha", "build-outcome", "output"):
        record.add_argument("--" + name, required=True)
    record.add_argument("--skip-tests", action="store_true")
    check = commands.add_parser("compare")
    check.add_argument("--manifest", required=True)
    check.add_argument("--reports", required=True)
    args = parser.parse_args()
    if args.command == "plan":
        print(json.dumps({"include": manifest(args.manifest)}, separators=(",", ":")))
    elif args.command == "collect":
        collect(args)
    else:
        return compare(args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
