"""只读打开当前 checkout 的既有 Gate 回执。"""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any

from scripts.gates.evidence.plan_codec import expand_plan
from scripts.gates.evidence.receipt_store import (
    LEGACY_SCHEMA_VERSION,
    SCHEMA_VERSION,
    plan_fingerprint,
)

RECEIPTS = Path('tmp/quality/runs')


def _read_object(root: Path, relative: Path) -> dict[str, Any]:
    path = root / relative
    if path.resolve() != path:
        raise ValueError(f'unsafe receipt path: {relative}')
    payload = json.loads(path.read_text(encoding='utf-8'))
    if not isinstance(payload, dict):
        raise ValueError(f'expected a JSON object in {relative}')
    return payload


def _locate_receipt(repo_root: Path, run_id: str | None) -> tuple[Path, Path, dict[str, Any]]:
    root = repo_root.resolve() / RECEIPTS
    pointer = _read_object(root, Path('latest.json')) if run_id is None else None
    selected = pointer.get('runId') if pointer is not None else run_id
    if (
        not isinstance(selected, str)
        or not re.fullmatch(r'[A-Za-z0-9._-]+', selected)
        or selected in {'.', '..'}
    ):
        raise ValueError('invalid Gate run ID')
    relative = Path(selected) / 'summary.json'
    if pointer is not None and pointer.get('summary') != relative.as_posix():
        raise ValueError('latest pointer does not match the Gate run ID')
    payload = _read_object(root, relative)
    if (
        payload.get('kind') != 'gate-run-receipt'
        or payload.get('schemaVersion') not in (LEGACY_SCHEMA_VERSION, SCHEMA_VERSION)
        or payload.get('runId') != selected
        or payload.get('status') not in ('PASS', 'BLOCKED', 'FAIL')
        or payload.get('mode') not in ('full', 'incremental')
    ):
        raise ValueError(f'invalid or unsupported Gate receipt: {relative}')
    return root, relative.parent, payload


def _checked_plan(root: Path, directory: Path, receipt: dict[str, Any]) -> dict[str, Any]:
    relative = directory / 'plan.json'
    payload = _read_object(root, relative)
    fingerprint = payload.get('planFingerprint')
    snapshot = payload.get('snapshot')
    if (
        payload.get('kind') != 'gate-plan'
        or payload.get('schemaVersion') != receipt['schemaVersion']
        or payload.get('mode') != receipt['mode']
        or not isinstance(snapshot, dict)
        or payload.get('processCount') != receipt.get('processCount')
        or fingerprint != receipt.get('planFingerprint')
        or fingerprint != plan_fingerprint(payload)
    ):
        raise ValueError(f'Gate plan does not match its receipt: {relative}')
    expected_snapshot = (
        {key: value for key, value in snapshot.items() if key != 'files'}
        if receipt['schemaVersion'] == SCHEMA_VERSION
        else snapshot
    )
    if receipt.get('snapshot') != expected_snapshot:
        raise ValueError(f'Gate plan snapshot does not match its receipt: {relative}')
    return payload


def read_run_receipt(repo_root: Path, run_id: str | None) -> dict[str, Any]:
    """读既有回执；v6 的未触发原因从同一次运行的计划取得。"""
    root, directory, receipt = _locate_receipt(repo_root, run_id)
    if receipt['schemaVersion'] == SCHEMA_VERSION:
        plan = _checked_plan(root, directory, receipt)
        return {**receipt, 'notTriggered': plan.get('notTriggered')}
    return receipt


def read_run_plan(repo_root: Path, run_id: str | None) -> dict[str, Any]:
    """校验并展开既有计划的触发关系、命令和环境，不执行其中的任何命令。"""
    root, directory, receipt = _locate_receipt(repo_root, run_id)
    plan = _checked_plan(root, directory, receipt)
    return expand_plan(plan) if receipt['schemaVersion'] == SCHEMA_VERSION else plan
