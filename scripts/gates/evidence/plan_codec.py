"""Gate plan v6 的无损持久化编码；不读取运行环境或执行命令。"""

import json
from copy import deepcopy
from typing import Any

from scripts.gates.catalog.gate_contracts import ExecutionMode


def _snapshot_files(plan: dict[str, Any]) -> list[str]:
    snapshot = plan.get('snapshot')
    files = snapshot.get('files') if isinstance(snapshot, dict) else None
    if not isinstance(files, list) or not all(isinstance(file, str) for file in files):
        raise ValueError('Expected snapshot.files to be a list of paths')
    return files


def _plan_environment(plan: dict[str, Any], files: list[str]) -> dict[str, str]:
    mode = plan.get('mode')
    if not isinstance(mode, str) or mode not in (ExecutionMode.INCREMENTAL, ExecutionMode.FULL):
        raise ValueError('Expected a canonical plan mode')
    return {
        'QUALITY_EXECUTION_MODE': mode,
        'QUALITY_CHANGED_FILES': json.dumps(files, ensure_ascii=False),
    }


def _invocations(plan: dict[str, Any]) -> list[dict[str, Any]]:
    invocations = plan.get('commandInvocations')
    if not isinstance(invocations, list) or not all(
        isinstance(invocation, dict) and isinstance(invocation.get('environment'), dict)
        for invocation in invocations
    ):
        raise ValueError('Expected commandInvocations with environment maps')
    return invocations


def _matches(plan: dict[str, Any]) -> list[Any]:
    matches = plan.get('matches')
    if not isinstance(matches, list):
        raise ValueError('Expected a list of plan matches')
    return matches


def compact_plan(plan: dict[str, Any]) -> dict[str, Any]:
    """将展开的 v6 plan 编为紧凑格式，保留原始路径和环境字符串。"""
    if plan.get('schemaVersion') != 6 or 'matchRules' in plan:
        raise ValueError('Expected an expanded v6 plan')

    compact = deepcopy(plan)
    files = _snapshot_files(compact)
    file_indexes: dict[str, int] = {}
    for index, file in enumerate(files):
        file_indexes.setdefault(file, index)

    rules: list[dict[str, str]] = []
    rule_indexes: dict[tuple[str, str], int] = {}
    edges: list[list[int | str]] = []
    for match in _matches(compact):
        if (
            not isinstance(match, dict)
            or match.keys() != {'file', 'pattern', 'gate'}
            or not all(isinstance(value, str) for value in match.values())
        ):
            raise ValueError('Expected expanded file/pattern/gate match')
        rule = (match['pattern'], match['gate'])
        rule_index = rule_indexes.get(rule)
        if rule_index is None:
            rule_index = len(rules)
            rule_indexes[rule] = rule_index
            rules.append({'pattern': rule[0], 'gate': rule[1]})
        # Trigger 路径可能经过规范化；只引用逐字相同的 snapshot 路径。
        file = match['file']
        edges.append([file_indexes.get(file, file), rule_index])
    compact['matchRules'] = rules
    compact['matches'] = edges

    canonical_environment = _plan_environment(compact, files)
    for invocation in _invocations(compact):
        if 'environmentFromPlan' in invocation:
            raise ValueError('Expected an expanded invocation environment')
        environment = invocation['environment']
        references = [
            name for name, value in canonical_environment.items() if environment.get(name) == value
        ]
        if references:
            invocation['environmentFromPlan'] = references
            for name in references:
                del environment[name]
    return compact


def _index(reference: Any, length: int, label: str) -> int:
    if type(reference) is not int or not 0 <= reference < length:
        raise ValueError(f'Invalid {label} reference in plan match')
    return reference


def expand_plan(plan: dict[str, Any]) -> dict[str, Any]:
    """展开紧凑的 v6 plan；引用缺失、冲突或越界时拒绝读取。"""
    if plan.get('schemaVersion') != 6 or 'matchRules' not in plan:
        raise ValueError('Expected a compact v6 plan')

    expanded = deepcopy(plan)
    files = _snapshot_files(expanded)
    rules = expanded.pop('matchRules')
    if not isinstance(rules, list) or not all(
        isinstance(rule, dict)
        and rule.keys() == {'pattern', 'gate'}
        and all(isinstance(value, str) for value in rule.values())
        for rule in rules
    ):
        raise ValueError('Expected a matchRules table of pattern/gate pairs')

    matches: list[dict[str, str]] = []
    for edge in _matches(expanded):
        if not isinstance(edge, list) or len(edge) != 2:
            raise ValueError('Expected a plan match pair')
        file_ref, rule_ref = edge
        file = (
            file_ref if isinstance(file_ref, str) else files[_index(file_ref, len(files), 'file')]
        )
        rule = rules[_index(rule_ref, len(rules), 'rule')]
        matches.append({'file': file, **rule})
    expanded['matches'] = matches

    canonical_environment = _plan_environment(expanded, files)
    for invocation in _invocations(expanded):
        if 'environmentFromPlan' not in invocation:
            continue
        references = invocation.pop('environmentFromPlan')
        if not isinstance(references, list):
            raise ValueError('Expected a list of plan environment references')
        environment = invocation['environment']
        for name in references:
            if not isinstance(name, str) or name not in canonical_environment:
                raise ValueError('Unknown plan environment reference')
            if name in environment:
                raise ValueError('Conflicting plan environment reference')
            environment[name] = canonical_environment[name]
    return expanded
