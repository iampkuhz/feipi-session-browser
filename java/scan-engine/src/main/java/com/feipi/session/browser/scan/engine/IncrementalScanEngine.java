package com.feipi.session.browser.scan.engine;

import com.feipi.session.browser.index.api.write.IndexWriterPort;
import com.feipi.session.browser.index.api.write.ScanFailure;
import com.feipi.session.browser.index.api.write.StoredSessionFingerprint;
import com.feipi.session.browser.normalization.NormalizationEngine;
import com.feipi.session.browser.scan.artifact.NormalizedArtifactWriter;
import com.feipi.session.browser.source.spi.BoundedStream;
import com.feipi.session.browser.source.spi.Candidate;
import com.feipi.session.browser.source.spi.SourceAdapter;
import com.feipi.session.browser.source.spi.SourceNormalizationInputs;
import com.feipi.session.browser.source.spi.SourceRoot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Java 增量扫描引擎。
 *
 * <p>实现候选项 fingerprint 状态机：对每个发现的候选项，与已索引数据进行指纹比较， 分类为 {@link
 * CandidateState}（NEW/UNCHANGED/CHANGED/RETRYABLE）， 仅处理需要更新的候选项，跳过未变化的会话。
 *
 * <p>处理管线：
 *
 * <ol>
 *   <li>确保 index schema 已就绪。
 *   <li>写入 {@code scan_log} 行（{@code mode = 'incremental'}）。
 *   <li>加载 sessions 表中全部已索引会话的指纹数据。
 *   <li>检查 scan logic version，判断是否需要重建。
 *   <li>遍历每个源条目：发现候选项 → 状态分类 → 处理需要更新的候选项。
 *   <li>更新 scan logic version。
 *   <li>完成 {@code scan_log} 行。
 *   <li>返回 {@link IncrementalScanSummary}。
 * </ol>
 *
 * <p>复用 {@link FullScanEngine#processCandidate} 进行实际的解析→归一化→写入管线。
 *
 * <p>校验放置：根目录安全检查在 {@link SourceAdapter#checkRoot} 边界执行一次； 指纹比较依赖 {@link FingerprintComparator}
 * 分层策略， 不在本层重复 size/mtime 比较。
 */
public final class IncrementalScanEngine {

  private static final Logger log = LoggerFactory.getLogger(IncrementalScanEngine.class);

  /** 每 N 个候选项 flush 一次 index writer。 */
  private static final int FLUSH_INTERVAL = 100;

  /** 当前扫描逻辑版本；同发行版重扫以恢复 Codex 的计量与历史上下文证据。 */
  public static final int CURRENT_SCAN_LOGIC_VERSION = 26;

  private final NormalizationEngine normalizationEngine;
  private final NormalizedArtifactWriter artifactWriter;
  private final Clock clock;

  /** 使用默认归一化引擎、制品写入器和系统时钟创建增量扫描引擎。 */
  public IncrementalScanEngine() {
    this(new NormalizationEngine(), new NormalizedArtifactWriter(), Clock.systemUTC());
  }

  /**
   * 使用指定的归一化引擎和制品写入器创建增量扫描引擎。
   *
   * <p>用于测试注入。时钟使用系统 UTC 时钟。
   *
   * @param normalizationEngine 归一化引擎
   * @param artifactWriter 制品写入器
   */
  public IncrementalScanEngine(
      NormalizationEngine normalizationEngine, NormalizedArtifactWriter artifactWriter) {
    this(normalizationEngine, artifactWriter, Clock.systemUTC());
  }

  /**
   * 使用指定的归一化引擎、制品写入器和时钟创建增量扫描引擎。
   *
   * <p>完整构造器，用于测试注入 fake clock。
   *
   * @param normalizationEngine 归一化引擎
   * @param artifactWriter 制品写入器
   * @param clock 时间源
   */
  public IncrementalScanEngine(
      NormalizationEngine normalizationEngine,
      NormalizedArtifactWriter artifactWriter,
      Clock clock) {
    this.normalizationEngine =
        Objects.requireNonNull(normalizationEngine, "normalizationEngine 不得为 null");
    this.artifactWriter = Objects.requireNonNull(artifactWriter, "artifactWriter 不得为 null");
    this.clock = Objects.requireNonNull(clock, "clock 不得为 null");
  }

  /**
   * 执行增量扫描。
   *
   * <p>与 full scan 不同，增量扫描先加载已索引指纹，对每个候选项进行状态分类， 仅处理 NEW、CHANGED 和 RETRYABLE 状态的候选项。 UNCHANGED
   * 候选项不触发任何 artifact 或 index 写入。
   *
   * @param indexWriter index 写入端口
   * @param config 扫描配置
   * @param maxAgeSeconds 调度窗口（秒），不限制已发现的变化
   * @return 增量扫描汇总
   * @throws NullPointerException 当参数为 null 时
   */
  public IncrementalScanSummary scan(
      IndexWriterPort indexWriter, ScanConfig config, Double maxAgeSeconds) {
    return scan(indexWriter, config, maxAgeSeconds, null);
  }

  /**
   * 执行增量扫描，支持取消。
   *
   * <p>在候选项循环中检查 cancelToken，一旦取消立即停止处理并标记 scan_log 为 failure。
   *
   * @param indexWriter index 写入端口
   * @param config 扫描配置
   * @param maxAgeSeconds 调度窗口（秒），不限制已发现的变化
   * @param cancelToken 可选的取消令牌，null 表示不取消
   * @return 增量扫描汇总
   * @throws CancellationException 当扫描被取消时
   * @throws NullPointerException 当 indexWriter 或 config 为 null 时
   */
  public IncrementalScanSummary scan(
      IndexWriterPort indexWriter,
      ScanConfig config,
      Double maxAgeSeconds,
      ScanCancelToken cancelToken) {
    return scan(indexWriter, config, maxAgeSeconds, cancelToken, null);
  }

  /**
   * 执行增量扫描，支持取消和进度回调。
   *
   * <p>在候选项循环中检查 cancelToken，一旦取消立即停止处理并标记 scan_log 为 failure。 通过 progress 参数报告每个源的处理进度。
   *
   * @param indexWriter index 写入端口
   * @param config 扫描配置
   * @param maxAgeSeconds 调度窗口（秒），不限制已发现的变化
   * @param cancelToken 可选的取消令牌，null 表示不取消
   * @param progress 可选的进度回调，null 表示不报告进度
   * @return 增量扫描汇总
   * @throws CancellationException 当扫描被取消时
   * @throws NullPointerException 当 indexWriter 或 config 为 null 时
   */
  public IncrementalScanSummary scan(
      IndexWriterPort indexWriter,
      ScanConfig config,
      Double maxAgeSeconds,
      ScanCancelToken cancelToken,
      ScanProgress progress) {
    var fatal = new ScanFatalDiagnostics("incremental");
    try {
      return scan(indexWriter, config, cancelToken, progress, fatal);
    } catch (Error error) {
      fatal.report(error);
      throw error;
    }
  }

  private IncrementalScanSummary scan(
      IndexWriterPort indexWriter,
      ScanConfig config,
      ScanCancelToken cancelToken,
      ScanProgress progress,
      ScanFatalDiagnostics fatal) {
    Objects.requireNonNull(indexWriter, "indexWriter 不得为 null");
    Objects.requireNonNull(config, "config 不得为 null");

    long startNanos = System.nanoTime();
    long startMs = clock.millis();
    double startEpoch = startMs / 1000.0;

    // 每次扫描使用不可变制品代，失败不得覆盖上一已发布代。
    config =
        new ScanConfig(
            config.sourceEntries(),
            config.artifactOutputDir().resolve(UUID.randomUUID().toString()),
            config.agentFilter(),
            config.parseParallelism());

    // 确保 artifact 输出目录存在
    try {
      Files.createDirectories(config.artifactOutputDir().getParent());
    } catch (IOException e) {
      return buildErrorSummary(
          startMs,
          fatal.setupFailure(
              ScanIssue.ScanPhase.ARTIFACT_WRITE, "SCAN_ARTIFACT_DIRECTORY_FAILED", e),
          fatal.scanLogId());
    }

    fatal.at("SCHEMA_INIT", "");
    // 1. 确保 schema
    try {
      long phaseStart = System.nanoTime();
      if (progress != null) progress.onPhaseStart("schema");
      indexWriter.ensureSchema();
      if (progress != null)
        progress.onPhaseEnd("schema", (System.nanoTime() - phaseStart) / 1_000_000);
    } catch (RuntimeException e) {
      return buildErrorSummary(
          startMs,
          fatal.setupFailure(ScanIssue.ScanPhase.INDEX_WRITE, "SCAN_SCHEMA_INIT_FAILED", e),
          fatal.scanLogId());
    }

    fatal.at("SCAN_LOG_START", "");
    // 2. 开始 scan_log（incremental 模式）
    long scanLogId;
    try {
      scanLogId = indexWriter.startScan(startEpoch, "incremental");
    } catch (RuntimeException e) {
      return buildErrorSummary(
          startMs,
          fatal.setupFailure(ScanIssue.ScanPhase.INDEX_WRITE, "SCAN_LOG_START_FAILED", e),
          fatal.scanLogId());
    }

    boolean scanFailed = false;
    Map<String, Integer> perSourceCountByValue = new LinkedHashMap<>();
    Map<com.feipi.session.browser.source.spi.SourceId, Integer> perSourceCount =
        new LinkedHashMap<>();
    long scanLogIdFinal = scanLogId;
    fatal.scanStarted(scanLogId);
    boolean scanLogFinalized = false;

    fatal.at("INDEX_PREPARE", "");
    try {
      // 3. 加载已索引会话指纹
      Map<String, StoredSessionFingerprint> storedFingerprints;
      try {
        long phaseStart = System.nanoTime();
        if (progress != null) progress.onPhaseStart("load_fingerprints");
        storedFingerprints = indexWriter.loadStoredSessionFingerprints();
        if (progress != null)
          progress.onPhaseEnd("load_fingerprints", (System.nanoTime() - phaseStart) / 1_000_000);
      } catch (RuntimeException e) {
        return buildErrorSummary(
            startMs,
            fatal.setupFailure(ScanIssue.ScanPhase.INDEX_READ, "SCAN_FINGERPRINT_LOAD_FAILED", e),
            fatal.scanLogId());
      }

      // 4. 检查 scan logic version
      boolean rebuildTriggered = false;
      int storedVersion = indexWriter.loadScanLogicVersion();
      if (storedVersion != CURRENT_SCAN_LOGIC_VERSION) {
        log.debug(
            "scan logic version 变化: stored={}, current={} — 触发重建 (已索引 {} 个会话)",
            storedVersion,
            CURRENT_SCAN_LOGIC_VERSION,
            storedFingerprints.size());
        rebuildTriggered = true;

        // 仅重建所选来源，未扫描来源及全局旧版本保持不动。
        try {
          long phaseStart = System.nanoTime();
          if (progress != null) progress.onPhaseStart("clear_index");
          indexWriter.clearExistingIndex(config.agentFilter());
          if (progress != null)
            progress.onPhaseEnd("clear_index", (System.nanoTime() - phaseStart) / 1_000_000);
          storedFingerprints = Map.of(); // 清空内存指纹缓存
        } catch (RuntimeException e) {
          return buildErrorSummary(
              startMs,
              fatal.setupFailure(ScanIssue.ScanPhase.INDEX_WRITE, "SCAN_INDEX_PREPARE_FAILED", e),
              fatal.scanLogId());
        }
      }

      var published = storedFingerprints;

      // 5. 处理各源
      List<ScanIssue> issues = new ArrayList<>();
      var quarantined = new LinkedHashMap<Path, ScanFailure>();

      int[] stateCounts = new int[4]; // 状态计数：新增、变化、未变、可重试
      int successCount = 0;
      int errorCount = 0;
      int skippedCount = 0;
      int totalCandidates = 0;

      int processedInBatch = 0;

      for (ScanConfig.SourceEntry entry : config.sourceEntries()) {
        var adapter =
            entry
                .adapter()
                .forScan(
                    (key, version) -> {
                      var previous = published.get(key);
                      return previous != null
                          && !previous.filePath().isEmpty()
                          && CandidateMetadataFingerprint.matches(
                              version, previous.candidateMetadataFingerprint());
                    });
        String agentValue = adapter.sourceId().getValue();

        // agent 过滤
        if (!config.isAgentAllowed(agentValue)) {
          log.debug("跳过被过滤的源: {}", agentValue);
          continue;
        }

        fatal.at("ROOT_CHECK", agentValue);
        // 根目录安全检查
        SourceRoot root = adapter.checkRoot(entry.rootPath());
        if (!root.isSafe()) {
          issues.add(
              new ScanIssue(
                  "",
                  agentValue,
                  ScanIssue.ScanPhase.ROOT_CHECK,
                  "Unsafe root: " + entry.rootPath()));
          continue;
        }

        if (!Files.isDirectory(entry.rootPath())) {
          log.debug("源根目录不存在或不是目录: {}", agentValue);
          continue;
        }

        fatal.at("DISCOVERY", agentValue);
        // 发现候选项
        BoundedStream<Candidate> candidates;
        try {
          String discoverPhase = "discover:" + agentValue;
          long phaseStart = System.nanoTime();
          if (progress != null) progress.onPhaseStart(discoverPhase);
          candidates =
              adapter.discover(entry.rootPath(), () -> publishedInputs(published, agentValue));
          if (progress != null)
            progress.onPhaseEnd(discoverPhase, (System.nanoTime() - phaseStart) / 1_000_000);
        } catch (Exception e) {
          issues.add(new ScanIssue("", agentValue, ScanIssue.ScanPhase.DISCOVERY, e.getMessage()));
          continue;
        }

        int sourceCount = candidates.size();
        totalCandidates += sourceCount;

        if (progress != null) {
          progress.onSourceStart(agentValue, sourceCount);
        }

        fatal.at("CANDIDATE", agentValue);
        // 逐候选处理
        int progressCount = 0;
        int sourceSuccessCount = 0;
        var ownership = new OwnershipChanges(agentValue, issues);
        for (Candidate candidate : candidates.orderedItems()) {
          // 取消检查
          if (cancelToken != null) {
            cancelToken.throwIfCancelled();
          }

          String sessionKey = candidate.sessionKey();
          StoredSessionFingerprint stored = storedFingerprints.get(sessionKey);

          // 状态分类
          CandidateState state;
          if (stored == null) {
            state = CandidateState.NEW;
          } else if (rebuildTriggered
              || candidate.aliases().keySet().stream().anyMatch(published::containsKey)) {
            // 旧库可能同时留下了权威记录和别名，必须在同一事务内核实并修正。
            state = CandidateState.CHANGED;
          } else {
            state = FingerprintComparator.compare(candidate, stored);
          }

          // 记录状态计数
          switch (state) {
            case NEW -> stateCounts[0]++;
            case CHANGED -> stateCounts[1]++;
            case UNCHANGED -> stateCounts[2]++;
            case RETRYABLE -> stateCounts[3]++;
          }

          // 来源暂缺时保留原指纹与制品，下一轮重新发现。
          if (state == CandidateState.RETRYABLE
              || (state == CandidateState.UNCHANGED && !rebuildTriggered)) {
            progressCount++;
            if (progress != null) {
              progress.onCandidateProcessed(agentValue, progressCount, sourceCount);
            }
            continue;
          }

          // 发现的新输入和已确认的变化均在本轮发布，不能再用旧时间过滤。
          FullScanEngine.CandidateResult result;
          if (FullScanEngine.isTranscriptMissing(candidate)) {
            result =
                FullScanEngine.processTranscriptMissingCandidate(candidate, adapter, indexWriter);
          } else {
            result =
                FullScanEngine.processCandidate(
                    candidate,
                    adapter,
                    config,
                    indexWriter,
                    normalizationEngine,
                    artifactWriter,
                    quarantined);
          }

          switch (result.outcome()) {
            case SUCCESS -> {
              successCount++;
              sourceSuccessCount++;
              if (!FullScanEngine.isTranscriptMissing(candidate)) {
                ownership.written.add(sessionKey);
              }
              ownership.retire(result.mergedSessions());
              perSourceCount.merge(adapter.sourceId(), 1, Integer::sum);
              perSourceCountByValue.merge(agentValue, 1, Integer::sum);
            }
            case SKIPPED -> skippedCount++;
            case QUARANTINED ->
                ownership.isolated.put(
                    sessionKey,
                    SourceNormalizationInputs.transcriptPath(candidate)
                        .toAbsolutePath()
                        .normalize());
            case ERROR -> {
              errorCount++;
              issues.add(result.issue(sessionKey, agentValue));
            }
          }

          processedInBatch++;
          progressCount++;
          if (progress != null) {
            progress.onCandidateProcessed(agentValue, progressCount, sourceCount);
          }

          if (processedInBatch >= FLUSH_INTERVAL && indexWriter.pendingWriteCount() > 0) {
            fatal.at("INDEX_FLUSH", agentValue);
            if (!ScanFlush.flush(indexWriter, progress, "flush", agentValue, issues)) {
              scanFailed = true;
            }
            fatal.at("CANDIDATE", agentValue);
            processedInBatch = 0;
          }
        }

        if (!scanFailed && issues.isEmpty()) {
          ownership.reconcile(adapter, entry.rootPath(), candidates, published, indexWriter, fatal);
        }
        if (progress != null) {
          progress.onSourceEnd(agentValue, sourceSuccessCount);
        }
      }

      // 6. 最终 flush
      fatal.at("INDEX_FLUSH", "");
      if (!scanFailed && indexWriter.pendingWriteCount() > 0) {
        if (!ScanFlush.flush(indexWriter, progress, "flush_final", "", issues)) {
          scanFailed = true;
        }
      }

      if (!quarantined.isEmpty() && successCount + stateCounts[2] == 0 && issues.isEmpty()) {
        issues.add(
            new ScanIssue("", "codex", ScanIssue.ScanPhase.PARSE, "", "SCAN_NO_VALID_CANDIDATES"));
      }
      scanFailed = scanFailed || !issues.isEmpty() || errorCount > 0;

      // 最后一项或最终刷新期间也可能收到取消。与父写入一起回滚已撤下的独立行。
      if (cancelToken != null) cancelToken.throwIfCancelled();

      // 7. 完成 scan_log
      fatal.at("SCAN_LOG_FINISH", "");
      long endMs = clock.millis();
      double endEpoch = endMs / 1000.0;
      try {
        if (scanFailed) {
          indexWriter.failScan(
              scanLogIdFinal,
              endEpoch,
              perSourceCountByValue,
              Math.max(errorCount, issues.size()),
              ScanDiagnostics.withQuarantine(issues, List.copyOf(quarantined.values())));
        } else {
          if (config.agentFilter().isEmpty()) {
            indexWriter.saveScanLogicVersion(CURRENT_SCAN_LOGIC_VERSION, clock.instant());
          }
          if (quarantined.isEmpty()) {
            indexWriter.completeScan(scanLogIdFinal, endEpoch, perSourceCountByValue);
          } else {
            indexWriter.completeScan(
                scanLogIdFinal, endEpoch, perSourceCountByValue, List.copyOf(quarantined.values()));
          }
        }
        scanLogFinalized = true;
      } catch (RuntimeException e) {
        issues.add(
            fatal.setupFailure(ScanIssue.ScanPhase.INDEX_WRITE, "SCAN_LOG_FINISH_FAILED", e));
        scanFailed = true;
      }

      long duration = endMs - startMs;
      log.debug(
          "增量扫描完成: 候选={} 新增={} 变化={} 未变={} 跳过={} 错误={} 耗时={}ms",
          totalCandidates,
          stateCounts[0],
          stateCounts[1],
          stateCounts[2],
          skippedCount,
          errorCount,
          (System.nanoTime() - startNanos) / 1_000_000);
      return new IncrementalScanSummary(
          totalCandidates,
          successCount,
          skippedCount,
          Math.max(errorCount, issues.size()),
          duration,
          scanLogIdFinal,
          perSourceCount,
          issues,
          stateCounts[2], // 未变计数
          stateCounts[1], // 变化计数
          stateCounts[0], // 新增计数
          stateCounts[3], // 重试计数
          rebuildTriggered,
          quarantined.size());

    } catch (CancellationException e) {
      scanLogFinalized = false;
      log.info("增量扫描已取消");
      throw e;
    } catch (Error error) {
      fatal.report(error);
      throw error;
    } finally {
      if (!scanLogFinalized) {
        long endMs = clock.millis();
        double endEpoch = endMs / 1000.0;
        try {
          indexWriter.failScan(scanLogIdFinal, endEpoch, perSourceCountByValue, fatal.failures());
        } catch (RuntimeException writeEx) {
          log.error("scan_log 最终标记失败: exception={}", writeEx.getClass().getName());
        } catch (Error cleanup) {
          if (!fatal.hasReportedJvmError()) throw cleanup;
          log.error("scan_log 最终标记失败: exception={}", cleanup.getClass().getName());
        }
      }
    }
  }

  /**
   * 执行增量扫描（不带 age cutoff）。
   *
   * @param indexWriter index 写入端口
   * @param config 扫描配置
   * @return 增量扫描汇总
   */
  public IncrementalScanSummary scan(IndexWriterPort indexWriter, ScanConfig config) {
    return scan(indexWriter, config, null);
  }

  /** 构建错误汇总。 */
  private static IncrementalScanSummary buildErrorSummary(
      long startMs, ScanIssue issue, long scanLogId) {
    long endMs = System.currentTimeMillis();
    ScanSummary base =
        new ScanSummary(0, 0, 0, 1, endMs - startMs, scanLogId, Map.of(), List.of(issue));
    return IncrementalScanSummary.fromBase(base, 0, 0, 0, 0, false);
  }

  /** 只向当前来源提供已提交的路径、版本与子件归属。 */
  private static SourceAdapter.PublishedInputs publishedInputs(
      Map<String, StoredSessionFingerprint> published, String agent) {
    var locations = new LinkedHashMap<String, Path>();
    var versions = new LinkedHashMap<String, String>();
    var merged = new java.util.HashSet<String>();
    for (var old : published.values()) {
      if (!old.agent().equals(agent)) continue;
      if (!old.filePath().isEmpty()) {
        locations.put(old.sessionKey(), Path.of(old.filePath()).normalize());
      }
      versions.put(old.sessionKey(), old.candidateMetadataFingerprint());
      merged.addAll(CandidateMetadataFingerprint.mergedKeys(old.candidateMetadataFingerprint()));
    }
    return new SourceAdapter.PublishedInputs(
        Map.copyOf(locations),
        Map.copyOf(versions),
        key -> !merged.isEmpty() && merged.contains(CandidateMetadataFingerprint.keyDigest(key)));
  }

  /** 同来源每个键本轮只允许一种去向。先核对全部旧归属，再在写入事务中撤下旧行。 */
  private static final class OwnershipChanges {
    private final String agent;
    private final List<ScanIssue> issues;
    private final java.util.Set<String> written = new java.util.HashSet<>();
    private final Map<String, Path> isolated = new LinkedHashMap<>();
    private final Map<String, Path> retirements = new LinkedHashMap<>();

    OwnershipChanges(String agent, List<ScanIssue> issues) {
      this.agent = agent;
      this.issues = issues;
    }

    void retire(Map<String, Path> sessions) {
      for (var item : sessions.entrySet()) {
        if (retirements.putIfAbsent(item.getKey(), item.getValue()) != null) {
          issues.add(ownershipConflict(item.getKey(), agent));
        }
      }
    }

    void reconcile(
        SourceAdapter adapter,
        Path root,
        BoundedStream<Candidate> candidates,
        Map<String, StoredSessionFingerprint> published,
        IndexWriterPort writer,
        ScanFatalDiagnostics fatal) {
      if (written.isEmpty() && isolated.isEmpty() && retirements.isEmpty()) return;
      for (String owner : written) {
        try {
          retire(adapter.quarantinedChildren(root, owner));
        } catch (IOException e) {
          issues.add(ownershipConflict(owner, agent));
          return;
        }
      }
      // 独立候选不能同时作为另一行的子件或别名，即使其中一份被隔离。
      if (!retirements.isEmpty()) {
        for (var top : candidates.orderedItems()) {
          if (retirements.containsKey(top.sessionKey())) {
            issues.add(ownershipConflict(top.sessionKey(), agent));
            return;
          }
        }
      }
      retire(isolated);
      if (!issues.isEmpty() || !checkPreviousChildren(published)) return;
      for (var item : retirements.entrySet()) {
        String key = item.getKey();
        var old = published.get(key);
        try {
          if ((isolated.containsKey(key)
                  && !adapter.confirmsQuarantinedRoot(root, key, item.getValue()))
              || (old != null && !matchesPrevious(adapter, root, old, item.getValue()))) {
            issues.add(ownershipConflict(key, agent));
            return;
          }
        } catch (IOException e) {
          issues.add(ownershipConflict(key, agent));
          return;
        }
      }
      for (String key : retirements.keySet()) {
        if (!published.containsKey(key)) continue;
        try {
          writer.removeIndexedSession(key);
        } catch (RuntimeException e) {
          String code =
              isolated.containsKey(key)
                  ? "SCAN_QUARANTINE_REMOVE_FAILED"
                  : "SCAN_MERGED_SESSION_REMOVE_FAILED";
          issues.add(fatal.setupFailure(ScanIssue.ScanPhase.INDEX_WRITE, code, e));
          return;
        }
      }
    }

    private boolean matchesPrevious(
        SourceAdapter adapter, Path root, StoredSessionFingerprint old, Path current)
        throws IOException {
      if (!agent.equals(old.agent())) return false;
      if (old.filePath().isEmpty()) return true;
      Path previous = Path.of(old.filePath()).normalize();
      return previous.equals(current)
          || adapter.confirmsMergedSessionMove(
              root, old.sessionKey(), previous, current, old.candidateMetadataFingerprint());
    }

    /** 旧根被改写或撤下时，所有已计量子件都要有去向。保留的旧根不得与新归属重叠。 */
    private boolean checkPreviousChildren(Map<String, StoredSessionFingerprint> published) {
      var accounted = new java.util.HashSet<String>();
      for (var old : published.values()) {
        if (!agent.equals(old.agent())) continue;
        var children = CandidateMetadataFingerprint.mergedKeys(old.candidateMetadataFingerprint());
        if (children.isEmpty()) continue;
        if (accounted.isEmpty()) {
          written.forEach(key -> accounted.add(CandidateMetadataFingerprint.keyDigest(key)));
          retirements
              .keySet()
              .forEach(key -> accounted.add(CandidateMetadataFingerprint.keyDigest(key)));
        }
        boolean replaced =
            written.contains(old.sessionKey()) || retirements.containsKey(old.sessionKey());
        for (var child : children) {
          if (replaced != accounted.contains(child)) {
            issues.add(ownershipConflict(old.sessionKey(), agent));
            return false;
          }
        }
      }
      return true;
    }
  }

  private static ScanIssue ownershipConflict(String key, String agent) {
    return new ScanIssue(
        key,
        agent,
        ScanIssue.ScanPhase.INDEX_WRITE,
        "Cannot confirm unique merged session",
        "SCAN_MERGED_SESSION_CONFLICT");
  }
}
