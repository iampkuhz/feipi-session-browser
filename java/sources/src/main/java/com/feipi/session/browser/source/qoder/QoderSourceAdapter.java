package com.feipi.session.browser.source.qoder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.feipi.session.browser.domain.source.SourceRecord;
import com.feipi.session.browser.domain.source.SourceRecordUsage;
import com.feipi.session.browser.source.common.JsonCandidateMetadataReader;
import com.feipi.session.browser.source.common.JsonNodeReaders;
import com.feipi.session.browser.source.common.JsonNodeSpool;
import com.feipi.session.browser.source.common.JsonlReader;
import com.feipi.session.browser.source.common.JsonlReaderResult;
import com.feipi.session.browser.source.common.SourceInputs;
import com.feipi.session.browser.source.common.SourceTitleTexts;
import com.feipi.session.browser.source.json.JsonCandidateParser;
import com.feipi.session.browser.source.json.JsonRecordTypes;
import com.feipi.session.browser.source.json.JsonSourceRecordMapper;
import com.feipi.session.browser.source.qoder.QoderDiscovery.QoderDiscoveryResult;
import com.feipi.session.browser.source.qoder.QoderDiscovery.SourceKind;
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
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Qoder 源适配器实现。
 *
 * <p>实现 {@link SourceAdapter} SPI 接口，负责从 Qoder 本地数据目录 发现会话文件、生成文件指纹和解析 JSONL 会话内容。
 *
 * <p>Qoder 会话目录结构：
 *
 * <pre>{@code
 * {root}/
 *   projects/
 *     {project-dir}/
 *       {session-id}.jsonl
 *   cache/
 *     projects/
 *       {project-dir}/
 *         {session-id}.jsonl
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
 * <p><b>INTENTIONAL_DUPLICATION</b>：本类与 {@code ClaudeSourceAdapter}、{@code CodexSourceAdapter}
 * 存在结构性相似（语句级 STATEMENT_DUPLICATE），原因：三者分别实现 {@link SourceAdapter} SPI， 各 provider
 * 数据格式不同但适配逻辑结构一致（目录遍历、指纹计算、JSONL 解析、诊断构建）。 此重复是 SPI 适配器模式的固有特征，不宜提取公共基类以避免 provider 间耦合。
 */
public final class QoderSourceAdapter implements SourceAdapter {

  private static final Logger LOG = Logger.getLogger(QoderSourceAdapter.class.getName());
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String DIAG_CODE_UNKNOWN_PART_TYPE = "UNKNOWN_PART_TYPE";
  private static final int ESTIMATE_TEXT_CAP_BYTES = 32 * 1024;
  private static final String DEFAULT_QODER_MODEL = "Qwen-3.6-Plus";

  private final JsonlReader jsonlReader;
  private final BiPredicate<String, String> published;

  /** 使用默认 JSONL 读取器配置创建适配器。 */
  public QoderSourceAdapter() {
    this(new JsonlReader());
  }

  /**
   * 使用指定 JSONL 读取器创建适配器。
   *
   * @param jsonlReader JSONL 读取器实例，不得为 null
   */
  public QoderSourceAdapter(JsonlReader jsonlReader) {
    this(jsonlReader, (key, version) -> false);
  }

  private QoderSourceAdapter(JsonlReader reader, BiPredicate<String, String> published) {
    this.jsonlReader = Objects.requireNonNull(reader, "jsonlReader 不得为 null");
    this.published = published;
  }

  @Override
  public SourceAdapter forScan(BiPredicate<String, String> published) {
    return new QoderSourceAdapter(jsonlReader, published);
  }

  @Override
  public RecordKind classifyRecord(String type, String role, String messageRole) {
    return JsonRecordTypes.classify(sourceId(), type, role, messageRole);
  }

  @Override
  public SourceId sourceId() {
    return SourceId.QODER;
  }

  /** 单文件按实际布局选择原估算法；混合无计量布局保持 unknown，不推断临时路径。 */
  @Override
  public Map<String, String> singleFileMetadata(Path filePath) throws IOException {
    try (var events = new JsonNodeSpool()) {
      jsonlReader.readTo(filePath, events);
      events.seal();
      var estimationKind = estimationSourceKind(events);
      boolean real = hasRealUsage(events);
      if (!real && estimationKind.isEmpty()) {
        return Map.of();
      }
      SourceKind kind = estimationKind.orElse(SourceKind.PROJECTS);
      Map<String, String> metadata = new HashMap<>(tokenMetadata(events, kind));
      if (!real) {
        TokenEstimate estimate = estimateTokens(events, kind);
        metadata.put("freshInputTokens", Long.toString(estimate.freshInputTokens()));
        metadata.put("outputTokens", Long.toString(estimate.outputTokens()));
        metadata.put(
            "totalTokens", Long.toString(estimate.freshInputTokens() + estimate.outputTokens()));
      }
      return Map.copyOf(metadata);
    } catch (java.io.UncheckedIOException failure) {
      throw failure;
    }
  }

  /**
   * 从源根目录发现候选会话。
   *
   * <p>使用结构化发现结果和 canonical map 去重：cache 中的会话若映射到已发现的 projects UUID，则跳过。 session_key 和 project_key
   * 与 Python 主分支对齐。
   *
   * @param rootPath 源根目录路径
   * @return 有界确定性候选项流
   */
  @Override
  public BoundedStream<Candidate> discover(Path rootPath) {
    return discover(rootPath, PublishedInputs::empty);
  }

  @Override
  public BoundedStream<Candidate> discover(
      Path rootPath, java.util.function.Supplier<PublishedInputs> previous) {
    Objects.requireNonNull(rootPath, "rootPath 不得为 null");
    var last = previous.get();
    var prior = last.locations();

    QoderDiscoveryResult discoveryResult =
        QoderDiscovery.discover(rootPath, dir -> dir.getFileName().toString());
    var recovery = new HashMap<Path, List<Path>>();
    var projects = new HashMap<Path, String>();
    var inventory = new SourceInputs.Inventory();
    var cache = rootPath.resolve(QoderConstants.CACHE_PROJECTS_DIR);
    var ownership = new QoderOwnership(rootPath, discoveryResult.sessions(), last);
    List<Candidate> candidates = new ArrayList<>();
    for (var disc : ownership.selected()) {
      var claims = ownership.aliases(disc.path());
      var copies = ownership.copies(disc.path());
      try {
        String canonicalSessionId = disc.sessionId();
        String sessionKey = "qoder:" + canonicalSessionId;
        Path projectDir =
            disc.sourceKind() == SourceKind.CACHE
                ? cache.resolve(cache.relativize(disc.path()).getName(0))
                : null;
        var dependencies =
            QoderOwnership.dependencies(
                disc.path(),
                projectDir == null
                    ? List.of()
                    : recovery.computeIfAbsent(projectDir, QoderDiscovery::recoveryFiles),
                claims,
                copies);
        var inputs =
            inventory.capture(
                sourceId(),
                disc.path(),
                dependencies,
                Map.of("source", disc.sourceKind().name(), "project", disc.projectKey()));
        inputs = QoderOwnership.identify(inputs, disc.path());
        var unchanged = inputs.unchanged(sessionKey, published);
        if (unchanged.isPresent() && claims.keySet().stream().noneMatch(prior::containsKey)) {
          candidates.add(unchanged.get());
          continue;
        }
        SourceFingerprint fp = fingerprint(disc.path());
        if (fp.contentHash().isEmpty()) throw new IOException("Cannot fingerprint transcript");
        QoderCandidateMetadata discoveredMeta =
            inspectCandidateFile(disc.path(), canonicalSessionId, disc.sourceKind());
        String projectKey =
            meaningfulProject(
                discoveredMeta.cwd(),
                projectDir == null
                    ? disc.projectKey()
                    : projects.computeIfAbsent(projectDir, QoderDiscovery::cacheProjectKey));
        if (projectKey.isEmpty()) {
          projectKey = canonicalSessionId;
        }

        Map<String, String> meta = new HashMap<>();
        inputs.attach(meta);
        if (projectDir == null
            && (!claims.isEmpty()
                || ownership.hasExactCache(canonicalSessionId)
                || prior.containsKey(sessionKey))) {
          meta.put("requireProjectBody", "true");
        }
        if (projectDir != null)
          meta.put(
              "cacheProjectDepth",
              Integer.toString(projectDir.relativize(disc.path()).getNameCount()));
        meta.put("source_kind", disc.sourceKind().name().toLowerCase(Locale.ROOT));
        putIfNotEmpty(meta, "title", discoveredMeta.title());
        putIfNotEmpty(meta, "cwd", discoveredMeta.cwd());
        putIfNotEmpty(meta, "model", discoveredMeta.model());
        putIfNotEmpty(meta, "git_branch", discoveredMeta.gitBranch());
        putIfPositive(meta, "freshInputTokens", discoveredMeta.freshInputTokens());
        putIfPositive(meta, "outputTokens", discoveredMeta.outputTokens());
        putIfPositive(meta, "cacheReadTokens", discoveredMeta.cacheReadTokens());
        putIfPositive(meta, "cacheWriteTokens", discoveredMeta.cacheWriteTokens());
        putIfPositive(meta, "totalTokens", discoveredMeta.totalTokens());
        meta.putAll(discoveredMeta.tokenMetadata());
        Candidate candidate = new Candidate(fp, sessionKey, projectKey, meta, claims, copies);
        candidates.add(candidate);
      } catch (Exception e) {
        if (!copies.isEmpty() || !claims.isEmpty())
          throw new IllegalStateException("Qoder ownership unavailable", e);
        LOG.log(Level.FINE, "跳过无法处理的会话文件: " + disc.path(), e);
      }
    }

    Comparator<Candidate> bySessionKey = Comparator.comparing(Candidate::sessionKey);
    return BoundedStream.of(
        candidates, SourceConstants.MAX_CANDIDATES_PER_DISCOVERY, Optional.of(bySessionKey));
  }

  @Override
  public boolean confirmsMergedSessionMove(
      Path root, String sessionKey, Path previous, Path current, String previousVersion) {
    return QoderOwnership.moved(root, sessionKey, previous, current, previousVersion);
  }

  private QoderCandidateMetadata inspectCandidateFile(
      Path path, String canonicalSessionId, SourceKind sourceKind) {
    try {
      JsonlReaderResult result = jsonlReader.read(path);
      List<JsonNode> events = result.events();
      JsonCandidateMetadataReader.Metadata metadata =
          JsonCandidateMetadataReader.firstComplete(
              events,
              event -> isUserEvent(event) ? text(event, "cwd") : "",
              event -> isUserEvent(event) && !isMetaEvent(event),
              QoderSourceAdapter::firstMessageText,
              QoderSourceAdapter::extractModel,
              QoderSourceAdapter::extractGitBranch);
      String model = metadata.model();
      if (model.isEmpty()) {
        model = DEFAULT_QODER_MODEL;
      }
      TokenEstimate estimate = estimateTokens(events, sourceKind);
      return new QoderCandidateMetadata(
          metadata.cwd(),
          metadata.title(),
          model,
          metadata.gitBranch(),
          estimate.freshInputTokens(),
          0,
          0,
          estimate.outputTokens(),
          tokenMetadata(events, sourceKind));
    } catch (IOException e) {
      LOG.log(Level.FINEST, "读取 Qoder 候选元数据失败: " + path, e);
      return QoderCandidateMetadata.empty();
    }
  }

  private static boolean isUserEvent(JsonNode event) {
    return "user".equals(extractEventType(event));
  }

  private static String meaningfulProject(String cwd, String fallback) {
    if (cwd != null && !cwd.isBlank() && !".".equals(cwd) && !cwd.startsWith("./")) {
      return cwd;
    }
    return fallback == null ? "" : fallback;
  }

  private static void putIfNotEmpty(Map<String, String> meta, String key, String value) {
    if (value != null && !value.isBlank()) {
      meta.put(key, value);
    }
  }

  private static void putIfPositive(Map<String, String> meta, String key, long value) {
    if (value <= 0) {
      return;
    }
    meta.put(key, Long.toString(value));
  }

  private static String extractModel(JsonNode event) {
    String model = text(event, "model");
    if (!model.isEmpty()) {
      return model;
    }
    JsonNode message = JsonNodeReaders.objectChild(event, "message");
    model = text(message, "model");
    if (!model.isEmpty()) {
      return model;
    }
    JsonNode metadata = JsonNodeReaders.objectChild(event, "metadata");
    model = text(metadata, "model");
    if (!model.isEmpty()) {
      return model;
    }
    JsonNode content = message == null ? null : message.get("content");
    if (content != null && content.isArray()) {
      for (JsonNode item : content) {
        model = text(item, "model");
        if (!model.isEmpty()) {
          return model;
        }
      }
    }
    return "";
  }

  /** 已知 SourceKind 优先；只为原估算法构建内容视图，不改原始事件。 */
  private static TokenEstimate estimateTokens(List<JsonNode> events, SourceKind sourceKind) {
    if (hasRealUsage(events)
        || estimationSourceKind(events).filter(kind -> kind == sourceKind).isEmpty()) {
      return TokenEstimate.empty();
    }
    return sourceKind == SourceKind.CACHE
        ? estimateCacheTokens(events)
        : estimateProjectTokens(events);
  }

  private static JsonNode estimationEvent(JsonNode event) {
    ObjectNode copy = event.deepCopy();
    JsonNode content = estimationContent(event);
    if (content == null) {
      return copy;
    }
    ObjectNode message =
        copy.get("message") instanceof ObjectNode object ? object : copy.putObject("message");
    if (content.isTextual() && "assistant".equals(text(event, "type"))) {
      message.putArray("content").addObject().put("type", "text").put("text", content.textValue());
    } else {
      message.set("content", content.deepCopy());
    }
    return copy;
  }

  private static JsonNode estimationContent(JsonNode event) {
    for (JsonNode owner : List.of(event.path("message"), event, event.path("payload"))) {
      for (String field : List.of("content", "parts")) {
        JsonNode value = owner.get(field);
        if (value != null && !value.isNull()) {
          return value;
        }
      }
    }
    return null;
  }

  private static TokenEstimate estimateCacheTokens(List<JsonNode> events) {
    long inputTokens = 0;
    long outputTokens = 0;
    for (JsonNode sourceEvent : events) {
      JsonNode event = estimationEvent(sourceEvent);
      String role = text(event, "role");
      String text = messageText(event);
      if (text.isBlank()) {
        continue;
      }
      long tokens = countTokens(text);
      if ("user".equals(role)) {
        inputTokens += tokens;
      } else if ("assistant".equals(role)) {
        outputTokens += tokens;
      }
    }
    return new TokenEstimate(inputTokens, outputTokens);
  }

  private static TokenEstimate estimateProjectTokens(List<JsonNode> events) {
    if (hasRealUsage(events)) {
      return TokenEstimate.empty();
    }
    long visibleContextTokens = 0;
    long estimatedInput = 0;
    long estimatedOutput = 0;
    Set<String> seenAssistantKeys = new HashSet<>();
    for (JsonNode sourceEvent : events) {
      JsonNode event = estimationEvent(sourceEvent);
      EventText eventText = extractEventText(event);
      if (eventText.category().isEmpty() || eventText.text().isBlank()) {
        continue;
      }
      long tokens = countTokens(eventText.text());
      if (eventText.category().startsWith("assistant")) {
        String key = assistantKey(event);
        if (seenAssistantKeys.add(key)) {
          estimatedInput += visibleContextTokens;
        }
        estimatedOutput += tokens;
      }
      visibleContextTokens += tokens;
    }
    return new TokenEstimate(estimatedInput, estimatedOutput);
  }

  private static boolean hasRealUsage(List<JsonNode> events) {
    return events.stream()
        .filter(event -> "assistant".equals(extractEventType(event)))
        .map(JsonSourceRecordMapper::extractUsage)
        .anyMatch(SourceRecordUsage::hasMeasurement);
  }

  // 仅原估算法已支持的单一布局可估算；message 包装可读不代表已有计量依据。
  private static Optional<SourceKind> estimationSourceKind(List<JsonNode> events) {
    boolean cache = events.stream().anyMatch(QoderSourceAdapter::isCacheRoleEvent);
    boolean project =
        events.stream()
            .anyMatch(event -> List.of("user", "assistant").contains(text(event, "type")));
    return cache == project
        ? Optional.empty()
        : Optional.of(cache ? SourceKind.CACHE : SourceKind.PROJECTS);
  }

  private static Map<String, String> tokenMetadata(List<JsonNode> events, SourceKind sourceKind) {
    Map<String, String> metadata = new HashMap<>();
    String[] keys = {
      "freshInputTokenPrecision",
      "cacheReadTokenPrecision",
      "cacheWriteTokenPrecision",
      "outputTokenPrecision"
    };
    boolean real = hasRealUsage(events);
    if (!real) {
      if (estimationSourceKind(events).filter(kind -> kind == sourceKind).isEmpty()) {
        return Map.of();
      }
      metadata.put(keys[0], "estimated");
      metadata.put(keys[1], "unavailable");
      metadata.put(keys[2], "unavailable");
      metadata.put(keys[3], "estimated");
      metadata.put(
          "tokenEstimationMethod",
          sourceKind == SourceKind.CACHE ? "cache_transcript_v1" : "visible_context_v1");
      metadata.put("tokenContainsEstimated", "true");
      metadata.put("tokenContainsUnavailable", "true");
      return Map.copyOf(metadata);
    }
    List<SourceRecordUsage> snapshots = precisionSnapshots(events);
    for (String key : keys) {
      String precision = "";
      for (SourceRecordUsage snapshot : snapshots) {
        String next = snapshot.provenance().getOrDefault(key, "unavailable");
        if (next.equals("unavailable") || next.equals("mixed")) {
          metadata.put("tokenContainsUnavailable", "true");
        }
        precision = precision.isEmpty() || precision.equals(next) ? next : "mixed";
      }
      metadata.put(key, precision.isEmpty() ? "unknown" : precision);
    }
    return Map.copyOf(metadata);
  }

  /** 仅为精度构建响应视图；不更改源记录、数值或内容。边界与 Qoder 响应分片保持一致。 */
  private static List<SourceRecordUsage> precisionSnapshots(List<JsonNode> events) {
    List<SourceRecordUsage> snapshots = new ArrayList<>();
    SourceRecordUsage missing = SourceRecordUsage.empty();
    SourceRecord previous = null;
    for (int index = 0; index < events.size(); index++) {
      JsonNode event = events.get(index);
      String eventType = extractEventType(event);
      if (JsonRecordTypes.ignoredMetadata(eventType)) continue;
      if (!"assistant".equals(eventType)) {
        previous = null;
        continue;
      }
      SourceRecord record =
          JsonSourceRecordMapper.toSourceRecords("qoder-precision", index, event, eventType)
              .getFirst();
      boolean continues =
          previous != null
              && record.responseMessageId().filter(id -> !id.isBlank()).isPresent()
              && record.responseMessageId().equals(previous.responseMessageId())
              && record.metaContext() == previous.metaContext()
              && record.relation().equals(previous.relation());
      if (!continues) {
        snapshots.add(missing);
      }
      if (record.usage().hasMeasurement()) {
        snapshots.set(snapshots.size() - 1, record.usage());
      }
      previous = record;
      if (record.responseMessageId().isEmpty()
          || record
              .responseStopReason()
              .filter(reason -> Set.of("end_turn", "tool_use", "max_tokens").contains(reason))
              .isPresent()) {
        previous = null;
      }
    }
    return snapshots;
  }

  private static EventText extractEventText(JsonNode event) {
    String type = text(event, "type");
    JsonNode message = JsonNodeReaders.objectChild(event, "message");
    JsonNode content = message == null ? null : message.get("content");
    if ("user".equals(type)) {
      JsonNode isMeta = event.get("isMeta");
      if (isMeta != null && isMeta.isBoolean() && isMeta.asBoolean()) {
        return EventText.empty();
      }
      if (content != null && content.isTextual()) {
        return new EventText("user_prompt", content.asText());
      }
      if (content != null && content.isArray()) {
        StringBuilder textParts = new StringBuilder();
        StringBuilder toolResultParts = new StringBuilder();
        for (JsonNode item : content) {
          if (item == null || !item.isObject()) {
            continue;
          }
          if ("text".equals(text(item, "type"))) {
            String text = text(item, "text");
            if (!text.isBlank() && !text.contains("Caveat: The messages below were generated")) {
              appendLine(textParts, text);
            }
          } else if ("tool_result".equals(text(item, "type"))) {
            appendLine(toolResultParts, stringifyContent(item.get("content")));
          }
        }
        if (!textParts.isEmpty()) {
          return new EventText("user_prompt", textParts.toString());
        }
        if (!toolResultParts.isEmpty()) {
          return new EventText("tool_result", toolResultParts.toString());
        }
      }
    }
    if ("assistant".equals(type) && content != null && content.isArray()) {
      StringBuilder textParts = new StringBuilder();
      StringBuilder toolParts = new StringBuilder();
      for (JsonNode item : content) {
        if (item == null || !item.isObject()) {
          continue;
        }
        if ("text".equals(text(item, "type"))) {
          appendLine(textParts, text(item, "text"));
        } else if ("tool_use".equals(text(item, "type"))) {
          appendLine(toolParts, pythonStyleJson(item));
        }
      }
      if (!toolParts.isEmpty() && textParts.isEmpty()) {
        return new EventText("assistant_tool_call", toolParts.toString());
      }
      if (!textParts.isEmpty() || !toolParts.isEmpty()) {
        String combined =
            !textParts.isEmpty() && !toolParts.isEmpty()
                ? textParts + "\n" + toolParts
                : (!textParts.isEmpty() ? textParts.toString() : toolParts.toString());
        return new EventText("assistant_text", combined);
      }
    }
    return EventText.empty();
  }

  private static String assistantKey(JsonNode event) {
    JsonNode message = JsonNodeReaders.objectChild(event, "message");
    String id = text(message, "id");
    if (!id.isEmpty()) {
      return id;
    }
    id = text(event, "uuid");
    if (!id.isEmpty()) {
      return id;
    }
    id = text(event, "parentUuid");
    if (!id.isEmpty()) {
      return id;
    }
    id = text(event, "id");
    return id.isEmpty() ? "event:" + System.identityHashCode(event) : id;
  }

  private static String messageText(JsonNode event) {
    JsonNode message = JsonNodeReaders.objectChild(event, "message");
    JsonNode container = message == null ? event : message;
    String content = contentText(container.get("content"));
    return content.isBlank() ? contentText(container.get("parts")) : content;
  }

  private static String firstMessageText(JsonNode event) {
    String value = messageText(event).strip();
    if (value.isEmpty()) {
      value = text(event, "text").strip();
    }
    value = SourceTitleTexts.clean(value);
    if (value.length() > 120) {
      return value.substring(0, 120);
    }
    return value;
  }

  private static String extractGitBranch(JsonNode event) {
    String branch = text(event, "git_branch");
    if (!branch.isEmpty()) {
      return branch;
    }
    branch = text(event, "gitBranch");
    if (!branch.isEmpty()) {
      return branch;
    }
    JsonNode git = JsonNodeReaders.objectChild(event, "git");
    branch = text(git, "branch");
    if (!branch.isEmpty()) {
      return branch;
    }
    JsonNode metadata = JsonNodeReaders.objectChild(event, "metadata");
    branch = text(metadata, "git_branch");
    if (!branch.isEmpty()) {
      return branch;
    }
    return text(metadata, "gitBranch");
  }

  private static String contentText(JsonNode content) {
    if (content == null) {
      return "";
    }
    if (content.isTextual()) {
      return content.asText();
    }
    if (!content.isArray()) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    for (JsonNode item : content) {
      String text = "";
      if (item != null && item.isObject() && "text".equals(text(item, "type"))) {
        text = text(item, "text");
      } else if (item != null && item.isTextual()) {
        text = item.asText();
      }
      if (!text.isBlank()) {
        if (!sb.isEmpty()) {
          sb.append('\n');
        }
        sb.append(text);
      }
    }
    return sb.toString();
  }

  private static String stringifyContent(JsonNode content) {
    if (content == null || content.isNull()) {
      return "";
    }
    if (content.isTextual()) {
      return content.asText();
    }
    if (content.isArray()) {
      StringBuilder sb = new StringBuilder();
      for (JsonNode item : content) {
        appendLine(sb, stringifyContent(item));
      }
      return sb.toString();
    }
    if (content.isObject()) {
      if ("text".equals(text(content, "type"))) {
        return text(content, "text");
      }
      if (content.has("content")) {
        return stringifyContent(content.get("content"));
      }
    }
    return content.toString();
  }

  private static void appendLine(StringBuilder sb, String text) {
    if (text == null || text.isBlank()) {
      return;
    }
    if (!sb.isEmpty()) {
      sb.append('\n');
    }
    sb.append(text);
  }

  private static String pythonStyleJson(JsonNode node) {
    if (node == null || node.isNull()) {
      return "null";
    }
    if (node.isObject()) {
      StringBuilder sb = new StringBuilder("{");
      var fields = node.fields();
      boolean first = true;
      while (fields.hasNext()) {
        var field = fields.next();
        if (!first) {
          sb.append(", ");
        }
        first = false;
        sb.append(quoteJson(field.getKey())).append(": ").append(pythonStyleJson(field.getValue()));
      }
      return sb.append('}').toString();
    }
    if (node.isArray()) {
      StringBuilder sb = new StringBuilder("[");
      boolean first = true;
      for (JsonNode item : node) {
        if (!first) {
          sb.append(", ");
        }
        first = false;
        sb.append(pythonStyleJson(item));
      }
      return sb.append(']').toString();
    }
    if (node.isTextual()) {
      return quoteJson(node.asText());
    }
    return node.toString();
  }

  private static String quoteJson(String value) {
    try {
      return MAPPER.writeValueAsString(value);
    } catch (IOException e) {
      return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
  }

  private static long countTokens(String text) {
    if (text == null || text.isBlank()) {
      return 0;
    }
    String capped = capText(text);
    return Math.max(1L, (long) (capped.getBytes(StandardCharsets.UTF_8).length / 3.5));
  }

  private static String capText(String text) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    if (bytes.length <= ESTIMATE_TEXT_CAP_BYTES) {
      return text;
    }
    double averageBytes = (double) bytes.length / Math.max(1, text.length());
    int safeChars = Math.max(1, (int) (ESTIMATE_TEXT_CAP_BYTES / averageBytes));
    String capped = text.substring(0, Math.min(text.length(), safeChars));
    while (capped.getBytes(StandardCharsets.UTF_8).length > ESTIMATE_TEXT_CAP_BYTES
        && !capped.isEmpty()) {
      capped = capped.substring(0, Math.max(0, capped.length() - 100));
    }
    return capped;
  }

  private static String text(JsonNode node, String fieldName) {
    if (node == null) {
      return "";
    }
    if (!node.isObject()) {
      return "";
    }
    JsonNode child = node.get(fieldName);
    if (child == null || !child.isTextual()) {
      return "";
    }
    return child.textValue();
  }

  /**
   * 表示 QoderCandidateMetadata 数据。
   *
   * @param cwd 工作目录。
   * @param title 会话标题。
   * @param model 模型名称。
   * @param gitBranch Git branch 名称。
   * @param freshInputTokens fresh input token 数量。
   * @param cacheReadTokens cache read token 数量。
   * @param cacheWriteTokens cache write token 数量。
   * @param outputTokens output token 数量。
   * @param tokenMetadata 四段 token 计量来源。
   */
  private record QoderCandidateMetadata(
      @NotNull String cwd,
      @NotNull String title,
      @NotNull String model,
      @NotNull String gitBranch,
      @PositiveOrZero long freshInputTokens,
      @PositiveOrZero long cacheReadTokens,
      @PositiveOrZero long cacheWriteTokens,
      @PositiveOrZero long outputTokens,
      Map<String, String> tokenMetadata) {
    private static QoderCandidateMetadata empty() {
      return new QoderCandidateMetadata("", "", "", "", 0, 0, 0, 0, Map.of());
    }

    private long totalTokens() {
      return freshInputTokens + cacheReadTokens + cacheWriteTokens + outputTokens;
    }
  }

  /**
   * 表示 TokenEstimate 数据。
   *
   * @param freshInputTokens fresh input token 数量。
   * @param outputTokens output token 数量。
   */
  private record TokenEstimate(
      @PositiveOrZero long freshInputTokens, @PositiveOrZero long outputTokens) {
    private static TokenEstimate empty() {
      return new TokenEstimate(0, 0);
    }
  }

  /**
   * 表示 EventText 数据。
   *
   * @param category 分类值。
   * @param text 文本内容。
   */
  private record EventText(@NotNull String category, @NotNull String text) {
    private static EventText empty() {
      return new EventText("", "");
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
      long size = Files.size(filePath);
      long lastModified = Files.getLastModifiedTime(filePath).toMillis();
      String hash = SourcePathOps.computeSha256(filePath);
      return new SourceFingerprint(
          filePath.toAbsolutePath().toString(),
          SourceId.QODER,
          size,
          lastModified,
          Optional.of(hash),
          Optional.of(SourceConstants.DEFAULT_HASH_ALGORITHM));
    } catch (IOException e) {
      // 文件不存在或无法访问，返回零值指纹
      LOG.log(Level.FINE, "无法生成文件指纹: " + filePath, e);
      return new SourceFingerprint(
          filePath.toAbsolutePath().toString(),
          SourceId.QODER,
          0,
          0,
          Optional.empty(),
          Optional.empty());
    }
  }

  /**
   * 解析指定候选项的会话数据。
   *
   * <p>使用 {@link JsonlReader} 解析 JSONL 文件，将每个 JSON 事件转为源中性 {@link SourceRecord}。
   *
   * <p>Qoder 特有的 schema 变体处理：
   *
   * <ul>
   *   <li>主格式事件使用 {@code type} 字段标识事件类型（如 {@code user}、{@code assistant}）。
   *   <li>Cache 格式事件使用 {@code role} 字段代替 {@code type}，产生 {@code CACHE_FORMAT_ROLE} 诊断信息。
   *   <li>缺少 {@code type} 和 {@code role} 字段的事件产生 {@code UNKNOWN_BLOCK_TYPE} 诊断警告， 但不会丢失整个 session。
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
    return SourceInputs.parse(
        candidate,
        () -> {
          Path path = Path.of(candidate.fingerprint().locator());
          int depth = Integer.parseInt(candidate.metadata().getOrDefault("cacheProjectDepth", "0"));
          Path project = path;
          for (int i = 0; i < depth; i++) project = project.getParent();
          return SourceInputs.capture(
              sourceId(),
              path,
              QoderOwnership.dependencies(
                  path,
                  depth == 0 ? List.of() : QoderDiscovery.recoveryFiles(project),
                  candidate.aliases(),
                  candidate.copies()),
              Map.of());
        },
        () -> {
          try {
            if (!QoderOwnership.identical(
                Path.of(candidate.fingerprint().locator()), candidate.copies())) {
              return new SourceResult.Fatal(
                  List.of(), "同一 Qoder 会话有多份不同正文", "QODER_SESSION_CONFLICT");
            }
          } catch (IOException error) {
            return SourceResult.Fatal.ioFailure("QODER_COPY_READ_FAILED", error);
          }
          var result =
              JsonCandidateParser.parse(
                  candidate,
                  cancellation,
                  jsonlReader,
                  QoderSourceAdapter::extractEventType,
                  QoderSourceAdapter::collectEventDiagnostics,
                  (diagnostics, eventCount) -> {});
          // 空文件或仅含未知事件的项目不能替换有效缓存。
          if (candidate.metadata().containsKey("requireProjectBody")
              && result instanceof SourceResult.Success success
              && success.records().stream()
                  .allMatch(
                      record -> QoderConstants.EVENT_TYPE_UNKNOWN.equals(record.eventType()))) {
            try (success) {
              return new SourceResult.RetryableIncomplete(List.of(), "Qoder project not ready");
            } catch (IOException failure) {
              return SourceResult.Fatal.ioFailure("SOURCE_RESOURCE_CLOSE_FAILED", failure);
            }
          }
          return result;
        });
  }

  private static void collectEventDiagnostics(
      JsonNode event,
      int eventIndex,
      String eventType,
      String locator,
      List<SourceDiagnostic> diagnostics) {
    if (isCacheRoleEvent(event)) {
      diagnostics.add(
          qoderDiagnostic(
              ParseSeverity.INFO,
              "Event at index " + eventIndex + " uses cache format with 'role' field: " + eventType,
              eventIndex,
              QoderConstants.DIAG_CODE_CACHE_FORMAT,
              locator));
    } else if (eventType.equals(QoderConstants.EVENT_TYPE_UNKNOWN)) {
      diagnostics.add(
          qoderDiagnostic(
              ParseSeverity.WARNING,
              "Event at index " + eventIndex + " missing 'type' field",
              eventIndex,
              QoderConstants.DIAG_CODE_MISSING_TYPE,
              locator));
    }
    addUnknownPartDiagnostics(event, diagnostics, locator, eventIndex);
  }

  private static SourceDiagnostic qoderDiagnostic(
      ParseSeverity severity, String message, int eventIndex, String code, String locator) {
    return new SourceDiagnostic(
        severity,
        ParseIssueType.NON_OBJECT_SKIPPED,
        message,
        eventIndex + 1,
        Optional.empty(),
        code,
        locator,
        OptionalInt.empty(),
        OptionalInt.empty(),
        OptionalInt.empty());
  }

  /**
   * 从 JSON 事件节点中提取 {@code type} 字段值。
   *
   * <p>当字段缺失或不是字符串时返回 {@link QoderConstants#EVENT_TYPE_UNKNOWN}。
   *
   * @param event JSON 事件节点
   * @return 非 null 的事件类型
   */
  private static String extractEventType(JsonNode event) {
    String type =
        JsonRecordTypes.qoderType(
            text(event, "type"), text(event, "role"), text(event.path("message"), "role"));
    return "user".equals(type) && isMetaEvent(event) ? "meta" : type;
  }

  private static boolean isMetaEvent(JsonNode event) {
    JsonNode isMeta = event.get("isMeta");
    return isMeta != null && isMeta.isBoolean() && isMeta.asBoolean();
  }

  /**
   * 检查 JSON 事件节点是否包含 {@code role} 字段。
   *
   * <p>Qoder cache 格式使用 {@code role} 字段代替 {@code type} 字段标识事件类型。
   *
   * @param event JSON 事件节点
   * @return 包含 {@code role} 字段且为字符串时返回 {@code true}
   */
  private static boolean hasRoleField(JsonNode event) {
    JsonNode roleNode = event.get("role");
    return roleNode != null && roleNode.isTextual();
  }

  private static boolean isCacheRoleEvent(JsonNode event) {
    JsonNode typeNode = event.get("type");
    return (typeNode == null || !typeNode.isTextual() || typeNode.asText().isEmpty())
        && hasRoleField(event);
  }

  private static void addUnknownPartDiagnostics(
      JsonNode event, List<SourceDiagnostic> diagnostics, String locator, int eventIndex) {
    JsonNode parts = event.get("parts");
    if (parts == null || !parts.isArray()) {
      return;
    }
    for (JsonNode part : parts) {
      JsonNode typeNode = part.get("type");
      if (typeNode == null || !typeNode.isTextual() || !isKnownPartType(typeNode.asText())) {
        diagnostics.add(
            new SourceDiagnostic(
                ParseSeverity.WARNING,
                ParseIssueType.NON_OBJECT_SKIPPED,
                "Event at index " + eventIndex + " contains unknown part type",
                eventIndex + 1,
                Optional.empty(),
                DIAG_CODE_UNKNOWN_PART_TYPE,
                locator,
                OptionalInt.empty(),
                OptionalInt.empty(),
                OptionalInt.empty()));
      }
    }
  }

  private static boolean isKnownPartType(String partType) {
    return switch (partType) {
      case "text", "tool_use", "tool_result", "image", "file", "reasoning" -> true;
      default -> false;
    };
  }
}
