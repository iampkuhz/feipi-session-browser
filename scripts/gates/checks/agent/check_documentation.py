"""一次加载 Agent policy 文档并检查大小、受保护路径与 handoff 协议。

共用文档快照可以避免各规则重复读取文件，并保证一次检查始终针对同一份内容。
公开入口 ``check(arguments)`` 先建立单次文档快照，再按体积、路径和交接协议顺序汇总诊断。输入不可读取
时返回 FAIL；文档已完整读取但不符合政策时返回 BLOCKED。
"""

from __future__ import annotations

import os
import posixpath
import re
import subprocess
import tomllib
from dataclasses import dataclass
from urllib.parse import unquote, urlsplit

import yaml
from scripts.gates.checks.check_protocol import (
    CheckResult,
    CheckStatus,
    argument_parser,
    repository_root,
)

ROOT = repository_root()
POLICY_REQUIRED_ROOTS = [
    '.claude/',
    '.codex/',
    '.qoder/',
    '.agents/',
    'skills/',
    'harness/',
    'scripts/',
    'openspec/',
    'src/session_browser/',
    'scripts/tests/',
    'java/tests/',
    'AGENTS.md',
    '.claude/CLAUDE.md',
]
HANDOFF_ENTRYPOINTS = (
    '.claude/CLAUDE.md',
    '.claude/agents/qwen-main-default.md',
    '.codex/model-instructions.md',
)
HANDOFF_RUNTIME = 'docs/agent-runtime.md'
HANDOFF_HEADING = '原生 subagent 委派'
HANDOFF_CONTRACT = (
    'skills/authoring/feipi-openspec-orchestrate-change/references/subagent-contract.md'
)
PROTOCOL_DOCS = (*HANDOFF_ENTRYPOINTS, HANDOFF_RUNTIME, HANDOFF_CONTRACT)
# 跳过注释和围栏。交接契约中的 YAML 样例由同一个扫描读取。
MARKDOWN_BLOCK = re.compile(
    r'<!--.*?(?:-->|\Z)'
    r'|^ {0,3}(?P<fence>(?P<char>[`~])(?P=char){2,})(?P<info>[^\n]*)\n'
    r'(?P<body>.*?)(?:(?P<close>^ {0,3}(?P=fence)(?P=char)*[ \t]*$)|\Z)',
    re.MULTILINE | re.DOTALL,
)
MARKDOWN_LINK = re.compile(
    r'''(?<![!\\])\[[^\]\n]+\]\((<[^>\n]+>|[^\s()]+)(?:[ \t]+["'][^\n]*?["'])?\)'''
)
REQUIRED_HANDOFF_FIELDS = [
    'Goal',
    'Task id',
    'Task source',
    'Allowed files/directories',
    'Forbidden files/directories',
    'Required context files',
    'Expected output',
    'Validation command',
    'Failure policy',
]
REQUIRED_OUTPUT_FIELDS = ['Status', 'Changed files', 'Validation', 'Effect checks', 'Risks']
MULTICA_BEGIN = '<!-- BEGIN MULTICA-RUNTIME (auto-managed; do not edit) -->'
MULTICA_END = '<!-- END MULTICA-RUNTIME -->'
MULTICA_IDENTITY_KEYS = (
    'MULTICA_TOKEN',
    'MULTICA_TASK_ID',
    'MULTICA_AGENT_ID',
    'MULTICA_WORKSPACE_ID',
    'MULTICA_SERVER_URL',
)
MULTICA_UUID_PATTERN = r'[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}'


def _has_runtime_marker(text: str) -> bool:
    """识别不完整或被修改的原生标记，不输出注入内容。"""
    return 'MULTICA-RUNTIME' in text


@dataclass(frozen=True)
class DocumentInputs:
    """保存每份 policy 文档的一次读取结果。"""

    manifest: object
    agents_text: str
    codex_config: object
    documents: dict[str, str]


def _load_document_inputs() -> DocumentInputs:
    """一次读取 manifest、AGENTS、Codex config 和各 handoff 文档。"""

    root = ROOT
    manifest_text = (root / 'harness/agent-policy.manifest.yaml').read_text(encoding='utf-8')
    agents_text = (root / 'AGENTS.md').read_bytes().decode('utf-8')
    documents = {relative: _read_document(relative) for relative in PROTOCOL_DOCS}
    return DocumentInputs(
        manifest=yaml.safe_load(manifest_text),
        agents_text=agents_text,
        codex_config=tomllib.loads((root / '.codex/config.toml').read_text(encoding='utf-8')),
        documents=documents,
    )


def _read_document(relative: str) -> str:
    """读取约定的文档位置，并在编码错误时指明文件。"""
    try:
        return (ROOT / relative).read_text(encoding='utf-8')
    except UnicodeDecodeError:
        raise OSError(f'{relative}: invalid UTF-8') from None


def _normalize_repo_path(value: str) -> str:
    """把 manifest 路径统一为仓库相对的正斜杠形式。"""
    normalized = value.strip().replace('\\', '/')
    if normalized.startswith('./'):
        normalized = normalized[2:]
    while '//' in normalized:
        normalized = normalized.replace('//', '/')
    return normalized


