package com.feipi.session.browser.web.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.feipi.session.browser.common.validation.ParamChecks;
import com.feipi.session.browser.domain.source.SourceToolObservation;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * JSON API 统一响应类型。
 *
 * <p>每个 API 端点使用独立的 record 类型作为 JSON 响应载体，避免 {@code Map<String, Object>} 响应。 JSON field order
 * 不作为语义契约，schema 版本通过 {@code schemaVersion} 字段标识。
 */
public final class ApiResponses {

  private ApiResponses() {}

  /**
   * 显式本地结果视图；关系页不重复读取原始载荷。
   *
   * @param payload 原载荷全文与阅读合同，关系页为空
   * @param localResults 有界结果或引用窗口，关系页为空
   * @param relations 有界包含关系，正文页为空
   */
  public record LocalResultPayloadResponse(
      PayloadResponse payload, LocalResultPage localResults, LocalRelationsPage relations) {}

  /**
   * 单个安全结果或输入引用，不暴露内部执行上下文。
   *
   * @param referenceId 输入中的不透明引用标识，结果项为空
   * @param occurrence 服务端签名的结果关系入口
   * @param toolId 安全工具标识
   * @param toolName 安全工具显示名
   * @param position 来源或引用位置
   * @param identity 来源资格
   * @param content 当前策略下的正文与真实裁剪状态
   * @param targetPreview 最多一个准确目标及手动续页；为空表示本次未加载，不表示没有目标
   */
  public record LocalResultItem(
      String referenceId,
      String occurrence,
      String toolId,
      String toolName,
      long position,
      String identity,
      com.feipi.session.browser.application.sessiondetail.PayloadLookup.ResultContent content,
      LocalRelationsPage targetPreview) {}

  /**
   * 显式手动正文窗口。
   *
   * @param items 本页结果或引用
   * @param offset 当前起点
   * @param nextCursor 手动续页句柄，结束时为空
   * @param coverage 元数据覆盖资格，不代表本页含全集
   * @param reason 覆盖限制原因
   * @param targetReferenceId 本次精确定位的输入引用，非目标请求为空
   */
  public record LocalResultPage(
      List<LocalResultItem> items,
      long offset,
      String nextCursor,
      String coverage,
      String reason,
      String targetReferenceId) {}

  /**
   * 已核验的准确输入目标，不代表 provider 采用。
   *
   * @param callId 安全调用标识
   * @param requestPayloadId 准确请求载荷标识
   * @param referenceId 准确引用标识
   * @param target 服务端签名的精确窗口句柄
   * @param apiUrl 当前 normal 或 import 范围的载荷 URL
   * @param recordIndex 本地模型记录编号，未知为空，不是 provider 调用次数
   * @param scope 真实调用作用域，仅 main 或 subagent
   * @param attributionPath 相对当前 API 基址的完整调用身份归因路径
   */
  public record LocalRelationTarget(
      String callId,
      String requestPayloadId,
      String referenceId,
      String target,
      String apiUrl,
      Integer recordIndex,
      String scope,
      String attributionPath) {}

  /**
   * 手动有界的已确认包含关系。
   *
   * @param targets 当前页的准确目标
   * @param offset 当前页起点
   * @param nextCursor 手动续页句柄，结束时为空
   * @param coverage 全集覆盖资格
   * @param reason 覆盖限制原因
   * @param identity 结果来源资格
   */
  public record LocalRelationsPage(
      List<LocalRelationTarget> targets,
      long offset,
      String nextCursor,
      String coverage,
      String reason,
      String identity) {}

