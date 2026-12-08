package com.feipi.session.browser.domain.source;

import com.feipi.session.browser.domain.annotation.DomainModel;
import com.feipi.session.browser.validation.ValidationSupport;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.List;
import java.util.Optional;

/**
 * 源中性的已解析事件记录。
 *
 * <p>该模型是 adapter parse 阶段与 normalization engine 之间的共享 core model。它只承载归一化所需的稳定字段，不保存 Jackson {@code
 * JsonNode}、SQLite row 或文件句柄；content 仅承载实际文本且不得进入日志。locator 应为可复现定位标识。
 *
 * @param locator 源记录定位符，来源于相对路径/会话内偏移等稳定信息
 * @param eventIndex 事件在源输入中的序号，从 0 开始
 * @param eventType 源中性事件类型，未知时为 {@code "unknown"}
 * @param callId 助手调用标识，缺失时为空
 * @param model 模型标识，缺失时为空
 * @param timestamp provider 原始时间戳文本，缺失时为空；时区语义保留在原始文本中
 * @param turnId 会话轮次标识，缺失时为空
 * @param usage token 用量分量，缺失分量为 0
 * @param toolCalls 该记录声明的工具调用列表，保持源内顺序
 * @param toolUseId 工具结果引用的工具调用标识，缺失时为空
 * @param toolName 独立工具调用记录的工具名称，缺失时为空
 * @param toolError 工具结果中的错误信息，非空表示工具执行失败；缺失时为空
 * @param relation 该记录携带的父子关系证据，缺失时为空关系
 * @param content 实际文本内容，缺失时为空且不输出到日志
 * @param responseMessageId assistant 响应的显式 message.id，仅 Qoder 合并使用，缺失时为空
 * @param responseStopReason assistant 响应的 stop_reason（如 end_turn、tool_use），缺失时为空
 * @param timing 源显式计时事实，缺失时为空计时
 * @param metaContext provider 显式声明的 meta 上下文，不作为人类 prompt 计数
 * @param toolObservation 工具执行器显式观测，缺失时为空
 * @param readingEvidence 该物理事件附带的阅读证据，不改变正文或事件类型
 * @param collaboration 明确协议的紧凑协作事实
 * @param callEvidence 源确认的响应身份，不从兼容调用 ID 推断
 * @param messageRole 原始消息的显式 user/assistant 角色；usage、推理和派生表示默认无角色
 */
