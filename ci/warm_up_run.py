#!/usr/bin/env python3
"""The newest run of the warm-up workflow (.github/workflows/warm-up.yml) whose "before" screenshots can be trusted.

Usage: warm_up_run.py <owner/repo> <default branch> [--sha <commit>] [--exclude <run id>]
Prints the run's id, or nothing if there is none. Needs the GitHub CLI with a token that can read Actions.
--sha: only a run for that commit (screens.yml: the commit a pull request branched off).
--exclude: not this run (the warm-up looking for the screenshots of an earlier run).

The warm-up stores the "before" screenshots of each commit of the default branch as artifacts named screens-before-*.
Any run can upload artifacts with such names, so a run counts only if it is certain to have run the default branch's
own warm-up workflow on a commit of that branch:
- the workflow file is .github/workflows/warm-up.yml, started by a push, the schedule or the Actions tab (never by a
  pull request), in this repository and on the default branch;
- its commit is on the default branch (a push of a tag named like the branch reports that name as well).
Such a run built and ran only code that passed the default branch's protection. The screenshots are additionally
keyed by everything they depend on (ci/screens.py), so a matching key means the same APK, screen and emulator.
"""
import argparse
import json
import subprocess
import sys

WORKFLOW = ".github/workflows/warm-up.yml"
EVENTS = {"push", "schedule", "workflow_dispatch"}


def api(path):
    r = subprocess.run(["gh", "api", path], capture_output=True, text=True, stdin=subprocess.DEVNULL, timeout=60)
    if r.returncode != 0:
        raise RuntimeError(f"gh api {path}: {r.stderr.strip()}")
    return json.loads(r.stdout)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("repo")
    parser.add_argument("branch")
    parser.add_argument("--sha")
    parser.add_argument("--exclude", type=int)
    args = parser.parse_args()
    query = f"repos/{args.repo}/actions/workflows/warm-up.yml/runs?branch={args.branch}&per_page=30"
    if args.sha:
        query += f"&head_sha={args.sha}"
    on_branch = {}
    for run in api(query)["workflow_runs"]:  # newest first
        if (run["id"] == args.exclude or run["event"] not in EVENTS or run["head_branch"] != args.branch
                or run["path"] != WORKFLOW or (run.get("head_repository") or {}).get("full_name") != args.repo
                or (args.sha and run["head_sha"] != args.sha)):
            continue
        sha = run["head_sha"]
        if sha not in on_branch:
            # "behind" or "identical": the run's commit is the branch's tip or one of its ancestors.
            status = api(f"repos/{args.repo}/compare/{args.branch}...{sha}")["status"]
            on_branch[sha] = status in ("behind", "identical")
        if not on_branch[sha]:
            continue
        artifacts = api(f"repos/{args.repo}/actions/runs/{run['id']}/artifacts?per_page=100")["artifacts"]
        if any(a["name"].startswith("screens-before-") and not a["expired"] for a in artifacts):
            print(run["id"])
            return


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, KeyError, ValueError) as e:
        # Without the screenshots the run takes them itself: report, but do not fail.
        print(f"warm_up_run.py: {e}", file=sys.stderr)
