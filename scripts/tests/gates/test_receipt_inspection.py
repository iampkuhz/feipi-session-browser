"""验证短视图只解释已保存证据，不产生新运行。"""

from __future__ import annotations

import json

import pytest
from scripts.gates import cli
from scripts.gates.evidence.receipt_store import LEGACY_SCHEMA_VERSION

_RUN = 'fixture-run'
_GATE = 'javaBuildVerification'
_RERUN = "python3 scripts/gates/cli.py run --mode full --gate javaBuildVerification"
_STEP_RERUN = "/synthetic/gradlew -p '/synthetic/java path' check --parallel"


@pytest.fixture
def receipt(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)

    def unexpected(*_args, **_kwargs):
        pytest.fail('inspect must not enter Gate execution or persistence')

    for target in (
        '_compile',
        'capture_change_snapshot',
        'orchestrate_gate_run',
        'store_run_receipt',
    ):
        monkeypatch.setattr(cli, target, unexpected)

    root = tmp_path / 'tmp/quality/runs'
    run = root / _RUN
    (run / 'logs').mkdir(parents=True)
    (run / 'logs/example.log').write_text('synthetic log body', encoding='utf-8')
    (run / 'plan.json').write_text('synthetic plan body', encoding='utf-8')
    (root / 'latest.json').write_text(
        json.dumps({'runId': _RUN, 'summary': f'{_RUN}/summary.json'}), encoding='utf-8'
    )
    payload = {
        'kind': 'gate-run-receipt',
        'schemaVersion': LEGACY_SCHEMA_VERSION,
        'runId': _RUN,
        'mode': 'incremental',
        'status': 'PASS',
        'durationMs': 41,
        'matches': ['synthetic trigger detail'],
        'commandInvocations': ['synthetic command environment'],
        'inputValidation': {'status': 'PASS'},
        'notTriggered': [{'gate': 'bashSyntax', 'reason': 'no-trigger-pattern-matched'}],
        'canonicalRerun': 'python3 scripts/gates/cli.py run --mode incremental',
        'gateResults': [
            {
                'gate': _GATE,
                'status': 'PASS',
                'canonicalRerun': _RERUN,
                'recipeSteps': [
                    {
                        'recipeStep': 'javaBuildVerification',
                        'status': 'PASS',
                        'canonicalRerun': _STEP_RERUN,
                        'invocationResults': [
                            {
                                'invocationId': 'fixture-call',
                                'status': 'PASS',
                                'returnCode': 0,
                                'logPath': 'logs/example.log',
                                'taskOutcomes': {':check': 'EXECUTED', ':classes': 'UP-TO-DATE'},
                                'taskFailureReasons': {},
                            }
                        ],
                    },
                    {
                        'recipeStep': 'passing-sibling',
                        'status': 'PASS',
                        'invocationResults': [],
                    },
                ],
            }
        ],
    }
    return run, payload


def _save(run, payload):
    (run / 'summary.json').write_text(json.dumps(payload), encoding='utf-8')


def test_default_pass_stays_short_and_does_not_change_any_run_file(receipt, capsys):
    run, payload = receipt
    _save(run, payload)
    before = {
        path: (path.read_bytes(), path.stat().st_mtime_ns)
        for path in run.parent.rglob('*')
        if path.is_file()
    }
    assert cli.main(['inspect']) == 0
    out = capsys.readouterr().out
    assert 'status=PASS mode=incremental duration_ms=41' in out
    assert 'INPUT status=PASS' in out
    assert 'GATES PASS=1 BLOCKED=0 FAIL=0 NOT_TRIGGERED=1' in out
    assert len(out.splitlines()) == 4
    assert before == {
        path: (path.read_bytes(), path.stat().st_mtime_ns)
        for path in run.parent.rglob('*')
        if path.is_file()
    }


