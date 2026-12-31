package io.github.charleshyf.commonllm.core;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 为 Agent 事件填写公共字段与序号并写入缓存
 * 创建日期：2026-11-16
 * 修改日期：2026-12-31
 */
public final class AgentEventEmitter {

	private ExecutionInfo execution = new ExecutionInfo();

	@com.fasterxml.jackson.annotation.JsonIgnore
	public ExecutionInfo getExecution() {
		return execution;
	}


	private final String traceId;
	private final String runId;
	private final String agent;
	private final AgentEventBuffer buffer;
	private String sessionId;
	private long nextSequence;
	private boolean hasTerminalEvent;
	private boolean includeReasoning;
	private final Map<String, AgentReasoningPart> parts = new LinkedHashMap<>();
	private final Set<String> completedParts = new HashSet<>();

	public void setReasoning(Reasoning reasoning) {
		includeReasoning = reasoning != null && reasoning.shouldIncludeContent();
	}

	public List<AgentReasoningPart> getReasoningParts() {
		return List.copyOf(parts.values());
	}

	public synchronized void reasoning(String messageId, int index, String parent, String text, boolean isFinal) {
		String key = (parent == null ? "" : parent) + ":" + messageId + ":" + index;

		if (!includeReasoning || messageId == null || completedParts.contains(key) || text == null || (text.isEmpty() && !parts.containsKey(key))) {
			return;
		}

		if (!parts.containsKey(key)) {
			parts.put(key, new AgentReasoningPart(key, parent, ""));
			emitPart(AgentEventType.REASONING_STARTED, key, parent, null);
		}

		String prefix = parts.get(key).text();

		if (isFinal) {
			text = text.startsWith(prefix) ? text.substring(prefix.length()) : "";
		}

		if (!text.isEmpty()) {
			parts.put(key, new AgentReasoningPart(key, parent, prefix + text));
			emitPart(AgentEventType.REASONING_DELTA, key, parent, text);
		}

		if (isFinal) {
			completedParts.add(key);
			emitPart(AgentEventType.REASONING_COMPLETED, key, parent, null);
		}
	}

	private void emitPart(AgentEventType type, String key, String parent, String delta) {
		emit(AgentEvent.builder(type).field("segmentId", key).field("parentToolUseId", parent).field("delta", delta));
	}

	public AgentEventEmitter(String traceId, String runId, String agent, AgentEventBuffer buffer) {
		this.traceId = traceId;
		this.runId = runId;
		this.agent = agent;
		execution.dispatch = "not_sent";
		this.buffer = buffer;
	}

	public synchronized void setSessionId(String sessionId) {
		this.sessionId = sessionId;
	}

	public synchronized String getSessionId() {
		return sessionId;
	}

	public String getTraceId() {
		return traceId;
	}

	public String getRunId() {
		return runId;
	}

	public String getAgent() {
		return agent;
	}

	/**
	 * 发出事件，终止事件之后的事件一律丢弃并返回 null
	 */
	public AgentEvent emit(AgentEvent.Builder builder) {
		AgentEvent event;

		synchronized (this) {
			if (hasTerminalEvent) {
				return null;
			}

			event = builder.build(traceId, runId, sessionId, nextSequence, agent);
			if (event.getType() == AgentEventType.USAGE) {
				execution.usage = event.getUsage();
			}

			if (event.getType() == AgentEventType.MESSAGE || event.getType() == AgentEventType.TOOL_STARTED || event.getType() == AgentEventType.REASONING_DELTA) {
				execution.hasOutput = true;
				execution.dispatch = "sent";
			}

			if (event.getType().isTerminal()) {
				for (AgentReasoningPart part : parts.values()) {
					if (completedParts.add(part.segmentId())) {
						buffer.add(AgentEvent.builder(AgentEventType.REASONING_COMPLETED)
							.field("segmentId", part.segmentId()).field("parentToolUseId", part.parentToolUseId())
							.field("delta", null).field("interrupted", true)
							.build(traceId, runId, sessionId, nextSequence++, agent));
					}
				}

				event = builder.build(traceId, runId, sessionId, nextSequence, agent);
				event.withExecution(execution);
				if (event.getError() != null) {
					if ("not_sent".equals(execution.dispatch)) {
						execution.failureConfirmed = true;
					}

					event.getError().withExecution(execution);
				}

				if (event.getResult() != null) {
					event.getResult().withExecution(execution);
				}

				hasTerminalEvent = true;
			}

			nextSequence++;
		}

		buffer.add(event);
		return event;
	}

	public synchronized boolean hasTerminalEvent() {
		return hasTerminalEvent;
	}
}
