package com.feipi.session.browser.domain.source;

import com.feipi.session.browser.domain.annotation.DomainModel;
import com.feipi.session.browser.validation.ValidationSupport;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.Map;

/**
 * 源中性 token 用量。
 *
 * <p>用于承载 provider 解析阶段提取出的 token 分量；单位为 token，缺失或 unknown 时用 0 表示该分量未知/未提供，不表示 provider 真实用量一定为 0。
 *
 * @param inputTokens 新鲜输入 token 数，单位 token；未提供时为 0
 * @param cacheReadInputTokens 缓存读取输入 token 数，单位 token；未提供时为 0
 * @param cacheCreationInputTokens 缓存创建输入 token 数，单位 token；未提供时为 0
 * @param outputTokens 输出 token 数，单位 token；未提供时为 0
 * @param reportedTotal 服务商独立上报的总量，未上报时为 null
 * @param provenance 本记录各 token 分量的来源精度；空 map 表示 unknown，不从数值推断
 */
@DomainModel
public record SourceRecordUsage(
    /* 新鲜输入 token 数，单位 token；未提供时为 0。 */
    @PositiveOrZero long inputTokens,

    /* 缓存读取输入 token 数，单位 token；未提供时为 0。 */
    @PositiveOrZero long cacheReadInputTokens,

    /* 缓存创建输入 token 数，单位 token；未提供时为 0。 */
    @PositiveOrZero long cacheCreationInputTokens,

    /* 输出 token 数，单位 token；未提供时为 0。 */
    @PositiveOrZero long outputTokens,

    /* 服务商独立上报的总量，未上报时为 null。 */
    @PositiveOrZero Long reportedTotal,

    /* 本记录用量来源精度；空 map 表示未知。 */
    @NotNull Map<String, String> provenance) {

  /** 紧凑构造器，校验约束。 */
  public SourceRecordUsage {
    provenance = Map.copyOf(provenance);
    try {
      ValidationSupport.validateCanonicalConstructor(
          SourceRecordUsage.class,
          inputTokens,
          cacheReadInputTokens,
          cacheCreationInputTokens,
          outputTokens,
          reportedTotal,
          provenance);
    } catch (ConstraintViolationException e) {
      translateValidation(e);
    }
  }

  /** 构造只有分量及其来源精度的用量。 */
  public SourceRecordUsage(
      long inputTokens,
      long cacheReadInputTokens,
      long cacheCreationInputTokens,
      long outputTokens,
      Map<String, String> provenance) {
    this(
        inputTokens,
        cacheReadInputTokens,
        cacheCreationInputTokens,
        outputTokens,
        null,
        provenance);
  }

  /**
   * 兼容未携带来源精度的旧构造入口，不根据 token 数值推断来源。
   *
   * @param inputTokens 新鲜输入 token 数
   * @param cacheReadInputTokens 缓存读取 token 数
   * @param cacheCreationInputTokens 缓存创建 token 数
   * @param outputTokens 输出 token 数
   */
  public SourceRecordUsage(
      long inputTokens,
      long cacheReadInputTokens,
      long cacheCreationInputTokens,
      long outputTokens) {
    this(inputTokens, cacheReadInputTokens, cacheCreationInputTokens, outputTokens, Map.of());
  }

  /**
   * 返回空用量实例。
   *
   * @return 所有分量均为 0 的 token 用量
   */
  public static SourceRecordUsage empty() {
    return new SourceRecordUsage(0, 0, 0, 0);
  }

  /** 显式上报零也有计量；旧记录的非零分量可用但没有精度证据。 */
  public boolean hasMeasurement() {
    return reportedTotal != null
        || inputTokens > 0
        || cacheReadInputTokens > 0
        || cacheCreationInputTokens > 0
        || outputTokens > 0
        || provenance.containsValue("provider_reported")
        || provenance.containsValue("estimated");
  }

  /**
   * 返回总 token 数。
   *
   * @return 已知分量之和及未细分的独立计量
   */
  public long total() {
    return inputTokens
        + cacheReadInputTokens
        + cacheCreationInputTokens
        + outputTokens
        + unsegmented();
  }

  /** 分项缺测时，保留与已知分项不冲突的独立上报总量，不重复相加。 */
  public long unsegmented() {
    if (reportedTotal == null || provenance.containsValue("estimated")) return 0;
    long components = inputTokens + cacheReadInputTokens + cacheCreationInputTokens + outputTokens;
    boolean undivided = components == 0 && !provenance.containsValue("provider_reported");
    return undivided || provenance.containsValue("unavailable")
        ? Math.max(0, reportedTotal - components)
        : 0;
  }

  /**
   * 将 Jakarta 校验违规翻译为向后兼容的异常类型。
   *
   * @param e 原始校验违规异常
   */
  private static void translateValidation(ConstraintViolationException e) {
    for (ConstraintViolation<?> v : e.getConstraintViolations()) {
      String field = v.getPropertyPath().toString();
      Class<? extends java.lang.annotation.Annotation> type =
          v.getConstraintDescriptor().getAnnotation().annotationType();
      if (type == PositiveOrZero.class) {
        throw new IllegalArgumentException(field + " 不得为负: " + v.getInvalidValue());
      }
    }
    throw e;
  }
}
