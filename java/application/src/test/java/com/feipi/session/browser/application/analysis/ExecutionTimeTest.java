package com.feipi.session.browser.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.feipi.session.browser.application.analysis.ExecutionTime.Cohort;
import com.feipi.session.browser.application.analysis.ExecutionTime.Pair;
import com.feipi.session.browser.application.analysis.TimeEvidence.Activity;
import com.feipi.session.browser.application.analysis.TimeEvidence.Claim;
import com.feipi.session.browser.application.analysis.TimeEvidence.Reason;
import com.feipi.session.browser.application.analysis.TimeEvidence.Result;
import com.feipi.session.browser.application.analysis.TimeEvidence.Source;
import com.feipi.session.browser.application.analysis.TimeEvidence.Status;
import com.feipi.session.browser.application.analysis.TimeEvidence.Window;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** 用合成样本验证时间契约，不从真实会话推断原生时间。 */
class ExecutionTimeTest {
  private static final String CLOCK = "syn44-monotonic";
  private static final String REVISION = "synthetic-revision";
  private static final String ORIGIN = "synthetic";
  private static final Window WIDE = new Window(CLOCK, 0, 2000);
  private static final Source T1 = source("S04", "T1", "tool", "A1", 1, 500, 1250L);
  private static final Source T2 = source("S05", "T2", "tool", "A1", 1, 700, 1700L);
  private static final Source A2 = source("S07", "A2", "agent", "A2", 2, 900, 1100L);

  @Test
  void comparesSameClockAndClipsToCommonWindow() {
    Result first = verify(T1, WIDE);
    Result second = verify(T2, WIDE);
    assertThat(ExecutionTime.compare(first, second).pair()).contains(new Pair(550, 1200, 1750));
    assertThat(ExecutionTime.compare(second, verify(A2, WIDE)).pair().orElseThrow().overlapMs())
        .isEqualTo(200);

    Window narrow = new Window(CLOCK, 900, 1600);
    var comparison = ExecutionTime.compare(verify(T1, narrow), verify(T2, narrow));
    assertThat(comparison.first().durationMs()).hasValue(350);
    assertThat(comparison.second().durationMs()).hasValue(700);
    assertThat(comparison.pair()).contains(new Pair(350, 700, 1050));
    assertThat(ExecutionTime.compare(first, comparison.second()).commonWindow()).isFalse();
    assertThat(ExecutionTime.compare(first, comparison.second()).pair()).isEmpty();
  }

  @Test
  void keepsVerifiedPointButNotMissingOrConflictingEvidence() {
    Source point = source("S05", "T2", "tool", "A1", 1, 700, null);
    TimeEvidence index = new TimeEvidence(REVISION, List.of(T1, point));
    Result first = index.verifyTime(claim(T1), WIDE);
    Result incomplete = index.verifyTime(claim(point), WIDE);
    assertThat(incomplete.status()).isEqualTo(Status.POINT);
    assertThat(incomplete.startMs()).isEqualTo(700L);
    assertThat(incomplete.endMs()).isNull();
    assertThat(incomplete.reason()).isEqualTo(Reason.END_MISSING);
    Result missing = new TimeEvidence(REVISION, List.of(T1)).verifyTime(claim(T2), WIDE);
    Source conflict = source("S05", "T2", "tool", "A2", 1, 700, 1700L);
    Result wrongScope = new TimeEvidence(REVISION, List.of(conflict)).verifyTime(claim(T2), WIDE);
    assertExcluded(missing, Reason.SOURCE_MISSING);
    assertExcluded(wrongScope, Reason.SCOPE_CONFLICT);
    for (Result unavailable : List.of(incomplete, missing, wrongScope)) {
      var comparison = ExecutionTime.compare(first, unavailable);
      assertThat(comparison.first().durationMs()).hasValue(750);
      assertThat(comparison.second().durationMs()).isEmpty();
      assertThat(comparison.pair()).isEmpty();
    }
  }