def _manifest_roots(manifest: object) -> list[str]:
    """从已解析 manifest 提取受保护路径。"""

    roots = manifest.get('protected_roots', []) if isinstance(manifest, dict) else []
    normalized_roots: list[str] = []
    for value in roots if isinstance(roots, list) else []:
        if not isinstance(value, str):
            continue
        normalized = _normalize_repo_path(value)
        if value.endswith('/') and normalized and not normalized.endswith('/'):
            normalized += '/'
        if normalized and normalized not in normalized_roots:
            normalized_roots.append(normalized)
    return normalized_roots


def _check_required_manifest_roots(roots: list[str]) -> list[str]:
    """检查 manifest 是否登记全部受保护根路径。"""
    return [
        f'agent-policy manifest protected_roots 缺少必需项: {root}'
        for root in POLICY_REQUIRED_ROOTS
        if root not in roots
    ]


def _git_runtime_errors() -> list[str]:
    """读取提交和暂存源码身份，不记录文档内容。"""
    errors: list[str] = []
    for revision in ('HEAD:AGENTS.md', ':AGENTS.md'):
        try:
            result = subprocess.run(
                ['git', '-C', str(ROOT), 'show', revision],
                capture_output=True,
                check=False,
                timeout=10,
            )
        except (OSError, subprocess.TimeoutExpired):
            raise OSError(f'AGENTS.md Git source unavailable: {revision}') from None
        if result.returncode:
            raise OSError(f'AGENTS.md Git source unavailable: {revision}')
        try:
            text = result.stdout.decode('utf-8')
        except UnicodeDecodeError:
            raise OSError(f'AGENTS.md Git source unreadable: {revision}') from None
        if _has_runtime_marker(text):
            errors.append(f'AGENTS.md runtime marker forbidden in Git source: {revision}')
    return errors


def _runtime_source(text: str) -> tuple[str, str, list[str]]:
    """仅拆分环境一致的严格原生尾块，不暴露注入内容。"""
    if not _has_runtime_marker(text):
        return text, '', []
    if not all(os.environ.get(key, '').strip() for key in MULTICA_IDENTITY_KEYS):
        return text, '', ['AGENTS.md runtime block requires complete Multica task identity']
    if not all(
        re.fullmatch(MULTICA_UUID_PATTERN, os.environ[key])
        for key in (
            'MULTICA_TASK_ID',
            'MULTICA_AGENT_ID',
            'MULTICA_WORKSPACE_ID',
        )
    ):
        return text, '', ['AGENTS.md runtime block has invalid Multica task identity']
    if text.count(MULTICA_BEGIN) != 1 or text.count(MULTICA_END) != 1:
        return text, '', ['AGENTS.md malformed runtime markers']
    before, _, after = text.partition(MULTICA_BEGIN)
    if not before.endswith('\n\n'):
        return text, '', ['AGENTS.md runtime block requires exact separator']
    if not after.endswith('\n' + MULTICA_END + '\n'):
        return text, '', ['AGENTS.md runtime block must be a complete terminal suffix']
    body = after[1 : -(len(MULTICA_END) + 2)]
    # 原生首行边界元数据仅允许转义换行；完整原文仍计入 runtime 字节预算。
    body = re.sub(
        r'\A<!-- MULTICA-RUNTIME original-boundary: "(?:\\[nr])*" -->\n', '', body, count=1
    )
    if (
        not after.startswith('\n')
        or not body.strip()
        or body.endswith('\n')
        or _has_runtime_marker(body)
        or _has_runtime_marker(before)
    ):
        return text, '', ['AGENTS.md malformed runtime body']
    return before[:-2], text[len(before) - 2 :], []


def _check_sizes(inputs: DocumentInputs) -> list[str]:
    """分别约束维护源码和环境一致的临时尾块，并核对完整加载预算。"""
    manifest = inputs.manifest if isinstance(inputs.manifest, dict) else {}
    limits = manifest.get('size_limits', {})
    if not isinstance(limits, dict) or not isinstance(limits.get('AGENTS.md'), int):
        return ['policy manifest size_limits 缺少 AGENTS.md 限制']
    source, runtime, errors = _runtime_source(inputs.agents_text)
    errors.extend(_git_runtime_errors())
    size = len(source.encode('utf-8'))
    physical_size = len(inputs.agents_text.encode('utf-8'))
    limit = limits['AGENTS.md']
    if size > limit:
        errors.append(f'AGENTS.md {size} bytes 超过限制 {limit} bytes')
    if runtime:
        runtime_limit = limits.get('multica_runtime_bytes')
        if type(runtime_limit) is not int or runtime_limit <= 0:
            errors.append('policy manifest size_limits 缺少有效 multica_runtime_bytes 限制')
        elif len(runtime.encode('utf-8')) > runtime_limit:
            errors.append(f'AGENTS.md runtime block 超过限制 {runtime_limit} bytes')
    codex_max = inputs.codex_config.get('project_doc_max_bytes')
    if (runtime or codex_max is not None) and (
        type(codex_max) is not int or codex_max < physical_size + 100
    ):
        errors.append(
            '.codex/config.toml project_doc_max_bytes insufficient: '
            f'AGENTS.md physical size({physical_size}) + 100 required'
        )
    return errors