  /**
   * payload API 响应。
   *
   * <p>返回指定 payload_id 的内容元信息。
   *
   * @param payloadId payload 标识符
   * @param kind payload 类型（llm_request / llm_response / subagent_request / subagent_response）
   * @param callId 关联的归一化调用 ID
   * @param content payload 内容，标准可见性下可能为空
   * @param truncated 内容是否被截断
   * @param schemaVersion 响应 schema 版本
   * @param text payload 文本内容，与 content 一致，供前端 payloadNodeFromJson 读取
   * @param status 内容可用状态，区分已记录内容与缺失内容
   * @param reading 按证据来源和角色投影的阅读片段
   * @param unconfirmedContext 原始请求含归属无法确认的独立上下文样式段落
   * @param modelProvider 当时记录的模型提供方
   * @param source 来源枚举，不从 originator 推测
   * @param originator 原始客户端标识
   * @param cliVersion 原始客户端版本
   * @param tokens 可证的 total 和 reasoning
   * @param skillNames 当时记录的技能清单名称
   * @param toolResult 结果对应的工具发起与执行器观测证据
   * @param responseTools 当前响应中有唯一归属的工具声明及原文可用状态
   * @param wireTrace 匹配本机 Codex 记录的调用证据；未验证时为空
   * @param outputPresence 缺测结果的原生字段形态；没有唯一来源证据时省略
   */
  public record PayloadResponse(
      String payloadId,
      String kind,
      String callId,
      String content,
      boolean truncated,
      String schemaVersion,
      String text,
      String status,
      List<PayloadReadingBlock> reading,
      boolean unconfirmedContext,
      String modelProvider,
      String source,
      String originator,
      String cliVersion,
      Map<String, Long> tokens,
      List<String> skillNames,
      ToolResultEvidence toolResult,
      List<ResponseToolEvidence> responseTools,
      @JsonInclude(JsonInclude.Include.NON_NULL) RequestWireTrace wireTrace,
      @JsonInclude(JsonInclude.Include.NON_NULL) String outputPresence) {

    /**
     * 紧凑构造器，验证不变量。
     *
     * @throws NullPointerException 当必填字段为 null 时
     */
    public PayloadResponse {
      Objects.requireNonNull(payloadId, "payloadId 不得为 null");
      Objects.requireNonNull(kind, "kind 不得为 null");
      Objects.requireNonNull(callId, "callId 不得为 null");
      content = content == null ? "" : content;
      schemaVersion = schemaVersion == null ? "" : schemaVersion;
      text = text == null ? content : text;
      reading = List.copyOf(reading);
      responseTools = List.copyOf(responseTools);
    }
  }

  /**
   * 已确认的本机 Codex 调用证据。
   *
   * @param wire 传输请求体中的分类统计
   * @param prepared Codex 预备上下文的分类统计
   * @param continuation 传输请求带有续接身份
   * @param requestExcerpts 发送请求中可显示的对话片段
   * @param preparedExcerpts 客户端准备阶段可显示的对话片段
   * @param responseExcerpts 同次响应中可显示的助手片段
   */
  public record RequestWireTrace(
      List<WireTraceCategory> wire,
      List<WireTraceCategory> prepared,
      boolean continuation,
      List<WireTraceExcerpt> requestExcerpts,
      List<WireTraceExcerpt> preparedExcerpts,
      List<WireTraceExcerpt> responseExcerpts) {}

  /**
   * 从单一 Trace 来源取得的有限对话证据。
   *
   * @param kind 对话角色
   * @param locator 所属来源内部的字段位置
   * @param text 默认遮盖、限长的正文
   */
  public record WireTraceExcerpt(String kind, String locator, String text) {}

  /**
   * 单类实际字段统计，不表示服务商 Token 计量。
   *
   * @param kind 字段分类
   * @param count 分类的项目计数
   * @param characters 分类中的字符数
   * @param estimatedTokens 可读片段的本地 Token 估算，不是服务商计量
   */
  public record WireTraceCategory(String kind, int count, long characters, long estimatedTokens) {}

  /**
   * 直接由响应载荷提供的证据目录，不依赖另外的 Token 归因请求。
   *
   * @param id 已确认的工具声明身份
   * @param name 脱敏后的工具名称，没有来源时为空
   * @param preview 脱敏、限长的参数预览，没有原文时为空
   * @param inputObserved 是否保存了声明参数
   * @param resultObserved 是否记录了可归属的此工具结果，包括已记录的空输出
   * @param outputPresence 缺测结果的原生字段形态；不是可读结果
   */
  public record ResponseToolEvidence(
      String id,
      String name,
      String preview,
      boolean inputObserved,
      boolean resultObserved,
      @JsonInclude(JsonInclude.Include.NON_NULL) String outputPresence) {}

