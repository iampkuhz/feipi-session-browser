package com.feipi.session.browser.source.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.feipi.session.browser.source.spi.SourceDiagnostic;
import com.feipi.session.browser.validation.ValidationSupport;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.Collections;
import java.util.List;

/**
 * JSONL 读取器的解析结果。
 *
 * <p>封装一次 JSONL 解析的完整输出：解析成功的 JSON 事件列表、 诊断信息列表、统计信息和停止原因。不可变 record。
 *
 * <p>此类是读取器级别的输出载体，不属于核心领域模型，因此不使用 {@code @DomainModel} 标注。
 *
 * <p>不变量：
 *
 * <ul>
 *   <li>{@code events} 不得为 null，元素按文件出现顺序排列。
 *   <li>{@code diagnostics} 不得为 null，元素按行号顺序排列。
 *   <li>{@code stats} 不得为 null。
 * </ul>
 *
 * @param events 解析成功的 JSON 对象列表（仅包含 {@code isObject()} 返回真的节点）
 * @param diagnostics 解析过程中收集的诊断信息
 * @param stats 解析统计信息
 * @param stoppedByLimit 当达到 {@code maxRecords} 上限后停止解析时为 {@code true}
 */
public record JsonlReaderResult(
    /* 解析成功的 JSON 对象列表 */
    @NotNull List<JsonNode> events,
    /* 解析过程中收集的诊断信息 */
    @NotNull List<SourceDiagnostic> diagnostics,
    /* 解析统计信息 */
    @NotNull @Valid JsonlStats stats,
    /* 当达到上限后停止解析时为 true */
    boolean stoppedByLimit) {

  /** 读取期间文件发生变化，已产出的记录不得发布。 */
  public boolean retryable() {
    return diagnostics.stream()
        .anyMatch(d -> JsonlConstants.CODE_RETRYABLE_INCOMPLETE.equals(d.code()));
  }

  /**
   * 紧凑构造器，验证不变量并创建不可变副本。
   *
   * @throws NullPointerException 当必填字段为 null 时
   */
  public JsonlReaderResult {
    ValidationSupport.validateCanonicalConstructor(
        JsonlReaderResult.class, events, diagnostics, stats, stoppedByLimit);
    events = Collections.unmodifiableList(events);
    diagnostics = Collections.unmodifiableList(diagnostics);
  }

  /**
   * 向后兼容构造器（默认 {@code stoppedByLimit = false}）。
   *
   * @param events 解析成功的 JSON 对象列表
   * @param diagnostics 解析过程中收集的诊断信息
   * @param stats 解析统计信息
   */
  public JsonlReaderResult(
      List<JsonNode> events, List<SourceDiagnostic> diagnostics, JsonlStats stats) {
    this(events, diagnostics, stats, false);
  }
}
