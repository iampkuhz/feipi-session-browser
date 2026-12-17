package com.feipi.session.browser.source.codex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.feipi.session.browser.source.codex.db.ThreadsDbReader;
import com.feipi.session.browser.source.common.JsonNodeReaders;
import com.feipi.session.browser.source.common.JsonlObjectReader;
import com.feipi.session.browser.source.spi.SourcePathOps;
import com.feipi.session.browser.validation.ValidationSupport;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Codex 会话发现逻辑。
 *
 * <p>从 {@code state_5.sqlite} threads 表和 {@code session_index.jsonl} 驱动发现。 排除 subagent
 * thread，rollout 文件仅作为定位/解析来源。
 *
 * <p>发现策略与 Python master 对齐：
 *
 * <ol>
 *   <li>读 threads.db → 过滤 subagent → 得到 top-level threads 列表
 *   <li>读 session_index.jsonl → 补充 threads.db 中没有的条目
 *   <li>对每个 top-level session，定位 rollout 文件
 * </ol>
 *
 * <p>该类是不可变的，线程安全。
 */
public final class CodexDiscovery {

  private static final Logger LOG = Logger.getLogger(CodexDiscovery.class.getName());

  private CodexDiscovery() {
    // 工具类，禁止实例化
  }

  /**
   * 从根目录发现所有 Codex 顶层会话候选路径。
   *
   * <p>使用 threads.db + session_index.jsonl 驱动，排除 subagent thread。 返回的每个路径都对应一个顶层会话的 rollout
   * 文件（可能不存在）。
   *
   * @param rootPath 源根目录路径
   * @return 按 sessionId 排序的会话发现结果列表
   */
  public static List<CodexSessionDiscovery> discoverSessionsWithMetadata(Path rootPath) {
    if (rootPath == null) return List.of();
    return discoverSessionsWithMetadata(
        rootPath, CodexDiscovery::isSubagentRolloutFile, new RolloutFiles(rootPath, ignored -> ""));
  }

  static List<CodexSessionDiscovery> discoverSessionsWithMetadata(
      Path rootPath, java.util.function.Predicate<Path> subagent, RolloutFiles rollouts) {
    if (rootPath == null || !Files.isDirectory(rootPath)) {
      return List.of();
    }

    // 第一步：读 threads.db
    Path threadsDbPath = rootPath.resolve(CodexConstants.THREADS_DB);
    var threadsResult = ThreadsDbReader.readThreadsWithDiagnostics(threadsDbPath);
    if (threadsResult.diagnostic().isPresent()) {
      var diagnostic = threadsResult.diagnostic().orElseThrow();
      throw new IllegalStateException(
          "Codex threads DB 发现失败 (" + diagnostic.code() + "): " + diagnostic.message());
    }
    List<Map<String, String>> allThreads = threadsResult.threads();

    // 第二步：过滤 subagent threads，保留顶层
    Map<String, Map<String, String>> topLevelThreads = new LinkedHashMap<>();
    Set<String> excludedThreadIds = new LinkedHashSet<>();
    for (Map<String, String> thread : allThreads) {
      String id = thread.getOrDefault("id", "");
      if (id.isEmpty()) {
        continue;
      }
      if (!isSubagentThread(thread)) {
        topLevelThreads.put(id, thread);
      } else {
        excludedThreadIds.add(id);
      }
    }

    // 第三步：读取会话索引，补充缺失条目
    Map<String, Map<String, String>> indexEntries = readSessionIndex(rootPath);
    Set<String> allSessionIds = new LinkedHashSet<>(topLevelThreads.keySet());
    for (String id : indexEntries.keySet()) {
      if (excludedThreadIds.contains(id)) {
        continue;
      }
      if (!topLevelThreads.containsKey(id)) {
        allSessionIds.add(id);
      }
    }

    // 只接受本轮来源实际枚举的路径。旧库可能保留归档前的位置，或指向源根之外。
    List<CodexSessionDiscovery> results = new ArrayList<>();
    for (String sessionId : allSessionIds) {
      Map<String, String> threadInfo = topLevelThreads.get(sessionId);
      Map<String, String> indexEntry = indexEntries.get(sessionId);
      String path = threadInfo == null ? "" : threadInfo.getOrDefault("rollout_path", "");
      Path rolloutFile = rollouts.locate(sessionId, path);
      boolean hasFile = rollouts.files().contains(rolloutFile);
      // threads 条目可能早于归属更正，已明确标记为子会话的正文不能再次成为顶层。
      if (hasFile && subagent.test(rolloutFile)) continue;
      results.add(
          new CodexSessionDiscovery(sessionId, threadInfo, indexEntry, rolloutFile, hasFile));
    }

    // 按 sessionId 排序，保证确定性
    results.sort(Comparator.comparing(CodexSessionDiscovery::sessionId));
    return List.copyOf(results);
  }