@pytest.mark.parametrize(
    ('status', 'reason'), [('BLOCKED', 'verification-failed'), ('FAIL', 'interrupted')]
)
def test_failed_default_points_to_exact_step_log_and_preserves_rerun(
    receipt, capsys, status, reason
):
    run, payload = receipt
    gate = payload['gateResults'][0]
    step = gate['recipeSteps'][0]
    invocation = step['invocationResults'][0]
    for item in (payload, gate, step, invocation):
        item.update(status=status, reason=reason)
    invocation.update(returnCode=1, taskOutcomes={':check': 'FAILED', ':classes': 'UP-TO-DATE'})
    _save(run, payload)
    assert cli.main(['inspect', _RUN]) == 0
    out = capsys.readouterr().out
    assert f'status={status} reason={reason}' in out
    assert f'log=tmp/quality/runs/{_RUN}/logs/example.log' in out
    assert f'RERUN scope=step command={_STEP_RERUN}' in out
    assert 'passing-sibling' not in out
    assert 'synthetic log body' not in out
    assert 'TASK_COUNTS' not in out

    assert cli.main(['inspect', _RUN, '--gate', _GATE]) == 0
    out = capsys.readouterr().out
    assert 'STEP name=passing-sibling status=PASS invocations=0' in out
    assert 'TASK_COUNTS counts=FAILED:1,UP-TO-DATE:1' in out
    assert 'TASK task=:check status=FAILED' in out
    assert f'RERUN scope=gate command={_RERUN}' in out
    assert 'synthetic command environment' not in out


@pytest.mark.parametrize(
    ('reason', 'field', 'label'),
    [
        ('input-changed', 'changedPaths', 'CHANGED'),
        ('input-unavailable', 'unavailablePaths', 'UNAVAILABLE'),
    ],
)
def test_input_failure_overrides_passing_gates_and_bounds_path_preview(
    receipt, capsys, reason, field, label
):
    run, payload = receipt
    payload.update(
        status='FAIL',
        reason=reason,
        inputValidation={'status': 'FAIL', 'reason': reason, field: [f'path{i}' for i in range(8)]},
    )
    _save(run, payload)
    assert cli.main(['inspect', _RUN]) == 0
    out = capsys.readouterr().out
    assert f'status=FAIL reason={reason}' in out
    assert 'evidence=diagnostic-only' in out
    assert f'{label} count=8 shown=5' in out
    assert 'path4' in out and 'path5' not in out
    assert 'NEXT stabilize inputs' in out
    assert 'RERUN' not in out

    assert cli.main(['inspect', _RUN, '--gate', _GATE]) == 0
    out = capsys.readouterr().out
    assert 'evidence=diagnostic-only' in out
    assert 'STEP name=javaBuildVerification status=PASS' in out


def test_not_triggered_is_not_a_pass_and_unknown_gate_is_an_error(receipt, capsys):
    run, payload = receipt
    _save(run, payload)
    assert cli.main(['inspect', '--gate', 'bashSyntax']) == 0
    assert 'gate=bashSyntax status=NOT_TRIGGERED reason=no-trigger-pattern-matched' in (
        capsys.readouterr().out
    )
    assert cli.main(['inspect', '--gate', 'unknown']) == 2
    assert 'Gate not found in this receipt' in capsys.readouterr().err


def test_invalid_id_pointer_and_receipt_are_rejected(receipt, capsys):
    run, payload = receipt
    _save(run, payload)
    assert cli.main(['inspect', '../fixture-run']) == 2
    assert 'invalid Gate run ID' in capsys.readouterr().err
    (run.parent / 'latest.json').write_text(
        json.dumps({'runId': _RUN, 'summary': '../summary.json'}), encoding='utf-8'
    )
    assert cli.main(['inspect']) == 2
    assert 'latest pointer does not match' in capsys.readouterr().err
    _save(run, {**payload, 'runId': 'other'})
    assert cli.main(['inspect', _RUN]) == 2
    assert 'invalid or unsupported Gate receipt' in capsys.readouterr().err


def test_receipt_symlink_cannot_redirect_read_outside_the_run(receipt, tmp_path, capsys):
    run, payload = receipt
    outside = tmp_path / 'other.json'
    outside.write_text(json.dumps(payload), encoding='utf-8')
    (run / 'summary.json').symlink_to(outside)
    assert cli.main(['inspect', _RUN]) == 2
    view = capsys.readouterr()
    assert 'unsafe receipt path' in view.err
    assert not view.out


def test_invalid_result_status_returns_a_read_error_not_a_traceback(receipt, capsys):
    run, payload = receipt
    payload['gateResults'][0]['status'] = []
    _save(run, payload)

    assert cli.main(['inspect', _RUN]) == 2
    view = capsys.readouterr()
    assert 'invalid Gate receipt status in gateResults' in view.err
    assert not view.out
