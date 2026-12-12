#!/usr/bin/env python3
import argparse
import json
import subprocess
import sys

DEFAULT_OWNER = "chebupelka332-pro"
DEFAULT_REPO = "chebupelka332-pro/vericode"
DEFAULT_TITLE = "Vericode Roadmap"

HORIZON_OPTIONS = [
    "Shipped",
    "v0.2.1 (Now)",
    "v0.2.x (Next)",
    "v0.3.0 (Later)",
    "v1.0.0",
]

PRIORITY_OPTIONS = ["High", "Medium", "Low"]

AREA_OPTIONS = [
    "Core & SPI",
    "Java Driver",
    "Go Driver",
    "Hooks & CLI",
    "CI & Governance",
]


def run_gh(args):
    res = subprocess.run(["gh", *args], capture_output=True, text=True)
    if res.returncode != 0:
        err = res.stderr.strip()
        if "read:project" in err or "project" in err and "missing required scopes" in err:
            sys.stderr.write(
                "Error: GitHub CLI token is missing the 'project' scope.\n"
                "Run once in your terminal:\n"
                "  gh auth refresh -h github.com -s project\n"
                "and then re-run:\n"
                "  python3 scripts/sync-project-board.py\n"
            )
            sys.exit(2)
        raise RuntimeError(f"gh {' '.join(args)} failed:\n{err}")
    out = res.stdout.strip()
    return json.loads(out) if out else None


def ensure_project(owner, repo, title):
    listed = run_gh(["project", "list", "--owner", owner, "--limit", "50", "--format", "json"])
    projects = (listed or {}).get("projects", [])
    project = next((p for p in projects if p.get("title") == title), None)
    if project is None:
        project = run_gh(["project", "create", "--owner", owner, "--title", title, "--format", "json"])
        print(f"Created GitHub Project #{project['number']}: {project.get('url')}")
    else:
        print(f"Found GitHub Project #{project['number']}: {project.get('url')}")

    subprocess.run(
        ["gh", "project", "link", str(project["number"]), "--owner", owner, "--repo", repo],
        capture_output=True,
        text=True,
    )
    return project


def load_fields(owner, number):
    data = run_gh(["project", "field-list", str(number), "--owner", owner, "--limit", "50", "--format", "json"])
    return {f["name"]: f for f in (data or {}).get("fields", [])}


def ensure_fields(owner, number):
    fields = load_fields(owner, number)
    desired = [
        ("Horizon", HORIZON_OPTIONS),
        ("Priority", PRIORITY_OPTIONS),
        ("Area", AREA_OPTIONS),
    ]
    created_any = False
    for name, options in desired:
        if name not in fields:
            run_gh(
                [
                    "project",
                    "field-create",
                    str(number),
                    "--owner",
                    owner,
                    "--name",
                    name,
                    "--data-type",
                    "SINGLE_SELECT",
                    "--single-select-options",
                    ",".join(options),
                    "--format",
                    "json",
                ]
            )
            created_any = True
    return load_fields(owner, number) if created_any else fields


def pick_option_id(field, target_name):
    if not field or not target_name:
        return None
    options = field.get("options") or []
    lower = target_name.lower()
    for opt in options:
        if opt["name"].lower() == lower:
            return opt["id"]
    for opt in options:
        if lower in opt["name"].lower() or opt["name"].lower() in lower:
            return opt["id"]
    return None


def map_horizon(issue):
    ms = ((issue.get("milestone") or {}).get("title") or "").lower()
    if issue.get("state") == "closed" or ms.startswith(("v0.1.", "v0.2.0")):
        return "Shipped"
    if ms.startswith("v0.2.1"):
        return "v0.2.1 (Now)"
    if ms.startswith("v0.2.x"):
        return "v0.2.x (Next)"
    if ms.startswith("v0.3"):
        return "v0.3.0 (Later)"
    if ms.startswith("v1.0"):
        return "v1.0.0"
    return "v0.2.1 (Now)"


def map_priority(label_names):
    if "priority:high" in label_names:
        return "High"
    if "priority:medium" in label_names:
        return "Medium"
    return None


def map_area(label_names):
    if "area:driver-go" in label_names and "area:driver-java" not in label_names:
        return "Go Driver"
    if "area:driver-java" in label_names and "area:driver-go" not in label_names:
        return "Java Driver"
    if "area:ci-release" in label_names:
        return "CI & Governance"
    if "area:hooks-cli" in label_names and "area:core" not in label_names:
        return "Hooks & CLI"
    if "area:core" in label_names or ("area:driver-java" in label_names and "area:driver-go" in label_names):
        return "Core & SPI"
    return None


def map_status(issue, label_names):
    if issue.get("state") == "closed":
        return "Done"
    if "status:in-progress" in label_names:
        return "In Progress"
    return "Todo"


def set_single_select(project_id, item_id, field, option_name):
    opt_id = pick_option_id(field, option_name)
    if not field or not opt_id:
        return
    run_gh(
        [
            "project",
            "item-edit",
            "--id",
            item_id,
            "--project-id",
            project_id,
            "--field-id",
            field["id"],
            "--single-select-option-id",
            opt_id,
        ]
    )


def sync_issues(owner, repo, project, fields):
    issues = run_gh(["api", f"repos/{repo}/issues?state=all&per_page=100"])
    real_issues = sorted(
        [i for i in (issues or []) if "pull_request" not in i],
        key=lambda x: x["number"],
    )
    num = str(project["number"])
    project_id = project["id"]
    for issue in real_issues:
        added = run_gh(["project", "item-add", num, "--owner", owner, "--url", issue["html_url"], "--format", "json"])
        item_id = added["id"]
        labels = {lbl["name"] for lbl in issue.get("labels", [])}
        status_val = map_status(issue, labels)
        horizon_val = map_horizon(issue)
        prio_val = map_priority(labels)
        area_val = map_area(labels)

        set_single_select(project_id, item_id, fields.get("Status"), status_val)
        set_single_select(project_id, item_id, fields.get("Horizon"), horizon_val)
        if prio_val:
            set_single_select(project_id, item_id, fields.get("Priority"), prio_val)
        if area_val:
            set_single_select(project_id, item_id, fields.get("Area"), area_val)
        print(f"  Synced #{issue['number']} -> Status={status_val}, Horizon={horizon_val}")


def main():
    parser = argparse.ArgumentParser(description="Create and synchronize the Vericode GitHub Project v2 board.")
    parser.add_argument("--owner", default=DEFAULT_OWNER)
    parser.add_argument("--repo", default=DEFAULT_REPO)
    parser.add_argument("--title", default=DEFAULT_TITLE)
    args = parser.parse_args()

    project = ensure_project(args.owner, args.repo, args.title)
    fields = ensure_fields(args.owner, project["number"])
    sync_issues(args.owner, args.repo, project, fields)
    print(f"Done. Project board URL: {project.get('url')}")


if __name__ == "__main__":
    main()
