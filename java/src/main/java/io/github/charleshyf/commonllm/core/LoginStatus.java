package io.github.charleshyf.commonllm.core;

/**
 * 只公开指定 CLI 的登录状态及可核对的失效时间
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public record LoginStatus(String status, Long expiresAt) {
}
