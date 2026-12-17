package com.feipi.session.browser.source.qoder;

import com.feipi.session.browser.source.common.SourceInputs;
import com.feipi.session.browser.source.qoder.QoderDiscovery.QoderDiscoveredSession;
import com.feipi.session.browser.source.qoder.QoderDiscovery.SourceKind;
import com.feipi.session.browser.source.spi.SourceAdapter.PublishedInputs;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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

  QoderOwnership(Path root, List<QoderDiscoveredSession> files, PublishedInputs last) {
    var prior = last.locations();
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
      var cache = caches.get(normalized);
      if (owner == null) owner = cache;
      if (owner == null) continue;
      Path current = owner.path().toAbsolutePath().normalize();
      if (previous.equals(current)) continue;
      // 仍可访问的缓存可能同时改名并被项目覆盖。先确认缓存本身，再由唯一项目接管。
      if (cache != null
          && owner.sourceKind() == SourceKind.PROJECTS
          && sameFile(previous, cache.path())) {
        if (!owner.sessionId().equals(id)) claim(owner, key, cache.path());
        continue;
      }
      boolean sameId = owner.sessionId().equalsIgnoreCase(id);
      boolean cacheMove =
          sameId && owner.sourceKind() == SourceKind.CACHE && !previous.startsWith(projectRoot);
      if (cacheMove
          && !copies(owner.path()).contains(previous)
          && !moved(root, key, previous, current, last.versions().get(key))) {
        throw new IllegalStateException("Unconfirmed Qoder cache relocation");
      }
      if (!owner.sessionId().equals(id)
          && (cacheMove || moved(root, key, previous, current, last.versions().get(key)))) {
        claim(owner, key, current);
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

  /** 文件路径和状态变化时间跟随重命名而变，单独保留文件键及创建时间的摘要用于跨目录核实。 */
  static SourceInputs identify(SourceInputs inputs, Path path) throws IOException {
    return new SourceInputs(inputs.primary(), inputs.files(), inputs.version() + identity(path));
  }

  private static String identity(Path path) throws IOException {
    var info = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (!info.isRegularFile() || info.fileKey() == null) return "";
    try {
      String value = info.fileKey() + ":" + info.creationTime();
      return ";file="
          + java.util.HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static boolean sameFile(Path previous, Path current) {
    try {
      return Files.isRegularFile(previous, LinkOption.NOFOLLOW_LINKS)
          && Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)
          && Files.isSameFile(previous, current);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  /** 改名后旧拼写可能仍能打开。短缓存跨项目移动须有实际文件证据。 */
  static boolean moved(Path root, String key, Path previous, Path current, String previousVersion) {
    Path base = root.toAbsolutePath().normalize();
    Path cache = base.resolve(QoderConstants.CACHE_PROJECTS_DIR);
    Path projects = base.resolve(QoderConstants.PROJECTS_DIR);
    if ((!current.startsWith(projects) && !current.startsWith(cache))
        || (!previous.startsWith(cache) && !previous.startsWith(projects))) return false;
    String id = key.substring("qoder:".length());
    String target = current.getFileName().toString();
    if (!target.endsWith(".jsonl")
        || !previous.getFileName().toString().equals(id + ".jsonl")
        || !Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)) return false;
    String uuid = target.substring(0, target.length() - 6);
    if (id.equalsIgnoreCase(uuid) && sameFile(previous, current)) return true;
    if (!Files.notExists(previous, LinkOption.NOFOLLOW_LINKS)) return false;
    if (current.startsWith(cache)) {
      if (!previous.startsWith(cache) || !id.equalsIgnoreCase(uuid)) return false;
      try {
        String proof = identity(current);
        return !proof.isEmpty() && previousVersion.endsWith(proof);
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    }
    if (!QoderDiscovery.UUID_PATTERN.matcher(uuid).matches()) return false;
    if (id.equalsIgnoreCase(uuid)) return true;
    return previous.startsWith(cache)
        && id.length() >= 8
        && uuid.toLowerCase(Locale.ROOT).startsWith(id.toLowerCase(Locale.ROOT))
        && QoderDiscovery.stripHashSuffix(cache.relativize(previous).getName(0).toString())
            .equals(projects.relativize(current).getName(0).toString());
  }

  static List<Path> dependencies(
      Path primary, List<Path> recovery, Map<String, Path> claims, List<Path> copies) {
    if (claims.isEmpty() && copies.isEmpty() && recovery.isEmpty()) return List.of();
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
