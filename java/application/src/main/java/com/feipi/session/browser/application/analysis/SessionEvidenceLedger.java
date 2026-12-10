package com.feipi.session.browser.application.analysis;

import com.feipi.session.browser.application.analysis.ExecutionTokenLedger.CallUsage;
import com.feipi.session.browser.application.analysis.ExecutionTokenLedger.Direction;
import com.feipi.session.browser.application.analysis.ExecutionTokenLedger.Distribution;
import com.feipi.session.browser.application.sessiondetail.CallReadingEvidence;
import com.feipi.session.browser.application.sessiondetail.CallReadingEvidence.ActivitySource;
import com.feipi.session.browser.application.sessiondetail.CallReadingEvidence.ResourceSignal;
import com.feipi.session.browser.domain.normalized.NormalizedSessionContent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** 一次已选窗口中的记录身份和双向用量；阅读窗口不计为新调用。 */
public final class SessionEvidenceLedger {
  private SessionEvidenceLedger() {}

  /**
   * 记录身份与 Token 计量独立；缺 usage 不影响已证明的响应。
   *
   * @param callId 当前内容范围内的归一化调用标识
   * @param callIndex 从一开始的归一化调用顺序
   * @param type 确证响应或本地逻辑记录的类别
   * @param usage 按方向和拥有作用域保留的 Token 计量
   * @param resources 定位到本调用片段的资源线索
   * @param activitySources 带原生事件位置的工具与资源观测
   */
  public record Record(
      String callId,
      int callIndex,
      String type,
      CallUsage usage,
      List<ResourceSignal> resources,
      List<ActivitySource> activitySources) {}

  /**
   * 无已核实响应时确证数未知，本地记录数和 Agent scope 另外给出。
   *
   * @param confirmedResponses 有独立响应证据的数量，不足以确认时为空
   * @param logicalRecords 未达到确证响应条件的本地记录数
   * @param executionScopes 已观察的拥有作用域列表，不表示委派边
   * @param request 请求方向的计量
   * @param response 响应方向的计量
   * @param records 选定范围内按各自身份计量的记录
   * @param estimateBasis 本地估算的口径，不等价于完整方向或实际发送
   */
  public record View(
      Integer confirmedResponses,
      int logicalRecords,
      List<String> executionScopes,
      Distribution request,
      Distribution response,
      List<Record> records,
      String estimateBasis) {}

  /**
   * 账本及来源投影的完整性；来源截断不影响账本统计。
   *
   * @param view 选定范围的账本
   * @param activitySourcesLimited 至少一个已纳入账本的调用未能返回完整来源
   */
  public record ReadResult(View view, boolean activitySourcesLimited) {}

  /** 从同一冻结内容、最多一百个调用位置构建账本。 */
  public static ReadResult read(NormalizedSessionContent content, int from, int to)
      throws IOException {
    if (from < 1 || to <= from || to - from > 100)
      throw new IllegalArgumentException("invalid ledger window");
    var agent = content.header().agent();
    var records = new ArrayList<Record>();
    var scopes = new TreeSet<String>();
    Set<List<String>> responses = new HashSet<>();
    int logical = 0;
    boolean activitySourcesLimited = false;
    try (var cursor = content.openCursor()) {
      while (cursor.hasNext()) {
        for (var call : cursor.next().calls()) {
          if (call.callIndex() < from || call.callIndex() >= to) continue;
          var measured = ExecutionTokenLedger.measure(agent, call);
          scopes.add(measured.ownerScope());
          var observed = CallIdentity.confirmedResponse(agent, call);
          if (observed.isEmpty()) {
            logical++;
          } else if (!responses.add(List.of(measured.ownerScope(), observed.get().identity()))) {
            continue;
          }
          var activitySources = CallReadingEvidence.activitySources(agent, call);
          activitySourcesLimited |= activitySources.limited();
          records.add(
              new Record(
                  call.callId(),
                  call.callIndex(),
                  observed.isPresent() ? "confirmed_response" : "local_record",
                  measured,
                  CallReadingEvidence.resourceSignals(agent, call),
                  activitySources.items()));
        }
      }
    }
    var ledger = records.stream().map(Record::usage).toList();
    return new ReadResult(
        new View(
            responses.isEmpty() ? null : responses.size(),
            logical,
            List.copyOf(scopes),
            ExecutionTokenLedger.summarize(ledger, Direction.REQUEST, null),
            ExecutionTokenLedger.summarize(ledger, Direction.RESPONSE, null),
            List.copyOf(records),
            "visible_inline_text_codepoints_div_4_ceiling"),
        activitySourcesLimited);
  }
}
