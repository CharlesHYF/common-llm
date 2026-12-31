package io.github.charleshyf.commonllm.core;

/**
 * 指向宿主核准目录中的本轮图片
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public record AgentArtifact(String threadId, String turnId, String itemId, String mediaType, String path) {
}