  /**
   * 从根目录发现所有 Codex 顶层会话候选路径（简化 API）。
   *
   * @param rootPath 源根目录路径
   * @return 按 sessionId 排序的 rollout 文件路径列表
   */
  public static List<Path> discoverSessions(Path rootPath) {
    return discoverSessionsWithMetadata(rootPath).stream()
        .map(CodexSessionDiscovery::rolloutPath)
        .toList();
  }

  /**
   * 判断 thread 信息是否表示 subagent。
   *
   * <p>与 Python {@code is_codex_subagent_thread_info} 对齐：
   *
   * <ul>
   *   <li>{@code thread_source} 为 "subagent"
   *   <li>{@code parent_thread_id} 非空
   *   <li>{@code source.subagent.thread_spawn.parent_thread_id} 非空
   * </ul>
   */
  static boolean isSubagentThread(Map<String, String> threadInfo) {
    if (threadInfo == null) {
      return false;
    }

    String threadSource = threadInfo.getOrDefault("thread_source", "").trim();
    if ("subagent".equalsIgnoreCase(threadSource)) {
      return true;
    }

    String parentId = threadInfo.getOrDefault("parent_thread_id", "").trim();
    if (!parentId.isEmpty()) {
      return true;
    }

    // 检查嵌套 source.subagent.thread_spawn.parent_thread_id
    return hasNestedSubagentParent(threadInfo.get("source"), "source 字段解析失败");
  }

  private static boolean hasNestedSubagentParent(String sourceJson, String parseErrorMessage) {
    if (sourceJson == null || sourceJson.isEmpty()) {
      return false;
    }
    try {
      ObjectMapper mapper = new ObjectMapper();
      JsonNode sourceNode = mapper.readTree(sourceJson);
      if (!sourceNode.isObject()) {
        return false;
      }
      JsonNode subagent = sourceNode.get("subagent");
      if (subagent == null || !subagent.isObject()) {
        return false;
      }
      JsonNode spawn = subagent.get("thread_spawn");
      if (spawn == null || !spawn.isObject()) {
        return false;
      }
      JsonNode spawnParent = spawn.get("parent_thread_id");
      return spawnParent != null
          && spawnParent.isTextual()
          && !spawnParent.asText().trim().isEmpty();
    } catch (IOException e) {
      LOG.log(Level.FINEST, parseErrorMessage, e);
      return false;
    }
  }

  /** 读取会话索引文件。 */
  private static Map<String, Map<String, String>> readSessionIndex(Path rootPath) {
    Path indexPath = rootPath.resolve(CodexConstants.SESSION_INDEX_FILE);
    if (!Files.isRegularFile(indexPath)) {
      return Map.of();
    }

    Map<String, Map<String, String>> entries = new LinkedHashMap<>();
    for (JsonNode node :
        JsonlObjectReader.readObjects(
            indexPath, LOG, "跳过无法解析的 session_index.jsonl 行", "读取 session_index.jsonl 失败: ")) {
      String id = JsonNodeReaders.textOrEmpty(node, "id");
      if (id.isEmpty()) {
        continue;
      }
      Map<String, String> entry = new LinkedHashMap<>();
      entry.put("id", id);
      entry.put("thread_name", JsonNodeReaders.textOrEmpty(node, "thread_name"));
      entry.put("updated_at", JsonNodeReaders.textOrEmpty(node, "updated_at"));
      for (String field : List.of("model", "created_at", "cwd", "git_branch")) {
        String value = JsonNodeReaders.textOrEmpty(node, field);
        if (!value.isEmpty()) {
          entry.put(field, value);
        }
      }
      entries.put(id, entry);
    }

    return entries;
  }

  private static Path missingRollout(Path rootPath, String sessionId) {
    Path sessionsDir = rootPath.resolve(CodexConstants.SESSIONS_DIR);
    // 文件不存在：返回明确的缺失标记，不把 glob 或 sessionId 解释成文件路径。
    String missingFilename =
        "missing-rollout-"
            + UUID.nameUUIDFromBytes(sessionId.getBytes(StandardCharsets.UTF_8))
            + ".jsonl";
    if (Files.isDirectory(sessionsDir)) {
      return sessionsDir.resolve("0000/00/00").resolve(missingFilename);
    }
    return sessionsDir.resolve(missingFilename);
  }

