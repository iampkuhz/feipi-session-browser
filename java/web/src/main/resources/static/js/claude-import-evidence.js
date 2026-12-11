const VERSION = '2.1.287';
const ID = /^[A-Za-z0-9_-]{1,256}$/;
const STOP_REASONS = new Set([
  'end_turn', 'tool_use', 'max_tokens', 'stop_sequence', 'pause_turn', 'refusal',
  'model_context_window_exceeded',
]);
const MESSAGE = 'Claude 流式证据无效、版本不支持或超过上限。可移除附加证据，仅导入转录。';

function validId(value) {
  return typeof value === 'string' && ID.test(value);
}

function hex(bytes) {
  return Array.from(bytes, value => value.toString(16).padStart(2, '0')).join('');
}

function checkedNumber(key, value, context) {
  if (key !== 'output_tokens' && key !== 'thinking_tokens') return value;
  if (typeof value !== 'number') return value;
  // 检查数字字面量，避免小数被 JavaScript 舍入成看似合法的整数。
  return /^(0|[1-9][0-9]*)$/.test(context?.source ?? '') && Number.isSafeInteger(value)
    ? value : null;
}

async function readEvents(file, limits, observe) {
  if (file.size === 0 || file.size > limits.bytes) throw new Error(MESSAGE);
  const decoder = new TextDecoder('utf-8', { fatal: true });
  const reader = file.stream().getReader();
  let pending = '';
  let row = 0;

  function line(text) {
    if (++row > limits.rows || text.length > limits.chars) throw new Error(MESSAGE);
    if (!text.trim()) return;
    const event = JSON.parse(text, checkedNumber);
    if (!event || typeof event !== 'object' || Array.isArray(event)) throw new Error(MESSAGE);
    observe(event, row);
  }

  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      const lines = (pending + decoder.decode(value, { stream: true })).split('\n');
      pending = lines.pop();
      if (pending.length > limits.chars) throw new Error(MESSAGE);
      for (const text of lines) line(text);
    }
    pending += decoder.decode();
    if (pending) line(pending);
  } finally {
    await reader.cancel();
  }
}

function terminal(event) {
  const reason = event.delta?.stop_reason;
  if (!reason) return null;
  const output = event.usage?.output_tokens;
  const reasoning = event.usage?.output_tokens_details?.thinking_tokens;
  return {
    stopReason: reason, output, reasoning,
    valid: STOP_REASONS.has(reason) && Number.isSafeInteger(output) && output >= 0
      && Number.isSafeInteger(reasoning) && reasoning >= 0 && reasoning <= output,
  };
}

function sameTerminal(left, right) {
  if (!left || !right) return left === right;
  return left.stopReason === right.stopReason && left.output === right.output
    && left.reasoning === right.reasoning && left.valid === right.valid;
}

class ClaudeStream {
  session = null;
  active = null;
  completed = new Map();
  requests = new Map();
  conflicts = new Set();
  last = null;

  observe(row, number) {
    if (row.type === 'system' && row.subtype === 'init') {
      if (this.session || row.claude_code_version !== VERSION || !validId(row.session_id))
        throw new Error(MESSAGE);
      this.session = row.session_id;
      return;
    }
    if (row.type === 'assistant' || row.type === 'stream_event') {
      if (!this.session || row.session_id !== this.session) throw new Error(MESSAGE);
      if (row.parent_tool_use_id !== null) return;
      if (row.type === 'assistant') this.assistant(row, number);
      else this.frame(row.event, number);
      return;
    }
    if (row.type === 'system' && row.subtype === 'compact_boundary') {
      if (this.last) this.conflicts.add(this.last);
      this.abandon();
    }
    if (row.type === 'error' || row.type === 'result' && row.is_error === true) this.abandon();
  }

  abandon() {
    if (this.active) this.conflicts.add(this.active.id);
    this.active = null;
  }

  assistant(row, number) {
    const id = row.message?.id;
    const request = row.request_id;
    if (row.error || row.is_error || row.isCompactSummary) {
      this.abandon();
      return;
    }
    if (!validId(id) || !validId(request)) return;
    const previous = this.requests.get(request);
    if (previous && previous !== id) {
      this.conflicts.add(previous);
      this.conflicts.add(id);
    }
    this.requests.set(request, id);
    const active = this.active;
    if (!active || active.id !== id) {
      if (active) this.abandon();
      if (this.completed.has(id) && this.completed.get(id).request !== request) this.conflicts.add(id);
      return;
    }
    if (active.request && active.request !== request) this.conflicts.add(id);
    if (!active.request) {
      active.request = request;
      active.assistantLine = number;
    }
  }

  frame(event, number) {
    switch (event?.type) {
      case 'message_start': {
        this.abandon();
        const id = event.message?.id;
        if (validId(id)) this.active = { id, startLine: number, tail: null };
        break;
      }
      case 'message_delta':
        this.delta(event, number);
        break;
      case 'message_stop':
        this.stop(number);
        break;
      case 'error':
        this.abandon();
        break;
    }
  }

  delta(event, number) {
    const active = this.active;
    if (!active) return;
    const next = terminal(event);
    if (active.tail && !sameTerminal(active.tail, next)) this.conflicts.add(active.id);
    active.tail = next;
    active.terminalLine = number;
  }

  stop(number) {
    const active = this.active;
    this.active = null;
    if (!active) return;
    this.last = active.id;
    if (!active.request || !active.tail) {
      this.conflicts.add(active.id);
      return;
    }
    const previous = this.completed.get(active.id);
    if (previous && (previous.request !== active.request || !sameTerminal(previous.tail, active.tail)))
      this.conflicts.add(active.id);
    if (!previous) this.completed.set(active.id, { ...active, stopLine: number });
  }

  candidates() {
    if (!this.session) throw new Error(MESSAGE);
    this.abandon();
    return Array.from(this.completed.values()).filter(
      call => call.tail.valid && !this.conflicts.has(call.id)
    );
  }
}

/** 原始数据仅用于本地关联，返回允许随转录提交的计量与行号。 */
export async function summarizeClaudeEvidence(file, limits) {
  try {
    const stream = new ClaudeStream();
    await readEvents(file, limits, (row, number) => stream.observe(row, number));
    const nonce = hex(crypto.getRandomValues(new Uint8Array(16)));
    const encoder = new TextEncoder();
    const candidates = stream.candidates();
    if (candidates.length > 128) throw new Error(MESSAGE);
    const calls = [];
    for (const call of candidates) {
      const { id, request, startLine, assistantLine, terminalLine, stopLine, tail } = call;
      const key = encoder.encode(JSON.stringify([nonce, stream.session, 'main', request, id]));
      const binding = hex(new Uint8Array(await crypto.subtle.digest('SHA-256', key)));
      const { stopReason, output, reasoning } = tail;
      calls.push({ binding, stopReason, output, reasoning, startLine, assistantLine, terminalLine, stopLine });
    }
    const summary = JSON.stringify({ schemaVersion: 1, cliVersion: VERSION, nonce, calls });
    if (summary.length > limits.summary) throw new Error(MESSAGE);
    return summary;
  } catch (error) {
    throw new Error(MESSAGE);
  }
}
