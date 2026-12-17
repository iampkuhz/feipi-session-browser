package com.feipi.session.browser.source.spi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * 会话源适配器 SPI 接口。
 *
 * <p>定义三种 agent 会话源（Claude Code、Codex、Qoder）的统一操作契约。 每个适配器实现负责从特定源发现候选会话、生成文件指纹和执行解析。
 *
 * <p>SPI 设计原则：
 *
 * <ul>
 *   <li>不泄漏 provider 特定载荷（如 Jackson {@code JsonNode}）。
 *   <li>批次处理层接收候选项（{@link Candidate}），而非原始根目录。
 *   <li>所有操作返回密封结果类型（{@link SourceResult}），禁止 null 返回值。
 *   <li>发现结果按确定性排序，通过 {@link BoundedStream} 限制大小。
 *   <li>SPI 参数禁止使用 {@code Optional}，可选语义通过 nullable 或专用类型表达。
 * </ul>
 *
 * <p>实现方必须保证：
 *
 * <ul>
 *   <li>{@link #discover(Path)} 对同一输入产生确定排序的结果。
 *   <li>{@link #fingerprint(Path)} 包含内容哈希作为 mtime 之外的一致性证据。
 *   <li>{@link #checkRoot(Path)} 检测符号链接和路径逃逸。
 * </ul>
 */
public interface SourceAdapter {

  /** 仅由来源适配器生成，随会话写入的输入版本。 */
  String INPUT_VERSION = "sourceInputVersion";

  /**
   * 创建单轮使用的适配器。没有快速判据的来源继续完整发现。
   *
   * @param published 判断会话及其输入版本是否已成功发布
   * @return 供本轮发现与解析共用的适配器
   */
  default SourceAdapter forScan(java.util.function.BiPredicate<String, String> published) {
    return this;
  }

  /**
   * 核实本轮已隔离的关联子件。仅用于与诊断和旧位置交叉核对，不能作为已归并的调用。
   *
   * @param root 当前来源根目录
   * @param owner 本轮成功写入的根会话键
   * @return 唯一子会话键及其规范绝对路径
   * @throws IOException 已隔离的子件身份不再可靠
   */
  default Map<String, Path> quarantinedChildren(Path root, String owner) throws IOException {
    return Map.of();
  }

  /** 确认本轮明确隔离的顶层文件仍是该来源中唯一且未变的会话，文件名本身不足以认领旧账。 */
  default boolean confirmsQuarantinedRoot(Path root, String sessionKey, Path file)
      throws IOException {
    return false;
  }

  /** 已归并子会话与原独立行位置不同时，由来源确认是否为同一会话的唯一新位置。 默认不允许用不同位置替换已发布的独立行。 */
  default boolean confirmsMergedSessionMove(
      Path root, String sessionKey, Path previous, Path current, String previousVersion)
      throws IOException {
    return false;
  }

  /**
   * 返回该适配器处理的源标识。
   *
   * @return 非 null 的源标识
   */
  SourceId sourceId();

  /** 单条记录的来源识别结果；不是会话内容模型，也不替代入口的安全检查。 */
  enum RecordKind {
    /** 可证明本文件为会话的消息或来源事件。 */
    TRANSCRIPT,
    /** 可伴随消息出现，但不能单独证明会话的辅助记录。 */
    AUXILIARY,
    /** 校验身份后从分析正文中排除的配置元数据。 */
    IGNORED_METADATA,
    /** 具有另一来源的明确格式特征。 */
    FOREIGN,
    /** 本来源没有定义的记录，严格导入必须拒绝。 */
    UNKNOWN
  }

  /**
   * 识别记录的格式，不读取文件、邻居或 provider 载荷。
   *
   * @param type 顶层 type；非文本或未提供时为空字符串
   * @param role 顶层 role；非文本或未提供时为空字符串
   * @param messageRole message.role；非文本或未提供时为空字符串
   * @return 本来源对记录的判断；未实现的来源默认拒绝严格导入
   */
  default RecordKind classifyRecord(String type, String role, String messageRole) {
    return RecordKind.UNKNOWN;
  }

  /**
   * 检查源根目录的安全性和可用性。
   *
   * <p>默认实现检测符号链接跟踪和只读状态。路径逃逸检测在根目录层级始终返回 {@code false}， 深层符号链接跟踪在 discover/fingerprint 阶段逐文件检测。
   *
   * @param rootPath 待检查的根目录路径
   * @return 源根安全检查结果
   */
  default SourceRoot checkRoot(Path rootPath) {
    Objects.requireNonNull(rootPath, "rootPath 不得为 null");

    Path resolved;
    boolean symlinkFollowed;
    try {
      resolved = rootPath.toRealPath();
      Path absNormalized = rootPath.toAbsolutePath().normalize();
      symlinkFollowed = !resolved.equals(absNormalized);
    } catch (IOException e) {
      // 目录不存在或无法访问，返回基本信息
      return new SourceRoot(rootPath, rootPath.toAbsolutePath().normalize(), false, false, false);
    }

    boolean pathEscape = false;
    boolean readOnly = !Files.isWritable(rootPath);

    return new SourceRoot(rootPath, resolved, symlinkFollowed, pathEscape, readOnly);
  }

  /**
   * 从源根目录发现候选会话。
   *
   * <p>返回按确定性排序的有界候选项流。排序规则由实现定义但必须一致。 目录不存在或为空时返回空的 {@link BoundedStream}。
   *
   * @param rootPath 源根目录路径
   * @return 有界确定性候选项流
   */
  BoundedStream<Candidate> discover(Path rootPath);

  /**
   * 仅供本轮发现使用的同来源发布证据，独立行和已归入父行的调用分别查询。
   *
   * @param locations 已发布的独立文件位置
   * @param versions 已发布的输入版本，含无正文的占位行
   * @param wasMerged 检查子件是否确实计入过已发布的父会话
   */
  record PublishedInputs(
      /* 独立文件位置 */ Map<String, Path> locations,
      /* 输入版本 */ Map<String, String> versions,
      /* 已计入的子会话 */ java.util.function.Predicate<String> wasMerged) {
    /** 全量发现不依赖已有索引。 */
    public static PublishedInputs empty() {
      return new PublishedInputs(Map.of(), Map.of(), key -> false);
    }
  }

  /** 按需核对本来源上次发布的路径。全量与不涉及键变更的来源只按现有文件发现。 */
  default BoundedStream<Candidate> discover(
      Path rootPath, java.util.function.Supplier<PublishedInputs> previous) {
    return discover(rootPath);
  }

  /**
   * 为指定源文件生成指纹。
   *
   * <p>指纹必须包含 locator（相对路径或稳定标识）、源标识、文件大小和修改时间。 当实现支持内容哈希时，应填充 {@code contentHash} 字段， 使其作为 mtime
   * 之外的独立一致性证据，并明确指定 {@code hashAlgorithm}。
   *
   * @param filePath 源文件路径
   * @return 文件指纹
   */
  SourceFingerprint fingerprint(Path filePath);

  /**
   * 只读取指定文件的权威计量元数据，不执行发现或读取邻居、sidecar。
   *
   * <p>旧适配器默认不提供证据，消费者保持 unknown；不得从归一化后的零值推断字段存在性。
   *
   * @param filePath 已校验的单个来源文件
   * @return 四段计量来源及同范围估算数值，未提供时为空映射
   * @throws IOException 文件读取失败
   */
  default Map<String, String> singleFileMetadata(Path filePath) throws IOException {
    return Map.of();
  }

  /**
   * 解析指定候选项的会话数据。
   *
   * <p>解析结果封装为密封类型，明确区分成功、可重试、跳过和致命错误。 实现不得抛出异常来表示可预期的解析失败，应通过 {@link SourceResult} 返回。
   *
   * <p>解析成功时必须携带源中性解析记录（{@link com.feipi.session.browser.domain.source.SourceRecord}）、诊断信息、 指纹和定位器。
   *
   * @param candidate 待解析的候选项
   * @param cancellation 可选的取消信号，{@code null} 表示不取消
   * @return 密封的解析结果
   */
  SourceResult parse(Candidate candidate, CancellationSignal cancellation);

  /**
   * 取消信号接口。
   *
   * <p>用于在长时间解析操作中传递取消请求。
   */
  interface CancellationSignal {

    /**
     * 判断是否已请求取消。
     *
     * @return 已请求取消时返回 {@code true}
     */
    boolean isCancelled();
  }
}
