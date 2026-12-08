package com.feipi.session.browser.domain.normalized;

import com.feipi.session.browser.domain.annotation.CoreField;
import com.feipi.session.browser.domain.annotation.DomainModel;
import com.feipi.session.browser.validation.ValidationSupport;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 单次归一化调用的 token 用量。
 *
 * <p>总量等于四段之和加上服务商只给出总量的部分。
 *
 * @param fresh 归因到该调用的非缓存输入 token 数
 * @param cacheRead 归因到该调用的缓存读取 token 数
 * @param cacheWrite 归因到该调用的缓存写入 token 数
 * @param output 归因到该调用的输出 token 数
 * @param total 已知总量
 * @param unsegmented 服务商未提供分项的用量
 */
@DomainModel
public record NormalizedCallUsage(
    /* 归因到该调用的非缓存输入 token 数。 */
    @PositiveOrZero @CoreField long fresh,

    /* 归因到该调用的缓存读取 token 数。 */
    @PositiveOrZero @CoreField long cacheRead,

    /* 归因到该调用的缓存写入 token 数。 */
    @PositiveOrZero @CoreField long cacheWrite,

    /* 归因到该调用的输出 token 数。 */
    @PositiveOrZero @CoreField long output,

    /* 已知总量。 */
    @PositiveOrZero @CoreField long total,

    /* 服务商未提供分项的用量。 */
    @PositiveOrZero long unsegmented) {

  /** 校验非负计数与已知总量。 */
  public NormalizedCallUsage {
    try {
      ValidationSupport.validateCanonicalConstructor(
          NormalizedCallUsage.class, fresh, cacheRead, cacheWrite, output, total, unsegmented);
    } catch (ConstraintViolationException e) {
      translateValidation(e);
    }
    long expected = fresh + cacheRead + cacheWrite + output + unsegmented;
    if (total != expected) {
      throw new IllegalArgumentException(
          "usage.total must equal component sum plus unsegmented usage; expected="
              + expected
              + ", got="
              + total);
    }
  }

  /** 构造所有已知用量均有分项的计量。 */
  public NormalizedCallUsage(long fresh, long cacheRead, long cacheWrite, long output, long total) {
    this(fresh, cacheRead, cacheWrite, output, total, 0);
  }

  /**
   * 创建全零的默认 token 用量。
   *
   * @return 所有 token 计数为零的默认实例
   */
  public static NormalizedCallUsage empty() {
    return new NormalizedCallUsage(0, 0, 0, 0, 0);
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
