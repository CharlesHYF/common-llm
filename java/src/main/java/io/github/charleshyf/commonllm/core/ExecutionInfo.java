package io.github.charleshyf.commonllm.core;

/**
 * 记录单次调用的派发证据、用量、终止原因和实际服务等级
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public final class ExecutionInfo {
	boolean hasOutput;
	String dispatch = "unknown";
	Boolean failureConfirmed;
	String vendorFinishReason;
	Boolean truncated;
	Boolean filtered;
	Object usage;
	String requestedServiceTier;
	String effectiveServiceTier;
	Boolean effectiveFast;

	public String getDispatch() {
		return dispatch;
	}

	public Boolean getFailureConfirmed() {
		return failureConfirmed;
	}

	public String getVendorFinishReason() {
		return vendorFinishReason;
	}

	public Boolean getTruncated() {
		return truncated;
	}

	public Boolean getFiltered() {
		return filtered;
	}

	public Object getUsage() {
		return usage;
	}

	public String getRequestedServiceTier() {
		return requestedServiceTier;
	}

	public String getEffectiveServiceTier() {
		return effectiveServiceTier;
	}

	public Boolean getEffectiveFast() {
		return effectiveFast;
	}

	public void recordDispatch(String value) {
		dispatch = value;
	}

	public void recordTerminal(String reason, Boolean failed) {
		dispatch = "sent";
		failureConfirmed = failed;
		vendorFinishReason = reason;
	}

	public void recordUsage(Object value) {
		usage = value;
	}

	public void recordRequest(String tier) {
		requestedServiceTier = tier;
	}

	public void recordTier(String value) {
		if (value == null) {
			return;
		}

		switch (value) {
			case "fast", "priority" -> effectiveFast = true;
			case "default", "standard", "flex" -> effectiveFast = false;
			case "auto", "scale" -> effectiveFast = null;
			default -> {
				return;
			}
		}

		effectiveServiceTier = value;
	}
}