  /** 顶层定位和子关系使用同一轮清单。日期树递归，归档只看直属文件，均不跟随链接。 */
  static final class RolloutFiles {
    final Path root;
    final Map<Path, Object> epochs = new LinkedHashMap<>();
    final Set<String> uncertain = new LinkedHashSet<>();
    private final Set<Path> paths = new LinkedHashSet<>();
    private final Map<String, Path> named = new LinkedHashMap<>();
    private final Set<Path> unnamed = new LinkedHashSet<>();
    private final java.util.function.Function<Path, String> identity;
    private boolean loaded;

    RolloutFiles(Path root, java.util.function.Function<Path, String> identity) {
      this.root = root.toAbsolutePath().normalize();
      this.identity = identity;
    }

    /** 以真实文件头定位。没有身份信息的旧文件才按受管路径或文件名回退。 */
    Path locate(String id, String stored) {
      files();
      Path known = named.get(id);
      if (known != null) return known;
      if (!stored.isEmpty()) {
        Path path = Path.of(stored).toAbsolutePath().normalize();
        if (unnamed.contains(path)) return path;
      }
      for (Path path : unnamed) {
        if (path.getFileName().toString().contains(id)) return path;
      }
      return missingRollout(root, id);
    }

    Set<Path> files() {
      if (!loaded) {
        try {
          collect(root.resolve(CodexConstants.SESSIONS_DIR), true);
          collect(root.resolve(CodexConstants.ARCHIVED_SESSION_DIR), false);
          for (Path path : paths) {
            String id = identity.apply(path);
            if (id.isBlank()) unnamed.add(path);
            else named.putIfAbsent(id, path);
          }
          loaded = true;
        } catch (IOException failure) {
          throw new java.io.UncheckedIOException(failure);
        }
      }
      return paths;
    }

