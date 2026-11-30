package io.github.charleshyf.commonllm.core;

/**
 * 统一的文本向量化客户端
 * 创建日期：2026-11-30
 * 修改日期：2026-11-30
 */
public interface EmbeddingClient extends AutoCloseable {

	/**
	 * 同步生成向量，失败时抛出 CommonLlmException
	 */
	EmbeddingResponse embed(EmbeddingRequest request);

	/**
	 * 查询是否支持指定能力，只对 embeddings 返回 true
	 */
	boolean supports(String feature);

	/**
	 * 返回底层官方 SDK 客户端，与同一 Provider 的 ModelClient 共用
	 */
	Object nativeClient();

	/**
	 * 释放向量化客户端自身的资源，共用的 SDK 客户端由 ModelClient 关闭
	 */
	@Override
	void close();
}