  @Test
  void verifiesUniqueIdentityAndBothBoundaries() {
    assertExcluded(
        new TimeEvidence(REVISION, List.of(T2, T2)).verifyTime(claim(T2), WIDE),
        Reason.SOURCE_AMBIGUOUS);
    TimeEvidence index = new TimeEvidence(REVISION, List.of(T1, T2));
    assertExcluded(
        index.verifyTime(new Claim("S05", T1.activity(), CLOCK, 700L, 1700L), WIDE),
        Reason.ACTIVITY_MISMATCH);
    assertExcluded(
        index.verifyTime(new Claim("S05", T2.activity(), CLOCK, 701L, 1700L), WIDE),
        Reason.BOUNDARY_MISMATCH);
    assertExcluded(
        index.verifyTime(new Claim("S05", T2.activity(), CLOCK, 700L, null), WIDE),
        Reason.BOUNDARY_MISMATCH);
    assertExcluded(
        index.verifyTime(new Claim("S05", T2.activity(), null, 700L, 1700L), WIDE),
        Reason.CLOCK_UNVERIFIED);
    var unknownClock = new Source("S05", T2.activity(), null, 700L, 1700L);
    assertExcluded(verify(unknownClock, WIDE), Reason.CLOCK_UNVERIFIED);
    var unknownStart = new Source("S05", T2.activity(), CLOCK, null, 1700L);
    assertExcluded(verify(unknownStart, WIDE), Reason.START_MISSING);
    assertExcluded(
        verify(source("S05", "T2", "tool", "A1", 1, 700, 699L), WIDE), Reason.REVERSED_INTERVAL);
  }

  @Test
  void treatsTrueZeroAndAdjacentIntervalsAsKnown() {
    Window bounds = new Window(CLOCK, 10, 20);
    Result zero = verify(source("S0", "Z", "tool", "A1", 1, 10, 10L), bounds);
    Result left = verify(source("SL", "L", "tool", "A1", 1, 10, 15L), bounds);
    Result right = verify(source("SR", "R", "tool", "A1", 1, 15, 20L), bounds);
    assertThat(zero.durationMs()).hasValue(0);
    assertThat(ExecutionTime.compare(left, zero).pair()).contains(new Pair(0, 5, 5));
    assertThat(ExecutionTime.compare(left, right).pair()).contains(new Pair(0, 10, 10));
    assertExcluded(
        verify(source("SE", "E", "tool", "A1", 1, 20, 20L), bounds), Reason.OUTSIDE_WINDOW);
    assertExcluded(
        verify(source("SE", "E", "tool", "A1", 1, 20, null), bounds), Reason.OUTSIDE_WINDOW);
    assertExcluded(
        verify(source("SE", "E", "tool", "A1", 1, 0, 10L), bounds), Reason.OUTSIDE_WINDOW);
    Window differentClock = new Window("other-clock", 10, 20);
    assertExcluded(verify(T1, differentClock), Reason.CLOCK_UNVERIFIED);
    Result other =
        verify(new Source("SL", left.activity(), "other-clock", 10L, 15L), differentClock);
    assertThat(ExecutionTime.compare(left, other).pair()).isEmpty();
    assertThat(other.durationMs()).hasValue(5);
  }

  @Test
  void sumsOneLevelAndReportsIndependentWallTimeTotals() {
    var first = verify(T1, WIDE);
    var second = verify(T2, WIDE);
    var child = verify(A2, WIDE);
    var cohort = cohort(WIDE);
    var syn44 = ExecutionTime.summarize(cohort, List.of(first, second)).totals().orElseThrow();
    assertThat(syn44.exclusiveMs())
        .containsExactlyInAnyOrderEntriesOf(Map.of("T1", 200L, "T2", 450L));
    assertThatThrownBy(() -> ExecutionTime.summarize(cohort, List.of(first, second, child)))
        .isInstanceOf(IllegalArgumentException.class);
    var deeper = verify(source("deep", "deep", "tool", "A1", 2, 500, 700L), WIDE);
    assertThatThrownBy(() -> ExecutionTime.summarize(cohort, List.of(first, deeper)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ExecutionTime.summarize(cohort, List.of(first, first)))
        .isInstanceOf(IllegalArgumentException.class);

    Window wall = new Window(CLOCK, 0, 500);
    var fixtures =
        verify(
            wall,
            source("sm", "mcp", "tool", "A1", 1, 0, 300L),
            source("sa", "agent", "agent", "A1", 1, 120, 300L),
            source("st", "tool", "tool", "A1", 1, 180, 300L),
            source("s2", "last", "tool", "A1", 1, 325, 500L));
    var totals = ExecutionTime.summarize(cohort(wall), fixtures).totals().orElseThrow();
    assertThat(totals.spanMs()).isEqualTo(500);
    assertThat(totals.activitySumMs()).isEqualTo(775);
    assertThat(totals.coverageMs()).isEqualTo(475);
    assertThat(totals.uncoveredSpanMs()).isEqualTo(25);
    assertThat(
            ExecutionTime.compare(fixtures.get(0), fixtures.get(1))
                .pair()
                .orElseThrow()
                .overlapMs())
        .isEqualTo(180);
    assertThat(totals.exclusiveMs())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of("mcp", 120L, "agent", 0L, "tool", 0L, "last", 175L));
  }

