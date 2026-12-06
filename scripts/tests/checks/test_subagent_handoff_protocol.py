"""Run the actual documentation Gate on synthetic handoff and routing inputs."""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

import pytest
import yaml
from scripts.gates.checks.agent import check_documentation as policy

ROOT = Path(__file__).resolve().parents[3]
GATE = 'agentConfigurationPolicy'
RUNTIME_LINK = '../docs/agent-runtime.md#原生-subagent-委派'


@pytest.fixture
def checkout(tmp_path):
    """Isolate the real Gate and its checked inputs from the developer checkout."""
    shutil.copytree(
        ROOT / 'scripts/gates',
        tmp_path / 'scripts/gates',
        ignore=shutil.ignore_patterns('__pycache__'),
    )
    roles = subprocess.check_output(
        ['git', 'ls-files', '-z', '--', '.claude/agents', '.codex/agents'],
        cwd=ROOT,
        text=True,
    ).split('\0')
    for relative in (
        '.claude/settings.json',
        '.codex/config.toml',
        'harness/agent-policy.manifest.yaml',
        'harness/agent-runtime.manifest.yaml',
        'scripts/harness/python_env.py',
        'scripts/pyproject.toml',
        *policy.PROTOCOL_DOCS,
        *filter(None, roles),
    ):
        target = tmp_path / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / relative, target)
    (tmp_path / 'AGENTS.md').write_text('# Synthetic project\n', encoding='utf-8')
    (tmp_path / '.gitignore').write_text('/tmp/\n', encoding='utf-8')
    manifest = (tmp_path / 'harness/agent-runtime.manifest.yaml').read_text(encoding='utf-8')
    for agent in yaml.safe_load(manifest)['domain_agents'].values():
        target = tmp_path / agent['skill']
        target.parent.mkdir(parents=True, exist_ok=True)
        target.touch()
    for args in (
        ('init', '-q'),
        ('add', '.'),
        (
            '-c',
            'user.name=Gate Test',
            '-c',
            'user.email=gate@example.invalid',
            '-c',
            'core.hooksPath=/dev/null',
            'commit',
            '-qm',
            'fixture',
        ),
    ):
        subprocess.run(['git', *args], cwd=tmp_path, check=True, capture_output=True)
    return tmp_path


def _cli(root, *arguments):
    return subprocess.run(
        [sys.executable, '-B', 'scripts/gates/cli.py', *arguments],
        cwd=root,
        env={
            **os.environ,
            'SESSION_BROWSER_PYTHON': sys.executable,
            'PYTHONDONTWRITEBYTECODE': '1',
        },
        text=True,
        capture_output=True,
        check=False,
    )


def _assert_gate(root, status, diagnostic=None):
    result = _cli(root, 'run', '--mode', 'full', '--gate', GATE)
    assert result.returncode == {'PASS': 0, 'BLOCKED': 1, 'FAIL': 2}[status], result.stderr
    receipt_path = Path(result.stdout.split(' receipt=', 1)[1].split(' rerun=', 1)[0])
    receipt = json.loads(receipt_path.read_text(encoding='utf-8'))
    step = next(
        item
        for item in receipt['gateResults'][0]['recipeSteps']
        if item['recipeStep'] == 'agentDocumentation'
    )
    assert step['status'] == receipt['status'] == status
    if diagnostic:
        log = receipt_path.parent / step['invocationResults'][0]['logPath']
        assert diagnostic in log.read_text(encoding='utf-8')


def test_real_gate_validates_handoff_sample(checkout):
    path = checkout / policy.HANDOFF_CONTRACT
    original = path.read_text(encoding='utf-8')
    _assert_gate(checkout, 'PASS')
    path.write_text(original.replace('  Task id: DOC-1\n', ''), encoding='utf-8')
    _assert_gate(checkout, 'BLOCKED', 'handoff missing or empty field: Task id')
    path.write_text(original.replace('  Status: PASS', '  Status: SKIPPED'), encoding='utf-8')
    _assert_gate(checkout, 'BLOCKED', 'result Status must be one of')
    path.write_bytes(b'\xff')
    _assert_gate(checkout, 'FAIL', 'invalid UTF-8')
    path.unlink()
    _assert_gate(checkout, 'FAIL', policy.HANDOFF_CONTRACT)


def test_sample_fields_are_checked_in_their_own_record():
    contract = (ROOT / policy.HANDOFF_CONTRACT).read_text(encoding='utf-8')
    sample = yaml.safe_load(contract.split('```yaml handoff\n', 1)[1].split('```', 1)[0])
    for group, fields in sample.items():
        for field in fields:
            mutation = {**sample, group: {**fields, field: ' '}}
            document = f'```yaml handoff\n{yaml.safe_dump(mutation)}```\n'
            assert f'{group} missing or empty field: {field}' in policy._check_handoff_sample(
                document
            )


@pytest.mark.parametrize(
    'placement', ('wrong-path', 'wrong-section', 'inline-code', 'comment', 'fenced')
)
def test_handoff_route_requires_a_real_link(placement):
    documents = {
        relative: (ROOT / relative).read_text(encoding='utf-8') for relative in policy.PROTOCOL_DOCS
    }
    assert policy._check_handoff_routes(documents) == []
    entry = '.codex/model-instructions.md'
    wrong_path = RUNTIME_LINK.replace('../docs/', '../retired/docs/')
    wrong_section = RUNTIME_LINK.replace('原生-subagent-委派', '显式验证')
    link = f'[共享交接]({RUNTIME_LINK})'
    replacements = {
        'wrong-path': f'[共享交接]({wrong_path})',
        'wrong-section': f'[共享交接]({wrong_section})',
        'inline-code': f'`{link}`',
        'comment': f'<!-- {link} -->',
        'fenced': f'```md\n{link}\n```',
    }
    documents[entry] = replacements[placement]
    assert policy._check_handoff_routes(documents)[0].startswith(f'{entry}:')


def test_handoff_route_accepts_equivalent_markdown_links():
    documents = {
        relative: (ROOT / relative).read_text(encoding='utf-8') for relative in policy.PROTOCOL_DOCS
    }
    documents['.codex/model-instructions.md'] = (
        '[交接](<../docs/./agent-runtime.md#原生-subagent-委派> "交接指南")'
    )
    documents['.claude/CLAUDE.md'] = f'[交接](../{policy.HANDOFF_CONTRACT})'
    assert policy._check_handoff_routes(documents) == []


def test_real_incremental_plan_triggers_for_handoff_route_and_contract(checkout):
    runtime = checkout / policy.HANDOFF_RUNTIME
    runtime.write_text(
        runtime.read_text(encoding='utf-8').replace('## 原生 subagent 委派', '## 其他说明'),
        encoding='utf-8',
    )
    (checkout / policy.HANDOFF_CONTRACT).unlink()
    (checkout / 'docs/unrelated.md').write_text('# unrelated\n', encoding='utf-8')
    result = _cli(checkout, 'plan', '--mode', 'incremental', '--format', 'json')
    assert result.returncode == 0, result.stderr
    paths = {item['file'] for item in json.loads(result.stdout)['matches'] if item['gate'] == GATE}
    assert paths == {policy.HANDOFF_RUNTIME, policy.HANDOFF_CONTRACT}
    shutil.copyfile(ROOT / policy.HANDOFF_CONTRACT, checkout / policy.HANDOFF_CONTRACT)
    _assert_gate(checkout, 'BLOCKED', f'{policy.HANDOFF_RUNTIME}#原生-subagent-委派: missing link')
