from __future__ import annotations

import subprocess
import sys
from dataclasses import replace
from pathlib import Path

import pytest
from scripts.gates.checks.agent import check_entrypoints
from scripts.gates.checks.check_protocol import CheckStatus

ROOT = Path(__file__).resolve().parents[2]


def test_claude_project_memory_has_one_client_owned_entry():
    entry = ROOT / '.claude/CLAUDE.md'
    assert entry.is_file() and not entry.is_symlink()
    assert not (ROOT / 'CLAUDE.md').exists()
    text = entry.read_text(encoding='utf-8')
    assert '.claude/agents/qwen-main-default.md' in text
    assert 'harness/agent-policy.manifest.yaml' in text


def test_shared_agent_entry_parity_check_passes():
    result = subprocess.run(
        [sys.executable, '-m', 'scripts.gates.checks', 'agent.entrypoints'],
        cwd=ROOT,
        text=True,
        capture_output=True,
        check=False,
    )
    assert result.returncode == 0, result.stdout + result.stderr
    assert 'GATE_RESULT status=PASS check=agent.entrypoints' in result.stdout


def test_codex_role_can_delegate_handoff_instructions_to_shared_docs(monkeypatch):
    inputs = check_entrypoints._load_runtime_inputs()
    domain = inputs.manifest['domain_agents']['session-ingestion-specialist']
    domain_path = domain['entries']['codex']
    portable_path = '.codex/agents/portable_worker.toml'
    entries = {
        **inputs.codex_agents,
        domain_path: {
            **inputs.codex_agents[domain_path],
            'developer_instructions': f"请先读 {domain['skill']}，再按共享委派协议工作。",
        },
        portable_path: {
            'name': 'portable_worker',
            'description': '使用共享项目协议执行派工。',
            'developer_instructions': '按项目共享规约核对任务范围、验证和回执。',
        },
    }
    monkeypatch.setattr(
        check_entrypoints, '_load_runtime_inputs', lambda: replace(inputs, codex_agents=entries)
    )

    assert check_entrypoints.check([]).status == CheckStatus.PASS


@pytest.mark.parametrize(
    ('role', 'override', 'diagnostic'),
    [
        (
            'implementer',
            {'developer_instructions': '   '},
            'developer_instructions 必须是非空字符串',
        ),
        ('implementer', {'model_reasoning_effort': ['low']}, 'model_reasoning_effort 非法'),
        ('qa-verifier', {'sandbox_mode': 'workspace-write'}, '只读 agent 必须设置 sandbox_mode'),
        (
            'session-ingestion-specialist',
            {'developer_instructions': '入口缺失'},
            'missing shared Skill entry',
        ),
    ],
)
def test_codex_role_structural_policy_still_blocks_invalid_entries(
    monkeypatch, role, override, diagnostic
):
    inputs = check_entrypoints._load_runtime_inputs()
    path = f'.codex/agents/{role}.toml'
    entries = {**inputs.codex_agents, path: {**inputs.codex_agents[path], **override}}
    monkeypatch.setattr(
        check_entrypoints, '_load_runtime_inputs', lambda: replace(inputs, codex_agents=entries)
    )

    result = check_entrypoints.check([])

    assert result.status == CheckStatus.BLOCKED
    assert any(
        item.message.startswith(path) and diagnostic in item.message for item in result.diagnostics
    )