  @Test
  void calculatesNearestRankFromOnlyVerifiedDurationsAndChecksBothThresholds() {
    Source[] sources =
        IntStream.rangeClosed(1, 20)
            .mapToObj(i -> source("s" + i, "tool" + i, "tool", "A1", 1, 0, (long) i))
            .toArray(Source[]::new);
    var sample = verify(WIDE, sources);
    var point = verify(source("sp", "P", "tool", "A1", 1, 0, null), WIDE);
    var noClock =
        verify(new Source("sc", new Activity("C", ORIGIN, "tool", "A1", 1), null, 0L, 100L), WIDE);
    var outside = verify(source("so", "O", "tool", "A1", 1, 2000, 2100L), WIDE);
    Cohort cohort = cohort(WIDE);
    var full = Stream.concat(sample.stream(), Stream.of(point, noClock, outside)).toList();
    var distribution = ExecutionTime.distribution(cohort, "tool", full);
    assertThat(distribution.counts().valid()).isEqualTo(20);
    assertThat(distribution.counts().missing()).isEqualTo(2);
    assertThat(distribution.counts().omitted()).containsEntry(Reason.OUTSIDE_WINDOW, 1);
    assertThat(distribution.shortestMs()).hasValue(1);
    assertThat(distribution.longestMs()).hasValue(20);
    assertThat(distribution.p50Ms()).hasValue(10);
    assertThat(distribution.p95Ms()).hasValue(19);
    assertThat(ExecutionTime.distribution(cohort, "tool", sample.subList(0, 4)).p50Ms()).isEmpty();
    assertThat(ExecutionTime.distribution(cohort, "tool", sample.subList(0, 5)).p50Ms())
        .hasValue(3);
    assertThat(ExecutionTime.distribution(cohort, "tool", sample.subList(0, 19)).p95Ms()).isEmpty();
    assertThat(ExecutionTime.summarize(cohort, List.of(point, noClock, outside)).totals())
        .isEmpty();
  }

  private static void assertExcluded(Result result, Reason reason) {
    assertThat(result.status()).isEqualTo(Status.EXCLUDED);
    assertThat(result.reason()).isEqualTo(reason);
    assertThat(result.startMs()).isNull();
    assertThat(result.endMs()).isNull();
    assertThat(result.durationMs()).isEmpty();
  }

  private static Cohort cohort(Window window) {
    return new Cohort(REVISION, window, ORIGIN, "A1", 1);
  }

  private static Result verify(Source source, Window window) {
    return verify(window, source).getFirst();
  }

  private static List<Result> verify(Window window, Source... sources) {
    var evidence = new TimeEvidence(REVISION, List.of(sources));
    return Arrays.stream(sources)
        .map(source -> evidence.verifyTime(claim(source), window))
        .toList();
  }

  private static Claim claim(Source source) {
    return new Claim(
        source.sourceRef(), source.activity(), source.clock(), source.startMs(), source.endMs());
  }

  private static Source source(
      String ref, String id, String kind, String scope, int level, long start, Long end) {
    return new Source(ref, new Activity(id, ORIGIN, kind, scope, level), CLOCK, start, end);
  }
}
