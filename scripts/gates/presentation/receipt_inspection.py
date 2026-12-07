"""将已保存的 Gate 回执投影成给操作者和 Agent 读取的短视图。"""

from __future__ import annotations

import shlex
from collections import Counter
from pathlib import Path
from typing import Any

from scripts.gates.evidence.receipt_reader import RECEIPTS

_PREVIEW_LIMIT = 5
_RESULT_STATUSES = ('PASS', 'BLOCKED', 'FAIL')


def _rows(value: object, field: str) -> list[dict[str, Any]]:
    if not isinstance(value, list) or any(not isinstance(item, dict) for item in value):
        raise ValueError(f'invalid Gate receipt field: {field}')
    if field != 'notTriggered' and any(
        item.get('status') not in _RESULT_STATUSES for item in value
    ):
        raise ValueError(f'invalid Gate receipt status in {field}')
    return value


def _field(value: object) -> str:
    # 路径、原因与命令来自保存的证据，不允许其中的控制字符伪造输出行。
    return ''.join(c if c.isprintable() else ascii(c)[1:-1] for c in str(value))


def _line(kind: str, **values: object) -> str:
    fields = (
        f'{key}={shlex.quote(_field(value))}'
        for key, value in values.items()
        if value is not None and value != ''
    )
    return ' '.join([kind, *fields])


def _rerun(lines: list[str], scope: str, item: dict[str, Any]) -> None:
    if command := item.get('canonicalRerun'):
        lines.append(f'RERUN scope={shlex.quote(scope)} command={_field(command)}')


def _input_lines(lines: list[str], validation: dict[str, Any] | None) -> bool:
    if validation is None:
        lines.append('INPUT status=NOT_RECORDED')
        return True
    if not isinstance(validation, dict) or validation.get('status') not in ('PASS', 'FAIL'):
        raise ValueError('invalid Gate receipt field: inputValidation')
    valid = validation['status'] == 'PASS'
    lines.append(
        _line(
            'INPUT',
            status=validation['status'],
            reason=validation.get('reason'),
            evidence=None if valid else 'diagnostic-only',
        )
    )
    if not valid:
        for field, kind in (('changedPaths', 'CHANGED'), ('unavailablePaths', 'UNAVAILABLE')):
            paths = validation.get(field, [])
            if not isinstance(paths, list) or any(not isinstance(path, str) for path in paths):
                raise ValueError(f'invalid Gate receipt field: inputValidation.{field}')
            if paths:
                lines.append(_line(kind, count=len(paths), shown=min(_PREVIEW_LIMIT, len(paths))))
                lines.extend(_line('PATH', path=path) for path in paths[:_PREVIEW_LIMIT])
        lines.append('NEXT stabilize inputs and run the whole-worktree incremental Gate again')
    return valid


def _invocation_lines(
    lines: list[str], invocation: dict[str, Any], run_dir: Path, *, expanded: bool
) -> None:
    log_path = invocation.get('logPath') or '.'
    if not isinstance(log_path, str):
        raise ValueError('invalid Gate receipt field: logPath')
    log = Path(log_path)
    safe_log = log.parts[:1] == ('logs',) and '..' not in log.parts and len(log.parts) > 1
    lines.append(
        _line(
            'INVOCATION',
            id=invocation.get('invocationId'),
            status=invocation.get('status'),
            reason=invocation.get('reason'),
            exit_code=invocation.get('returnCode'),
            log=(run_dir / log).as_posix() if safe_log else None,
        )
    )
    if expanded and (tasks := invocation.get('taskOutcomes')):
        if not isinstance(tasks, dict) or any(
            not isinstance(state, str) for state in tasks.values()
        ):
            raise ValueError('invalid Gate receipt field: taskOutcomes')
        counts = sorted(Counter(tasks.values()).items())
        lines.append(_line('TASK_COUNTS', counts=','.join(f'{status}:{n}' for status, n in counts)))
        reasons = invocation.get('taskFailureReasons', {})
        if not isinstance(reasons, dict):
            raise ValueError('invalid Gate receipt field: taskFailureReasons')
        for task, status in tasks.items():
            if status == 'FAILED' or task in reasons:
                lines.append(_line('TASK', task=task, status=status, reason=reasons.get(task)))


