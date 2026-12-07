"""CLI 子命令、输入边界和空运行 receipt 合同。"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
from typing import TYPE_CHECKING

import pytest
from scripts.gates import cli
from scripts.gates.execution import command_adapter
from scripts.gates.execution.process_supervisor import ProcessObservation
from scripts.gates.planning.plan_compiler import CommandInvocation
from scripts.harness.python_env import (
    DEV_SYNC_COMMAND,
    ProjectPythonNotReadyError,
    PythonCandidateCheck,
)

if TYPE_CHECKING:
    from pathlib import Path


@pytest.fixture(autouse=True)
def _use_project_python(monkeypatch) -> None:
    # 临时 Git 仓库没有自己的 venv，命令适配仍使用运行本套测试的解释器。
    monkeypatch.setenv('SESSION_BROWSER_PYTHON', sys.executable)


def _init_repo(root: Path) -> None:
    subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
    subprocess.run(['git', 'config', 'user.email', 'gate@example.invalid'], cwd=root, check=True)
    subprocess.run(['git', 'config', 'user.name', 'Gate Test'], cwd=root, check=True)
    (root / 'README.md').write_text('fixture\n', encoding='utf-8')
    subprocess.run(['git', 'add', 'README.md'], cwd=root, check=True)
    subprocess.run(['git', 'commit', '-qm', 'fixture'], cwd=root, check=True)


@pytest.fixture
def synthetic_project_python(monkeypatch) -> None:
    # 合成仓库只编译计划或模拟执行，不安装项目虚拟环境。
    monkeypatch.setattr(command_adapter, '_project_python', lambda _root: sys.executable)


def test_list_json_exposes_catalog_names(capsys) -> None:
    assert cli.main(['list', '--format', 'json']) == 0
    payload = json.loads(capsys.readouterr().out)
    assert len(payload['targetPresets']) == 6
    assert 'javaBuildVerification' in {item['id'] for item in payload['gates']}
    assert 'agent-governance' in {item['id'] for item in payload['targetPresets']}


def test_explain_requires_one_subject(capsys) -> None:
    assert cli.main(['explain']) == 2
    assert 'requires exactly one' in capsys.readouterr().err


def test_explain_points_to_the_registered_check_implementation(capsys) -> None:
    arguments = ['explain', '--gate', 'agentConfigurationPolicy']
    assert cli.main([*arguments, '--format', 'json']) == 0
    steps = json.loads(capsys.readouterr().out)['recipeSteps']
    implementation = 'scripts/gates/checks/agent/check_documentation.py:check'
    assert steps[1]['checkId'] == 'agent.documentation'
    assert steps[1]['implementation'] == implementation
    assert cli.main(arguments) == 0
    assert f'check=agent.documentation implementation={implementation}' in capsys.readouterr().out


def test_run_reports_project_python_bootstrap_instructions(
    tmp_path: Path, monkeypatch, capsys
) -> None:
    _init_repo(tmp_path)
    monkeypatch.chdir(tmp_path)

    def unavailable(repo_root: Path) -> str:
        raise ProjectPythonNotReadyError(
            repo_root, [PythonCandidateCheck('project-venv', 'missing')]
        )

    monkeypatch.setattr(command_adapter, '_project_python', unavailable)

    assert cli.main(['run', '--mode', 'full', '--gate', 'agentConfigurationPolicy']) == 2
    stderr = capsys.readouterr().err
    assert f'remediation: {DEV_SYNC_COMMAND}' in stderr
    assert '"source":"project-venv","status":"missing"' in stderr
    assert stderr.splitlines()[-1].startswith(
        'DONE status=FAIL reason=input-or-runtime-unavailable'
    )


@pytest.mark.usefixtures('synthetic_project_python')
def test_plan_reports_match_and_process_count(tmp_path: Path, monkeypatch, capsys) -> None:
    _init_repo(tmp_path)
    monkeypatch.chdir(tmp_path)
    source = tmp_path / 'scripts/gates/cli.py'
    source.parent.mkdir(parents=True)
    source.write_text('synthetic change\n')
    assert cli.main(['plan', '--mode', 'incremental', '--format', 'json']) == 0
    payload = json.loads(capsys.readouterr().out)
    assert payload['snapshot']['source'] == 'git-working-tree'
    assert payload['matches']
    assert payload['processCount'] > 0


def test_plan_allows_empty_automatic_input(tmp_path: Path, monkeypatch, capsys) -> None:
    _init_repo(tmp_path)
    monkeypatch.chdir(tmp_path)
    assert cli.main(['plan', '--mode', 'incremental']) == 0
    assert 'gates=0' in capsys.readouterr().out


@pytest.mark.contract_case('HOOK-HARNESS-012')
def test_run_empty_input_writes_fail_receipt(tmp_path: Path, monkeypatch, capsys) -> None:
    _init_repo(tmp_path)
    monkeypatch.chdir(tmp_path)
    assert cli.main(['run', '--mode', 'incremental']) == 2
    summary = next((tmp_path / 'tmp/quality/runs').glob('*/summary.json'))
    payload = json.loads(summary.read_text(encoding='utf-8'))
    assert payload['status'] == 'FAIL'
    assert payload['reason'] == 'input-empty'
    event_output = capsys.readouterr().err
    assert 'DONE ' in event_output
    assert 'status=FAIL' in event_output


def test_incremental_selector_without_input_requires_full(tmp_path: Path, monkeypatch) -> None:
    _init_repo(tmp_path)
    monkeypatch.chdir(tmp_path)
    assert (
        cli.main(
            [
                'run',
                '--mode',
                'incremental',
                '--gate',
                'javaBuildVerification',
            ]
        )
        == 2
    )


def test_stalled_run_returns_fail_and_preserves_immutable_receipt(
    tmp_path: Path, monkeypatch, capsys
) -> None:
    _init_repo(tmp_path)
    monkeypatch.chdir(tmp_path)
    stalled = True

    def adapt(gate, step, *_args, **_kwargs):
        return (
            CommandInvocation(
                f'{gate.name}:{step.name}', 'command', ('synthetic-tool',), (), gate.name, step.name
            ),
        )

    def supervise(_invocation, **kwargs):
        log = kwargs['log_path']
        log.parent.mkdir(parents=True, exist_ok=True)
        log.write_text('GATE_RESULT status=PASS\n', encoding='utf-8')
        return ProcessObservation(
            0, 'EXITED', 'c', 'e', 's', 'f', 0.1, 1, str(log), '', stalled=stalled
        )

    orchestrate = cli.orchestrate_gate_run

    def run(plan, root, **kwargs):
        return orchestrate(plan, root, supervisor=supervise, **kwargs)

    monkeypatch.setattr(cli, 'adapt_recipe_step', adapt)
    monkeypatch.setattr(cli, 'orchestrate_gate_run', run)
    arguments = ['run', '--mode', 'full', '--gate', 'javaBuildVerification']
    assert cli.main(arguments) == 2
    output = capsys.readouterr()
    assert 'FAIL' in output.out
    assert 'PASS' not in output.out
    assert 'status=PASS' not in output.err
    assert any(
        line.startswith('DONE ') and 'status=FAIL' in line and 'reason=process-stalled' in line
        for line in output.err.splitlines()
    )
    runs_root = tmp_path / 'tmp/quality/runs'
    summary = next(runs_root.glob('*/summary.json'))
    original = summary.read_bytes()
    payload = json.loads(original)
    assert (payload['status'], payload['reason']) == ('FAIL', 'process-stalled')
    invocation = payload['gateResults'][0]['recipeSteps'][0]['invocationResults'][0]
    assert (invocation['status'], invocation['reason'], invocation['returnCode']) == (
        'FAIL',
        'process-stalled',
        0,
    )

    stalled = False
    assert cli.main(arguments) == 0
    capsys.readouterr()
    assert summary.read_bytes() == original
    assert len(list(runs_root.glob('*/summary.json'))) == 2
    latest = json.loads((runs_root / 'latest.json').read_text(encoding='utf-8'))
    latest_payload = json.loads((runs_root / latest['summary']).read_text(encoding='utf-8'))
    assert latest_payload['status'] == 'PASS'


def test_parser_exposes_exact_current_command_surface() -> None:
    parser = cli._parser()
    subcommands = next(
        action for action in parser._actions if isinstance(action, argparse._SubParsersAction)
    )

    assert set(subcommands.choices) == {'list', 'explain', 'plan', 'run', 'inspect', 'health'}
    health_options = {
        option
        for action in subcommands.choices['health']._actions
        for option in action.option_strings
    }
    assert health_options == {'-h', '--help', '--format'}


@pytest.mark.usefixtures('synthetic_project_python')
def test_edit_during_run_does_not_publish_a_pass_receipt(tmp_path, monkeypatch, capsys) -> None:
    _init_repo(tmp_path)
    monkeypatch.chdir(tmp_path)
    target = tmp_path / 'README.md'
    target.write_text('first change\n')

    def run(_plan, _root, *, event_sink):
        from scripts.gates.execution import ExecutionEvent

        target.write_text('second change\n')
        event_sink(ExecutionEvent(kind='DONE', status='PASS'))
        return ()

    monkeypatch.setattr(cli, 'orchestrate_gate_run', run)
    assert cli.main(['run', '--mode', 'incremental']) == 2
    output = capsys.readouterr()
    assert 'reason=input-changed' in output.out
    assert 'status=PASS' not in output.err + output.out
    summary = next((tmp_path / 'tmp/quality/runs').glob('*/summary.json'))
    payload = json.loads(summary.read_text())
    assert payload['status'] == 'FAIL'
    assert payload['inputValidation']['changedPaths'] == ['README.md']
    assert (
        payload['inputValidation']['beforeFingerprint']
        != payload['inputValidation']['afterFingerprint']
    )
    assert (tmp_path / 'tmp/quality/runs/latest.json').exists()


def test_input_recapture_failure_still_saves_a_fail_receipt(tmp_path, monkeypatch, capsys):
    _init_repo(tmp_path)
    monkeypatch.chdir(tmp_path)
    original_capture = cli.capture_change_snapshot
    captures = 0

    def capture(*args, **kwargs):
        nonlocal captures
        captures += 1
        if captures == 2:
            raise RuntimeError('synthetic unavailable input')
        return original_capture(*args, **kwargs)

    monkeypatch.setattr(cli, 'capture_change_snapshot', capture)
    assert cli.main(['run', '--mode', 'incremental']) == 2
    assert 'reason=input-unavailable' in capsys.readouterr().out
    summary = next((tmp_path / 'tmp/quality/runs').glob('*/summary.json'))
    payload = json.loads(summary.read_text())
    assert payload['inputValidation']['status'] == payload['status'] == 'FAIL'
    assert payload['inputValidation']['unavailablePaths'] == []


@pytest.mark.usefixtures('synthetic_project_python')
def test_unavailable_input_points_to_path_without_leaking_private_error(
    tmp_path, monkeypatch, capsys
):
    _init_repo(tmp_path)
    monkeypatch.chdir(tmp_path)
    target = tmp_path / 'README.md'
    target.write_text('changed\n')
    path_type = type(target)
    original = path_type.read_bytes

    def unavailable(path):
        if path == target:
            raise PermissionError('synthetic private error detail')
        return original(path)

    def run(_plan, _root, *, event_sink):
        from scripts.gates.execution import ExecutionEvent

        monkeypatch.setattr(path_type, 'read_bytes', unavailable)
        event_sink(ExecutionEvent(kind='DONE', status='PASS'))
        return ()

    monkeypatch.setattr(cli, 'orchestrate_gate_run', run)
    assert cli.main(['run', '--mode', 'incremental']) == 2
    output = capsys.readouterr()
    summary = next((tmp_path / 'tmp/quality/runs').glob('*/summary.json'))
    payload = json.loads(summary.read_text())
    validation = payload['inputValidation']
    assert validation['unavailablePaths'] == ['README.md']
    assert validation['changedPaths'] == []  # 未能读取不等于已确认内容变化。
    assert validation['beforeFingerprint'] == payload['snapshot']['contentFingerprint']
    assert validation['afterFingerprint'] is None
    assert payload['status'] == 'FAIL'
    assert 'README.md' in output.out
    assert 'status=PASS' not in output.out + output.err
    assert 'synthetic private error detail' not in output.out + output.err + summary.read_text()
