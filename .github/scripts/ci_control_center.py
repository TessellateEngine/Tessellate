#!/usr/bin/env python3
"""Generic GitHub Actions workflow control center."""
from __future__ import annotations

import base64
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import PurePosixPath

import yaml

REPO = os.environ["GITHUB_REPOSITORY"]
TOKEN = os.environ["GH_TOKEN"]
API = "https://api.github.com"
SUMMARY = os.environ.get("GITHUB_STEP_SUMMARY")


def emit(message: str) -> None:
    print(message)
    if SUMMARY:
        with open(SUMMARY, "a", encoding="utf-8") as stream:
            stream.write(message + "\n")


def request(method: str, path: str, payload=None):
    url = path if path.startswith("https://") else API + path
    headers = {
        "Accept": "application/vnd.github+json",
        "Authorization": f"Bearer {TOKEN}",
        "X-GitHub-Api-Version": "2022-11-28",
    }
    data = None
    if payload is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=30) as response:
            body = response.read()
            if not body:
                return None
            return json.loads(body.decode("utf-8"))
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"GitHub API returned HTTP {exc.code}: {detail}") from exc
    except urllib.error.URLError as exc:
        raise RuntimeError(f"GitHub API request failed: {exc.reason}") from exc


def workflows():
    result = request("GET", f"/repos/{REPO}/actions/workflows?per_page=100")
    return result.get("workflows", [])


def resolve_workflow(selector: str):
    if not selector:
        raise RuntimeError("Provide workflow_file for this operation.")
    available = workflows()
    matches = [
        item for item in available
        if str(item["id"]) == selector
        or item["path"] == selector
        or PurePosixPath(item["path"]).name == selector
    ]
    if len(matches) != 1:
        if not matches:
            raise RuntimeError(f"No workflow matches '{selector}'. Run the discover operation.")
        raise RuntimeError(f"'{selector}' matches multiple workflows. Use its full path or numeric ID.")
    return matches[0]


def workflow_definition(item):
    path = urllib.parse.quote(item["path"], safe="/")
    result = request("GET", f"/repos/{REPO}/contents/{path}")
    encoded = result.get("content", "")
    raw = base64.b64decode(encoded)
    # BaseLoader keeps GitHub's 'on' key as a string instead of YAML 1.1 boolean.
    definition = yaml.load(raw.decode("utf-8"), Loader=yaml.BaseLoader) or {}
    if not isinstance(definition, dict):
        raise RuntimeError("Workflow YAML must contain a mapping at its root.")
    return definition


def normalize_inputs(item, supplied):
    definition = workflow_definition(item)
    dispatch = definition.get("on", {}).get("workflow_dispatch")
    if dispatch is None:
        raise RuntimeError(f"{item['name']} does not declare workflow_dispatch.")
    declared = dispatch.get("inputs", {}) or {}
    unknown = sorted(set(supplied) - set(declared))
    if unknown:
        raise RuntimeError("Unknown input(s): " + ", ".join(unknown))
    normalized = {}
    for name, spec in declared.items():
        spec = spec or {}
        if name not in supplied:
            if spec.get("required") == "true" and "default" not in spec:
                raise RuntimeError(f"Missing required input: {name}")
            continue
        value = supplied[name]
        kind = spec.get("type", "string")
        if kind == "boolean":
            if not isinstance(value, bool):
                raise RuntimeError(f"Input '{name}' must be true or false (JSON boolean).")
            normalized[name] = "true" if value else "false"
        elif kind == "choice":
            options = spec.get("options", []) or []
            if str(value) not in options:
                raise RuntimeError(f"Input '{name}' must be one of: {', '.join(options)}")
            normalized[name] = str(value)
        elif kind == "number":
            if isinstance(value, bool) or not isinstance(value, (int, float)):
                raise RuntimeError(f"Input '{name}' must be a JSON number.")
            normalized[name] = str(value)
        elif kind in ("string", "environment"):
            if not isinstance(value, str):
                raise RuntimeError(f"Input '{name}' must be a JSON string.")
            normalized[name] = value
        else:
            raise RuntimeError(f"Unsupported GitHub input type '{kind}' for '{name}'.")
    if len(normalized) > 25:
        raise RuntimeError("GitHub workflow_dispatch accepts at most 25 inputs.")
    return normalized