def render_receipt_inspection(receipt: dict[str, Any], gate_name: str | None) -> str:
    """默认只展示结论和有限失败定位；展开时仍不读日志正文或执行环境。"""
    run_dir = RECEIPTS / receipt['runId']
    gates = _rows(receipt.get('gateResults'), 'gateResults')
    unselected = _rows(receipt.get('notTriggered'), 'notTriggered')
    lines = [
        _line(
            'RUN',
            id=receipt['runId'],
            status=receipt['status'],
            reason=receipt.get('reason'),
            mode=receipt['mode'],
            duration_ms=receipt.get('durationMs'),
        ),
        _line('RECEIPT', path=(run_dir / 'summary.json').as_posix()),
    ]
    valid_input = _input_lines(lines, receipt.get('inputValidation'))
    counts = Counter(gate.get('status') for gate in gates)
    lines.append(
        _line(
            'GATES',
            **{status: counts[status] for status in _RESULT_STATUSES},
            NOT_TRIGGERED=len(unselected),
        )
    )
    expanded = gate_name is not None
    if expanded:
        selected = next((gate for gate in gates if gate.get('gate') == gate_name), None)
        if selected is None:
            for gate in unselected:
                if gate.get('gate') == gate_name:
                    lines.append(
                        _line(
                            'GATE',
                            gate=gate_name,
                            status='NOT_TRIGGERED',
                            reason=gate.get('reason'),
                        )
                    )
                    return '\n'.join(lines)
            raise ValueError(f'Gate not found in this receipt: {_field(gate_name)}')
        shown = [selected]
    else:
        failed = [gate for gate in gates if gate.get('status') != 'PASS']
        shown = failed[:_PREVIEW_LIMIT]
        if len(failed) > len(shown):
            lines.append(_line('OMITTED', failed_gates=len(failed) - len(shown)))
    for gate in shown:
        _gate_lines(lines, gate, run_dir, expanded=expanded, valid_input=valid_input)
    if not shown and receipt['status'] != 'PASS' and valid_input:
        _rerun(lines, 'run', receipt)
    return '\n'.join(lines)


def _gate_lines(
    lines: list[str], gate: dict[str, Any], run_dir: Path, *, expanded: bool, valid_input: bool
) -> None:
    lines.append(
        _line('GATE', gate=gate.get('gate'), status=gate.get('status'), reason=gate.get('reason'))
    )
    steps = _rows(gate.get('recipeSteps'), 'recipeSteps')
    if not expanded:
        steps = [step for step in steps if step.get('status') != 'PASS']
    for step in steps if expanded else steps[:_PREVIEW_LIMIT]:
        invocations = _rows(step.get('invocationResults'), 'invocationResults')
        lines.append(
            _line(
                'STEP',
                name=step.get('recipeStep'),
                status=step.get('status'),
                reason=step.get('reason'),
                invocations=len(invocations),
            )
        )
        if not expanded:
            invocations = [item for item in invocations if item.get('status') != 'PASS']
        for item in invocations if expanded else invocations[:_PREVIEW_LIMIT]:
            _invocation_lines(lines, item, run_dir, expanded=expanded)
        if not expanded and len(invocations) > _PREVIEW_LIMIT:
            lines.append(_line('OMITTED', failed_invocations=len(invocations) - _PREVIEW_LIMIT))
        if expanded or (valid_input and invocations):
            _rerun(lines, 'step', step)
    if not expanded and len(steps) > _PREVIEW_LIMIT:
        lines.append(_line('OMITTED', failed_steps=len(steps) - _PREVIEW_LIMIT))
    if expanded:
        _rerun(lines, 'gate', gate)
