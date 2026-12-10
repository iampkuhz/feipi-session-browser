package com.feipi.session.browser.application.analysis;

import static com.feipi.session.browser.application.analysis.ExecutionTokenLedger.Direction.REQUEST;
import static com.feipi.session.browser.application.analysis.ExecutionTokenLedger.Direction.RESPONSE;
import static org.assertj.core.api.Assertions.assertThat;

import com.feipi.session.browser.application.analysis.ExecutionTokenLedger.CallUsage;
import com.feipi.session.browser.application.analysis.ExecutionTokenLedger.Direction;
import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.normalized.NormalizedCallRequest;
import com.feipi.session.browser.domain.normalized.NormalizedCallResponse;
import com.feipi.session.browser.domain.normalized.NormalizedCallUsage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ExecutionTokenLedgerTest {
  @Test
  void sixteenDesignCasesKeepCompleteDenominatorsSeparateFromPartialAmounts() {
    List<CallUsage> claude =
        List.of(
            row(1, NormalizedAgent.CLAUDE_CODE, null, null, 20L, 40L, 10L, 12L, null),
            row(2, NormalizedAgent.CLAUDE_CODE, null, null, null, null, null, null, null),
            row(3, NormalizedAgent.CLAUDE_CODE, null, null, 9L, null, null, 4L, null),
            row(4, NormalizedAgent.CLAUDE_CODE, "child", null, 8L, 12L, 2L, 7L, null),
            row(5, NormalizedAgent.CLAUDE_CODE, "grandchild", null, 5L, 3L, 1L, 2L, null));
    List<CallUsage> codex =
        List.of(
            row(6, NormalizedAgent.CODEX, null, 60L, null, 25L, null, 15L, 6L),
            row(7, NormalizedAgent.CODEX, null, 90L, null, 50L, null, 18L, 7L),
            row(8, NormalizedAgent.CODEX, null, 110L, null, 80L, null, 20L, 5L),
            row(9, NormalizedAgent.CODEX, null, 25L, null, 5L, null, 8L, 3L),
            row(10, NormalizedAgent.CODEX, null, null, null, null, null, null, null));
    List<CallUsage> qoder =
        List.of(
            row(11, NormalizedAgent.QODER, null, null, 15L, 25L, 5L, 11L, null),
            row(12, NormalizedAgent.QODER, null, 50L, null, 30L, null, 15L, 9L),
            row(13, NormalizedAgent.QODER, null, 30L, null, null, null, 10L, null),
            row(14, NormalizedAgent.QODER, null, 0L, null, 0L, null, 0L, null),
            row(15, NormalizedAgent.QODER, null, null, null, null, null, null, null),
            row(16, NormalizedAgent.QODER, null, null, null, null, null, null, null));
    var all = new ArrayList<>(claude);
    all.addAll(codex);
    all.addAll(qoder);

    assertTotals(claude, REQUEST, 3, 5, 101, 9L);
    assertTotals(claude, RESPONSE, 4, 5, 25, null);
    assertTotals(codex, REQUEST, 4, 5, 285, null);
    assertTotals(codex, RESPONSE, 4, 5, 61, null);
    assertTotals(qoder, REQUEST, 4, 6, 125, null);
    assertTotals(qoder, RESPONSE, 4, 6, 36, null);
    assertTotals(all, REQUEST, 11, 16, 511, 9L);
    assertTotals(all, RESPONSE, 12, 16, 122, null);
    assertThat(codex.stream().limit(4).mapToLong(entry -> entry.response().reasoning()).sum())
        .isEqualTo(21);
    assertThat(qoder.get(1).response().reasoning()).isEqualTo(9);
    assertThat(
            claude.stream()
                .filter(row -> row.request().total() != null)
                .mapToLong(row -> row.request().cacheRead())
                .sum())
        .isEqualTo(55);
    assertThat(
            claude.stream()
                .filter(row -> row.request().total() != null)
                .mapToLong(row -> row.request().cacheWrite())
                .sum())
        .isEqualTo(13);
    assertThat(codex.stream().limit(4).mapToLong(row -> row.request().cacheRead()).sum())
        .isEqualTo(160);
    assertThat(qoder.stream().mapToLong(row -> orZero(row.request().cacheRead())).sum())
        .isEqualTo(55);
    assertThat(qoder.stream().mapToLong(row -> orZero(row.request().cacheWrite())).sum())
        .isEqualTo(5);
    assertThat(qoder.get(3).request().total()).isZero();
    assertThat(qoder.get(4).request().total()).isNull();
    var zeroOnly = ExecutionTokenLedger.summarize(List.of(qoder.get(3)), REQUEST, null);
    assertThat(zeroOnly.residual()).isZero();
    assertThat(zeroOnly.coverage()).isNull();
    var missingOnly = ExecutionTokenLedger.summarize(List.of(qoder.get(4)), REQUEST, null);
    assertThat(missingOnly.residual()).isNull();
    assertThat(missingOnly.coverage()).isNull();

    assertThat(ownerKnown(claude, "main")).isEqualTo(95);
    assertThat(ownerKnown(claude, "subagent:child")).isEqualTo(29);
    assertThat(ownerKnown(claude, "subagent:grandchild")).isEqualTo(11);
    all.add(codex.getFirst()); // 同一调用的第二个阅读或引用入口不应重复计量。
    assertTotals(all, REQUEST, 11, 16, 511, 9L);
  }

  @Test
  void inclusiveAndAdditiveInputsHaveSameTotalWithoutInventingFreshOrAttribution() {
    var additive = row(1, NormalizedAgent.CLAUDE_CODE, null, null, 24L, 40L, 10L, 26L, null);
    var inclusive = row(2, NormalizedAgent.QODER, null, 74L, 24L, 40L, 10L, 26L, 6L);
    assertThat(additive.request().total()).isEqualTo(74);
    assertThat(additive.request().fresh()).isEqualTo(24);
    assertThat(inclusive.request().total()).isEqualTo(74);
    assertThat(inclusive.request().fresh()).isNull();
    assertThat(inclusive.response().total()).isEqualTo(26);
    assertThat(inclusive.response().residual()).isEqualTo(26);
    assertThat(inclusive.response().reasoning()).isEqualTo(6);
  }

  private static void assertTotals(
      List<CallUsage> calls,
      Direction direction,
      int complete,
      int size,
      long total,
      Long partial) {
    var sum = ExecutionTokenLedger.summarize(calls, direction, null);
    assertThat(sum)
        .isEqualTo(
            new ExecutionTokenLedger.Distribution(
                complete,
                size,
                total,
                0,
                total,
                0.0,
                partial,
                null,
                0,
                size - complete,
                (double) (size - complete) / size,
                1.0));
  }

  private static long ownerKnown(List<CallUsage> calls, String owner) {
    var request = ExecutionTokenLedger.summarize(calls, REQUEST, owner);
    var response = ExecutionTokenLedger.summarize(calls, RESPONSE, owner);
    return orZero(request.total())
        + orZero(request.partialKnown())
        + orZero(response.total())
        + orZero(response.partialKnown());
  }

  private static long orZero(Long value) {
    return value == null ? 0 : value;
  }

  private static CallUsage row(
      int index,
      NormalizedAgent agent,
      String scope,
      Long input,
      Long fresh,
      Long read,
      Long write,
      Long output,
      Long reasoning) {
    var evidence = new LinkedHashMap<String, Object>();
    if (input != null) {
      evidence.put("inputTokenPrecision", "provider_reported");
      evidence.put("providerInputTokens", input.toString());
    }
    if (fresh != null) evidence.put("freshInputTokenPrecision", "provider_reported");
    if (read != null) evidence.put("cacheReadTokenPrecision", "provider_reported");
    if (write != null) evidence.put("cacheWriteTokenPrecision", "provider_reported");
    if (output != null) evidence.put("outputTokenPrecision", "provider_reported");
    List<Map<String, Object>> units = List.of();
    if (reasoning != null && agent == NormalizedAgent.QODER) {
      evidence.put("qoderReasoningOutputTokens", reasoning.toString());
    } else if (reasoning != null && agent == NormalizedAgent.CODEX) {
      units =
          List.of(Map.of("type", "codex_context_reasoning_tokens", "text", reasoning.toString()));
    }
    long normalizedFresh = input == null ? orZero(fresh) : input - orZero(read) - orZero(write);
    var counts =
        new NormalizedCallUsage(
            normalizedFresh,
            orZero(read),
            orZero(write),
            orZero(output),
            normalizedFresh + orZero(read) + orZero(write) + orZero(output));
    return ExecutionTokenLedger.measure(
        agent,
        new NormalizedCall(
            "syn-" + index,
            index,
            "C" + index,
            scope == null ? CallScope.MAIN : CallScope.SUBAGENT,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            "synthetic-model",
            Optional.empty(),
            counts,
            new NormalizedCallRequest(List.of()),
            new NormalizedCallResponse(List.of()),
            List.of(),
            units,
            Map.of(),
            evidence,
            Optional.ofNullable(scope),
            Optional.empty()));
  }
}