  /**
   * 阅读区片段；纯文本和安全 HTML 二选一。
   *
   * @param kind 正文类别
   * @param source 当前记录或历史重建
   * @param label 多个调用并列时显示的简短标识
   * @param text 无需 Markdown 渲染的纯文本
   * @param html presentation 层生成并净化的结构化内容
   * @param toolCallId 有关联工具时的稳定调用标识
   * @param characters 脱敏正文渲染前的字符数
   * @param tokenEstimate 脱敏正文的本地 Token 估算
   */
  public record PayloadReadingBlock(
      String kind,
      String source,
      String label,
      String text,
      String html,
      String toolCallId,
      int characters,
      int tokenEstimate) {}

  /**
   * 工具结果的同 ID 发起与耗时证据；不把声明时间称为执行器启动时间。
   *
   * @param name 工具名称
   * @param declaredAt 记录的工具声明时间
   * @param durationMs 来源记录的执行耗时（毫秒）
   * @param durationNanos 执行器上报的原始执行耗时（纳秒）
   * @param exitCode 外层工具记录的退出码，未提供时为空
   * @param innerCommand 已关联的子命令证据，不计入外层耗时
   * @param declaringResponse 可追溯的唯一声明响应；冲突、未知或不可定位时为空
   */
  public record ToolResultEvidence(
      String name,
      String declaredAt,
      Long durationMs,
      Long durationNanos,
      @JsonInclude(JsonInclude.Include.NON_NULL) Integer exitCode,
      InnerCommandEvidence innerCommand,
      @JsonInclude(JsonInclude.Include.ALWAYS) DeclaringResponse declaringResponse) {}

  /**
   * 从工具结果回到声明响应的定位信息；不指向后续消费工具结果的调用。
   *
   * @param payloadId 同一会话内的响应载荷标识
   * @param callId 响应调用的稳定身份
   * @param callKey 响应调用在页面中的显示标识
   * @param scope 响应调用的执行作用域
   * @param roundIndex 响应实际所在轮次
   */
  public record DeclaringResponse(
      String payloadId, String callId, String callKey, String scope, int roundIndex) {}

  /**
   * 子命令完成事件中的标量证据，不含命令、输出、进程或路径。
   *
   * @param durationNanos 子命令耗时（纳秒），未提供时为空
   * @param exitCode 子命令退出码，未提供时为空
   * @param status 执行器记录的子命令状态
   * @param source 已核对的源事件引用
   */
  public record InnerCommandEvidence(
      Long durationNanos, Integer exitCode, String status, String source) {}

  /**
   * round lazy-load API 响应。
   *
   * <p>返回指定轮次的结构化摘要数据，供前端展开详情。
   *
   * @param roundId 轮次序号（1-based）
   * @param round 轮次摘要
   * @param schemaVersion 响应 schema 版本
   */
  public record RoundResponse(int roundId, RoundSummary round, String schemaVersion) {

    /**
     * 紧凑构造器，验证不变量。
     *
     * @throws NullPointerException 当必填字段为 null 时
     */
    public RoundResponse {
      Objects.requireNonNull(round, "round 不得为 null");
      schemaVersion = schemaVersion == null ? "" : schemaVersion;
    }
  }

  /**
   * 轮次摘要数据。
   *
   * @param callIds 本轮次包含的调用 ID 列表
   * @param toolCallIds 本轮次关联的工具调用 ID 列表
   * @param tools 本轮次每个工具执行的摘要
   * @param calls 本轮次每个调用的摘要
   * @param totalTokens 本轮次累计 token 用量
   * @param isSubagent 是否为子 agent 轮次
   * @param parentCallId 父调用 ID，主会话轮次为空
   * @param callAssistantTexts 每个调用的 assistant 可见文本预览，key 为 callId
   */
  public record RoundSummary(
      List<String> callIds,
      List<String> toolCallIds,
      List<ToolExecutionSummary> tools,
      List<CallSummary> calls,
      long totalTokens,
      boolean isSubagent,
      String parentCallId,
      Map<String, String> callAssistantTexts) {

    /**
     * 紧凑构造器，验证不变量。
     *
     * @throws NullPointerException 当集合字段为 null 时
     */
    public RoundSummary {
      Objects.requireNonNull(callIds, "callIds 不得为 null");
      Objects.requireNonNull(toolCallIds, "toolCallIds 不得为 null");
      Objects.requireNonNull(tools, "tools 不得为 null");
      Objects.requireNonNull(calls, "calls 不得为 null");
      callIds = List.copyOf(callIds);
      toolCallIds = List.copyOf(toolCallIds);
      tools = List.copyOf(tools);
      calls = List.copyOf(calls);
      parentCallId = parentCallId == null ? "" : parentCallId;
      callAssistantTexts = callAssistantTexts == null ? Map.of() : Map.copyOf(callAssistantTexts);
    }
  }