    private void collect(Path dir, boolean recursive) throws IOException {
      if (Files.notExists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)
          || Files.isSymbolicLink(dir)) return;
      epochs.put(
          dir, Files.getAttribute(dir, "unix:ctime", java.nio.file.LinkOption.NOFOLLOW_LINKS));
      try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
        for (Path entry : stream) {
          if (SourcePathOps.isHidden(entry)) continue;
          var attrs =
              Files.readAttributes(
                  entry,
                  java.nio.file.attribute.BasicFileAttributes.class,
                  java.nio.file.LinkOption.NOFOLLOW_LINKS);
          String name = entry.getFileName().toString();
          if (recursive && attrs.isDirectory()) collect(entry, true);
          else if (name.endsWith(".jsonl")) {
            if (attrs.isRegularFile()) paths.add(entry);
            else if (name.startsWith("rollout-")) uncertain.add(name);
          }
        }
      }
    }
  }

  /**
   * 检查 rollout 文件的 session_meta 事件是否表示 subagent 会话。
   *
   * <p>与 Python {@code is_codex_subagent_session_file} 对齐：读取文件首行， 若为 {@code session_meta} 事件则委托
   * {@link #isSubagentMetaEvent} 判断。 文件不存在或解析失败时返回 {@code false}。
   *
   * @param rolloutFile rollout 文件路径
   * @return 识别为 subagent 时返回 {@code true}
   */
  static boolean isSubagentRolloutFile(Path rolloutFile) {
    if (rolloutFile == null || !Files.isRegularFile(rolloutFile)) {
      return false;
    }
    Map<String, String> meta = readFirstEventAsMap(rolloutFile);
    if (meta == null || !"session_meta".equals(meta.get("type"))) {
      return false;
    }
    return isSubagentMetaEvent(meta);
  }

  /**
   * 判断 session_meta 事件字段是否表示 subagent。
   *
   * <p>检测条件与 Python {@code is_codex_subagent_session_meta} 对齐：
   *
   * <ul>
   *   <li>{@code thread_source} 为 "subagent"
   *   <li>{@code parent_thread_id} 非空
   *   <li>{@code source.subagent.thread_spawn.parent_thread_id} 非空
   * </ul>
   */
  static boolean isSubagentMetaEvent(Map<String, String> meta) {
    if (meta == null) {
      return false;
    }
    String threadSource = meta.getOrDefault("thread_source", "");
    if ("subagent".equalsIgnoreCase(threadSource.trim())) {
      return true;
    }
    String parentId = meta.getOrDefault("parent_thread_id", "").trim();
    if (!parentId.isEmpty()) {
      return true;
    }
    return hasNestedSubagentParent(meta.get("source"), "session_meta.source 解析失败");
  }

  /**
   * 将 JSON 节点的 payload 字段扁平化为字符串映射。
   *
   * <p>对 {@code payload} 内的文本、数字、布尔值字段做扁平化处理， 嵌套结构序列化为 JSON 字符串保留。 供 {@link
   * CodexSourceAdapter#extractSessionMeta} 等方法复用，避免重复实现。
   *
   * @param event JSON 事件节点
   * @return payload 字段映射；payload 不存在时返回空 map
   */
  static Map<String, String> flattenPayloadFields(JsonNode event) {
    Map<String, String> result = new LinkedHashMap<>();
    JsonNode payload = event.get("payload");
    if (payload == null || !payload.isObject()) {
      return result;
    }
    var fields = payload.fields();
    while (fields.hasNext()) {
      var entry = fields.next();
      JsonNode value = entry.getValue();
      if (value.isTextual()) {
        result.put(entry.getKey(), value.asText());
      } else if (value.isNumber()) {
        result.put(entry.getKey(), String.valueOf(value.asLong()));
      } else if (value.isBoolean()) {
        result.put(entry.getKey(), String.valueOf(value.asBoolean()));
      } else if (value.isObject() || value.isArray()) {
        result.put(entry.getKey(), value.toString());
      }
    }
    return result;
  }

  /**
   * 读取 JSONL 文件的首个非空物理行，解析为扁平字符串映射。
   *
   * <p>委托 {@link #flattenPayloadFields} 做 payload 扁平化。
   *
   * @param filePath JSONL 文件路径
   * @return 事件字段映射；文件为空或解析失败时返回 null
   */
  private static Map<String, String> readFirstEventAsMap(Path filePath) {
    try {
      String line = readMetadataLine(filePath);
      if (line == null) {
        return null;
      }
      ObjectMapper mapper = new ObjectMapper();
      JsonNode event = mapper.readTree(line.trim());
      if (!event.isObject()) {
        return null;
      }
      Map<String, String> result = flattenPayloadFields(event);
      // 顶层 type 字段
      JsonNode typeNode = event.get("type");
      if (typeNode != null && typeNode.isTextual()) {
        result.put("type", typeNode.asText());
      }
      return result;
    } catch (IOException e) {
      LOG.log(Level.FINE, "读取 rollout 文件首行失败: " + filePath, e);
      return null;
    }
  }

  /** 按物理行隔离编码验证，读取首个非空行，不对后续正文解码。 */
  static String readMetadataLine(Path path) throws IOException {
    // UTF-8 最多四字节一字符，独立限制原始字节和解码后的长度。
    try (var input =
            new BufferedInputStream(
                Files.newInputStream(path, java.nio.file.LinkOption.NOFOLLOW_LINKS), 256);
        var line = new ByteArrayOutputStream()) {
      for (int i = 0; i < 4 * 65536; i++) {
        int next = input.read();
        if (next == -1 || next == '\n' || next == '\r') {
          String value =
              StandardCharsets.UTF_8
                  .newDecoder()
                  .decode(ByteBuffer.wrap(line.toByteArray()))
                  .toString();
          if (!value.isBlank()) return value.length() < 65536 ? value : null;
          if (next == -1) return null;
          line.reset();
        } else {
          line.write(next);
        }
      }
      return null;
    }
  }

  /**
   * Codex 会话发现结果，包含 threads.db 元数据和 rollout 文件信息。
   *
   * @param sessionId 会话 UUID
   * @param threadInfo threads.db 中的线程信息，不存在时为 null
   * @param indexEntry session_index.jsonl 中的条目，不存在时为 null
   * @param rolloutPath rollout 文件路径（可能不存在）
   * @param hasFile rollout 文件是否实际存在
   */
  public record CodexSessionDiscovery(
      /* 会话唯一标识 */
      @NotBlank String sessionId,
      /* threads.db 中的线程信息，不存在时为 null */
      Map<String, String> threadInfo,
      /* session_index.jsonl 中的条目，不存在时为 null */
      Map<String, String> indexEntry,
      /* rollout 文件路径（可能不存在） */
      @NotNull Path rolloutPath,
      /* rollout 文件是否实际存在 */
      boolean hasFile) {
    /** 校验 Codex 会话发现结果参数。 */
    public CodexSessionDiscovery {
      ValidationSupport.validateCanonicalConstructor(
          CodexSessionDiscovery.class, sessionId, threadInfo, indexEntry, rolloutPath, hasFile);
    }
  }
}
