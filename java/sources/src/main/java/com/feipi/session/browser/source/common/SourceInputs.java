package com.feipi.session.browser.source.common;

import com.feipi.session.browser.source.spi.Candidate;
import com.feipi.session.browser.source.spi.SourceAdapter;
import com.feipi.session.browser.source.spi.SourceFingerprint;
import com.feipi.session.browser.source.spi.SourceId;
import com.feipi.session.browser.source.spi.SourceResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/**
 * 单个候选项的文件集合，版本只覆盖真实输入，不包含归一化推导字段。
 *
 * @param primary 未读正文的主文件属性
 * @param files 包含主文件和全部依赖的有序摘要
 * @param version 同时覆盖外部元数据的版本
 */
public record SourceInputs(SourceFingerprint primary, String files, String version) {
  private static final String FILES = "sourceFiles";

  /** 先取文件快照，再合并稳定排序的来源元数据。 */
  public static SourceInputs capture(
      SourceId source, Path path, List<Path> dependencies, Map<String, String> metadata)
      throws IOException {
    return new Inventory().capture(source, path, dependencies, metadata);
  }

  /** 同轮读文件头与收集依赖共用第一次读取前的属性，解析复核必须重新采集。 */
  public static final class Inventory {
    private final Map<Path, SourceFileState> states = new java.util.HashMap<>();

    /** 在第一次读头之前记录身份。 */
    public void observe(Path path) throws IOException {
      state(path);
    }

    /** 发布时核对先前确已观察的来源，不能在首次缺少证据时补采。 */
    public boolean stillCurrent(Path path) {
      var observed = states.get(path);
      return observed != null && observed.stillCurrent(path);
    }

    private SourceFileState state(Path path) throws IOException {
      var known = states.get(path);
      if (known != null) return known;
      var current = SourceFileState.read(path);
      states.put(path, current);
      return current;
    }

    /** 用本轮第一次观察到的身份生成候选。 */
    public SourceInputs capture(
        SourceId source, Path path, List<Path> dependencies, Map<String, String> metadata)
        throws IOException {
      var state = state(path);
      var digest = digest();
      add(digest, path.toAbsolutePath().normalize().toString());
      add(digest, state.toString());
      for (Path dependency : dependencies) {
        add(digest, dependency.toAbsolutePath().normalize().toString());
        add(digest, state(dependency).toString());
      }
      String files = HexFormat.of().formatHex(digest.digest());
      add(digest, files);
      new TreeMap<>(metadata)
          .forEach(
              (key, value) -> {
                add(digest, key);
                add(digest, value);
              });
      var primary =
          new SourceFingerprint(
              path.toAbsolutePath().toString(),
              source,
              state.size(),
              state.modified().toMillis(),
              Optional.empty(),
              Optional.empty());
      return new SourceInputs(primary, files, "v2:" + HexFormat.of().formatHex(digest.digest()));
    }
  }

  private static MessageDigest digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static void add(MessageDigest digest, String value) {
    var bytes = value.getBytes(StandardCharsets.UTF_8);
    digest.update(java.nio.ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
    digest.update(bytes);
  }

  /** 只在上次成功发布了相同输入时返回免解析候选。 */
  public Optional<Candidate> unchanged(String key, BiPredicate<String, String> published) {
    if (!published.test(key, version)) return Optional.empty();
    return Optional.of(
        new Candidate(primary, key, "", Map.of(SourceAdapter.INPUT_VERSION, version)));
  }

  /** 仅随正常解析的候选交付给扫描引擎。 */
  public void attach(Map<String, String> metadata) {
    metadata.put(FILES, files);
    metadata.put(SourceAdapter.INPUT_VERSION, version);
  }

  /** 按来源的关联规则重新枚举依赖。 */
  @FunctionalInterface
  public interface Probe {
    /** 返回重新采集的快照。 */
    SourceInputs read() throws IOException;
  }

  /** 在解析前后重新检查整组文件，丢弃受并发改写影响的结果并关闭其资源。 */
  public static SourceResult parse(
      Candidate candidate, Probe probe, Supplier<SourceResult> parser) {
    String expected = candidate.metadata().get(FILES);
    if (expected == null) return parser.get();
    if (!matches(expected, probe)) return retry();
    var result = parser.get();
    if (matches(expected, probe)) return result;
    if (result instanceof SourceResult.Success success) {
      try (success) {
        return retry();
      } catch (IOException failure) {
        return SourceResult.Fatal.ioFailure("SOURCE_RESOURCE_CLOSE_FAILED", failure);
      }
    }
    return retry();
  }

  private static boolean matches(String expected, Probe probe) {
    try {
      return expected.equals(probe.read().files());
    } catch (IOException | java.io.UncheckedIOException unavailable) {
      return false;
    }
  }

  private static SourceResult retry() {
    return new SourceResult.RetryableIncomplete(List.of(), "Source inputs changed during scan");
  }
}
