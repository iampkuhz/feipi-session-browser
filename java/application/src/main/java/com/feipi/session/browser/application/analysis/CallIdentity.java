package com.feipi.session.browser.application.analysis;

import com.feipi.session.browser.domain.enums.CallScope;
import com.feipi.session.browser.domain.normalized.CallEvidenceCodec;
import com.feipi.session.browser.domain.normalized.NormalizedAgent;
import com.feipi.session.browser.domain.normalized.NormalizedCall;
import com.feipi.session.browser.domain.source.SourceCallEvidence;
import java.util.Optional;

/** 区分来源确证的响应和本地逻辑记录，不推断请求外发或重试。 */
public final class CallIdentity {
  private CallIdentity() {}

  /**
   * 返回所选内容中与客户端及执行角色一致的响应观测。
   *
   * <p>身份只可在同一会话或独立导入内去重；缺计量不是缺身份。
   */
  public static Optional<SourceCallEvidence> confirmedResponse(
      NormalizedAgent agent, NormalizedCall call) {
    if (agent != NormalizedAgent.CODEX) return Optional.empty();
    var actor =
        call.scope() == CallScope.MAIN
            ? SourceCallEvidence.Actor.MAIN
            : SourceCallEvidence.Actor.SUBAGENT;
    return CallEvidenceCodec.decode(call.attributionCandidates())
        .filter(fact -> "codex_responses".equals(fact.protocol()) && fact.actor() == actor);
  }
}
