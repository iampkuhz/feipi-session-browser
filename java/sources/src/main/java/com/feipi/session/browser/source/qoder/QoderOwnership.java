package com.feipi.session.browser.source.qoder;

import com.feipi.session.browser.source.qoder.QoderDiscovery.QoderDiscoveredSession;
import com.feipi.session.browser.source.qoder.QoderDiscovery.SourceKind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/** 同源全体文件先按身份确定主件，再允许按输入版本跳过。目录顺序不能决定冲突账本。 */
final class QoderOwnership {
  private final Map<String, QoderDiscoveredSession> projects = new LinkedHashMap<>();
  private final Map<String, QoderDiscoveredSession> caches = new LinkedHashMap<>();
  private final TreeSet<String> uuids = new TreeSet<>();
  private final Map<Path, List<Path>> copies = new HashMap<>();
  private final Map<Path, Map<String, Path>> aliases = new HashMap<>();

  QoderOwnership(Path root, List<QoderDiscoveredSession> files, Map<String, Path> prior) {
    for (var file : files) {
      String id = file.sessionId().toLowerCase(Locale.ROOT);
      boolean project = file.sourceKind() == SourceKind.PROJECTS;
      if (project && QoderDiscovery.UUID_PATTERN.matcher(id).matches()) uuids.add(id);
      var first = (project ? projects : caches).putIfAbsent(id, file);
      if (first != null)
        copies.computeIfAbsent(first.path(), ignored -> new ArrayList<>()).add(file.path());
    }
    for (var file : files) {
      String id = file.sessionId().toLowerCase(Locale.ROOT);
      var owner = owner(id);
      if (owner == null) owner = caches.get(id);
      if (!owner.sessionId().equals(file.sessionId())) {
        claim(owner, "qoder:" + file.sessionId(), file.path());
      }
    }
    Path projectRoot = root.toAbsolutePath().normalize().resolve(QoderConstants.PROJECTS_DIR);
    var missing = new TreeSet<String>();
    for (var item : prior.entrySet()) {
      var previous = item.getValue();
      String key = item.getKey();
      if (!key.startsWith("qoder:")) continue;
      String id = key.substring("qoder:".length());
      String normalized = id.toLowerCase(Locale.ROOT);
      if (previous.startsWith(projectRoot)
          && !projects.containsKey(normalized)
          && QoderDiscovery.UUID_PATTERN.matcher(normalized).matches()) {
        missing.add(normalized);
      }
      var owner = owner(normalized);
      if (owner == null || owner.sessionId().equals(id)) continue;
      if (moved(root, key, previous, owner.path().toAbsolutePath().normalize())) {
        claim(owner, key, owner.path());
      }
    }
    // 项目暂缺时不能把已被它覆盖的缓存再独立发布，也不能覆盖同键的项目正文。
    caches
        .entrySet()
        .removeIf(
            entry -> {
              String id = entry.getKey();
              if (owner(id) != null) return false;
              String previous = QoderDiscovery.uniquePrefix(missing, id);
              if (previous == null) return false;
              Path old = prior.get("qoder:" + entry.getValue().sessionId());
              return old == null || old.startsWith(projectRoot);
            });
  }

  boolean hasExactCache(String id) {
    return caches.containsKey(id.toLowerCase(Locale.ROOT));
  }

  private void claim(QoderDiscoveredSession owner, String key, Path path) {
    aliases
        .computeIfAbsent(owner.path(), ignored -> new LinkedHashMap<>())
        .putIfAbsent(key, path.toAbsolutePath().normalize());
  }

  private QoderDiscoveredSession owner(String id) {
    var exact = projects.get(id);
    return exact != null ? exact : projects.get(QoderDiscovery.uniquePrefix(uuids, id));
  }

  List<QoderDiscoveredSession> selected() {
    var result = new ArrayList<>(projects.values());
    caches.forEach(
        (id, file) -> {
          if (owner(id) == null) result.add(file);
        });
    return result;
  }

  Map<String, Path> aliases(Path file) {
    return aliases.getOrDefault(file, Map.of());
  }

  List<Path> copies(Path file) {
    return copies.getOrDefault(file, List.of());
  }

  /** 同项目、原位置确实消失、有效短键或完整 UUID，且本轮唯一匹配。 */
  static boolean moved(Path root, String key, Path previous, Path current) {
    Path base = root.toAbsolutePath().normalize();
    Path cache = base.resolve(QoderConstants.CACHE_PROJECTS_DIR);
    Path projects = base.resolve(QoderConstants.PROJECTS_DIR);
    if (!current.startsWith(projects)
        || (!previous.startsWith(cache) && !previous.startsWith(projects))) return false;
    String id = key.substring("qoder:".length());
    String target = current.getFileName().toString();
    if (!target.endsWith(".jsonl")) return false;
    String uuid = target.substring(0, target.length() - 6);
    if (!QoderDiscovery.UUID_PATTERN.matcher(uuid).matches()
        || !previous.getFileName().toString().equals(id + ".jsonl")
        || !Files.notExists(previous, LinkOption.NOFOLLOW_LINKS)
        || !Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)) return false;
    if (id.equalsIgnoreCase(uuid)) return true;
    return previous.startsWith(cache)
        && id.length() >= 8
        && uuid.toLowerCase(Locale.ROOT).startsWith(id.toLowerCase(Locale.ROOT))
        && QoderDiscovery.stripHashSuffix(cache.relativize(previous).getName(0).toString())
            .equals(projects.relativize(current).getName(0).toString());
  }

  static List<Path> dependencies(
      Path primary, List<Path> recovery, Map<String, Path> claims, List<Path> copies) {
    if (claims.isEmpty() && copies.isEmpty()) return recovery;
    var files = new TreeSet<>(recovery);
    files.addAll(claims.values());
    files.addAll(copies);
    files.remove(primary.toAbsolutePath().normalize());
    return List.copyOf(files);
  }

  static boolean identical(Path primary, List<Path> copies) throws IOException {
    for (Path copy : copies) if (Files.mismatch(primary, copy) != -1) return false;
    return true;
  }
}
