package io.github.charleshyf.commonllm.core;

import java.util.List;

/**
 * 具体模型及其别名和能力，未声明档位为 null，明确不支持为空列表
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */
public record ModelInfo(
	String id,
	String displayName,
	String description,
	List<String> aliases,
	boolean isDefault,
	List<String> declaredEfforts,
	Boolean supportsFastMode,
	Boolean supportsAutoMode
) {
	public ModelInfo {
		aliases = List.copyOf(aliases);

		if (declaredEfforts != null) {
			declaredEfforts = List.copyOf(declaredEfforts);
		}
	}
}
