package io.github.charleshyf.commonllm.core;

/**
 * 厂商允许展示的思考片段，段标识只在当前运行内有效
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public record AgentReasoningPart(String segmentId, String parentToolUseId, String text) {
}
