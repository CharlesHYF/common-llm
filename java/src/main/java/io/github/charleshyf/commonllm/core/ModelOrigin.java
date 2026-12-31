package io.github.charleshyf.commonllm.core;

import java.lang.ref.WeakReference;

/**
 * 关联当前客户端与本次查询，避免目录或上下文延长旧客户端的生命周期
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public final class ModelOrigin {
	private final WeakReference<Object> client;

	public ModelOrigin(Object client) {
		this.client = new WeakReference<>(client);
	}

	public boolean matches(Object target) {
		return target != null && client.get() == target;
	}
}
