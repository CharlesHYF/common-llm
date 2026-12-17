package io.github.charleshyf.commonllm.core.process;

import io.github.charleshyf.commonllm.core.CommonLlmException;
import io.github.charleshyf.commonllm.core.ErrorCategory;
import io.github.charleshyf.commonllm.core.ErrorInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

/**
 * 限制单个 AgentClient 的并发运行数并按 runId 登记取消与关闭操作
 * 创建日期：2026-11-16
 * 修改日期：2026-12-17
 */
public final class AgentRunTracker {

	private final String agent;
	private final int maxConcurrentRuns;
	private final Semaphore permits;
	private final BooleanSupplier acquireGeneration;
	private final Runnable releaseGeneration;
	private final Map<String, Runnable> cancelActions = new ConcurrentHashMap<>();
	private final Map<String, Runnable> closeActions = new ConcurrentHashMap<>();

	public AgentRunTracker(String agent, int maxConcurrentRuns) {
		this(agent, maxConcurrentRuns, () -> true, () -> {});
	}

	public AgentRunTracker(String agent, int maxConcurrentRuns, BooleanSupplier acquireGeneration, Runnable releaseGeneration) {
		this.acquireGeneration = acquireGeneration;
		this.releaseGeneration = releaseGeneration;
		this.agent = agent;
		this.maxConcurrentRuns = maxConcurrentRuns;
		this.permits = new Semaphore(maxConcurrentRuns);
	}

	/**
	 * 占用一个运行名额，超出上限报可重试的 RATE_LIMITED
	 */
	public void acquire() {
		if (!acquireGeneration.getAsBoolean()) {
			throw CommonLlmException.of(ErrorCategory.CONFIG_INVALID, "客户端已关闭", agent);
		}

		if (!permits.tryAcquire()) {
			releaseGeneration.run();
			throw new CommonLlmException(ErrorInfo.builder(ErrorCategory.RATE_LIMITED, "并发运行数已达上限 max_concurrent_runs=" + maxConcurrentRuns).provider(agent).retriable(true).build());
		}
	}

	/**
	 * 登记运行的取消操作与客户端关闭时执行的关闭操作
	 */
	public void register(String runId, Runnable cancelAction, Runnable closeAction) {
		cancelActions.put(runId, cancelAction);
		closeActions.put(runId, closeAction);
	}

	/**
	 * 运行结束时注销并释放名额，重复调用只释放一次
	 */
	public void release(String runId) {
		closeActions.remove(runId);

		if (cancelActions.remove(runId) != null) {
			permits.release();
			releaseGeneration.run();
		}
	}

	/**
	 * 取消指定运行，runId 不存在时返回 false
	 */
	public boolean cancel(String runId) {
		Runnable cancelAction = cancelActions.get(runId);

		if (cancelAction == null) {
			return false;
		}

		cancelAction.run();
		return true;
	}

	/**
	 * 客户端关闭时对所有未结束的运行执行关闭操作
	 */
	public void closeAll() {
		List<Runnable> actions = new ArrayList<>(closeActions.values());

		for (Runnable closeAction : actions) {
			closeAction.run();
		}
	}
}