  /**
   * 工具执行摘要数据。
   *
   * @param toolCallId 工具调用 ID
   * @param name 工具名称
   * @param scope 调用作用域
   * @param declaredByCallId 声明该工具调用的 LLM call ID
   * @param status 工具状态或错误描述
   * @param exitCode 退出码，缺失时为 null
   * @param timestamp 独立来源的工具声明时间，缺测时为 null，不表示执行器启动时间
   * @param durationMs 执行耗时毫秒
   * @param subagentId 子 agent 标识，主会话为空
   * @param inputPreview 安全输入预览（路径、查询或命令）
   * @param executionKind 依据工具名与参数识别的类别
   * @param observation 显式执行器观测，缺失时为空，与启发式 status 分开
   * @param resultObserved 源中是否存在该工具结果边
   * @param outputPresence 缺测结果的原生字段形态；不是可读结果
   */
  public record ToolExecutionSummary(
      String toolCallId,
      String name,
      String scope,
      String declaredByCallId,
      String status,
      Integer exitCode,
      String timestamp,
      Long durationMs,
      String subagentId,
      String inputPreview,
      String executionKind,
      boolean resultObserved,
      SourceToolObservation observation,
      @JsonInclude(JsonInclude.Include.NON_NULL) String outputPresence) {

    /** 校验字段和业务不变量。 */
    public ToolExecutionSummary {
      Objects.requireNonNull(toolCallId, "toolCallId 不得为 null");
      Objects.requireNonNull(name, "name 不得为 null");
      Objects.requireNonNull(scope, "scope 不得为 null");
      Objects.requireNonNull(declaredByCallId, "declaredByCallId 不得为 null");
      status = status == null ? "" : status;
      subagentId = subagentId == null ? "" : subagentId;
      inputPreview = inputPreview == null ? "" : inputPreview;
      if (durationMs != null && durationMs < 0) {
        throw new IllegalArgumentException("durationMs must be non-negative");
      }
    }
  }

  /**
   * 调用摘要数据。
   *
   * @param callId 调用 ID
   * @param callKey 调用展示键
   * @param model 模型名称
   * @param usage 调用 token 用量
   * @param scope 调用作用域
   * @param requestToolResultIds 请求侧工具结果 ID 列表
   * @param responseToolCallIds 响应侧工具调用 ID 列表
   * @param timestamp provider 时间戳
   * @param subagentId 子 agent 标识，主会话为空
   * @param parentCallId 启动子代理的父调用
   * @param parentToolCallId 触发子 agent 的父工具调用 ID
   * @param parentToolName 触发子 agent 的父工具名
   * @param phaseLabel 来源明确时展示的 Side Chat 调用阶段
   * @param requestAvailable 请求载荷是否可单独打开
   * @param responseAvailable 响应是否有正文、工具声明或明确的逐响应计量证据
   */
  public record CallSummary(
      String callId,
      String callKey,
      String model,
      CallUsage usage,
      String scope,
      List<String> requestToolResultIds,
      List<String> responseToolCallIds,
      String timestamp,
      String subagentId,
      String parentCallId,
      String parentToolCallId,
      String parentToolName,
      String phaseLabel,
      boolean requestAvailable,
      boolean responseAvailable) {

    /**
     * 紧凑构造器，验证不变量。
     *
     * @throws NullPointerException 当必填字段为 null 时
     */
    public CallSummary {
      Objects.requireNonNull(callId, "callId 不得为 null");
      Objects.requireNonNull(callKey, "callKey 不得为 null");
      Objects.requireNonNull(model, "model 不得为 null");
      Objects.requireNonNull(usage, "usage 不得为 null");
      Objects.requireNonNull(scope, "scope 不得为 null");
      Objects.requireNonNull(requestToolResultIds, "requestToolResultIds 不得为 null");
      Objects.requireNonNull(responseToolCallIds, "responseToolCallIds 不得为 null");
      requestToolResultIds = List.copyOf(requestToolResultIds);
      responseToolCallIds = List.copyOf(responseToolCallIds);
      timestamp = timestamp == null ? "" : timestamp;
      subagentId = subagentId == null ? "" : subagentId;
      parentCallId = parentCallId == null ? "" : parentCallId;
      parentToolCallId = parentToolCallId == null ? "" : parentToolCallId;
      parentToolName = parentToolName == null ? "" : parentToolName;
    }
  }

