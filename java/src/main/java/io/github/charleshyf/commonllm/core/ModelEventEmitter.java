package io.github.charleshyf.commonllm.core;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 按契约规则生成带序号的模型事件并缓存待读取事件
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */
public final class ModelEventEmitter {

	public ModelEventEmitter withRequestTier(String tier) {
		execution.recordRequest(tier);
		return this;
	}


	private ExecutionInfo execution = new ExecutionInfo();
	private String requestId;

	public void recordRequestId(String value) {
		requestId = value;
	}

	@com.fasterxml.jackson.annotation.JsonIgnore
	public ExecutionInfo getExecution() {
		return execution;
	}


	private final Object client;
	private final String protocol;
	private final String traceId;
	private final String provider;
	private final Deque<ModelEvent> pendingEvents = new ArrayDeque<>();
	private long nextSequence;
	private boolean hasTerminalEvent;

	public ModelEventEmitter(String traceId, String provider) {
		this(traceId, provider, null, null);
	}

	public ModelEventEmitter(String traceId, String provider, Object client, String protocol) {
		this.client = client;
		this.protocol = protocol;
		this.traceId = traceId;
		this.provider = provider;
	}

	public void emitStarted(String model, String responseId) {
		add(newBuilder(ModelEventType.STARTED).model(model).responseId(responseId));
	}

	/**
	 * 发出文本增量，空字符串不发出
	 */
	public void emitTextDelta(String text) {
		if (text == null || text.isEmpty()) {
			return;
		}

		add(newBuilder(ModelEventType.TEXT_DELTA).text(text));
	}

	/**
	 * 发出思考摘要或思考文本增量，空字符串不发出
	 */
	public void emitReasoningDelta(String text) {
		if (text == null || text.isEmpty()) {
			return;
		}

		add(newBuilder(ModelEventType.REASONING_DELTA).text(text));
	}

	/**
	 * 发出工具调用增量，id、name 与参数都为空时不发出
	 */
	public void emitToolCallDelta(int index, String toolCallId, String toolName, String argumentsDelta) {
		String safeDelta = argumentsDelta == null ? "" : argumentsDelta;

		if (toolCallId == null && toolName == null && safeDelta.isEmpty()) {
			return;
		}

		add(newBuilder(ModelEventType.TOOL_CALL_DELTA).index(index).toolCallId(toolCallId).toolName(toolName).argumentsDelta(safeDelta));
	}

	public void emitToolCallDelta(int index, ContentPart part) {
		add(newBuilder(ModelEventType.TOOL_CALL_DELTA)
			.index(index)
			.toolCallId(part.getId())
			.toolName(part.getName())
			.argumentsDelta(part.getArguments()));
	}

	public void emitUsage(Usage usage) {
		execution.usage = usage;
		add(newBuilder(ModelEventType.USAGE).usage(usage));
	}

	public void emitCompleted(ModelResponse response) {
		response.getExecution().recordRequest(execution.requestedServiceTier);
		if (client != null) {
			response.bindOrigin(client, protocol);
		}
		add(newBuilder(ModelEventType.COMPLETED).response(response));
	}

	public void emitError(ErrorInfo error) {
		ExecutionInfo failure = error.getExecution();
		if (requestId != null || nextSequence > 0 || execution.usage != null) {
			failure.dispatch = "sent";
		}

		failure.requestedServiceTier = execution.requestedServiceTier;
		failure.hasOutput = execution.hasOutput;
		if (failure.usage == null) {
			failure.usage = execution.usage;
		}

		add(newBuilder(ModelEventType.ERROR).error(error.withRequestId(requestId)));
	}

	public boolean hasTerminalEvent() {
		return hasTerminalEvent;
	}

	public boolean hasPendingEvents() {
		return !pendingEvents.isEmpty();
	}

	public ModelEvent pollEvent() {
		return pendingEvents.pollFirst();
	}

	public String getTraceId() {
		return traceId;
	}

	public String getProvider() {
		return provider;
	}

	private ModelEvent.Builder newBuilder(ModelEventType type) {
		if (type == ModelEventType.TEXT_DELTA || type == ModelEventType.REASONING_DELTA || type == ModelEventType.TOOL_CALL_DELTA) {
			execution.hasOutput = true;
		}

		return ModelEvent.builder(type, traceId, nextSequence, provider);
	}

	private void add(ModelEvent.Builder builder) {
		// 终止事件之后不再产生任何事件
		if (hasTerminalEvent) {
			return;
		}

		ModelEvent event = builder.build();
		nextSequence++;
		pendingEvents.addLast(event);

		if (event.getType().isTerminal()) {
			hasTerminalEvent = true;
		}
	}
}
