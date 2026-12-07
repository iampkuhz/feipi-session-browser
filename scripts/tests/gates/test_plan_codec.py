"""v6 plan 的紧凑编码、无损往返和坏引用拒绝。"""

import json
from copy import deepcopy
from typing import Any

import pytest
from scripts.gates.evidence.plan_codec import compact_plan, expand_plan

MODE = 'QUALITY_EXECUTION_MODE'
FILES = 'QUALITY_CHANGED_FILES'


def _invocation(index: int, environment: dict[str, str]) -> dict[str, Any]:
    return {
        'invocationId': f'check:step-{index}:run',
        'kind': 'command',
        'argv': ['python', 'scripts/检查.py'],
        'environment': environment,
        'gate': 'check',
        'recipeStep': f'step-{index}',
    }


def _plan() -> dict[str, Any]:
    files = ['java/目录/A.java', './java/B.java', 'java/目录/A.java']
    return {
        'schemaVersion': 6,
        'kind': 'gate-plan',
        'mode': 'incremental',
        'snapshot': {
            'source': 'git-base',
            'head': 'head-sha',
            'base': 'base-sha',
            'files': files,
            'contentFingerprint': 'content-sha',
        },
        'selector': None,
        'matches': [
            {'file': 'java/B.java', 'pattern': 'java/**', 'gate': 'check'},
            {'file': files[0], 'pattern': 'java/**', 'gate': 'build'},
            {'file': files[2], 'pattern': 'java/**', 'gate': 'check'},
            {'file': 'java/B.java', 'pattern': 'java/**', 'gate': 'check'},
        ],
        'notTriggered': [{'gate': 'web', 'reason': 'no-trigger-pattern-matched'}],
        'gates': [{'gate': 'check', 'recipeSteps': [{'name': 'step-1', 'kind': 'command'}]}],
        'commandInvocations': [
            _invocation(1, {MODE: 'incremental', FILES: json.dumps(files, ensure_ascii=False)}),
            _invocation(2, {MODE: 'full', FILES: json.dumps(files)}),
            _invocation(3, {MODE: 'incremental', FILES: '<redacted>', 'TOKEN': '<redacted>'}),
        ],
        'processCount': 3,
    }


def test_compact_plan_round_trips_paths_rules_and_exact_environment() -> None:
    plan = _plan()
    original = deepcopy(plan)
    compact = compact_plan(plan)

    assert compact['matchRules'] == [
        {'pattern': 'java/**', 'gate': 'check'},
        {'pattern': 'java/**', 'gate': 'build'},
    ]
    assert compact['matches'] == [['java/B.java', 0], [0, 1], [0, 0], ['java/B.java', 0]]
    first, second, third = compact['commandInvocations']
    assert first['environment'] == {}
    assert first['environmentFromPlan'] == [MODE, FILES]
    assert second == original['commandInvocations'][1]
    assert third['environment'] == {FILES: '<redacted>', 'TOKEN': '<redacted>'}
    assert third['environmentFromPlan'] == [MODE]

    original_compact = deepcopy(compact)
    assert expand_plan(compact) == original
    assert plan == original
    assert compact == original_compact


def test_round_trips_full_plan_without_adding_unset_environment() -> None:
    plan = _plan()
    plan['mode'] = 'full'
    plan['matches'] = []
    plan['snapshot']['files'] = []
    plan['commandInvocations'] = [_invocation(1, {MODE: 'full'}), _invocation(2, {})]
    plan['processCount'] = 2
    compact = compact_plan(plan)

    assert compact['matchRules'] == []
    assert compact['matches'] == []
    first, second = compact['commandInvocations']
    assert first['environmentFromPlan'] == [MODE]
    assert 'environmentFromPlan' not in second
    assert expand_plan(compact) == plan


@pytest.mark.parametrize(
    'matches',
    [
        [[-1, 0]],
        [[3, 0]],
        [[True, 0]],
        [[{}, 0]],
        [[0, 2]],
        [[0, -1]],
        [[0, False]],
        [[0, '0']],
        [[0]],
        [[0, 0, 0]],
        [{'file': 'java/B.java', 'pattern': 'java/**', 'gate': 'check'}],
    ],
)
def test_expand_rejects_invalid_match_references(matches: list[Any]) -> None:
    compact = compact_plan(_plan())
    compact['matches'] = matches
    with pytest.raises(ValueError, match='plan match'):
        expand_plan(compact)


def test_expand_rejects_malformed_rule_table() -> None:
    compact = compact_plan(_plan())
    compact['matchRules'] = [{'pattern': 'java/**'}]
    with pytest.raises(ValueError, match='matchRules'):
        expand_plan(compact)


@pytest.mark.parametrize('references', [[MODE, MODE], ['OTHER'], [1], MODE, None])
def test_expand_rejects_invalid_environment_references(references: Any) -> None:
    compact = compact_plan(_plan())
    compact['commandInvocations'][0]['environmentFromPlan'] = references
    with pytest.raises(ValueError, match='environment reference'):
        expand_plan(compact)


def test_expand_rejects_environment_key_with_both_reference_and_literal() -> None:
    compact = compact_plan(_plan())
    compact['commandInvocations'][0]['environment'][MODE] = 'incremental'
    with pytest.raises(ValueError, match='Conflicting plan environment reference'):
        expand_plan(compact)
