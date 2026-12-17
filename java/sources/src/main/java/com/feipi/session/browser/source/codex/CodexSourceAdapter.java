package com.feipi.session.browser.source.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.domain.source.CodexToolOutputPresence;
import com.feipi.session.browser.domain.source.SourceCallEvidence;
import com.feipi.session.browser.domain.source.SourceReadingEvidence;
import com.feipi.session.browser.domain.source.SourceRecord;
import com.feipi.session.browser.domain.source.SourceRecordRelation;
import com.feipi.session.browser.domain.source.SourceRecordUsage;
import com.feipi.session.browser.domain.source.SourceTiming;
import com.feipi.session.browser.domain.source.SourceToolCall;
import com.feipi.session.browser.domain.source.SourceToolObservation;
import com.feipi.session.browser.source.common.JsonlReader;
import com.feipi.session.browser.source.common.JsonlReaderResult;
import com.feipi.session.browser.source.common.SourceInputs;
import com.feipi.session.browser.source.common.ToolFailureClassifier;
import com.feipi.session.browser.source.json.JsonRecordTypes;
import com.feipi.session.browser.source.json.JsonSourceRecordMapper;
import com.feipi.session.browser.source.spi.BoundedStream;
import com.feipi.session.browser.source.spi.Candidate;
import com.feipi.session.browser.source.spi.ParseIssueType;
import com.feipi.session.browser.source.spi.ParseSeverity;
import com.feipi.session.browser.source.spi.SourceAdapter;
import com.feipi.session.browser.source.spi.SourceConstants;
import com.feipi.session.browser.source.spi.SourceDiagnostic;
import com.feipi.session.browser.source.spi.SourceFingerprint;
import com.feipi.session.browser.source.spi.SourceId;
import com.feipi.session.browser.source.spi.SourcePathOps;
import com.feipi.session.browser.source.spi.SourceResult;
import com.feipi.session.browser.validation.ValidationSupport;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Codex 源适配器实现。
 *
 * <p>实现 {@link SourceAdapter} SPI 接口，负责从 Codex 本地数据目录 发现会话文件、生成文件指纹和解析 JSONL 会话内容。
 *
 * <p>Codex 会话目录结构：
 *
 * <pre>{@code
 * {root}/
 *   sessions/
 *     {year}/
 *       {month}/
 *         {day}/
 *           rollout-{timestamp}-{uuid}.jsonl
 *   archived_sessions/
 *     rollout-{timestamp}-{uuid}.jsonl
 * }</pre>
 *
 * <p>该适配器保证：
 *
 * <ul>
 *   <li>{@link #discover(Path)} 对同一输入产生确定排序的结果。
 *   <li>{@link #fingerprint(Path)} 包含 SHA-256 内容哈希。
 *   <li>{@link #checkRoot(Path)} 检测符号链接、路径逃逸和只读状态。
 *   <li>{@link #parse(Candidate, CancellationSignal)} 不抛出异常表示可预期失败。
 * </ul>
 *
 * <p><b>INTENTIONAL_DUPLICATION</b>：本类与 {@code ClaudeSourceAdapter}、{@code QoderSourceAdapter}
 * 存在结构性相似（语句级 STATEMENT_DUPLICATE），原因：三者分别实现 {@link SourceAdapter} SPI， 各 provider
 * 数据格式不同但适配逻辑结构一致（目录遍历、指纹计算、JSONL 解析、诊断构建）。 此重复是 SPI 适配器模式的固有特征，不宜提取公共基类以避免 provider 间耦合。
 */
public final class CodexSourceAdapter implements SourceAdapter {

  private static final Logger LOG = Logger.getLogger(CodexSourceAdapter.class.getName());
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final JsonlReader jsonlReader;
  private final Rollouts scan;
  private final BiPredicate<String, String> published;

  /** 使用默认 JSONL 读取器配置创建适配器。 */
  public CodexSourceAdapter() {
    this(new JsonlReader());
  }

  /**
   * 使用指定 JSONL 读取器创建适配器。
   *
   * @param jsonlReader JSONL 读取器实例，不得为 null
   */
  public CodexSourceAdapter(JsonlReader jsonlReader) {
    this(jsonlReader, (key, version) -> false, null);
  }

  private CodexSourceAdapter(
      JsonlReader reader, BiPredicate<String, String> published, Rollouts scan) {
    this.scan = scan;
    this.jsonlReader = Objects.requireNonNull(reader, "jsonlReader 不得为 null");
    this.published = published;
  }

  @Override
  public SourceAdapter forScan(BiPredicate<String, String> published) {
    return new CodexSourceAdapter(jsonlReader, published, new Rollouts());
  }

  @Override
  public Map<String, Path> quarantinedChildren(Path root, String owner) throws IOException {
    if (scan == null) return Map.of();
    var children = scan.quarantined.get(owner);
    if (children == null) return Map.of();
    Path base = root.toAbsolutePath().normalize();
    for (var entry : children.entrySet()) {
      String id = entry.getKey().substring("codex:".length());
      Path file = entry.getValue();
      if (!scan.confirmedLocation(base, id, file)) {
        throw new IOException("Cannot confirm quarantined Codex child");
      }
    }
    return Map.copyOf(children);
  }

  @Override
  public boolean confirmsQuarantinedRoot(Path root, String sessionKey, Path file)
      throws IOException {
    if (scan == null || !sessionKey.startsWith("codex:")) return false;
    String id = sessionKey.substring("codex:".length());
    return scan.confirmedLocation(root.toAbsolutePath().normalize(), id, file)
        && !CodexDiscovery.isSubagentMetaEvent(scan.header(file));
  }

  @Override
  public boolean confirmsMergedSessionMove(
      Path root, String sessionKey, Path previous, Path current, String previousVersion)
      throws IOException {
    if (scan == null || !sessionKey.startsWith("codex:")) return false;
    String id = sessionKey.substring("codex:".length());
    Path base = root.toAbsolutePath().normalize();
    if (id.isBlank()
        || !isRolloutLocation(base, previous, id)
        || !isRolloutLocation(base, current, id)) return false;

    return previousLocationClear(previous, current) && scan.confirmedLocation(base, id, current);
  }

  /** 不区分大小写的卷上，旧拼写仍可命中唯一的新条目。硬链接共享文件标识，不能仅凭标识撤账。 */
  private static boolean previousLocationClear(Path previous, Path current) throws IOException {
    if (Files.notExists(previous, LinkOption.NOFOLLOW_LINKS)) return true;
    var old =
        Files.readAttributes(
            previous, "unix:isRegularFile,nlink,fileKey", LinkOption.NOFOLLOW_LINKS);
    if (!Boolean.TRUE.equals(old.get("isRegularFile"))
        || !Integer.valueOf(1).equals(old.get("nlink"))) {
      return false;
    }
    var file = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    return file.isRegularFile()
        && file.fileKey() != null
        && file.fileKey().equals(old.get("fileKey"));
  }

  private static boolean isRolloutLocation(Path base, Path file, String id) {
    if (!file.startsWith(base.resolve(CodexConstants.SESSIONS_DIR))
        && !file.startsWith(base.resolve(CodexConstants.ARCHIVED_SESSION_DIR))) return false;
    String name = file.getFileName().toString();
    if (!name.startsWith("rollout-") || !name.endsWith("-" + id + ".jsonl")) return false;
    for (Path parent = file.getParent(); !parent.equals(base); parent = parent.getParent()) {
      if (Files.isSymbolicLink(parent)) return false;
    }
    return true;
  }

  @Override
  public RecordKind classifyRecord(String type, String role, String messageRole) {
    if (List.of("compacted", "feipi_resource_interval_v1", "feipi_outbound_part_v1").contains(type))
      return RecordKind.AUXILIARY;
    return JsonRecordTypes.classify(sourceId(), type, role, messageRole);
  }

  @Override
  public SourceId sourceId() {
    return SourceId.CODEX;
  }

  /**
   * 从源根目录发现候选会话。
   *
   * <p>遍历日期目录，找到所有 {@code session.jsonl} 会话文件，按路径排序。 目录不存在或为空时返回空的 {@link BoundedStream}。
   *
   * @param rootPath 源根目录路径
   * @return 有界确定性候选项流
   */
  @Override
  public BoundedStream<Candidate> discover(Path rootPath) {
    Objects.requireNonNull(rootPath, "rootPath 不得为 null");

    var rollouts = scan == null ? new Rollouts() : scan;
    rollouts.files = rollouts.source(rootPath);
    List<CodexDiscovery.CodexSessionDiscovery> discoveries =
        CodexDiscovery.discoverSessionsWithMetadata(
            rootPath,
            path -> CodexDiscovery.isSubagentMetaEvent(rollouts.header(path)),
            rollouts.files);
    List<Candidate> candidates = new ArrayList<>(discoveries.size());

    for (CodexDiscovery.CodexSessionDiscovery disc : discoveries) {
      try {
        String sessionKey = "codex:" + disc.sessionId();
        var meta = buildCandidateMetadata(disc, rollouts);
        SourceFingerprint fp;
        if (disc.hasFile()) {
          var path = disc.rolloutPath();
          var directory = rollouts.directory(path);
          var inputs = rollouts.inputs(path, sessionKey, directory, meta, rollouts.inventory);
          var unchanged = inputs.unchanged(sessionKey, published);
          if (unchanged.isPresent()) {
            candidates.add(unchanged.get());
            continue;
          }
          inputs.attach(meta);
          // 无扫描上下文的直接调用也按发现时的来源边界复查，导入不携带这个范围。
          if (scan == null) meta.put("codexSourceRoot", rollouts.files.root.toString());
          meta.put("collaborationSourceFingerprint", inputs.files());
          meta.putAll(discoveryEvidence(disc, directory));
          fp = readRolloutFingerprint(disc.rolloutPath());
        } else {
          meta.putAll(discoveryEvidence(disc, null));
          // rollout 缺失：零值指纹，locator 使用 sessionId
          fp =
              new SourceFingerprint(
                  disc.sessionId(), SourceId.CODEX, 0, 0, Optional.empty(), Optional.empty());
        }

        String projectKey = meta.getOrDefault("cwd", "");
        Candidate candidate = new Candidate(fp, sessionKey, projectKey, meta);
        candidates.add(candidate);
      } catch (IOException e) {
        throw new IllegalStateException(
            "Codex rollout fingerprint failed (" + e.getClass().getSimpleName() + ")", e);
      } catch (RuntimeException e) {
        LOG.log(Level.FINE, "Codex 候选构建失败: " + disc.sessionId(), e);
        throw new IllegalStateException(
            "Codex 候选构建失败 (" + e.getClass().getSimpleName() + "): " + disc.sessionId(), e);
      }
    }

    Comparator<Candidate> bySessionKey = Comparator.comparing(Candidate::sessionKey);
    return BoundedStream.of(
        candidates, SourceConstants.MAX_CANDIDATES_PER_DISCOVERY, Optional.of(bySessionKey));
  }

  /** 源数据库时间按纪元秒解析；索引时间按标准时间文本解析。 */
  private static Optional<String> sourceTimestamp(String value) {
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    try {
      return Optional.of(java.time.Instant.ofEpochSecond(Long.parseLong(value)).toString());
    } catch (NumberFormatException ignored) {
      try {
        return Optional.of(java.time.Instant.parse(value).toString());
      } catch (java.time.DateTimeException invalid) {
        return Optional.empty();
      }
    } catch (java.time.DateTimeException invalid) {
      return Optional.empty();
    }
  }

  /** 从发现结果构建 Candidate 元数据。 */
  private static Map<String, String> buildCandidateMetadata(
      CodexDiscovery.CodexSessionDiscovery disc, Rollouts rollouts) {
    Map<String, String> meta = new java.util.HashMap<>();
    meta.put("has_transcript", String.valueOf(disc.hasFile()));
    for (Map<String, String> source :
        java.util.stream.Stream.of(disc.threadInfo(), disc.indexEntry())
            .filter(Objects::nonNull)
            .toList()) {
      for (String field : List.of("cwd", "git_branch", "model")) {
        String value = source.getOrDefault(field, "");
        if (!value.isBlank()) {
          meta.putIfAbsent(field, value);
        }
      }
      sourceTimestamp(source.get("created_at"))
          .ifPresent(value -> meta.putIfAbsent("started_at", value));
      sourceTimestamp(source.get("updated_at"))
          .ifPresent(value -> meta.putIfAbsent("ended_at", value));
    }

    // 优先从 threads.db 取 title
    if (disc.threadInfo() != null) {
      String title = disc.threadInfo().getOrDefault("title", "");
      if (!title.isEmpty()) {
        meta.put("title", title);
      }
      String cwd = disc.threadInfo().getOrDefault("cwd", "");
      if (!cwd.isEmpty()) {
        meta.put("cwd", cwd);
      }
      String gitBranch = firstNonEmpty(disc.threadInfo(), "git_branch", "gitBranch", "branch");
      if (!gitBranch.isEmpty()) {
        meta.put("git_branch", gitBranch);
      }
    }
    // 回退到 session_index.jsonl
    if (!meta.containsKey("title") && disc.indexEntry() != null) {
      String threadName = disc.indexEntry().getOrDefault("thread_name", "");
      if (!threadName.isEmpty()) {
        meta.put("title", threadName);
      }
    }
    // 从 first_user_message 补充 title
    if (!meta.containsKey("title") && disc.threadInfo() != null) {
      String fum = disc.threadInfo().getOrDefault("first_user_message", "");
      if (!fum.isEmpty()) {
        meta.put("title", fum.length() > 120 ? fum.substring(0, 120) : fum);
      }
    }
    // 模型回退：优先 threads.db，其次 session_index.jsonl
    if (disc.threadInfo() != null) {
      String model = disc.threadInfo().getOrDefault("model", "");
      if (!model.isEmpty()) {
        meta.put("model", model);
      }
    }
    if (!meta.containsKey("model") && disc.indexEntry() != null) {
      String model = disc.indexEntry().getOrDefault("model", "");
      if (!model.isEmpty()) {
        meta.put("model", model);
      }
    }
    if (disc.hasFile()) {
      Map<String, String> fileMeta = rollouts.header(disc.rolloutPath());
      if (!meta.containsKey("cwd")) {
        String cwd = fileMeta.getOrDefault("cwd", "");
        if (!cwd.isEmpty()) {
          meta.put("cwd", cwd);
        }
      }
      if (!meta.containsKey("git_branch")) {
        String gitBranch = firstNonEmpty(fileMeta, "git_branch", "gitBranch", "branch");
        if (gitBranch.isEmpty()) {
          gitBranch = extractGitBranchFromSource(fileMeta.getOrDefault("source", ""));
        }
        if (!gitBranch.isEmpty()) {
          meta.put("git_branch", gitBranch);
        }
      }
    }
    return meta;
  }

  /** 单轮共享文件头与目录身份判断，解析预算和诊断仍由每个根独占。 */
  private static final class Rollouts {
    private final SourceInputs.Inventory inventory = new SourceInputs.Inventory();
    private final Map<Path, Map<String, String>> headers = new java.util.HashMap<>();
    private CodexDiscovery.RolloutFiles files;
    private Directory index;
    private final Map<String, Map<String, Path>> quarantined = new java.util.HashMap<>();

    CodexDiscovery.RolloutFiles source(Path root) {
      return new CodexDiscovery.RolloutFiles(
          root, path -> header(path).getOrDefault("id", "").trim());
    }

    boolean confirmedLocation(Path root, String id, Path current) throws IOException {
      if (index == null
          || files == null
          || !files.root.equals(root)
          || !files.files().contains(current)) return false;
      index.check(current);
      return !id.isBlank()
          && id.equals(header(current).get("id"))
          && inventory.stillCurrent(current)
          && !index.conflicts.contains(id)
          && files.uncertain.stream().noneMatch(name -> name.endsWith("-" + id + ".jsonl"));
    }

    Map<String, String> header(Path path) {
      return headers.computeIfAbsent(
          path.toAbsolutePath().normalize(),
          key -> {
            try {
              inventory.observe(key);
              return readFirstSessionMeta(key);
            } catch (IOException failure) {
              throw new java.io.UncheckedIOException(failure);
            }
          });
    }

    Directory directory(Path path) throws IOException {
      if (index == null) {
        var directory = new Directory(this);
        if (files == null) {
          directory.indexLocal(path.toAbsolutePath().normalize().getParent());
        } else {
          directory.index(files.files());
        }
        index = directory;
      }
      return index;
    }

    SourceInputs inputs(
        Path root,
        String sessionKey,
        Directory directory,
        Map<String, String> metadata,
        SourceInputs.Inventory snapshots)
        throws IOException {
      var dependencies = new ArrayList<Path>();
      var main = header(root);
      String rootId = parentThreadIdForParent(main, sessionKey);
      var queue = new java.util.ArrayDeque<Map.Entry<String, Integer>>();
      queue.add(Map.entry(rootId, 0));
      Set<Path> visited = new HashSet<>();
      visited.add(root.toAbsolutePath().normalize());
      String fork = main.getOrDefault("forked_from_id", "");
      if (!fork.isBlank() && "paginated".equals(main.get("history_mode"))) {
        var parent = CodexForkReadingEvidence.findParent(root, fork);
        if (parent != null) dependencies.add(parent);
      }
      while (!queue.isEmpty()) {
        var entry = queue.removeFirst();
        if (directory.conflicts.contains(entry.getKey())) metadata.put("childConflict", "true");
        if (entry.getValue() >= 8) continue;
        for (Path child : directory.children(entry.getKey())) {
          if (!visited.add(child.toAbsolutePath().normalize())) continue;
          directory.check(child);
          dependencies.add(child);
          String id = header(child).getOrDefault("id", "");
          if (!id.isBlank()) queue.add(Map.entry(id, entry.getValue() + 1));
        }
      }
      // 旧版可能已经发布父正文却留下子会话的独立行。只让含子来源的旧快照重验一次。
      if (visited.size() > 1) metadata.put("childOwnership", "merged-v4");
      metadata.put("childDiscovery", directory.issues.toString());
      return snapshots.capture(
          SourceId.CODEX, root.toAbsolutePath().normalize(), dependencies, metadata);
    }
  }

  private static Map<String, String> discoveryEvidence(
      CodexDiscovery.CodexSessionDiscovery disc, Directory directory) {
    CodexTokenProvenance provenance = new CodexTokenProvenance();
    String historyParent = "";
    String historyKind = "";
    if (!disc.hasFile()) {
      provenance.addUnknown();
      return provenance.metadata();
    }
    try {
      var result = CodexMetadataProjection.read(new JsonlReader(), disc.rolloutPath());
      var range = CodexActivityRange.create(result.events(), result.diagnostics());
      var header = range.ownSessionMeta();
      if (disc.sessionId().equals(header.path("payload").path("id").asText())
          && !CodexDiscovery.isSubagentMetaEvent(CodexDiscovery.flattenPayloadFields(header))) {
        String declared = CodexForkReadingEvidence.declaredParent(header);
        if (!declared.isEmpty()) {
          historyParent = declared;
          boolean side =
              range.verifiedSideChat()
                  || range.events().stream()
                      .anyMatch(
                          event -> CodexSideContext.paginatedStartupWithParent(event, declared));
          historyKind = side ? "side_chat_history" : "attached_history";
        }
      }
      appendTokenProvenance(disc.rolloutPath(), range, provenance);
      Path root = disc.rolloutPath();
      var context = new ChildCollection("", null, new ArrayList<>(), null, directory);
      context.visited.add(root.toAbsolutePath().normalize());
      String rootId =
          parentThreadIdForParent(directory.rollouts.header(root), "codex:" + disc.sessionId());
      appendChildTokenProvenance(root, rootId, range, context, provenance, 1);
    } catch (IOException e) {
      provenance.addUnknown();
      LOG.fine("读取 Codex usage provenance 失败");
    }
    if (historyParent.isEmpty()) return provenance.metadata();
    var evidence = new LinkedHashMap<>(provenance.metadata());
    evidence.put("codex_history_parent_id", historyParent);
    evidence.put("codex_history_parent_kind", historyKind);
    return evidence;
  }

  /** 审计与 parse 使用相同的显式父边、深度、文件数和字节边界。 */
  private static void appendChildTokenProvenance(
      Path parent,
      String parentId,
      CodexActivityRange range,
      ChildCollection context,
      CodexTokenProvenance provenance,
      int depth)
      throws IOException {
    var children = context.directory.children(parentId);
    var relations =
        spawnRelations(
            range.events(),
            context.directory.headers(children),
            context.diagnostics,
            parent.toString());
    for (Path child : children) {
      String id = context.directory.rollouts.header(child).getOrDefault("id", "").trim();
      if (!relations.containsKey("agent:" + id)) continue;
      if (!context.claim(child, depth).isEmpty()) continue;
      var result = CodexMetadataProjection.read(new JsonlReader(), child);
      try {
        var childRange = CodexActivityRange.create(result.events(), result.diagnostics());
        appendTokenProvenance(child, childRange, provenance);
        appendChildTokenProvenance(child, id, childRange, context, provenance, depth + 1);
      } catch (CodexActivityRange.InvalidHistoryException e) {
        if (!CodexActivityRange.PARENT_CONFLICT.equals(e.code())) throw e;
        context.quarantine(id, child);
        provenance.addUnknown();
      }
    }
  }

  private static void appendTokenProvenance(
      Path path, CodexActivityRange range, CodexTokenProvenance provenance) {
    CodexUsageSelection selection = new CodexUsageSelection(range, path, null);
    selection.usageIndices.forEach(
        index ->
            provenance.addProvenance(
                selection.modernEvents.containsKey(index)
                    ? selection.responseAnchors.get(index).usage().provenance()
                    : selection.legacyDeltas.get(index).provenance()));
    if (!selection.ambiguousEvents.isEmpty() || selection.usageIndices.isEmpty()) {
      provenance.addUnknown();
    }
  }

  /** 复用同文件现代/历史 usage 归属裁定，不执行 child rollout 发现。 */
  @Override
  public Map<String, String> singleFileMetadata(Path filePath) throws IOException {
    CodexTokenProvenance provenance = new CodexTokenProvenance();
    try (var batch = CodexEventBatch.read(new JsonlReader(), filePath)) {
      appendTokenProvenance(
          filePath,
          CodexActivityRange.create(batch.events(), batch.result().diagnostics()),
          provenance);
    }
    return provenance.metadata();
  }

  private static boolean isTokenCount(JsonNode event) {
    return "event_msg".equals(extractEventType(event))
        && "token_count".equals(extractEventMsgType(event));
  }

  /** 在原始事件身份和完整线程累计锚点上选择 usage，不把数值残差猜成现代响应。 */
  private static final class CodexUsageSelection {
    private final Map<Integer, CodexResponseAnchors.Anchor> responseAnchors;
    private final NavigableMap<Integer, TokenTotals> modernEvents = new TreeMap<>();
    private final Map<Integer, SourceRecordUsage> legacyDeltas = new LinkedHashMap<>();
    private final Set<Integer> usageIndices = new java.util.LinkedHashSet<>();
    private final Set<Integer> ambiguousEvents = new java.util.LinkedHashSet<>();
    private final Set<Integer> resetEvents = new java.util.LinkedHashSet<>();
    private final Set<String> modernTurns = new HashSet<>();
    private final NavigableMap<Integer, TokenTotals> anchors = new TreeMap<>();
    private final Map<TokenTotals, Set<String>> mirrorTurns = new LinkedHashMap<>();
    private TokenTotals baseline = TokenTotals.zero();
    private boolean anchored;
    private boolean forkCountersVerified;
    private boolean completeCounterCoverage = true;
    private TokenTotals legacyBaseline;
    private boolean legacyCovered;
    private int lastLegacyIndex = -1;
    private int latestModernIndex = -1;
    private TokenTotals latestModernUsage = TokenTotals.zero();

    private CodexUsageSelection(
        CodexActivityRange range, Path path, CancellationSignal cancellation) {
      List<JsonNode> events = range.events();
      responseAnchors = CodexResponseAnchors.collect(range);
      int legacyEnd = events.size();
      for (var response : responseAnchors.values()) {
        if (response.conflict()) {
          ambiguousEvents.add(response.eventIndex());
          legacyEnd = Math.min(legacyEnd, response.eventIndex());
        } else if (response.usage().hasMeasurement()) {
          int index = response.eventIndex();
          JsonNode event = events.get(index);
          var measured = response.usage();
          modernEvents.put(
              index,
              new TokenTotals(
                  measured.inputTokens(),
                  measured.cacheReadInputTokens(),
                  measured.cacheCreationInputTokens(),
                  measured.outputTokens(),
                  measured.reportedTotal()));
          String turn = text(event.path("payload"), "turn_id");
          modernTurns.add(turn);
          usageIndices.add(index);
          TokenTotals total = threadTotals(event);
          if (total != null) {
            anchors.put(index, total);
            mirrorTurns.computeIfAbsent(total.components(), ignored -> new HashSet<>()).add(turn);
          }
        }
      }
      // 继承区或冲突响应之后，累计计数器的差额无法分配给一次调用。
      if (range.inheritedUsage()) legacyEnd = range.start();
      for (int index = legacyEnd; index < events.size(); index++) {
        JsonNode event = events.get(index);
        if (isTokenCount(event) && (hasCumulativeUsage(event) || hasLastTokenUsage(event))) {
          ambiguousEvents.add(index);
        }
      }
      if (range.inheritedUsage()) return;
      if (!modernEvents.headMap(legacyEnd, false).isEmpty()) {
        seedForkCounters(range, path, cancellation);
        selectLegacyEvents(events, legacyEnd);
      } else {
        selectLegacyOnly(events, legacyEnd);
      }
    }

    private Map<String, String> baselineProvenance = CodexTokenProvenance.reportedZero();

    /** 只在子首响应的累计差量精确吻合父级截止点时，采用父计数作为不计入子会话的基线。 */
    private void seedForkCounters(
        CodexActivityRange range, Path path, CancellationSignal cancellation) {
      var first = modernEvents.entrySet().iterator().next();
      var anchor = anchors.get(first.getKey());
      if (anchor == null || anchor.sameComponents(first.getValue())) return;
      var counters = CodexForkReadingEvidence.counters(path, range.ownSessionMeta(), cancellation);
      if (counters.isEmpty()) return;
      var modern = counters.getFirst();
      var legacy = counters.getLast();
      if (!CodexTokenProvenance.hasCompleteUsage(modern, true)) return;
      var parent = usageTotals(modern, true);
      if (!anchor.minus(first.getValue()).sameComponents(parent)
          || !CodexTokenProvenance.hasLegacyMirrorUsage(
              legacy, legacyIncludesCache(legacy), parent.cacheWrite() == 0)
          || !parent.covers(legacyTotals(legacy))) return;
      baseline = parent;
      baselineProvenance = CodexTokenProvenance.forUsage(modern, true);
      legacyBaseline = legacyTotals(legacy);
      legacyCovered = true;
      forkCountersVerified = true;
    }

    private void selectLegacyOnly(List<JsonNode> events, int end) {
      TokenTotals previous = TokenTotals.zero();
      JsonNode previousUsage = null;
      boolean ambiguous = false;
      for (int index = 0; index < end; index++) {
        JsonNode event = events.get(index);
        if (!isTokenCount(event)) continue;
        JsonNode usage = cumulativeUsageNode(event);
        if (usage == null) {
          if (hasLastTokenUsage(event)) ambiguousEvents.add(index);
          continue;
        }
        TokenTotals current = cumulativeTotals(event);
        boolean totalOnlyReset =
            current.rawTotal() != null
                && previous.rawTotal() != null
                && current.rawTotal() < previous.rawTotal()
                && current.hasOnlyTotal(usage)
                && previous.hasOnlyTotal(previousUsage);
        if (!current.covers(previous) || totalOnlyReset) {
          if (!ambiguous) resetEvents.add(index);
          ambiguous = true;
        }
        if (ambiguous) {
          ambiguousEvents.add(index);
          continue;
        }
        if (!current.sameAs(previous) || usageIndices.isEmpty()) {
          Map<String, String> precision = CodexTokenProvenance.forUsage(usage, false);
          legacyDeltas.put(
              index,
              withUsageProvenance(
                  current.deltaSince(previous),
                  CodexTokenProvenance.deltaProvenance(precision, baselineProvenance)));
          usageIndices.add(index);
          baselineProvenance = precision;
        }
        previous = current;
        previousUsage = usage;
      }
    }

    private void selectLegacyEvents(List<JsonNode> events, int end) {
      String turn = "";
      for (int index = 0; index < end; index++) {
        JsonNode event = events.get(index);
        if ("turn_context".equals(extractEventType(event))
            || ("event_msg".equals(extractEventType(event))
                && "task_started".equals(extractEventMsgType(event)))) {
          turn = text(event.path("payload"), "turn_id");
        }
        if (modernEvents.containsKey(index)) {
          advanceModern(index, event);
        } else if (isTokenCount(event)) {
          selectLegacy(index, event, turn);
        }
      }
    }

    private void advanceModern(int index, JsonNode event) {
      TokenTotals total = anchors.get(index);
      TokenTotals usage = usageTotals(event.path("payload").path("usage"), true);
      baselineProvenance =
          total != null
              ? CodexTokenProvenance.forUsage(
                  event.path("payload").path("thread_token_usage"), true)
              : CodexTokenProvenance.deltaProvenance(
                  CodexTokenProvenance.forUsage(event.path("payload").path("usage"), true),
                  baselineProvenance);
      latestModernIndex = index;
      latestModernUsage = usage;
      if (total != null) {
        boolean startsCounter = total.sameComponents(usage);
        completeCounterCoverage =
            startsCounter
                || (completeCounterCoverage && total.sameComponents(baseline.plus(usage)));
        if (!total.covers(baseline)) {
          resetEvents.add(index);
          if (!startsCounter) {
            ambiguousEvents.add(index);
          }
        }
        if (!completeCounterCoverage && ambiguousEvents.isEmpty()) {
          ambiguousEvents.add(index);
        }
        baseline = total;
        anchored = true;
      } else {
        baseline = baseline.plus(usage);
        anchored = false;
      }
    }

    private void selectLegacy(int index, JsonNode event, String turn) {
      JsonNode usage = cumulativeUsageNode(event);
      if (usage == null) {
        if (hasLastTokenUsage(event)) {
          ambiguousEvents.add(index);
        }
        return;
      }
      TokenTotals total = legacyTotals(usage);
      if (total.sameComponents(baseline)
          || isMirror(total, turn)
          || isIncrementalMirror(total, event)) {
        rememberLegacy(index, total, true);
        return;
      }
      if (!total.covers(baseline) || !ownsLegacyDelta(index, event, total, turn)) {
        ambiguousEvents.add(index);
        rememberLegacy(index, total, false);
        return;
      }
      legacyDeltas.put(
          index,
          withUsageProvenance(
              total.deltaSince(baseline),
              CodexTokenProvenance.deltaProvenance(legacyPrecision(usage), baselineProvenance)));
      baselineProvenance = legacyPrecision(usage);
      usageIndices.add(index);
      baseline = total;
      rememberLegacy(index, total, true);
    }

    private boolean isIncrementalMirror(TokenTotals total, JsonNode event) {
      if (!legacyCovered || legacyBaseline == null) {
        return false;
      }
      if (total.sameComponents(legacyBaseline)) {
        return true;
      }
      JsonNode last = lastTokenUsageNode(event);
      // legacy counter 可以漏过一个响应后永久落后，但相邻增量与完整 last usage 必须仍对应新现代响应。
      return anchored
          && completeCounterCoverage
          && latestModernIndex > lastLegacyIndex
          && baseline.covers(total)
          && total.covers(legacyBaseline)
          && last != null
          && CodexTokenProvenance.hasLegacyMirrorUsage(
              last,
              legacyIncludesCache(last),
              forkCountersVerified && latestModernUsage.cacheWrite() == 0)
          && legacyTotals(last).sameComponents(latestModernUsage)
          && total.minus(legacyBaseline).sameComponents(latestModernUsage);
    }

    private void rememberLegacy(int index, TokenTotals total, boolean covered) {
      legacyBaseline = total;
      legacyCovered = covered;
      lastLegacyIndex = index;
    }

    private boolean isMirror(TokenTotals total, String turn) {
      Set<String> owners = mirrorTurns.getOrDefault(total.components(), Set.of());
      return owners.contains(turn) || (turn.isEmpty() && !owners.isEmpty());
    }

    private boolean ownsLegacyDelta(int index, JsonNode event, TokenTotals total, String turn) {
      Map.Entry<Integer, TokenTotals> next = anchors.higherEntry(index);
      if (next != null) {
        TokenTotals before = next.getValue().minus(modernEvents.get(next.getKey()));
        return before.covers(total) && before.covers(baseline);
      }
      if (!turn.isBlank() && !modernTurns.contains("") && !modernTurns.contains(turn)) {
        return true;
      }
      JsonNode last = lastTokenUsageNode(event);
      return anchored && last != null && legacyTotals(last).sameComponents(total.minus(baseline));
    }

    private static boolean legacyIncludesCache(JsonNode usage) {
      return usage.has("cached_input_tokens") && !usage.has("cache_read_input_tokens");
    }

    private static Map<String, String> legacyPrecision(JsonNode usage) {
      return CodexTokenProvenance.forUsage(usage, legacyIncludesCache(usage));
    }

    private static TokenTotals legacyTotals(JsonNode usage) {
      return usageTotals(usage, legacyIncludesCache(usage));
    }

    private static TokenTotals threadTotals(JsonNode event) {
      JsonNode payload = event.path("payload");
      JsonNode thread = payload.path("thread_token_usage");
      JsonNode usage = payload.path("usage");
      if (!CodexTokenProvenance.hasCompleteUsage(thread, true)
          || !CodexTokenProvenance.hasCompleteUsage(usage, true)) {
        return null;
      }
      TokenTotals total = usageTotals(thread, true);
      return total.covers(usageTotals(usage, true)) ? total : null;
    }
  }

  private static String firstNonEmpty(Map<String, String> values, String... keys) {
    if (values == null) {
      return "";
    }
    for (String key : keys) {
      String value = values.getOrDefault(key, "").trim();
      if (!value.isEmpty()) {
        return value;
      }
    }
    return "";
  }

  private static String extractGitBranchFromSource(String source) {
    if (source == null || source.isBlank()) {
      return "";
    }
    try {
      JsonNode sourceNode = MAPPER.readTree(source);
      JsonNode git = sourceNode.path("git");
      JsonNode branch = git.get("branch");
      if (branch != null && branch.isTextual()) {
        return branch.asText().trim();
      }
      JsonNode direct = sourceNode.get("git_branch");
      if (direct != null && direct.isTextual()) {
        return direct.asText().trim();
      }
    } catch (IOException e) {
      return "";
    }
    return "";
  }

  private static Map<String, String> readFirstSessionMeta(Path candidate) {
    try {
      String line = CodexDiscovery.readMetadataLine(candidate);
      if (line != null) {
        JsonNode event = MAPPER.readTree(line);
        if (event != null
            && event.isObject()
            && event.has("type")
            && "session_meta".equals(event.get("type").asText())) {
          return CodexDiscovery.flattenPayloadFields(event);
        }
        return Map.of();
      }
    } catch (IOException e) {
      LOG.log(Level.FINEST, "读取 Codex session_meta 失败: " + candidate, e);
    }
    return Map.of();
  }

  private static String parentThreadId(Map<String, String> meta) {
    return subagentMetaField(meta, "parent_thread_id");
  }

  private static String subagentMetaField(Map<String, String> meta, String field) {
    if (meta == null || meta.isEmpty()) {
      return "";
    }
    String value = meta.getOrDefault(field, "").trim();
    if (!value.isEmpty()) {
      return value;
    }
    String source = meta.getOrDefault("source", "");
    if (source.isBlank()) {
      return "";
    }
    try {
      JsonNode sourceNode = MAPPER.readTree(source);
      JsonNode spawn = sourceNode.path("subagent").path("thread_spawn");
      return text(spawn, field).trim();
    } catch (IOException e) {
      return "";
    }
  }

  /**
   * 为指定源文件生成指纹。
   *
   * <p>指纹包含路径、源标识、文件大小、修改时间和 SHA-256 内容哈希。
   *
   * @param filePath 源文件路径
   * @return 文件指纹
   */
  @Override
  public SourceFingerprint fingerprint(Path filePath) {
    Objects.requireNonNull(filePath, "filePath 不得为 null");

    try {
      return readRolloutFingerprint(filePath);
    } catch (IOException e) {
      // 文件不存在或无法访问，返回零值指纹
      LOG.log(Level.FINE, "无法生成文件指纹: " + filePath, e);
      return new SourceFingerprint(
          filePath.toAbsolutePath().toString(),
          SourceId.CODEX,
          0,
          0,
          Optional.empty(),
          Optional.empty());
    }
  }

  private static SourceFingerprint readRolloutFingerprint(Path filePath) throws IOException {
    long size = Files.size(filePath);
    long lastModified = Files.getLastModifiedTime(filePath).toMillis();
    String hash = SourcePathOps.computeSha256(filePath);
    return new SourceFingerprint(
        filePath.toAbsolutePath().toString(),
        SourceId.CODEX,
        size,
        lastModified,
        Optional.of(hash),
        Optional.of(SourceConstants.DEFAULT_HASH_ALGORITHM));
  }

  /**
   * 解析指定候选项的会话数据。
   *
   * <p>使用 {@link JsonlReader} 解析 JSONL 文件，将每个 JSON 事件转为源中性 {@link SourceRecord}。 缺少 {@code type}
   * 字段的事件产生 {@code UNKNOWN_BLOCK_TYPE} 诊断警告，但不会丢失整个 session。
   *
   * <p>Codex 特有的语义提取：
   *
   * <ul>
   *   <li>session_meta 事件用于 subagent 检测（parent_thread_id、thread_source）。
   *   <li>token_count 事件跟踪 cumulative token 用量语义。
   *   <li>function_call 与 function_call_output 的 orphan 检测。
   * </ul>
   *
   * <p>文件不存在返回 {@link SourceResult.Skipped}，IO 错误返回 {@link SourceResult.Fatal}， 解析成功（含诊断）返回 {@link
   * SourceResult.Success}。
   *
   * @param candidate 待解析的候选项
   * @param cancellation 可选的取消信号
   * @return 密封的解析结果
   */
  @Override
  public SourceResult parse(Candidate candidate, CancellationSignal cancellation) {
    var rollouts = scan == null ? new Rollouts() : scan;
    Path path = Path.of(candidate.fingerprint().locator());
    if ("true".equals(candidate.metadata().get("childConflict"))) {
      return new SourceResult.Fatal(
          List.of(), "Ambiguous Codex rollout", "SCAN_MERGED_SESSION_CONFLICT");
    }
    if (scan == null
        && candidate.sessionKey().startsWith("codex:")
        && candidate.metadata().containsKey("codexSourceRoot")) {
      rollouts.files = rollouts.source(Path.of(candidate.metadata().get("codexSourceRoot")));
    }
    return SourceInputs.parse(
        candidate,
        () -> {
          var directory = rollouts.directory(path);
          directory.check(path);
          return rollouts.inputs(
              path,
              candidate.sessionKey(),
              directory,
              new java.util.HashMap<>(),
              new SourceInputs.Inventory());
        },
        () -> parseRollout(candidate, cancellation, rollouts));
  }

  private SourceResult parseRollout(
      Candidate candidate, CancellationSignal cancellation, Rollouts rollouts) {
    // 零值指纹 → rollout 缺失 → 跳过解析（engine 会 fallback 入库）
    if (candidate.fingerprint().sizeBytes() == 0
        && candidate.fingerprint().contentHash().isEmpty()) {
      return new SourceResult.Skipped(
          List.of(), "Rollout file missing for session " + candidate.sessionKey());
    }

    if (cancellation != null && cancellation.isCancelled()) {
      return new SourceResult.Skipped(List.of(), "解析已取消");
    }

    Path filePath = Path.of(candidate.fingerprint().locator());
    if (Files.notExists(filePath)) {
      return new SourceResult.Skipped(List.of(), "文件不存在: " + filePath);
    }

    List<SourceDiagnostic> diagnostics = new ArrayList<>();
    try (var owner = new CodexRecordOwner()) {
      String locator = candidate.fingerprint().locator();
      int candidateCount;
      ChildCollection context;
      try (var batch = CodexEventBatch.read(jsonlReader, filePath)) {
        JsonlReaderResult result = batch.result();
        if (result.retryable()) return retry(result.diagnostics());
        // 从候选元数据初始化模型，确保早期事件可使用发现阶段提取的模型
        String metaModel = candidate.metadata().get("model");
        String initialModel = metaModel == null || metaModel.isBlank() ? "" : metaModel;
        diagnostics.addAll(result.diagnostics());
        if (candidate.sessionKey().startsWith("codex:") && invalidUtf8(diagnostics)) {
          return new SourceResult.Fatal(
              List.copyOf(diagnostics),
              "Invalid UTF-8 in local Codex rollout",
              "CODEX_ROLLOUT_INVALID_UTF8");
        }
        var range = CodexActivityRange.create(batch.events(), result.diagnostics());
        if (CodexEmptySideChat.matches(batch)) {
          return new SourceResult.Skipped(List.of(), "CODEX_EMPTY_SIDE_CHAT");
        }
        List<JsonNode> events = range.events();
        var directory =
            candidate.sessionKey().startsWith("import:")
                ? new Directory(rollouts)
                : rollouts.directory(filePath);
        Map<String, String> parentMeta = rollouts.header(filePath);
        for (var code : directory.issues) {
          diagnostics.add(
              codexInfoDiagnostic("Ambiguous or truncated child discovery", code, locator));
        }
        context =
            new ChildCollection(initialModel, cancellation, diagnostics, owner.spool, directory);
        List<Path> childRollouts =
            context.directory.children(parentThreadIdForParent(parentMeta, candidate.sessionKey()));
        Map<String, SourceRecordRelation> spawnRelations =
            spawnRelations(events, directory.headers(childRollouts), diagnostics, locator);

        var inheritedReading =
            candidate.sessionKey().startsWith("codex:")
                    && !CodexDiscovery.isSubagentMetaEvent(parentMeta)
                ? CodexForkReadingEvidence.read(filePath, range.ownSessionMeta(), cancellation)
                : List.<SourceReadingEvidence>of();
        candidateCount =
            appendParsedEvents(
                range,
                new CodexParseState(locator, range.initialModel(initialModel), cancellation),
                CodexDiscovery.isSubagentMetaEvent(parentMeta)
                    ? new SourceRecordRelation(
                        optionalText(parentMeta.getOrDefault("id", "")),
                        optionalText(parentThreadId(parentMeta)),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty())
                    : SourceRecordRelation.empty(),
                spawnRelations,
                diagnostics,
                owner.spool,
                inheritedReading);
        // 每个事件写入批次 spool 前已投影；正文和身份逐条重放，非文本原文按 locator 读取。

        context.visited.add(filePath.toAbsolutePath().normalize());
        candidateCount += appendChildren(filePath, childRollouts, spawnRelations, context, 1);
      }
      if (!context.quarantined.isEmpty()) {
        rollouts.quarantined.put(candidate.sessionKey(), context.quarantined);
      }
      return owner.finish(
          boundedDiagnostics(diagnostics), candidateCount, candidate, context.merged);
    } catch (CancelledMapping e) {
      return new SourceResult.Skipped(List.of(), "解析已取消");
    } catch (CodexActivityRange.InvalidHistoryException e) {
      return new SourceResult.Fatal(boundedDiagnostics(diagnostics), e.getMessage(), e.code());
    } catch (java.io.UncheckedIOException e) {
      return SourceResult.Fatal.ioFailure("SOURCE_TEMP_IO_FAILED", e);
    } catch (IOException e) {
      return SourceResult.Fatal.ioFailure("SOURCE_IO_FAILED", e);
    }
  }

  private static SourceResult retry(List<SourceDiagnostic> diagnostics) {
    return new SourceResult.RetryableIncomplete(
        boundedDiagnostics(diagnostics), "Source changed during read");
  }

  /** 只沿明确且唯一的父工具链采集；深度、数量及输入字节共同限制资源。 */
  private int appendChildren(
      Path parent,
      List<Path> children,
      Map<String, SourceRecordRelation> relations,
      ChildCollection context,
      int depth)
      throws IOException {
    int count = 0;
    for (Path child : children) {
      if (context.cancellation != null && context.cancellation.isCancelled())
        throw new CancelledMapping();
      String id = context.directory.rollouts.header(child).getOrDefault("id", "").trim();
      var relation = relations.get("agent:" + id);
      if (relation == null) {
        context.diagnostics.add(
            codexInfoDiagnostic(
                "No unique parent spawn for child", "SUBAGENT_SPAWN_UNMATCHED", child.toString()));
        continue;
      }
      String issue = context.claim(child, depth);
      if (!issue.isEmpty()) {
        context.diagnostics.add(
            codexInfoDiagnostic(
                "Explicit child collection boundary reached", issue, parent.toString()));
        continue;
      }
      try (var batch = CodexEventBatch.read(jsonlReader, child)) {
        var childDiagnostics = batch.result().diagnostics();
        if (batch.result().retryable()) {
          context.diagnostics.addAll(childDiagnostics);
          return count;
        }
        if (invalidUtf8(childDiagnostics)) {
          context.quarantine(id, child);
          context.diagnostics.add(
              new SourceDiagnostic(
                  ParseSeverity.WARNING,
                  ParseIssueType.BAD_JSON,
                  "Invalid UTF-8 in a linked Codex child rollout",
                  childDiagnostics.getFirst().lineNo(),
                  Optional.empty(),
                  "CODEX_CHILD_ROLLOUT_INVALID_UTF8",
                  child.toAbsolutePath().normalize().toString(),
                  OptionalInt.empty(),
                  OptionalInt.empty(),
                  OptionalInt.empty()));
          continue;
        }
        context.diagnostics.addAll(childDiagnostics);
        var range = CodexActivityRange.create(batch.events(), childDiagnostics);
        var descendants = context.directory.children(id);
        var childRelations =
            spawnRelations(
                range.events(),
                context.directory.headers(descendants),
                context.diagnostics,
                child.toString());
        long before = context.spool.recordCount();
        count +=
            appendParsedEvents(
                range,
                new CodexParseState(
                    child.toAbsolutePath().toString(),
                    range.initialModel(context.model),
                    context.cancellation),
                relation,
                childRelations,
                context.diagnostics,
                context.spool,
                List.of());
        // 仅有 spawn 或文件头不代表采集完成。错误与身份冲突不能撤下先前记录。
        if (context.spool.recordCount() > before) {
          context.merged.put("codex:" + id, child.toAbsolutePath().normalize());
        }
        count += appendChildren(child, descendants, childRelations, context, depth + 1);
      } catch (CodexActivityRange.InvalidHistoryException e) {
        if (!CodexActivityRange.PARENT_CONFLICT.equals(e.code())) throw e;
        context.quarantine(id, child);
        context.diagnostics.add(
            new SourceDiagnostic(
                ParseSeverity.WARNING,
                ParseIssueType.NON_OBJECT_SKIPPED,
                "Conflicting Codex child rollout omitted: " + e.getMessage(),
                1,
                Optional.empty(),
                e.code(),
                child.toString(),
                OptionalInt.empty(),
                OptionalInt.empty(),
                OptionalInt.empty()));
      }
    }
    return count;
  }

  /** 一次解析共享有界采集状态，不持有任何子正文。 */
  private static final class ChildCollection {
    final String model;
    final CancellationSignal cancellation;
    final List<SourceDiagnostic> diagnostics;
    final CodexRecordSpool spool;
    final Set<Path> visited = new HashSet<>();
    final Map<String, Path> merged = new LinkedHashMap<>();
    final Map<String, Path> quarantined = new LinkedHashMap<>();
    final long[] budget = {0, 0};
    final Directory directory;

    /** 仅在唯一发起记录已匹配后调用。隔离原因不等于当前父子身份已经确认。 */
    void quarantine(String id, Path child) throws IOException {
      String line = CodexDiscovery.readMetadataLine(child);
      if (line == null) throw new IOException("Missing Codex child header");
      JsonNode first = MAPPER.readTree(line);
      JsonNode header = first.path("payload");
      boolean copiedHistory =
          header.has("subagent_history_start_ordinal")
              && !"paginated".equals(header.path("history_mode").asText());
      try {
        String parent = CodexActivityRange.validatedParent(first, copiedHistory);
        if (parent.isBlank()
            || !parent.equals(parentThreadId(directory.rollouts.header(child)))
            || !id.equals(header.path("id").asText())) return;
      } catch (CodexActivityRange.InvalidHistoryException ambiguous) {
        // 当前文件头本身有矛盾时保留隔离告警，不能据此撤下旧独立行。
        return;
      }
      if (quarantined.putIfAbsent("codex:" + id, child.toAbsolutePath().normalize()) != null) {
        throw new IOException("Duplicate quarantined Codex child");
      }
    }

    /** 仅成功采集时消耗全树预算。 */
    String claim(Path child, int depth) throws IOException {
      Path key = child.toAbsolutePath().normalize();
      if (visited.contains(key)) return "SUBAGENT_CYCLE";
      long size = Files.size(child);
      if (depth > 8 || budget[0] >= 128 || size > 128L * 1024 * 1024 - budget[1])
        return "SUBAGENT_COLLECTION_TRUNCATED";
      visited.add(key);
      budget[0]++;
      budget[1] += size;
      return "";
    }

    ChildCollection(
        String model,
        CancellationSignal cancellation,
        List<SourceDiagnostic> diagnostics,
        CodexRecordSpool spool,
        Directory directory) {
      this.directory = directory;
      this.model = model;
      this.cancellation = cancellation;
      this.diagnostics = diagnostics;
      this.spool = spool;
    }
  }

  /** 按来源建立反向父子索引，保留每个物理目录的上限与独立的读取前后检查。 */
  private static final class Directory {
    final Rollouts rollouts;
    final Map<String, List<Path>> childIndex = new java.util.HashMap<>();
    final Set<String> issues = new java.util.TreeSet<>();
    final Set<String> conflicts = new HashSet<>();
    private Object localEpoch;

    Directory(Rollouts rollouts) {
      this.rollouts = rollouts;
    }

    void check(Path path) throws IOException {
      var parent = path.toAbsolutePath().normalize().getParent();
      var epoch = rollouts.files == null ? localEpoch : rollouts.files.epochs.get(parent);
      if (epoch == null
          || !epoch.equals(
              Files.getAttribute(parent, "unix:ctime", java.nio.file.LinkOption.NOFOLLOW_LINKS))) {
        throw new IOException("Rollout directory changed");
      }
    }

    void indexLocal(Path dir) throws IOException {
      localEpoch = Files.getAttribute(dir, "unix:ctime", java.nio.file.LinkOption.NOFOLLOW_LINKS);
      try (var stream = Files.list(dir)) {
        index(
            stream
                .filter(path -> Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                .filter(Directory::rollout)
                .limit(4097)
                .toList());
      }
    }

    private static boolean rollout(Path path) {
      String name = path.getFileName().toString();
      return name.startsWith("rollout-") && name.endsWith(".jsonl");
    }

    void index(Iterable<Path> candidates) throws IOException {
      var ids = new java.util.HashMap<String, List<Path>>();
      var counts = new java.util.HashMap<Path, Integer>();
      for (var path : candidates) {
        if (counts.merge(path.getParent(), 1, Integer::sum) > 4096) {
          if (rollouts.files != null) throw new IOException("SUBAGENT_DISCOVERY_TRUNCATED");
          issues.add("SUBAGENT_DISCOVERY_TRUNCATED");
          return;
        }
        var meta = rollouts.header(path);
        String id = meta.getOrDefault("id", "").trim();
        String name = path.getFileName().toString();
        if (rollouts.files != null && (id.isEmpty() || !name.endsWith("-" + id + ".jsonl"))) {
          rollouts.files.uncertain.add(name);
        }
        if (!id.isBlank()) ids.computeIfAbsent(id, ignored -> new ArrayList<>()).add(path);
      }
      for (var group : ids.entrySet()) {
        if (group.getValue().size() != 1) {
          if (rollouts.files == null) issues.add("SUBAGENT_IDENTITY_CONFLICT");
          conflicts.add(group.getKey());
          for (var path : group.getValue()) conflicts.add(parentThreadId(rollouts.header(path)));
          continue;
        }
        Path path = group.getValue().getFirst();
        String parent = parentThreadId(rollouts.header(path));
        if (!parent.isBlank())
          childIndex.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(path);
      }
      childIndex.values().forEach(paths -> paths.sort(java.util.Comparator.naturalOrder()));
    }

    List<Map<String, String>> headers(List<Path> paths) {
      return paths.stream().map(rollouts::header).toList();
    }

    List<Path> children(String id) {
      return childIndex.getOrDefault(id, List.of());
    }
  }

  private static boolean invalidUtf8(List<SourceDiagnostic> diagnostics) {
    return diagnostics.size() == 1
        && diagnostics.getFirst().severity() == ParseSeverity.ERROR
        && "BAD_JSON:INVALID_UTF8".equals(diagnostics.getFirst().code());
  }

  /** 保留逐文件隔离证据，再按错误级别保留普通诊断；仅在超限时合并其他非错误诊断。 */
  private static List<SourceDiagnostic> boundedDiagnostics(List<SourceDiagnostic> diagnostics) {
    if (diagnostics.size() <= SourceResult.MAX_DIAGNOSTICS) return diagnostics;
    int detailLimit = SourceResult.MAX_DIAGNOSTICS - 1;
    List<SourceDiagnostic> retained = new ArrayList<>();
    diagnostics.stream()
        .filter(d -> "CODEX_CHILD_ROLLOUT_INVALID_UTF8".equals(d.code()))
        .forEach(retained::add);
    for (var severity : List.of(ParseSeverity.ERROR, ParseSeverity.WARNING, ParseSeverity.INFO)) {
      Set<String> seenCodes = new HashSet<>();
      for (var diagnostic : diagnostics) {
        if (retained.size() == detailLimit) break;
        if (diagnostic.severity() == severity
            && !"CODEX_CHILD_ROLLOUT_INVALID_UTF8".equals(diagnostic.code())
            && (severity == ParseSeverity.ERROR || seenCodes.add(diagnostic.code()))) {
          retained.add(diagnostic);
        }
      }
    }
    retained.add(
        codexInfoDiagnostic(
            "Additional Codex diagnostics omitted: " + (diagnostics.size() - retained.size()),
            "CODEX_DIAGNOSTICS_TRUNCATED",
            ""));
    return retained;
  }

  /** 最终 spool 仅在 managed 工厂成功后转移所有权，小表示同时受数量和全部载荷预算约束。 */
  private static final class CodexRecordOwner implements AutoCloseable {
    private final CodexRecordSpool spool;
    private boolean transferred;

    private CodexRecordOwner() throws IOException {
      spool = new CodexRecordSpool();
    }

    private SourceResult.Success finish(
        List<SourceDiagnostic> diagnostics,
        int count,
        Candidate candidate,
        Map<String, Path> merged)
        throws IOException {
      spool.seal();
      if (spool.recordCount() <= 1024 && spool.payloadBytes() <= 2L * 1024 * 1024) {
        List<SourceRecord> records = new ArrayList<>();
        try (var cursor = spool.openCursor()) {
          while (cursor.hasNext()) records.add(cursor.next());
        }
        return new SourceResult.Success(
            diagnostics,
            count,
            records,
            candidate.fingerprint(),
            candidate.fingerprint().locator(),
            merged);
      }
      var success =
          SourceResult.Success.managed(
              diagnostics,
              count,
              spool,
              candidate.fingerprint(),
              candidate.fingerprint().locator(),
              merged);
      transferred = true;
      return success;
    }

    @Override
    public void close() throws IOException {
      if (!transferred) spool.close();
    }
  }

  /** 取消不发布部分成功，外层 finally 仍清理所有中间文件。 */
  private static final class CancelledMapping extends IOException {
    private static final long serialVersionUID = 1L;
  }

  private static int appendParsedEvents(
      CodexActivityRange range,
      CodexParseState state,
      SourceRecordRelation defaultRelation,
      Map<String, SourceRecordRelation> toolRelations,
      List<SourceDiagnostic> diagnostics,
      CodexRecordSpool records,
      List<SourceReadingEvidence> inheritedReading)
      throws IOException {
    var collaboration = new CodexCollaborationFacts(range.events(), toolRelations);
    try (var rawRecords = new CodexRecordSpool()) {
      List<JsonNode> events = range.events();
      var sideTasks = new CodexSideTaskEvidence(range.verifiedSideChat());
      String locator = state.locator;
      CancellationSignal cancellation = state.cancellation;
      CodexUsageSelection selection =
          new CodexUsageSelection(range, Path.of(locator), cancellation);
      boolean hasResponseUsage = !selection.modernEvents.isEmpty();
      boolean hasTokenUsage =
          hasResponseUsage || events.stream().anyMatch(CodexSourceAdapter::hasCumulativeUsage);
      TokenTotals previousTotals = TokenTotals.zero();
      for (int eventIndex = range.start(); eventIndex < events.size(); eventIndex++) {
        if (cancellation != null && cancellation.isCancelled()) throw new CancelledMapping();
        JsonNode event = events.get(eventIndex);
        String rawEventType = extractEventType(event);
        String ts = extractTimestamp(event);
        collectEventDiagnostics(state, event, eventIndex, rawEventType, locator, diagnostics);
        updateCurrentModel(state, event);

        CodexRecordMapping mapped;
        if ("token_usage_record".equals(rawEventType)) {
          var anchor = selection.responseAnchors.get(eventIndex);
          var folderRole =
              defaultRelation.hasSubagentEvidence()
                  ? SourceCallEvidence.Actor.SUBAGENT
                  : SourceCallEvidence.Actor.MAIN;
          mapped =
              new CodexRecordMapping(
                  mapResponseUsage(
                      event, eventIndex, locator, state.currentModel, anchor, folderRole),
                  previousTotals);
        } else if (isTokenCount(event)) {
          SourceRecordUsage legacy = selection.legacyDeltas.get(eventIndex);
          mapped =
              new CodexRecordMapping(
                  legacy == null || legacy.total() == 0
                      ? neutralUsageRecord(
                          locator + "#event[" + eventIndex + "]",
                          eventIndex,
                          rawEventType,
                          ts,
                          state.currentModel,
                          legacy == null
                              ? withUsageProvenance(
                                  SourceRecordUsage.empty(), new CodexTokenProvenance().metadata())
                              : legacy)
                      : new SourceRecord(
                          locator + "#event[" + eventIndex + "]",
                          eventIndex,
                          "assistant",
                          Optional.of("token_count:" + eventIndex),
                          optionalText(state.currentModel),
                          optionalText(ts),
                          Optional.empty(),
                          legacy,
                          List.of(),
                          Optional.empty(),
                          Optional.empty(),
                          Optional.empty()),
                  previousTotals);
        } else {
          mapped =
              mapCodexRecord(
                  event,
                  eventIndex,
                  locator,
                  state.currentModel,
                  hasTokenUsage,
                  previousTotals,
                  ts);
        }
        previousTotals = mapped.previousTotals();
        SourceRecord record =
            withRelation(mapped.record(), relationForEvent(event, defaultRelation, toolRelations))
                .withCollaboration(collaboration.forEvent(event, mapped.record()));
        int sidePrefix =
            CodexSideContext.prefixLength(
                event,
                eventIndex > range.start() ? events.get(eventIndex - 1) : event,
                range.sideFork());
        if (sidePrefix >= 0 && "user".equals(record.eventType())) {
          String content = record.content();
          if (sidePrefix <= content.length()) {
            var startup = sideContextRecord(record, content.substring(0, sidePrefix));
            if (!startup.readingEvidence().isEmpty()) sideTasks.recognizeSide();
            rawRecords.add(startup);
            if (!content.substring(sidePrefix).isBlank()) {
              rawRecords.add(record.withContent(content.substring(sidePrefix)));
            }
          } else {
            rawRecords.add(record);
          }
        } else {
          rawRecords.add(record);
        }
        sideTasks.accept(record);
        // 工具正文/输入已由 SourceRecord 持有；后备与 usage 分段不再读取这些中间树。
        // 就地释放也覆盖 result.events() 的别名，不改变物理顺序、身份或原始来源。
        if (event.path("payload")
            instanceof com.fasterxml.jackson.databind.node.ObjectNode payload) {
          if ("tool_result".equals(mapped.record().eventType())) {
            payload.remove("output");
          } else if ("tool_use".equals(mapped.record().eventType())
              && !mapped.record().toolCalls().isEmpty()) {
            payload.remove(
                "function_call".equals(payload.path("type").asText()) ? "arguments" : "input");
          }
        }
      }
      selection.ambiguousEvents.forEach(
          index ->
              diagnostics.add(
                  codexInfoDiagnostic(
                      "Usage ownership cannot be established at event[" + index + "]",
                      "TOKEN_USAGE_AMBIGUOUS",
                      locator)));
      selection.resetEvents.forEach(
          index ->
              diagnostics.add(
                  codexInfoDiagnostic(
                      (selection.modernEvents.isEmpty()
                              ? "Legacy cumulative counter decreased; ownership is unknown at"
                                  + " event["
                              : "Modern cumulative counter decreased or restarted at event[")
                          + index
                          + "]",
                      "TOKEN_COUNTER_RESET",
                      locator)));
      rawRecords.seal();
      appendEventMessageFallbacks(
          range, rawRecords, records, cancellation, selection, sideTasks, inheritedReading);
      collectCompletionDiagnostics(state, diagnostics);
      return events.size();
    }
  }

  /**
   * 仅在当前物理 rollout 缺少权威 assistant message 时补正文表示。
   *
   * <p>保留原 event_msg 供消息计数；后备记录复用原 locator/index，不是新增源事件。 candidateCount 仍计原事件，normalized
   * eventCount 则包含后备表示。按显式输入/任务边界检查已有调用帧，仅向本段补 response_item 文本； 本段没有调用帧时才创建零 usage 的 assistant
   * 表示，不从别的轮次借用 usage 或伪造 turnId。
   */
  private static void appendEventMessageFallbacks(
      CodexActivityRange range,
      CodexRecordSpool rawRecords,
      CodexRecordSpool records,
      CancellationSignal cancellation,
      CodexUsageSelection selection,
      CodexSideTaskEvidence sideTasks,
      List<SourceReadingEvidence> inheritedReading)
      throws IOException {
    List<JsonNode> events = range.events();
    Set<Integer> mirroredEvents = completeMessageMirrors(events);
    List<SourceRecord> fileRecords =
        new java.util.AbstractList<>() {
          @Override
          public int size() {
            return rawRecords.size();
          }

          @Override
          public SourceRecord get(int ordinal) {
            SourceRecord record = rawRecords.get(ordinal);
            return mirroredEvents.contains(record.eventIndex())
                ? withRelation(
                    basicRecord(
                        record.locator(),
                        record.eventIndex(),
                        "event_msg",
                        record.timestamp().orElse("")),
                    record.relation())
                : record;
          }
        };
    int[] segments = messageSegments(events, fileRecords);
    boolean[] framedSegments = framedMessageSegments(fileRecords, segments);
    Map<Integer, SourceRecordUsage> zeroFrames =
        responseFrames(events, fileRecords, segments, framedSegments, selection);
    Set<Integer> zeroSegments = new HashSet<>();
    zeroFrames.keySet().forEach(index -> zeroSegments.add(segments[index]));
    for (int index = 0; index < framedSegments.length; index++) {
      framedSegments[index] |= zeroSegments.contains(segments[index]);
    }
    boolean[] authoritativeUsers = responseMessageSegments(events, fileRecords, segments, "user");
    boolean[] authoritativeAssistants =
        responseMessageSegments(events, fileRecords, segments, "assistant");
    for (int index = 0; index < fileRecords.size(); index++) {
      if (cancellation != null && cancellation.isCancelled()) throw new CancelledMapping();
      SourceRecord record = fileRecords.get(index);
      if (zeroFrames.containsKey(index)) {
        record = responseFrame(record, zeroFrames.get(index));
      }
      var evidence = new ArrayList<>(record.readingEvidence());
      if (index == 0) evidence.addAll(inheritedReading);
      if (index == 0 && range.start() > 0) {
        CodexReadingEvidence.collect(range.ownSessionMeta(), record, evidence);
      }
      int sourceIndex = record.eventIndex();
      JsonNode event = events.get(sourceIndex);
      CodexReadingEvidence.collect(event, record, evidence);
      if ("token_usage_record".equals(extractEventType(event)) && sourceIndex + 1 < events.size()) {
        CodexReadingEvidence.followingCompaction(
            event, events.get(sourceIndex + 1), record, evidence);
      }
      sideTasks.append(record, evidence);
      records.add(record.withReadingEvidence(evidence));
      if (!"event_msg".equals(record.eventType())) {
        continue;
      }
      String subtype = record.turnId().orElse("");
      boolean user = "user_message".equals(subtype);
      if ((user && authoritativeUsers[index])
          || (!user && (!"agent_message".equals(subtype) || authoritativeAssistants[index]))) {
        continue;
      }
      String content = eventMessageContent(events.get(record.eventIndex()));
      if (content.isBlank()) {
        continue;
      }
      String type =
          user
              ? "user"
              : framedSegments[index] ? CodexConstants.EVENT_TYPE_RESPONSE_ITEM : "assistant";
      records.add(
          new SourceRecord(
              record.locator(),
              record.eventIndex(),
              type,
              Optional.empty(),
              record.model(),
              record.timestamp(),
              Optional.empty(),
              SourceRecordUsage.empty(),
              List.of(),
              Optional.empty(),
              Optional.empty(),
              Optional.empty(),
              record.relation(),
              content));
    }
  }

  /** 调用依据独立于计量归属：正文可证调用，工具声明另需 closing counter。 */
  private static Map<Integer, SourceRecordUsage> responseFrames(
      List<JsonNode> events,
      List<SourceRecord> records,
      int[] segments,
      boolean[] framed,
      CodexUsageSelection selection) {
    Map<Integer, Integer> bodies = new LinkedHashMap<>();
    Set<Integer> outputs = new HashSet<>();
    Set<Integer> planned = new HashSet<>();
    Map<Integer, SourceRecordUsage> frames = new LinkedHashMap<>();
    SourceRecordUsage unknown =
        withUsageProvenance(SourceRecordUsage.empty(), new CodexTokenProvenance().metadata());
    for (int index = 0; index < records.size(); index++) {
      SourceRecord record = records.get(index);
      int segment = segments[index];
      JsonNode event = events.get(record.eventIndex());
      if ("assistant".equals(record.messageRole().orElse("")) && !record.content().isBlank()) {
        bodies.putIfAbsent(segment, index);
        outputs.add(segment);
      } else if ("tool_use".equals(record.eventType()) && !record.toolCalls().isEmpty()) {
        outputs.add(segment);
      } else if (isEventMessage(event, "agent_message")
          && record.turnId().filter("agent_message"::equals).isPresent()
          && !eventMessageContent(event).isBlank()) {
        outputs.add(segment);
      }
      if (framed[index]
          || planned.contains(segment)
          || !outputs.contains(segment)
          || !isTokenCount(event)
          || cumulativeUsageNode(event) == null
          || !cumulativeTotals(event).isZero()
          || selection.ambiguousEvents.contains(record.eventIndex())) {
        continue;
      }
      SourceRecordUsage selected = selection.legacyDeltas.get(record.eventIndex());
      // 被选择的 closing 保留原分量精度；重复累计值只能证明输出存在，不能背书实测零。
      frames.put(index, selected == null ? unknown : selected);
      planned.add(segment);
    }
    for (var body : bodies.entrySet()) {
      int index = body.getValue();
      if (!framed[index]
          && !planned.contains(body.getKey())
          && CodexConstants.EVENT_TYPE_RESPONSE_ITEM.equals(records.get(index).eventType())) {
        frames.put(index, unknown);
      }
    }
    return frames;
  }

  private static SourceRecord responseFrame(SourceRecord record, SourceRecordUsage usage) {
    return new SourceRecord(
        record.locator(),
        record.eventIndex(),
        "assistant",
        Optional.of(
            (CodexConstants.EVENT_TYPE_RESPONSE_ITEM.equals(record.eventType())
                    ? "unmetered_response:"
                    : "token_count:")
                + record.eventIndex()),
        record.model(),
        record.timestamp(),
        record.turnId(),
        usage,
        record.toolCalls(),
        record.toolUseId(),
        record.toolName(),
        record.toolError(),
        record.relation(),
        record.content(),
        record.responseMessageId(),
        record.responseStopReason(),
        record.timing(),
        record.metaContext(),
        record.messageRole(),
        record.toolObservation(),
        record.readingEvidence(),
        record.collaboration(),
        record.callEvidence());
  }

  /** 仅把连续完整、且源身份精确相同的问答表示视为镜像。 */
  private static Set<Integer> completeMessageMirrors(List<JsonNode> events) {
    Set<Integer> mirrors = new HashSet<>();
    for (int index = 0; index + 3 < events.size(); index++) {
      int[] roles = {-1, -1, -1, -1};
      boolean complete = true;
      for (int offset = 0; offset < 4; offset++) {
        JsonNode event = events.get(index + offset);
        int slot;
        if (isEventMessage(event, "user_message")) {
          slot = 0;
        } else if (isEventMessage(event, "agent_message")) {
          slot = 1;
        } else if (isResponseMessage(event, "user")) {
          slot = 2;
        } else if (isResponseMessage(event, "assistant")) {
          slot = 3;
        } else {
          complete = false;
          break;
        }
        if (roles[slot] >= 0) {
          complete = false;
          break;
        }
        roles[slot] = index + offset;
      }
      if (!complete || roles[0] >= roles[1] || roles[2] >= roles[3]) {
        continue;
      }
      if (sameMessageIdentity(events, roles[0], roles[1], roles[2], roles[3])) {
        mirrors.add(roles[0]);
        mirrors.add(roles[1]);
        index += 3;
      }
    }
    return mirrors;
  }

  private static boolean isEventMessage(JsonNode event, String subtype) {
    return "event_msg".equals(extractEventType(event))
        && subtype.equals(text(event.path("payload"), "type"));
  }

  private static String messageTurnId(JsonNode event) {
    String payloadId = text(event.path("payload"), "turn_id");
    return payloadId.isBlank() ? text(event, "turn_id") : payloadId;
  }

  private static boolean sameMessageIdentity(
      List<JsonNode> events,
      int eventUser,
      int eventAssistant,
      int responseUser,
      int responseAssistant) {
    Set<String> turnIds = new HashSet<>();
    boolean timestampsMatch = true;
    for (int offset = 0; offset < 2; offset++) {
      JsonNode event = events.get(offset == 0 ? eventUser : eventAssistant);
      JsonNode response = events.get(offset == 0 ? responseUser : responseAssistant);
      String content = eventMessageContent(event);
      if (content.isBlank()
          || !content.equals(responseMessageText(response, offset == 0 ? "user" : "assistant"))) {
        return false;
      }
      String eventTurn = messageTurnId(event);
      String responseTurn = messageTurnId(response);
      if (!eventTurn.isBlank()) {
        turnIds.add(eventTurn);
      }
      if (!responseTurn.isBlank()) {
        turnIds.add(responseTurn);
      }
      String timestamp = extractTimestamp(event);
      timestampsMatch &=
          sourceTimestamp(timestamp).isPresent() && timestamp.equals(extractTimestamp(response));
    }
    if (turnIds.size() > 1) {
      return false;
    }
    boolean sameTurn =
        !messageTurnId(events.get(eventUser)).isBlank()
            && messageTurnId(events.get(eventUser)).equals(messageTurnId(events.get(responseUser)));
    return timestampsMatch || sameTurn;
  }

  /** 仅配对相邻且非空同文的输入镜像，禁止跨输入查找相同正文。 */
  private static int[] messageSegments(List<JsonNode> events, List<SourceRecord> records) {
    int[] segments = new int[records.size()];
    int segment = 0;
    String pendingRepresentation = "";
    CodexFallbackPlan.Fingerprint pendingFingerprint = null;
    int pendingOrdinal = -1;
    for (int index = 0; index < records.size(); index++) {
      SourceRecord record = records.get(index);
      JsonNode event = events.get(record.eventIndex());
      String subtype = record.turnId().orElse("");
      boolean eventUser = "event_msg".equals(record.eventType()) && "user_message".equals(subtype);
      boolean responseUser = isResponseMessage(event, "user");
      if (eventUser || responseUser) {
        String representation = eventUser ? "event_msg" : CodexConstants.EVENT_TYPE_RESPONSE_ITEM;
        String content =
            eventUser ? eventMessageContent(event) : responseMessageText(event, "user");
        boolean mirror =
            !pendingRepresentation.isEmpty()
                && !pendingRepresentation.equals(representation)
                && !content.isBlank()
                && CodexFallbackPlan.fingerprint(content).equals(pendingFingerprint)
                && content.equals(
                    "event_msg".equals(pendingRepresentation)
                        ? eventMessageContent(events.get(pendingOrdinal))
                        : responseMessageText(events.get(pendingOrdinal), "user"));
        if (!mirror) {
          segment++;
        }
        pendingRepresentation = mirror ? "" : representation;
        pendingFingerprint = mirror ? null : CodexFallbackPlan.fingerprint(content);
        pendingOrdinal = mirror ? -1 : record.eventIndex();
      } else {
        pendingRepresentation = "";
        pendingFingerprint = null;
        pendingOrdinal = -1;
        if ("turn_context".equals(record.eventType())
            || ("event_msg".equals(record.eventType()) && "task_started".equals(subtype))) {
          segment++;
        }
      }
      segments[index] = segment;
    }
    return segments;
  }

  private static String eventMessageContent(JsonNode event) {
    JsonNode payload = event.path("payload");
    return responseText(
        payload.hasNonNull("message") ? payload.get("message") : payload.get("content"));
  }

  /** 不能仅凭角色判断权威表示；只有当前输入分段内相同且非空的正文才算镜像。 */
  private static boolean[] responseMessageSegments(
      List<JsonNode> events, List<SourceRecord> records, int[] segments, String role) {
    CodexFallbackPlan bodies = new CodexFallbackPlan();
    for (int index = 0; index < records.size(); index++) {
      JsonNode event = events.get(records.get(index).eventIndex());
      if (isResponseMessage(event, role)) {
        String content = responseMessageText(event, role);
        if (!content.isBlank()) {
          bodies.add(segments[index], records.get(index).eventIndex(), content);
        }
      }
    }
    boolean[] authoritative = new boolean[records.size()];
    for (int index = 0; index < records.size(); index++) {
      authoritative[index] =
          bodies.contains(
              segments[index],
              eventMessageContent(events.get(records.get(index).eventIndex())),
              ordinal -> responseMessageText(events.get(ordinal), role));
    }
    return authoritative;
  }

  private static boolean[] framedMessageSegments(List<SourceRecord> records, int[] segments) {
    Set<Integer> framed = new HashSet<>();
    for (int index = 0; index < records.size(); index++) {
      if ("assistant".equals(records.get(index).eventType())) {
        framed.add(segments[index]);
      }
    }
    boolean[] result = new boolean[records.size()];
    for (int index = 0; index < records.size(); index++) {
      result[index] = framed.contains(segments[index]);
    }
    return result;
  }

  private static boolean isResponseMessage(JsonNode event, String role) {
    JsonNode payload = event.path("payload");
    return CodexConstants.EVENT_TYPE_RESPONSE_ITEM.equals(extractEventType(event))
        && "message".equals(text(payload, "type"))
        && role.equals(text(payload, "role"))
        && (!"user".equals(role) || CodexUserMessage.hasConversationalInput(payload));
  }

  private static String responseMessageText(JsonNode event, String role) {
    JsonNode payload = event.path("payload");
    return "user".equals(role)
        ? CodexUserMessage.conversationalText(payload)
        : responseText(payload.get("content"));
  }

  private static SourceRecord mapResponseUsage(
      JsonNode event,
      int eventIndex,
      String locator,
      String model,
      CodexResponseAnchors.Anchor anchor,
      SourceCallEvidence.Actor actor) {
    JsonNode payload = event.path("payload");
    String recordLocator = locator + "#event[" + eventIndex + "]";
    if (anchor == null
        || (anchor.evidence(actor).isEmpty()
            && !anchor.usage().hasMeasurement()
            && !payload.path("usage").isObject())) {
      return basicRecord(recordLocator, eventIndex, "token_usage_record", extractTimestamp(event));
    }
    String callId =
        anchor.responseId().isEmpty()
            ? "token_usage_ordinal:" + eventIndex
            : "token_usage_record:" + anchor.responseId();
    return new SourceRecord(
        recordLocator,
        eventIndex,
        "assistant",
        Optional.of(callId),
        optionalText(model),
        optionalText(extractTimestamp(event)),
        optionalText(text(payload, "turn_id")),
        anchor.usage(),
        List.of(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        SourceRecordRelation.empty(),
        "",
        Optional.empty(),
        Optional.empty(),
        SourceTiming.empty(),
        false,
        Optional.empty(),
        Optional.empty(),
        List.of(),
        List.of(),
        anchor.evidence(actor));
  }

  static SourceRecordUsage responseMeasurement(JsonNode event) {
    JsonNode usage = event.path("payload").path("usage");
    var amount = usageTotals(usage, true).deltaSince(TokenTotals.zero());
    var provenance = new LinkedHashMap<>(CodexTokenProvenance.forUsage(usage, true));
    Long input = CodexTokenProvenance.reportedInput(usage);
    if (input != null) {
      if (amount.cacheReadInputTokens() > input
          || amount.cacheCreationInputTokens() > input - amount.cacheReadInputTokens()) {
        provenance.put("cacheReadTokenPrecision", "unavailable");
        provenance.put("cacheWriteTokenPrecision", "unavailable");
        return new SourceRecordUsage(
            0, 0, 0, amount.outputTokens(), amount.reportedTotal(), provenance);
      }
      provenance.put("inputTokenPrecision", "provider_reported");
      provenance.put("providerInputTokens", input.toString());
    }
    return withUsageProvenance(amount, provenance);
  }

  private static SourceRecordUsage withUsageProvenance(
      SourceRecordUsage usage, Map<String, String> provenance) {
    return new SourceRecordUsage(
        usage.inputTokens(),
        usage.cacheReadInputTokens(),
        usage.cacheCreationInputTokens(),
        usage.outputTokens(),
        usage.reportedTotal(),
        provenance);
  }

  private static SourceRecord neutralUsageRecord(
      String locator,
      int index,
      String type,
      String timestamp,
      String model,
      SourceRecordUsage usage) {
    return new SourceRecord(
        locator,
        index,
        type,
        Optional.empty(),
        optionalText(model),
        optionalText(timestamp),
        Optional.empty(),
        usage,
        List.of(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  private static SourceRecord withRelation(SourceRecord record, SourceRecordRelation relation) {
    return record.withRelation(relation == null ? SourceRecordRelation.empty() : relation);
  }

  private static SourceRecordRelation relationForEvent(
      JsonNode event,
      SourceRecordRelation defaultRelation,
      Map<String, SourceRecordRelation> toolRelations) {
    if (defaultRelation != null && defaultRelation.subagentId().isPresent()) return defaultRelation;
    String callId = responseItemCallId(event);
    if (!callId.isBlank()) {
      SourceRecordRelation relation = toolRelations.get("tool:" + callId);
      if (relation != null) {
        return relation;
      }
    }
    return defaultRelation == null ? SourceRecordRelation.empty() : defaultRelation;
  }

  private static Map<String, SourceRecordRelation> spawnRelations(
      List<JsonNode> events,
      List<Map<String, String>> children,
      List<SourceDiagnostic> diagnostics,
      String locator) {
    Map<String, String> spawnCalls = new LinkedHashMap<>();
    Set<String> conflictingCalls = new HashSet<>();
    for (JsonNode event : events) {
      JsonNode payload = event.path("payload");
      String payloadType = text(payload, "type");
      if (("function_call".equals(payloadType) || "custom_tool_call".equals(payloadType))
          && "spawn_agent".equals(text(payload, "name"))) {
        String callId = text(payload, "call_id");
        if (!callId.isBlank()) {
          if (spawnCalls.putIfAbsent(callId, "spawn_agent") != null) conflictingCalls.add(callId);
        }
      }
    }

    Map<String, Set<SpawnAgentResult>> spawnResults = new LinkedHashMap<>();
    for (JsonNode event : events) {
      JsonNode payload = event.path("payload");
      String payloadType = text(payload, "type");
      if (!("function_call_output".equals(payloadType)
          || "custom_tool_call_output".equals(payloadType))) {
        continue;
      }
      String callId = text(payload, "call_id");
      if (!spawnCalls.containsKey(callId)) {
        continue;
      }
      parseSpawnAgentResult(payload.get("output"))
          .ifPresent(
              result -> {
                var reports = spawnResults.computeIfAbsent(callId, ignored -> new HashSet<>());
                reports.add(result);
                if (reports.size() > 1) conflictingCalls.add(callId);
              });
    }

    Map<String, Set<SourceRecordRelation>> claimsByChild = new LinkedHashMap<>();
    for (var entry : spawnResults.entrySet()) {
      String callId = entry.getKey();
      if (conflictingCalls.contains(callId)) {
        diagnostics.add(
            codexInfoDiagnostic("Conflicting spawn identity", "SUBAGENT_SPAWN_AMBIGUOUS", locator));
      }
      for (var report : entry.getValue()) {
        resolveSpawnRelation(report, callId, children, diagnostics, locator)
            .ifPresent(
                relation ->
                    claimsByChild
                        .computeIfAbsent(
                            relation.subagentId().orElseThrow(), ignored -> new HashSet<>())
                        .add(relation));
      }
    }
    Map<String, SourceRecordRelation> relations = new LinkedHashMap<>();
    for (var child : claimsByChild.entrySet()) {
      if (child.getValue().size() != 1) {
        diagnostics.add(
            codexInfoDiagnostic("Conflicting child identity", "SUBAGENT_SPAWN_AMBIGUOUS", locator));
        continue;
      }
      var relation = child.getValue().iterator().next();
      var callId = relation.parentToolCallId().orElseThrow();
      if (conflictingCalls.contains(callId)) continue;
      relations.put("tool:" + callId, relation);
      relations.put("agent:" + child.getKey(), relation);
    }
    return Map.copyOf(relations);
  }

  /** 路径只是唯一匹配时的备选标识；所有父工具最终在来源子线程 ID 上判重。 */
  private static Optional<SourceRecordRelation> resolveSpawnRelation(
      SpawnAgentResult result,
      String callId,
      List<Map<String, String>> children,
      List<SourceDiagnostic> diagnostics,
      String locator) {
    boolean byPath = result.agentId().isEmpty();
    List<Map<String, String>> matches =
        children.stream()
            .filter(
                meta ->
                    byPath
                        ? result.agentPath().equals(subagentMetaField(meta, "agent_path"))
                        : result.agentId().equals(meta.get("id")))
            .toList();
    if (matches.size() > 1) {
      diagnostics.add(
          codexInfoDiagnostic(
              byPath ? "Multiple child rollouts share an agent_path" : "Conflicting child identity",
              "SUBAGENT_SPAWN_AMBIGUOUS",
              locator));
      return Optional.empty();
    }
    String agentId =
        byPath && !matches.isEmpty()
            ? matches.getFirst().getOrDefault("id", "").trim()
            : result.agentId();
    if (agentId.isEmpty()) return Optional.empty();
    return Optional.of(
        new SourceRecordRelation(
            Optional.of(agentId),
            matches.isEmpty() ? Optional.empty() : optionalText(parentThreadId(matches.getFirst())),
            Optional.of(callId),
            Optional.empty(),
            Optional.of("spawn_agent")));
  }

  /** 复用原关联解析，仅为 discovery 留下可核对的 child 身份。 */
  static JsonNode metadataSpawnOutput(JsonNode output) {
    var projected = MAPPER.createObjectNode();
    parseSpawnAgentResult(output)
        .ifPresent(
            result -> {
              projected.put("agent_id", result.agentId());
              projected.put("task_name", result.agentPath());
            });
    return projected;
  }

  private static Optional<SpawnAgentResult> parseSpawnAgentResult(JsonNode output) {
    if (output == null || output.isMissingNode() || output.isNull()) {
      return Optional.empty();
    }
    JsonNode resultNode = output;
    if (output.isTextual()) {
      if (output.textValue().length() > 1024 * 1024) return Optional.empty();
      try {
        resultNode = MAPPER.readTree(output.asText());
      } catch (IOException e) {
        return Optional.empty();
      }
    }
    if (resultNode == null || !resultNode.isObject()) {
      return Optional.empty();
    }
    String agentId = text(resultNode, "agent_id").trim();
    String agentPath = text(resultNode, "task_name").trim();
    if (agentId.isEmpty() && agentPath.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new SpawnAgentResult(agentId, agentPath));
  }

  private static String parentThreadIdForParent(Map<String, String> parentMeta, String sessionKey) {
    String id = parentMeta.getOrDefault("id", "").trim();
    if (!id.isEmpty()) {
      return id;
    }
    return sessionKey.startsWith("codex:") ? sessionKey.substring("codex:".length()) : sessionKey;
  }

  private static String responseItemCallId(JsonNode event) {
    Optional<JsonNode> payloadNode = objectPayload(event);
    if (payloadNode.isEmpty()) {
      return "";
    }
    JsonNode payload = payloadNode.get();
    String rawType = extractEventType(event);
    String payloadType = text(payload, "type");
    if (!CodexConstants.EVENT_TYPE_RESPONSE_ITEM.equals(rawType)
        || !("function_call".equals(payloadType)
            || "custom_tool_call".equals(payloadType)
            || "function_call_output".equals(payloadType)
            || "custom_tool_call_output".equals(payloadType))) {
      return "";
    }
    return text(payload, "call_id");
  }

  private static void updateCurrentModel(CodexParseState state, JsonNode event) {
    String model = extractPayloadModel(event);
    if (!model.isBlank()) {
      state.currentModel = model;
    }
  }

  private static String extractPayloadModel(JsonNode event) {
    Optional<JsonNode> payloadNode = objectPayload(event);
    if (payloadNode.isEmpty()) {
      return "";
    }
    JsonNode payload = payloadNode.get();
    JsonNode model = payload.get("model");
    if (model != null && model.isTextual()) {
      return model.asText();
    }
    JsonNode collaborationMode = payload.get("collaboration_mode");
    if (collaborationMode != null && collaborationMode.isObject()) {
      JsonNode settings = collaborationMode.get("settings");
      if (settings != null && settings.isObject()) {
        JsonNode nestedModel = settings.get("model");
        if (nestedModel != null && nestedModel.isTextual()) {
          return nestedModel.asText();
        }
      }
    }
    return "";
  }

  /**
   * 从 JSON 事件节点提取顶层 {@code timestamp} 字段。
   *
   * @param event JSON 事件节点
   * @return 时间戳字符串，缺失时返回空字符串
   */
  private static String extractTimestamp(JsonNode event) {
    if (event == null || !event.isObject()) {
      return "";
    }
    JsonNode ts = event.get("timestamp");
    return ts != null && ts.isTextual() ? ts.asText() : "";
  }

  private static Optional<JsonNode> objectPayload(JsonNode event) {
    if (event == null || !event.isObject()) {
      return Optional.empty();
    }
    JsonNode payload = event.get("payload");
    return payload != null && payload.isObject() ? Optional.of(payload) : Optional.empty();
  }

  private static CodexRecordMapping mapCodexRecord(
      JsonNode event,
      int eventIndex,
      String locator,
      String currentModel,
      boolean hasTokenUsage,
      TokenTotals previousTotals,
      String timestamp) {
    String rawType = extractEventType(event);
    String recordLocator = locator + "#event[" + eventIndex + "]";
    JsonNode payload = event.get("payload");
    if (payload == null || !payload.isObject()) {
      return new CodexRecordMapping(
          basicRecord(recordLocator, eventIndex, rawType, timestamp), previousTotals);
    }

    String payloadType = text(payload, "type");
    if ("event_msg".equals(rawType)) {
      // 为 event_msg 事件编码语义子类型到 turnId
      Optional<String> subType = optionalText(payloadType);
      if ("token_count".equals(payloadType)) {
        if (hasCumulativeUsage(event)) {
          TokenTotals currentTotals = cumulativeTotals(event);
          if (currentTotals.sameAs(previousTotals)) {
            return new CodexRecordMapping(
                basicRecord(recordLocator, eventIndex, rawType, timestamp), currentTotals);
          }
          SourceRecordUsage delta = currentTotals.deltaSince(previousTotals);
          return new CodexRecordMapping(
              new SourceRecord(
                  recordLocator,
                  eventIndex,
                  "assistant",
                  Optional.of("token_count:" + eventIndex),
                  optionalText(currentModel),
                  optionalText(timestamp),
                  Optional.empty(),
                  delta,
                  List.of(),
                  Optional.empty(),
                  Optional.empty(),
                  Optional.empty()),
              currentTotals);
        }
        if (hasLastTokenUsage(event)) {
          return new CodexRecordMapping(
              new SourceRecord(
                  recordLocator,
                  eventIndex,
                  "assistant",
                  Optional.of("token_count:" + eventIndex),
                  optionalText(currentModel),
                  optionalText(timestamp),
                  Optional.empty(),
                  SourceRecordUsage.empty(),
                  List.of(),
                  Optional.empty(),
                  Optional.empty(),
                  Optional.empty()),
              previousTotals);
        }
        return new CodexRecordMapping(
            basicRecord(recordLocator, eventIndex, rawType, timestamp), previousTotals);
      }
      // 非 token_count 的 event_msg：传递 payload 子类型作为 turnId
      return new CodexRecordMapping(
          new SourceRecord(
                  recordLocator,
                  eventIndex,
                  rawType,
                  Optional.empty(),
                  optionalText(currentModel),
                  optionalText(timestamp),
                  subType,
                  SourceRecordUsage.empty(),
                  List.of(),
                  Optional.empty(),
                  Optional.empty(),
                  Optional.empty(),
                  SourceRecordRelation.empty(),
                  "user_message".equals(payloadType)
                      ? responseText(
                          payload.hasNonNull("message")
                              ? payload.get("message")
                              : payload.get("content"))
                      : "")
              .withTiming(JsonSourceRecordMapper.extractTiming(event))
              .withToolObservation(
                  "exec_command_end".equals(payloadType)
                      ? toolObservation(payload, eventIndex)
                      : Optional.empty())
              .withMessageRole(
                  "user_message".equals(payloadType)
                      ? Optional.of("user")
                      : "agent_message".equals(payloadType)
                          ? Optional.of("assistant")
                          : Optional.empty()),
          previousTotals);
    }

    if (CodexConstants.EVENT_TYPE_RESPONSE_ITEM.equals(rawType)) {
      return new CodexRecordMapping(
          mapResponseItem(
              recordLocator, eventIndex, payload, currentModel, hasTokenUsage, timestamp),
          previousTotals);
    }

    return new CodexRecordMapping(
        basicRecord(recordLocator, eventIndex, rawType, timestamp), previousTotals);
  }

  /** 只接受结构化非负整数；写出时间和结果正文不参与工具计时。 */
  private static Optional<SourceToolObservation> toolObservation(JsonNode payload, int eventIndex) {
    return toolObservation(
        payload.path("call_id"),
        payload,
        "executor_reported",
        "codex:exec_command_end#event[" + eventIndex + "]");
  }

  private static Optional<SourceToolObservation> innerCommandObservation(JsonNode payload) {
    JsonNode projected = payload.path(CodexInnerCommand.PROJECTED);
    if (!projected.isObject()) return Optional.empty();
    return toolObservation(
        payload.path("call_id"),
        projected,
        SourceToolObservation.INNER_COMMAND,
        "codex:item_completed#event[" + projected.path("ordinal").asInt() + "]");
  }

  private static Optional<SourceToolObservation> toolObservation(
      JsonNode id, JsonNode payload, String kind, String source) {
    if (!id.isTextual() || id.asText().isBlank()) return Optional.empty();
    Long duration = null;
    String issue = null;
    JsonNode value = payload.get("duration");
    if (value != null && !value.isNull()) {
      JsonNode secs = value.path("secs");
      JsonNode nanos = value.path("nanos");
      if (!secs.isIntegralNumber()
          || !secs.canConvertToLong()
          || secs.longValue() < 0
          || !nanos.isIntegralNumber()
          || !nanos.canConvertToInt()
          || nanos.intValue() < 0
          || nanos.intValue() >= 1_000_000_000) {
        issue = "invalid_duration";
      } else {
        try {
          duration =
              Math.addExact(Math.multiplyExact(secs.longValue(), 1_000_000_000L), nanos.intValue());
        } catch (ArithmeticException overflow) {
          issue = "duration_overflow";
        }
      }
    }
    JsonNode exit = payload.path("exit_code");
    Integer exitCode = exit.isIntegralNumber() && exit.canConvertToInt() ? exit.intValue() : null;
    if (!exit.isMissingNode() && !exit.isNull() && exitCode == null) issue = "invalid_exit_code";
    JsonNode process = payload.path("process_id");
    String processId = process.isTextual() || process.isIntegralNumber() ? process.asText() : null;
    JsonNode status = payload.path("status");
    return Optional.of(
        new SourceToolObservation(
            id.asText(),
            duration,
            exitCode,
            status.isTextual() ? status.asText() : null,
            processId,
            kind,
            source,
            issue));
  }

  private static SourceRecord mapResponseItem(
      String recordLocator,
      int eventIndex,
      JsonNode payload,
      String currentModel,
      boolean hasTokenUsage,
      String timestamp) {
    String payloadType = text(payload, "type");
    if ("function_call".equals(payloadType) || "custom_tool_call".equals(payloadType)) {
      Optional<String> callId = optionalText(text(payload, "call_id"));
      Optional<String> name = optionalText(text(payload, "name"));
      List<SourceToolCall> toolCalls =
          callId.isPresent() && name.isPresent()
              ? List.of(
                  new SourceToolCall(callId.get(), name.get(), toolInput(payload, payloadType)))
              : List.of();
      return new SourceRecord(
          recordLocator,
          eventIndex,
          "tool_use",
          callId,
          optionalText(currentModel),
          optionalText(timestamp),
          Optional.of(payloadType),
          SourceRecordUsage.empty(),
          toolCalls,
          Optional.empty(),
          name,
          Optional.empty());
    }
    if ("function_call_output".equals(payloadType)
        || "custom_tool_call_output".equals(payloadType)) {
      if (!payload.hasNonNull("output")) {
        var id = payload.path("call_id");
        return new SourceRecord(
            recordLocator,
            eventIndex,
            CodexToolOutputPresence.EVENT_TYPE,
            Optional.empty(),
            Optional.empty(),
            optionalText(timestamp),
            Optional.of(
                payload.has("output")
                    ? CodexToolOutputPresence.EXPLICIT_NULL
                    : CodexToolOutputPresence.OMITTED),
            SourceRecordUsage.empty(),
            List.of(),
            id.isTextual() ? optionalText(id.textValue()) : Optional.empty(),
            Optional.empty(),
            Optional.empty());
      }
      return new SourceRecord(
              recordLocator,
              eventIndex,
              "tool_result",
              Optional.empty(),
              optionalText(currentModel),
              optionalText(timestamp),
              Optional.of(payloadType),
              SourceRecordUsage.empty(),
              List.of(),
              optionalText(text(payload, "call_id")),
              Optional.empty(),
              extractCodexToolError(payload),
              SourceRecordRelation.empty(),
              toolResultText(payload.get("output")))
          .withToolObservation(innerCommandObservation(payload));
    }
    if ("message".equals(payloadType)) {
      String role = text(payload, "role");
      if ("user".equals(role) && CodexUserMessage.hasConversationalInput(payload)) {
        return new SourceRecord(
                recordLocator,
                eventIndex,
                "user",
                Optional.empty(),
                optionalText(currentModel),
                optionalText(timestamp),
                Optional.empty(),
                SourceRecordUsage.empty(),
                List.of(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                SourceRecordRelation.empty(),
                CodexUserMessage.conversationalText(payload))
            .withMessageRole(Optional.of(role));
      }
      if ("assistant".equals(role)) {
        return new SourceRecord(
                recordLocator,
                eventIndex,
                hasTokenUsage ? CodexConstants.EVENT_TYPE_RESPONSE_ITEM : "assistant",
                Optional.empty(),
                optionalText(currentModel),
                optionalText(timestamp),
                Optional.empty(),
                SourceRecordUsage.empty(),
                List.of(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                SourceRecordRelation.empty(),
                responseText(payload.get("content")))
            .withMessageRole(Optional.of(role));
      }
    }
    if ("reasoning".equals(payloadType) && !hasTokenUsage) {
      return new SourceRecord(
          recordLocator,
          eventIndex,
          "assistant",
          Optional.empty(),
          optionalText(currentModel),
          optionalText(timestamp),
          Optional.empty(),
          SourceRecordUsage.empty(),
          List.of(),
          Optional.empty(),
          Optional.empty(),
          Optional.empty());
    }
    return basicRecord(
        recordLocator, eventIndex, CodexConstants.EVENT_TYPE_RESPONSE_ITEM, timestamp);
  }

  private static SourceRecord sideContextRecord(SourceRecord record, String content) {
    int length = CodexSideContext.readingPrefixLength(content);
    var evidence =
        length > 0
            ? List.of(new SourceReadingEvidence("side_context_chars", Integer.toString(length)))
            : List.<SourceReadingEvidence>of();
    return new SourceRecord(
        record.locator(),
        record.eventIndex(),
        record.eventType(),
        record.callId(),
        record.model(),
        record.timestamp(),
        record.turnId(),
        record.usage(),
        record.toolCalls(),
        record.toolUseId(),
        record.toolName(),
        record.toolError(),
        record.relation(),
        content,
        Optional.empty(),
        Optional.empty(),
        SourceTiming.empty(),
        true,
        Optional.of("user"),
        Optional.empty(),
        evidence,
        List.of(),
        Optional.empty());
  }

  private static String toolInput(JsonNode payload, String payloadType) {
    JsonNode input = payload.get("function_call".equals(payloadType) ? "arguments" : "input");
    if (input == null || input.isNull()) {
      return "";
    }
    return input.isTextual() ? input.asText() : input.toString();
  }

  /** 工具结果保留完整结构值；文本原文不再编码，缺失与 null 不生成正文。 */
  private static String toolResultText(JsonNode output) {
    if (output == null || output.isNull()) return "";
    if (output.isTextual()) return output.asText();
    if (output.isArray() && !output.isEmpty()) {
      boolean textBlocks = true;
      for (JsonNode part : output) {
        String type = text(part, "type");
        if (!part.isObject()
            || part.size() != 2
            || !part.path("text").isTextual()
            || !("text".equals(type) || "input_text".equals(type) || "output_text".equals(type))) {
          textBlocks = false;
          break;
        }
      }
      if (textBlocks) return responseText(output);
    }
    return output.toString();
  }

  /** 提取文本块，保持源顺序和空白，不将非文本结构序列化为响应内容。 */
  static String responseText(JsonNode node) {
    if (node == null) {
      return "";
    }
    if (node.isTextual()) {
      return node.asText();
    }
    if (node.isArray()) {
      StringBuilder content = new StringBuilder();
      for (JsonNode part : node) {
        content.append(responseText(part));
      }
      return content.toString();
    }
    String type = text(node, "type");
    if (type.isEmpty()
        || "text".equals(type)
        || "input_text".equals(type)
        || "output_text".equals(type)) {
      JsonNode value = node.get("text");
      return value != null && value.isTextual() ? value.asText() : "";
    }
    return "";
  }

  private static SourceRecord basicRecord(
      String recordLocator, int eventIndex, String eventType, String timestamp) {
    return new SourceRecord(
        recordLocator,
        eventIndex,
        eventType,
        Optional.empty(),
        Optional.empty(),
        optionalText(timestamp),
        Optional.empty(),
        SourceRecordUsage.empty(),
        List.of(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  private static Optional<String> optionalText(String value) {
    return value == null || value.isBlank() ? Optional.empty() : Optional.of(value);
  }

  /**
   * 从 Codex function_call_output payload 提取工具错误信息。
   *
   * <p>先检查显式 {@code error} 字段，再通过 {@link ToolFailureClassifier} 对 {@code output} 内容进行文本启发式失败检测。
   *
   * @param payload response_item 的 payload 节点
   * @return 错误信息，非空表示工具执行失败
   */
  private static Optional<String> extractCodexToolError(JsonNode payload) {
    if (payload == null || !payload.isObject()) {
      return Optional.empty();
    }
    JsonNode error = payload.get("error");
    if (error != null && error.isTextual() && !error.asText().isBlank()) {
      return Optional.of(error.asText());
    }
    if (error != null && error.isObject()) {
      JsonNode message = error.get("message");
      if (message != null && message.isTextual() && !message.asText().isBlank()) {
        return Optional.of(message.asText());
      }
    }
    // 文本启发式：检查 output 内容是否包含运行时错误标记
    JsonNode output = payload.get("output");
    if (output != null) {
      String outputText = output.isTextual() ? output.asText() : output.toString();
      if (!outputText.isBlank() && ToolFailureClassifier.looksFailed(outputText, "")) {
        return Optional.of("text_heuristic_failure");
      }
    }
    return Optional.empty();
  }

  private static String text(JsonNode node, String fieldName) {
    if (node == null || !node.isObject()) {
      return "";
    }
    JsonNode child = node.get(fieldName);
    return child != null && child.isTextual() ? child.asText() : "";
  }

  private static void collectEventDiagnostics(
      CodexParseState state,
      JsonNode event,
      int eventIndex,
      String eventType,
      String locator,
      List<SourceDiagnostic> diagnostics) {
    state.locator = locator;
    if (eventType.equals(CodexConstants.EVENT_TYPE_UNKNOWN)) {
      diagnostics.add(
          new SourceDiagnostic(
              ParseSeverity.WARNING,
              ParseIssueType.NON_OBJECT_SKIPPED,
              "Event at index " + eventIndex + " missing 'type' field",
              eventIndex + 1,
              Optional.empty(),
              CodexConstants.DIAG_CODE_MISSING_TYPE,
              locator,
              OptionalInt.empty(),
              OptionalInt.empty(),
              OptionalInt.empty()));
    }

    if (eventType.equals(CodexConstants.EVENT_TYPE_SESSION_META) && state.sessionMeta == null) {
      state.sessionMeta = extractSessionMeta(event);
      return;
    }
    if (eventType.equals(CodexConstants.EVENT_TYPE_EVENT_MSG)) {
      updateTokenState(state, event);
      return;
    }
    if (eventType.equals(CodexConstants.EVENT_TYPE_RESPONSE_ITEM)) {
      updateToolState(state, event);
    }
  }

  private static void updateTokenState(CodexParseState state, JsonNode event) {
    if (!"token_count".equals(extractEventMsgType(event))) {
      return;
    }
    state.tokenCountEvents++;
    state.hasCumulativeTokenUsage = state.hasCumulativeTokenUsage || hasCumulativeUsage(event);
  }

  private static void updateToolState(CodexParseState state, JsonNode event) {
    String responseType = extractResponseType(event);
    if ("function_call".equals(responseType) || "custom_tool_call".equals(responseType)) {
      state.toolCallCount++;
    } else if ("function_call_output".equals(responseType)
        || "custom_tool_call_output".equals(responseType)) {
      state.toolOutputCount++;
    }
  }

  private static void collectCompletionDiagnostics(
      CodexParseState state, List<SourceDiagnostic> diagnostics) {
    appendToolOrphanDiagnostics(state, diagnostics);
    appendTokenDiagnostics(state, diagnostics);
    appendSubagentDiagnostics(state, diagnostics);
  }

  private static void appendToolOrphanDiagnostics(
      CodexParseState state, List<SourceDiagnostic> diagnostics) {
    if (state.toolCallCount > 0 && state.toolOutputCount == 0) {
      diagnostics.add(
          codexInfoDiagnostic(
              "Tool calls without matching outputs (orphan): " + state.toolCallCount + " calls",
              "TOOL_ORPHAN",
              state.locator));
    }
    if (state.toolOutputCount > 0 && state.toolCallCount == 0) {
      diagnostics.add(
          codexInfoDiagnostic(
              "Tool outputs without matching requests (orphan result): "
                  + state.toolOutputCount
                  + " outputs",
              "TOOL_ORPHAN_RESULT",
              state.locator));
    }
  }

  private static void appendTokenDiagnostics(
      CodexParseState state, List<SourceDiagnostic> diagnostics) {
    if (state.tokenCountEvents > 0 && !state.hasCumulativeTokenUsage) {
      diagnostics.add(
          codexInfoDiagnostic(
              "Token count events present but no cumulative usage data",
              "TOKEN_NO_CUMULATIVE",
              state.locator));
    }
  }

  private static void appendSubagentDiagnostics(
      CodexParseState state, List<SourceDiagnostic> diagnostics) {
    if (state.sessionMeta != null && CodexDiscovery.isSubagentMetaEvent(state.sessionMeta)) {
      diagnostics.add(
          codexInfoDiagnostic(
              "Session identified as subagent thread", "SUBAGENT_SESSION", state.locator));
    }
  }

  private static SourceDiagnostic codexInfoDiagnostic(String message, String code, String locator) {
    return new SourceDiagnostic(
        ParseSeverity.INFO,
        ParseIssueType.NON_OBJECT_SKIPPED,
        message,
        1,
        Optional.empty(),
        code,
        locator,
        OptionalInt.empty(),
        OptionalInt.empty(),
        OptionalInt.empty());
  }

  /**
   * 表示 CodexRecordMapping 数据。
   *
   * @param record 原始记录对象。
   * @param previousTotals 上一条累计 token 值。
   */
  private record CodexRecordMapping(
      /* 原始记录对象 */
      @NotNull SourceRecord record,
      /* 上一条累计 token 值 */
      @NotNull TokenTotals previousTotals) {
    public CodexRecordMapping {
      ValidationSupport.validateCanonicalConstructor(
          CodexRecordMapping.class, record, previousTotals);
    }
  }

  /**
   * 表示 spawn_agent 输出中的稳定归属字段。
   *
   * @param agentId Codex 子线程标识。
   * @param agentPath 子线程完整 agent 路径，用于 task_name 与同父线程的 metadata 精确配对。
   */
  private record SpawnAgentResult(
      /* Codex 子线程标识 */
      @NotNull String agentId,
      /* 子线程完整 agent 路径 */
      @NotNull String agentPath) {
    public SpawnAgentResult {
      ValidationSupport.validateCanonicalConstructor(SpawnAgentResult.class, agentId, agentPath);
    }
  }

  /**
   * 表示 TokenTotals 数据。
   *
   * @param freshInput 该字段在 API 响应中的业务值。
   * @param cacheRead cache read token 数量。
   * @param cacheWrite cache write token 数量。
   * @param output 该字段在 API 响应中的业务值。
   * @param rawTotal provider 原始 token 总数。
   */
  private record TokenTotals(
      /* 该字段在 API 响应中的业务值 */
      @PositiveOrZero long freshInput,
      /* 缓存读取令牌数量 */
      @PositiveOrZero long cacheRead,
      /* 缓存写入令牌数量 */
      @PositiveOrZero long cacheWrite,
      /* 该字段在 API 响应中的业务值 */
      @PositiveOrZero long output,
      /* provider 原始 token 总数 */
      @PositiveOrZero Long rawTotal) {
    private static TokenTotals zero() {
      return new TokenTotals(0, 0, 0, 0, 0L);
    }

    private boolean isZero() {
      return sameComponents(zero()) && (rawTotal == null || rawTotal == 0);
    }

    private boolean hasOnlyTotal(JsonNode usage) {
      return sameComponents(zero())
          && !CodexTokenProvenance.forUsage(usage, false).containsValue("provider_reported");
    }

    private SourceRecordUsage deltaSince(TokenTotals previous) {
      return new SourceRecordUsage(
          Math.max(0L, freshInput - previous.freshInput),
          Math.max(0L, cacheRead - previous.cacheRead),
          Math.max(0L, cacheWrite - previous.cacheWrite),
          Math.max(0L, output - previous.output),
          rawTotal != null && previous.rawTotal != null && rawTotal >= previous.rawTotal
              ? rawTotal - previous.rawTotal
              : null,
          Map.of());
    }

    private TokenTotals components() {
      return new TokenTotals(freshInput, cacheRead, cacheWrite, output, null);
    }

    private boolean sameComponents(TokenTotals other) {
      return freshInput == other.freshInput
          && cacheRead == other.cacheRead
          && cacheWrite == other.cacheWrite
          && output == other.output;
    }

    private boolean covers(TokenTotals other) {
      return freshInput >= other.freshInput
          && cacheRead >= other.cacheRead
          && cacheWrite >= other.cacheWrite
          && output >= other.output;
    }

    private TokenTotals plus(TokenTotals other) {
      return new TokenTotals(
          freshInput + other.freshInput,
          cacheRead + other.cacheRead,
          cacheWrite + other.cacheWrite,
          output + other.output,
          rawTotal != null && other.rawTotal != null && rawTotal <= Long.MAX_VALUE - other.rawTotal
              ? rawTotal + other.rawTotal
              : null);
    }

    private TokenTotals minus(TokenTotals other) {
      return new TokenTotals(
          freshInput - other.freshInput,
          cacheRead - other.cacheRead,
          cacheWrite - other.cacheWrite,
          output - other.output,
          null);
    }

    private boolean sameAs(TokenTotals previous) {
      return freshInput == previous.freshInput
          && cacheRead == previous.cacheRead
          && cacheWrite == previous.cacheWrite
          && output == previous.output
          && Objects.equals(rawTotal, previous.rawTotal);
    }
  }

  /** Codex 单文件解析期间累计的 provider 特有诊断状态。 */
  private static final class CodexParseState {
    private Map<String, String> sessionMeta;
    private int toolCallCount;
    private int toolOutputCount;
    private int tokenCountEvents;
    private boolean hasCumulativeTokenUsage;
    private String currentModel = "";
    private String locator;
    private final CancellationSignal cancellation;

    private CodexParseState(String locator, String initialModel, CancellationSignal cancellation) {
      this.locator = locator;
      this.currentModel = initialModel == null ? "" : initialModel;
      this.cancellation = cancellation;
    }
  }

  /**
   * 从 JSON 事件节点中提取 {@code type} 字段值。
   *
   * <p>当字段缺失或不是字符串时返回 {@link CodexConstants#EVENT_TYPE_UNKNOWN}。
   *
   * @param event JSON 事件节点
   * @return 非 null 的事件类型
   */
  private static String extractEventType(JsonNode event) {
    JsonNode typeNode = event.get("type");
    if (typeNode != null && typeNode.isTextual()) {
      return typeNode.asText();
    }
    return CodexConstants.EVENT_TYPE_UNKNOWN;
  }

  /**
   * 从 session_meta 事件中提取 payload 键值对。
   *
   * @param event session_meta 事件节点
   * @return payload 字段的扁平字符串映射，缺失时返回空 map
   */
  private static Map<String, String> extractSessionMeta(JsonNode event) {
    return Map.copyOf(CodexDiscovery.flattenPayloadFields(event));
  }

  /**
   * 从 event_msg 事件中提取内部 {@code payload.type} 字段。
   *
   * @param event event_msg 事件节点
   * @return 消息类型字符串，缺失时返回空字符串
   */
  private static String extractEventMsgType(JsonNode event) {
    JsonNode payload = event.get("payload");
    if (payload != null && payload.isObject()) {
      JsonNode msgType = payload.get("type");
      if (msgType != null && msgType.isTextual()) {
        return msgType.asText();
      }
    }
    return "";
  }

  /**
   * 从 response_item 事件中提取内部 {@code payload.type} 字段。
   *
   * @param event response_item 事件节点
   * @return 响应类型字符串，缺失时返回空字符串
   */
  private static String extractResponseType(JsonNode event) {
    JsonNode payload = event.get("payload");
    if (payload != null && payload.isObject()) {
      JsonNode type = payload.get("type");
      if (type != null && type.isTextual()) {
        return type.asText();
      }
    }
    return "";
  }

  /**
   * 检查 token_count 事件是否包含 cumulative usage 数据。
   *
   * <p>Codex 通过 {@code total_token_usage} 字段提供累计 token 用量。 检查 {@code
   * payload.info.total_token_usage} 或 {@code payload.total_token_usage}。
   *
   * @param event token_count 事件节点
   * @return 包含 cumulative usage 时返回 {@code true}
   */
  private static boolean hasCumulativeUsage(JsonNode event) {
    return cumulativeUsageNode(event) != null;
  }

  private static boolean hasLastTokenUsage(JsonNode event) {
    return lastTokenUsageNode(event) != null;
  }

  private static TokenTotals cumulativeTotals(JsonNode event) {
    JsonNode usage = cumulativeUsageNode(event);
    if (usage == null) {
      return TokenTotals.zero();
    }
    return usageTotals(usage, false);
  }

  private static TokenTotals usageTotals(JsonNode usage, boolean responseUsage) {
    return new TokenTotals(
        CodexTokenProvenance.freshInputAmount(usage, responseUsage),
        CodexTokenProvenance.component(usage, "cacheReadTokenPrecision"),
        CodexTokenProvenance.component(usage, "cacheWriteTokenPrecision"),
        CodexTokenProvenance.component(usage, "outputTokenPrecision"),
        CodexTokenProvenance.reportedTotal(usage));
  }

  private static JsonNode cumulativeUsageNode(JsonNode event) {
    JsonNode payload = event.get("payload");
    if (payload == null || !payload.isObject()) {
      return null;
    }
    // 检查 payload.info.total_token_usage
    JsonNode info = payload.get("info");
    if (info != null && info.isObject()) {
      JsonNode totalUsage = info.get("total_token_usage");
      if (totalUsage != null && totalUsage.isObject()) {
        return totalUsage;
      }
    }
    // 检查 payload.total_token_usage
    JsonNode directUsage = payload.get("total_token_usage");
    return directUsage != null && directUsage.isObject() ? directUsage : null;
  }

  private static JsonNode lastTokenUsageNode(JsonNode event) {
    JsonNode payload = event.get("payload");
    if (payload == null || !payload.isObject()) {
      return null;
    }
    JsonNode info = payload.get("info");
    if (info != null && info.isObject()) {
      JsonNode lastUsage = info.get("last_token_usage");
      if (lastUsage != null && lastUsage.isObject()) {
        return lastUsage;
      }
    }
    JsonNode directUsage = payload.get("last_token_usage");
    return directUsage != null && directUsage.isObject() ? directUsage : null;
  }
}