@DomainModel
public record SourceRecord(
    /* 源记录定位符，来源于相对路径/会话内偏移等稳定信息。 */
    @NotBlank String locator,

    /* 事件在源输入中的序号，从 0 开始。 */
    @PositiveOrZero int eventIndex,

    /* 源中性事件类型，未知时为 {@code "unknown"}。 */
    @NotNull String eventType,

    /* 助手调用标识，缺失时为空。 */
    @NotNull Optional<String> callId,

    /* 模型标识，缺失时为空。 */
    @NotNull Optional<String> model,

    /* provider 原始时间戳文本，缺失时为空；时区语义保留在原始文本中。 */
    @NotNull Optional<String> timestamp,

    /* 会话轮次标识，缺失时为空。 */
    @NotNull Optional<String> turnId,

    /* token 用量分量，缺失分量为 0。 */
    @NotNull SourceRecordUsage usage,

    /* 该记录声明的工具调用列表，保持源内顺序。 */
    @NotNull List<SourceToolCall> toolCalls,

    /* 工具结果引用的工具调用标识，缺失时为空。 */
    @NotNull Optional<String> toolUseId,

    /* 独立工具调用记录的工具名称，缺失时为空。 */
    @NotNull Optional<String> toolName,

    /* 工具结果中的错误信息，非空表示工具执行失败；缺失时为空。 */
    @NotNull Optional<String> toolError,

    /* 该记录携带的父子关系证据，缺失时为空关系。 */
    @NotNull SourceRecordRelation relation,

    /* 记录的实际文本内容，用于归一化时填充 sourceUnits；缺失时为空。 */
    @NotNull String content,

    /* assistant 响应的显式 message.id，仅 Qoder 合并使用，缺失时为空。 */
    @NotNull Optional<String> responseMessageId,

    /* assistant 响应的 stop_reason（如 end_turn、tool_use），缺失时为空。 */
    @NotNull Optional<String> responseStopReason,

    /* 源显式计时事实。 */
    @NotNull SourceTiming timing,

    /* provider 显式声明的 meta 上下文，不改变原事件角色或内容。 */
    boolean metaContext,

    /* 仅原始消息的显式角色；不得从 usage 或调用边界推断。 */
    @NotNull Optional<String> messageRole,
    @NotNull Optional<SourceToolObservation> toolObservation,
    @NotNull List<SourceReadingEvidence> readingEvidence,
    @NotNull List<SourceCollaborationEvidence> collaboration,
    @NotNull Optional<SourceCallEvidence> callEvidence) {

  /** 未提供阅读或协作证据的源码便利入口。 */
  public SourceRecord(
      String locator,
      int eventIndex,
      String eventType,
      Optional<String> callId,
      Optional<String> model,
      Optional<String> timestamp,
      Optional<String> turnId,
      SourceRecordUsage usage,
      List<SourceToolCall> toolCalls,
      Optional<String> toolUseId,
      Optional<String> toolName,
      Optional<String> toolError,
      SourceRecordRelation relation,
      String content,
      Optional<String> responseMessageId,
      Optional<String> responseStopReason,
      SourceTiming timing,
      boolean metaContext,
      Optional<String> messageRole,
      Optional<SourceToolObservation> toolObservation) {
    this(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        content,
        responseMessageId,
        responseStopReason,
        timing,
        metaContext,
        messageRole,
        toolObservation,
        List.of(),
        List.of(),
        Optional.empty());
  }

  /** 仅替换明确来源关系，保留其余证据。 */
  public SourceRecord withRelation(SourceRecordRelation value) {
    return new SourceRecord(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        value,
        content,
        responseMessageId,
        responseStopReason,
        timing,
        metaContext,
        messageRole,
        toolObservation,
        readingEvidence,
        collaboration,
        callEvidence);
  }

  /** 仅替换紧凑协作事实。 */
  public SourceRecord withCollaboration(List<SourceCollaborationEvidence> facts) {
    return new SourceRecord(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        content,
        responseMessageId,
        responseStopReason,
        timing,
        metaContext,
        messageRole,
        toolObservation,
        readingEvidence,
        facts.stream()
            .map(fact -> fact.sourceLocator().isEmpty() ? fact.withSourceLocator(locator) : fact)
            .toList(),
        callEvidence);
  }

  /** 未提供执行器观测时保持未知。 */
  public SourceRecord(
      String locator,
      int eventIndex,
      String eventType,
      Optional<String> callId,
      Optional<String> model,
      Optional<String> timestamp,
      Optional<String> turnId,
      SourceRecordUsage usage,
      List<SourceToolCall> toolCalls,
      Optional<String> toolUseId,
      Optional<String> toolName,
      Optional<String> toolError,
      SourceRecordRelation relation,
      String content,
      Optional<String> responseMessageId,
      Optional<String> responseStopReason,
      SourceTiming timing,
      boolean metaContext,
      Optional<String> messageRole) {
    this(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        content,
        responseMessageId,
        responseStopReason,
        timing,
        metaContext,
        messageRole,
        Optional.empty());
  }

  /** 兼容未携带原始消息角色证据的旧构造器，不从事件类型猜角色。 */
  public SourceRecord(
      String locator,
      int eventIndex,
      String eventType,
      Optional<String> callId,
      Optional<String> model,
      Optional<String> timestamp,
      Optional<String> turnId,
      SourceRecordUsage usage,
      List<SourceToolCall> toolCalls,
      Optional<String> toolUseId,
      Optional<String> toolName,
      Optional<String> toolError,
      SourceRecordRelation relation,
      String content,
      Optional<String> responseMessageId,
      Optional<String> responseStopReason,
      SourceTiming timing,
      boolean metaContext) {
    this(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        content,
        responseMessageId,
        responseStopReason,
        timing,
        metaContext,
        Optional.empty());
  }

  /**
   * 兼容旧调用点的构造器。
   *
   * <p>未显式传入关系时使用空关系，新元数据默认为空。
   */
  public SourceRecord(
      String locator,
      int eventIndex,
      String eventType,
      Optional<String> callId,
      Optional<String> model,
      Optional<String> timestamp,
      Optional<String> turnId,
      SourceRecordUsage usage,
      List<SourceToolCall> toolCalls,
      Optional<String> toolUseId,
      Optional<String> toolName,
      Optional<String> toolError) {
    this(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        SourceRecordRelation.empty(),
        "");
  }

  /** 兼容未传入文本内容的关系记录，新元数据默认为空。 */
  public SourceRecord(
      String locator,
      int eventIndex,
      String eventType,
      Optional<String> callId,
      Optional<String> model,
      Optional<String> timestamp,
      Optional<String> turnId,
      SourceRecordUsage usage,
      List<SourceToolCall> toolCalls,
      Optional<String> toolUseId,
      Optional<String> toolName,
      Optional<String> toolError,
      SourceRecordRelation relation) {
    this(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        "");
  }

  /** 兼容未传入新元数据的 14 参数构造器。 */
  public SourceRecord(
      String locator,
      int eventIndex,
      String eventType,
      Optional<String> callId,
      Optional<String> model,
      Optional<String> timestamp,
      Optional<String> turnId,
      SourceRecordUsage usage,
      List<SourceToolCall> toolCalls,
      Optional<String> toolUseId,
      Optional<String> toolName,
      Optional<String> toolError,
      SourceRecordRelation relation,
      String content) {
    this(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        content,
        Optional.empty(),
        Optional.empty());
  }

  /** 兼容未携带显式计时事实的旧构造器。 */
  public SourceRecord(
      String locator,
      int eventIndex,
      String eventType,
      Optional<String> callId,
      Optional<String> model,
      Optional<String> timestamp,
      Optional<String> turnId,
      SourceRecordUsage usage,
      List<SourceToolCall> toolCalls,
      Optional<String> toolUseId,
      Optional<String> toolName,
      Optional<String> toolError,
      SourceRecordRelation relation,
      String content,
      Optional<String> responseMessageId,
      Optional<String> responseStopReason) {
    this(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        content,
        responseMessageId,
        responseStopReason,
        SourceTiming.empty());
  }

  /** 兼容未携带 meta 上下文标志的 17 参数构造器。 */
  public SourceRecord(
      String locator,
      int eventIndex,
      String eventType,
      Optional<String> callId,
      Optional<String> model,
      Optional<String> timestamp,
      Optional<String> turnId,
      SourceRecordUsage usage,
      List<SourceToolCall> toolCalls,
      Optional<String> toolUseId,
      Optional<String> toolName,
      Optional<String> toolError,
      SourceRecordRelation relation,
      String content,
      Optional<String> responseMessageId,
      Optional<String> responseStopReason,
      SourceTiming timing) {
    this(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        content,
        responseMessageId,
        responseStopReason,
        timing,
        false);
  }

  /** 仅替换显式计时事实，保留全部内容和父子证据。 */
  public SourceRecord withTiming(SourceTiming replacementTiming) {
    return new SourceRecord(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        content,
        responseMessageId,
        responseStopReason,
        replacementTiming,
        metaContext,
        messageRole,
        toolObservation,
        readingEvidence,
        collaboration,
        callEvidence);
  }

  /** 返回仅替换文本内容的不可变副本，保留全部元数据。 */
  public SourceRecord withContent(String replacementContent) {
    return new SourceRecord(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        replacementContent,
        responseMessageId,
        responseStopReason,
        timing,
        metaContext,
        messageRole,
        toolObservation,
        readingEvidence,
        collaboration,
        callEvidence);
  }

  /** 仅标注源明确提供的消息角色，不改变调用、内容或身份。 */
  public SourceRecord withMessageRole(Optional<String> role) {
    return new SourceRecord(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        content,
        responseMessageId,
        responseStopReason,
        timing,
        metaContext,
        role,
        toolObservation,
        readingEvidence,
        collaboration,
        callEvidence);
  }

  /** 仅替换执行器观测，不更改事件分类、结果或计数。 */
  public SourceRecord withToolObservation(Optional<SourceToolObservation> observation) {
    return new SourceRecord(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        content,
        responseMessageId,
        responseStopReason,
        timing,
        metaContext,
        messageRole,
        observation,
        readingEvidence,
        collaboration,
        callEvidence);
  }

  /** 返回绑定所选阅读证据的记录副本，保留全部事件字段。 */
  public SourceRecord withReadingEvidence(List<SourceReadingEvidence> evidence) {
    if (readingEvidence.equals(evidence)) return this;
    return new SourceRecord(
        locator,
        eventIndex,
        eventType,
        callId,
        model,
        timestamp,
        turnId,
        usage,
        toolCalls,
        toolUseId,
        toolName,
        toolError,
        relation,
        content,
        responseMessageId,
        responseStopReason,
        timing,
        metaContext,
        messageRole,
        toolObservation,
        evidence,
        collaboration,
        callEvidence);
  }

  /** 日志摘要不包含文本或其他 provider 原始字段。 */
  @Override
  public String toString() {
    return "SourceRecord[eventIndex=" + eventIndex + ", contentLength=" + content.length() + "]";
  }

  /**
   * 紧凑构造器，处理默认值并校验约束。
   *
   * <p>当 {@code eventType} 为空时默认为 {@code "unknown"}。新元数据规范化为 Optional.empty()。
   */
  public SourceRecord {
    callEvidence = callEvidence == null ? Optional.empty() : callEvidence;
    collaboration = List.copyOf(collaboration == null ? List.of() : collaboration);
    if (collaboration.size() > 128) throw new IllegalArgumentException("协作事实超限");
    toolObservation = toolObservation == null ? Optional.empty() : toolObservation;
    readingEvidence = readingEvidence == null ? List.of() : List.copyOf(readingEvidence);
    // eventType 默认值处理
    if (eventType == null || eventType.isBlank()) {
      eventType = "unknown";
    }
    // content 默认值处理
    content = content == null ? "" : content;
    // 集合防御性拷贝
    toolCalls = List.copyOf(toolCalls);
    // 新元数据规范化
    responseMessageId = responseMessageId == null ? Optional.empty() : responseMessageId;
    responseStopReason = responseStopReason == null ? Optional.empty() : responseStopReason;
    timing = timing == null ? SourceTiming.empty() : timing;
    messageRole = messageRole == null ? Optional.empty() : messageRole;
    if (messageRole.isPresent() && !List.of("user", "assistant").contains(messageRole.get())) {
      throw new IllegalArgumentException("messageRole must be user or assistant");
    }
    try {
      ValidationSupport.validateCanonicalConstructor(
          SourceRecord.class,
          locator,
          eventIndex,
          eventType,
          callId,
          model,
          timestamp,
          turnId,
          usage,
          toolCalls,
          toolUseId,
          toolName,
          toolError,
          relation,
          content,
          responseMessageId,
          responseStopReason,
          timing,
          metaContext,
          messageRole,
          toolObservation,
          readingEvidence,
          collaboration,
          callEvidence);
    } catch (ConstraintViolationException e) {
      translateValidation(e);
    }
  }

  /**
   * 创建只包含基础定位和类型信息的源记录。
   *
   * @param locator 源记录定位符
   * @param eventIndex 事件在源输入中的序号
   * @param eventType 源中性事件类型
   * @return 源中性记录
   */
  public static SourceRecord of(String locator, int eventIndex, String eventType) {
    return new SourceRecord(
        locator,
        eventIndex,
        eventType,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        SourceRecordUsage.empty(),
        List.of(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        SourceRecordRelation.empty(),
        "",
        Optional.empty(),
        Optional.empty());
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
      if (type == NotNull.class) {
        throw new NullPointerException(field + " 不得为 null");
      }
      if (type == NotBlank.class) {
        throw new IllegalArgumentException(field + " 不得为空");
      }
      if (type == PositiveOrZero.class) {
        throw new IllegalArgumentException(field + " 不得为负: " + v.getInvalidValue());
      }
    }
    throw e;
  }
}