  /**
   * 调用 token 用量。
   *
   * @param fresh 非缓存输入 token
   * @param cacheRead 缓存读取 token
   * @param cacheWrite 缓存写入 token
   * @param output 输出 token
   * @param total 总 token
   * @param provenance 分量计量依据
   */
  public record CallUsage(
      long fresh,
      long cacheRead,
      long cacheWrite,
      long output,
      long total,
      com.feipi.session.browser.domain.normalized.TokenProvenance provenance) {}

  /**
   * attribution API 响应。
   *
   * <p>返回指定调用的 token 归因信息。
   *
   * @param kind 归因类型（llm.request_attribution / llm.response_attribution）
   * @param source 源 agent 标识
   * @param sessionId 会话标识
   * @param roundIndex 轮次序号（1-based）
   * @param callIndex 旧位置路由为调用位置；完整身份路由为真实本地模型记录号，均从一开始
   * @param data 归因数据
   */
  public record AttributionResponse(
      String kind,
      String source,
      String sessionId,
      int roundIndex,
      int callIndex,
      AttributionData data) {

    /**
     * 紧凑构造器，验证不变量。
     *
     * @throws NullPointerException 当必填字段为 null 时
     */
    public AttributionResponse {
      Objects.requireNonNull(kind, "kind 不得为 null");
      Objects.requireNonNull(source, "source 不得为 null");
      Objects.requireNonNull(sessionId, "sessionId 不得为 null");
      Objects.requireNonNull(data, "data 不得为 null");
    }
  }

  /**
   * attribution 数据内容。
   *
   * @param callId 调用 ID
   * @param callKey 调用展示键
   * @param model 模型名称
   * @param scope 调用作用域
   * @param timestamp 调用时间戳
   * @param totalTokens 总 token 用量
   * @param freshInputTokens 非缓存输入 token
   * @param outputTokens 输出 token
   * @param cacheReadTokens 缓存读取 token
   * @param cacheWriteTokens 缓存写入 token
   * @param requestToolResultCount 请求侧工具结果数量
   * @param responseToolCallCount 响应侧工具调用数量
   * @param provenance 分量计量依据
   * @param responseTools 响应侧已记录工具指令的轻量链接
   * @param evidencePayloadId 可追溯的逐调用阅读载荷 ID，缺证时为空
   * @param evidence 该方向可回查的阅读片段及其本地估算
   */
  public record AttributionData(
      String callId,
      String callKey,
      String model,
      String scope,
      String timestamp,
      long totalTokens,
      long freshInputTokens,
      long outputTokens,
      long cacheReadTokens,
      long cacheWriteTokens,
      int requestToolResultCount,
      int responseToolCallCount,
      com.feipi.session.browser.domain.normalized.TokenProvenance provenance,
      List<AttributionTool> responseTools,
      String evidencePayloadId,
      List<AttributionEvidence> evidence) {

    /**
     * 紧凑构造器，验证不变量。
     *
     * @throws NullPointerException 当必填字段为 null 时
     */
    public AttributionData {
      Objects.requireNonNull(callId, "callId 不得为 null");
      Objects.requireNonNull(callKey, "callKey 不得为 null");
      Objects.requireNonNull(model, "model 不得为 null");
      Objects.requireNonNull(scope, "scope 不得为 null");
      timestamp = timestamp == null ? "" : timestamp;
      responseTools = List.copyOf(responseTools);
      evidence = List.copyOf(evidence);
    }
  }