def require_run_id():
    value = os.environ.get("RUN_ID", "0")
    try:
        run_id = int(float(value))
    except ValueError as exc:
        raise RuntimeError("run_id must be a positive integer.") from exc
    if run_id <= 0:
        raise RuntimeError("Provide a positive run_id.")
    return run_id


def discover():
    items = workflows()
    emit(f"## Available workflows ({len(items)})")
    emit("| Name | ID | State | Manual dispatch | File |")
    emit("|---|---:|---|---|---|")
    for item in sorted(items, key=lambda entry: entry["name"].lower()):
        try:
            definition = workflow_definition(item)
            manual = "Yes" if "workflow_dispatch" in (definition.get("on") or {}) else "No"
        except Exception:
            manual = "Unknown"
        emit(f"| {item['name']} | {item['id']} | {item['state']} | {manual} | `{item['path']}` |")
    emit(f"\n[Open repository Actions](https://github.com/{REPO}/actions)")


def dispatch(item):
    raw = os.environ.get("INPUTS_JSON", "{}").strip() or "{}"
    try:
        supplied = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"inputs_json is invalid JSON: {exc}") from exc
    if not isinstance(supplied, dict):
        raise RuntimeError("inputs_json must be a JSON object.")
    inputs = normalize_inputs(item, supplied)
    ref = os.environ.get("TARGET_REF", "").strip()
    if not ref:
        raise RuntimeError("Provide target_ref (branch or tag).")
    request("POST", f"/repos/{REPO}/actions/workflows/{item['id']}/dispatches",
            {"ref": ref, "inputs": inputs})
    emit(f"## Dispatch accepted")
    emit(f"- **Workflow:** {item['name']}")
    emit(f"- **File:** `{item['path']}`")
    emit(f"- **Ref:** `{ref}`")
    emit(f"- **Inputs:** `{json.dumps(inputs, sort_keys=True)}`")
    emit("\nGitHub's dispatch endpoint returns HTTP 204 and does not return a run ID.")
    emit(f"[Open this workflow's runs](https://github.com/{REPO}/actions/workflows/{PurePosixPath(item['path']).name})")


def inspect_run():
    run_id = require_run_id()
    run = request("GET", f"/repos/{REPO}/actions/runs/{run_id}")
    jobs = request("GET", f"/repos/{REPO}/actions/runs/{run_id}/jobs?per_page=100").get("jobs", [])
    emit(f"## Run {run_id}: {run.get('name', 'Workflow run')}")
    for key in ("status", "conclusion", "event", "head_branch", "head_sha", "created_at", "updated_at"):
        emit(f"- **{key.replace('_', ' ').title()}:** {run.get(key) or '—'}")
    emit(f"- **URL:** {run.get('html_url')}")
    emit("\n### Jobs")
    emit("| Job | Status | Conclusion |")
    emit("|---|---|---|")
    for job in jobs:
        emit(f"| {job['name']} | {job.get('status') or '—'} | {job.get('conclusion') or '—'} |")


def manage_run(operation):
    run_id = require_run_id()
    if operation == "cancel":
        request("POST", f"/repos/{REPO}/actions/runs/{run_id}/cancel")
        emit(f"Cancellation requested for run {run_id}.")
    elif operation == "rerun":
        request("POST", f"/repos/{REPO}/actions/runs/{run_id}/rerun")
        emit(f"Rerun requested for run {run_id}.")
    else:
        raise RuntimeError(f"Unsupported run operation: {operation}")
    emit(f"[Open run {run_id}](https://github.com/{REPO}/actions/runs/{run_id})")


def set_workflow_state(item, enabled):
    action = "enable" if enabled else "disable"
    request("PUT", f"/repos/{REPO}/actions/workflows/{item['id']}/{action}")
    emit(f"Workflow **{item['name']}** has been {action}d.")
    emit(f"[Open workflow](https://github.com/{REPO}/actions/workflows/{PurePosixPath(item['path']).name})")


def main():
    operation = os.environ["OPERATION"]
    if operation == "discover":
        discover()
        return
    if operation in ("inspect", "cancel", "rerun"):
        if operation == "inspect":
            inspect_run()
        else:
            manage_run(operation)
        return
    item = resolve_workflow(os.environ.get("WORKFLOW_FILE", "").strip())
    if operation == "dispatch":
        dispatch(item)
    elif operation == "enable":
        set_workflow_state(item, True)
    elif operation == "disable":
        set_workflow_state(item, False)
    else:
        raise RuntimeError(f"Unknown operation: {operation}")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"::error::{error}", file=sys.stderr)
        raise
