package com.feipi.session.browser.web.api;

import com.feipi.session.browser.domain.normalized.TokenProvenance;

/**
 * 同范围输入比例及其计量证据，供 Web 资源共享。
 *
 * @param value 零到一之间的比例，缺测时为空。
 * @param reason 不可用原因。
 * @param provenance 输入 token 的来源和覆盖范围。
 */
public record RatioDto(Double value, String reason, TokenProvenance provenance) {

  /** 缺少来源时保留未知状态。 */
  public RatioDto {
    reason = reason == null ? "" : reason;
    provenance = provenance == null ? TokenProvenance.unknown() : provenance;
    if (value != null && (value < 0.0 || value > 1.0)) {
      throw new IllegalArgumentException("ratio value must be between 0 and 1");
    }
  }

  /** 只有同范围输入段均为 provider 上报时才声明精确比例。 */
  public static RatioDto of(Double value, TokenProvenance provenance) {
    TokenProvenance evidence = provenance == null ? TokenProvenance.unknown() : provenance;
    if (value == null && TokenProvenance.empty().equals(evidence)) {
      return new RatioDto(null, "no_eligible_input_tokens", evidence);
    }
    if ("unavailable".equals(evidence.freshInput())
        || "unavailable".equals(evidence.cacheRead())
        || "unavailable".equals(evidence.cacheWrite())) {
      return new RatioDto(null, "token_measurement_unavailable", evidence);
    }
    if ("unknown".equals(evidence.freshInput())
        || "unknown".equals(evidence.cacheRead())
        || "unknown".equals(evidence.cacheWrite())) {
      return new RatioDto(null, "token_measurement_unknown", evidence);
    }
    if (value == null) {
      return new RatioDto(null, "no_eligible_input_tokens", evidence);
    }
    boolean reported =
        "provider_reported".equals(evidence.freshInput())
            && "provider_reported".equals(evidence.cacheRead())
            && "provider_reported".equals(evidence.cacheWrite());
    return new RatioDto(value, reported ? "" : "partial_token_measurement", evidence);
  }
}