  /**
   * 指向脱敏后的阅读片段；文本估算独立于服务商计量。
   *
   * @param bucketKey 归因桶键，对应阅读载荷中的片段位置
   * @param kind 片段类别
   * @param source 证据来源
   * @param label 阅读区标签
   * @param characters 脱敏正文的字符数
   * @param estimatedTokens 脱敏正文的本地 Token 估算
   */
  public record AttributionEvidence(
      String bucketKey,
      String kind,
      String source,
      String label,
      int characters,
      int estimatedTokens) {}

  /**
   * 单次响应中记录的工具声明；完整参数通过已存在的工具载荷接口读取。
   *
   * @param id 工具调用身份
   * @param name 工具名称
   * @param preview 工具输入的短预览
   * @param resultObserved 当前会话记录中是否观察到此工具结果
   * @param outputPresence 缺测结果的原生字段形态；不是可读结果
   */
  public record AttributionTool(
      String id,
      String name,
      String preview,
      boolean resultObserved,
      @JsonInclude(JsonInclude.Include.NON_NULL) String outputPresence) {}

  /**
   * bucket-detail API 响应。
   *
   * @param kind 响应类型（bucket_detail）
   * @param bucketKey 查询的 bucket 标识
   * @param roundIndex 轮次序号（1-based）
   * @param text bucket 内容文本
   * @param tokens 估算 token 数量
   * @param unavailableReason 缺少可读内容的原因
   * @param truncated 是否只返回限长片段
   */
  public record BucketDetailResponse(
      String kind,
      String bucketKey,
      int roundIndex,
      String text,
      long tokens,
      String unavailableReason,
      boolean truncated) {

    /**
     * 紧凑构造器，验证不变量。
     *
     * @throws NullPointerException 当必填字段为 null 时
     */
    public BucketDetailResponse {
      Objects.requireNonNull(kind, "kind 不得为 null");
      Objects.requireNonNull(bucketKey, "bucketKey 不得为 null");
      text = text == null ? "" : text;
      unavailableReason = unavailableReason == null ? "" : unavailableReason;
    }
  }

  /**
   * 统一错误响应。
   *
   * <p>所有 API 错误使用此 envelope，HTTP status code 决定错误类别。
   *
   * @param error 错误码（bad_request / not_found / internal_error）
   * @param message 人类可读错误描述
   */
  public record ApiErrorResponse(String error, String message) {

    /**
     * 紧凑构造器，验证不变量。
     *
     * @throws NullPointerException 当必填字段为 null 时
     */
    public ApiErrorResponse {
      Objects.requireNonNull(error, "error 不得为 null");
      Objects.requireNonNull(message, "message 不得为 null");
    }
  }

  /**
   * payload 未找到时的错误响应，包含可用 payload_id 列表。
   *
   * @param error 错误码
   * @param message 错误描述
   * @param availablePayloadIds 可用的 payload ID 列表（最多 10 个）
   */
  public record PayloadNotFoundResponse(
      String error, String message, List<String> availablePayloadIds) {

    /**
     * 紧凑构造器，验证不变量。
     *
     * @throws NullPointerException 当必填字段为 null 时
     */
    public PayloadNotFoundResponse {
      Objects.requireNonNull(error, "error 不得为 null");
      Objects.requireNonNull(message, "message 不得为 null");
      Objects.requireNonNull(availablePayloadIds, "availablePayloadIds 不得为 null");
      availablePayloadIds = List.copyOf(availablePayloadIds);
    }
  }

  /** API 响应 schema 版本常量。 */
  public static final String SCHEMA_VERSION = "1";

  /**
   * 规范化可为空字符串字段。
   *
   * @param value 原始字段值
   * @return 非 null 字符串
   */
  static String empty(String value) {
    return value == null ? "" : value;
  }

  /**
   * 校验必填字符串字段。
   *
   * @param value 原始字段值
   * @param fieldName 字段名称
   * @return 原始字段值
   */
  static String required(String value, String fieldName) {
    return ParamChecks.nonBlank(value, fieldName);
  }

  /**
   * 解码 URL 路径参数。
   *
   * @param value 已编码路径段
   * @return UTF-8 解码后的路径段
   */
  static String decodePathParam(String value) {
    return URLDecoder.decode(value, StandardCharsets.UTF_8);
  }
}