def _prose(text: str) -> str:
    """移除注释和代码围栏，保留可供读者导航的正文。"""
    return MARKDOWN_BLOCK.sub('\n', text)


def _links_to(text: str, source: str, target: str) -> bool:
    """检查可点击的仓内相对链接，忽略行内代码和图片。"""
    target_path, _, target_fragment = target.partition('#')
    prose = re.sub(r'(`+).*?\1', '', text)
    for reference in MARKDOWN_LINK.findall(prose):
        try:
            destination = urlsplit(reference.strip('<>'))
        except ValueError:
            continue
        if destination.scheme or destination.netloc or destination.query:
            continue
        path = posixpath.normpath(
            posixpath.join(posixpath.dirname(source), unquote(destination.path))
        )
        if path == target_path and unquote(destination.fragment) == target_fragment:
            return True
    return False


def _check_handoff_routes(documents: dict[str, str]) -> list[str]:
    """验证客户端及运行手册均能引导读者找到共享契约。"""
    anchor = HANDOFF_HEADING.lower().replace(' ', '-')
    route = f'{HANDOFF_RUNTIME}#{anchor}'
    runtime = _prose(documents[HANDOFF_RUNTIME])
    heading = re.search(rf'^## {re.escape(HANDOFF_HEADING)}[ \t]*$', runtime, re.MULTILINE)
    section = ''
    if heading:
        section = re.split(r'^#{1,2} ', runtime[heading.end() :], maxsplit=1, flags=re.MULTILINE)[0]
    errors = []
    if not _links_to(section, HANDOFF_RUNTIME, HANDOFF_CONTRACT):
        errors.append(f'{route}: missing link to {HANDOFF_CONTRACT}')
    for source in HANDOFF_ENTRYPOINTS:
        entry = _prose(documents[source])
        if not any(_links_to(entry, source, target) for target in (route, HANDOFF_CONTRACT)):
            errors.append(f'{source}: missing handoff link to {route} or {HANDOFF_CONTRACT}')
    return errors


def _check_sample_fields(
    sample: dict, group: str, required: list[str], *, allow_extra: bool = False
) -> list[str]:
    """检查字段是否在相应的样例记录中填写。"""
    record = sample.get(group)
    if not isinstance(record, dict):
        return [f'{group} must be a mapping']
    errors = [
        f'{group} missing or empty field: {field}'
        for field in required
        if not isinstance(record.get(field), str) or not record[field].strip()
    ]
    if not allow_extra and record.keys() - set(required):
        errors.append(f'{group} contains unexpected fields')
    return errors


def _check_handoff_sample(text: str) -> list[str]:
    """用实际简报和回传样例校验字段形状，运行态身份与证据由参与派工的 Agent 核对。"""
    samples = [
        match['body']
        for match in MARKDOWN_BLOCK.finditer(text)
        if match['close'] and (match['info'] or '').strip() == 'yaml handoff'
    ]
    if len(samples) != 1:
        return ['expected exactly one yaml handoff sample']
    try:
        sample = yaml.safe_load(samples[0])
    except yaml.YAMLError:
        return ['invalid handoff sample YAML']
    if not isinstance(sample, dict):
        return ['handoff sample must be a mapping']
    errors = [
        *_check_sample_fields(sample, 'handoff', REQUIRED_HANDOFF_FIELDS, allow_extra=True),
        *_check_sample_fields(sample, 'result', REQUIRED_OUTPUT_FIELDS),
    ]
    result = sample.get('result')
    if isinstance(result, dict) and result.get('Status') not in tuple(CheckStatus):
        errors.append(f'result Status must be one of {", ".join(CheckStatus)}')
    return errors


def check(arguments: list[str]) -> CheckResult:
    """返回 policy size、protected roots 与 subagent handoff 的合并结论。"""

    argument_parser(description='检查 Agent document policy').parse_args(arguments)
    try:
        inputs = _load_document_inputs()
        size_errors = _check_sizes(inputs)
    except (OSError, UnicodeDecodeError) as exc:
        return CheckResult.execution_failure(
            [f'Agent document 输入读取失败: {exc}'], reason='input-unavailable'
        )
    except (yaml.YAMLError, tomllib.TOMLDecodeError) as exc:
        return CheckResult.from_errors([f'Agent document 配置内容无效: {exc}'])
    return CheckResult.from_errors(
        [
            *size_errors,
            *_check_required_manifest_roots(_manifest_roots(inputs.manifest)),
            *_check_handoff_routes(inputs.documents),
            *(
                f'{HANDOFF_CONTRACT}: {error}'
                for error in _check_handoff_sample(inputs.documents[HANDOFF_CONTRACT])
            ),
        ]
    )
