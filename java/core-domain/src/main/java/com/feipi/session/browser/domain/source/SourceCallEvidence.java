package com.feipi.session.browser.domain.source;

import com.feipi.session.browser.domain.annotation.DomainModel;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 单线程协议明确声明的响应身份与计量状态。定位使用同一线程内的物理事件索引，不持有路径和正文。
 *
 * @param protocol 来源声明的响应协议
 * @param threadId 来源声明的线程标识
 * @param actor 线程角色
 * @param responseId 协议内的响应标识
 * @param eventIndex 首个响应身份观测的事件索引
 * @param observations 同一身份的观测数
 * @param measurement 逐响应计量状态
 */
@DomainModel
public record SourceCallEvidence(
    String protocol,
    String threadId,
    Actor actor,
    String responseId,
    int eventIndex,
    int observations,
    Measurement measurement) {

  private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,256}");

  /** 线程角色不等于调用用途。 */
  public enum Actor {
    /** 来源确认属于主线程。 */
    MAIN,
    /** 来源确认属于子线程。 */
    SUBAGENT,
    /** 来源未给出可确认的归属。 */
    UNKNOWN
  }

  /** 无计量和相互矛盾的计量都不能成为实报零。 */
  public enum Measurement {
    /** 来源明确上报至少一个用量事实。 */
    REPORTED,
    /** 响应身份已观察到，但无可信计量。 */
    MISSING,
    /** 同一响应的计量观察互相矛盾。 */
    CONFLICT
  }

  /** 校验标识格式和观测范围；标识来源由适配器判定。 */
  public SourceCallEvidence {
    if (!validId(protocol)
        || !validId(threadId)
        || !validId(responseId)
        || eventIndex < 0
        || observations < 1) {
      throw new IllegalArgumentException("Invalid response observation identity");
    }
    Objects.requireNonNull(actor);
    Objects.requireNonNull(measurement);
  }

  /** 校验被明确声明的标识，不从形式推断其来源。 */
  public static boolean validId(String value) {
    return value != null && ID.matcher(value).matches();
  }

  /** 稳定路由身份，与子调用的显示序号无关；分隔符不可出现在单项中。 */
  public String identity() {
    return protocol + "." + threadId + "." + responseId;
  }
}
