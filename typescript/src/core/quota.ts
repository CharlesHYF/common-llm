/**
 * 从公开事件读取额度并按模型族与窗口计算可用性
 * 创建日期：2026-12-31
 * 修改日期：2026-12-31
 */

import { isDeepStrictEqual } from "node:util";

import { createError } from "./errors.js";
import { isRecord, readNumber, readRecord, readString } from "./json.js";

type State = "blocked" | "warning" | "available" | "unknown";

export interface QuotaWindow {
	limitId: string | null;
	name: string;
	minutes: number;
	scope: string;
	status: State;
	usedPercent: number | null;
	resetAt: number | null;
}

export interface Availability {
	status: State;
	availableAt: number | null;
}

export interface QuotaSnapshot {
	unlimited: boolean | null;
	provider: string;
	sourceType: string;
	status: "unknown" | "known" | "unavailable";
	observedAt: number;
	windows: QuotaWindow[];
	balance: string | null;
	balanceUnit: "credits" | null;
	overageStatus: string | null;
	isUsingOverage: boolean | null;
	error: string | null;
}

export function emptyQuota(provider: string, sourceType: string, error: string | null = null): QuotaSnapshot {
	return {
		provider,
		sourceType,
		status: error ? "unavailable" : "unknown",
		observedAt: Math.floor(Date.now() / 1000),
		windows: [],
		unlimited: null,
		balance: null,
		balanceUnit: null,
		overageStatus: null,
		isUsingOverage: null,
		error,
	};
}

export function getAvailability(snapshot: QuotaSnapshot, model = ""): Availability {
	const result: Availability = {
		status: "unknown",
		availableAt: null,
	};

	for (const window of snapshot.windows) {
		if (window.scope.startsWith("model:")) {
			if (window.scope.slice(6) !== model) {
				continue;
			}
		} else if (window.scope !== "account" && !model.toLowerCase().split(/[.-]/).includes(window.scope)) {
			continue;
		}

		if (window.resetAt !== null && window.resetAt <= Date.now() / 1000) {
			continue;
		}

		if (window.status === "blocked") {
			if (result.status !== "blocked") {
				result.availableAt = window.resetAt;
			} else if (result.availableAt === null || window.resetAt === null) {
				result.availableAt = null;
			} else {
				result.availableAt = Math.max(result.availableAt, window.resetAt);
			}

			result.status = "blocked";
		} else if (result.status !== "blocked" && window.status === "warning") {
			result.status = "warning";
		} else if (result.status === "unknown" && window.status === "available") {
			result.status = "available";
		}
	}

	return result;
}

function readReset(row: unknown): number | null {
	const value = readNumber(row, "resetsAt");

	if (!value || value <= 0) {
		return null;
	}

	return Math.floor(value > 100_000_000_000 ? value / 1000 : value);
}

function readClaude(snapshot: QuotaSnapshot, payload: Record<string, unknown>): void {
	const info = isRecord(payload.rate_limit_info) ? payload.rate_limit_info : payload;
	snapshot.overageStatus = readString(info, "overageStatus") ?? snapshot.overageStatus;

	if (typeof info.isUsingOverage === "boolean") {
		snapshot.isUsingOverage = info.isUsingOverage;
	}

	const rows = { ...readRecord(info, "unifiedWindows") };
	const name = readString(info, "rateLimitType");

	if (name) {
		rows[name] = { ...readRecord(rows, name), ...info };
	}

	const states = new Map<string, State>([
		["allowed", "available"],

		["allowed_warning", "warning"],

		["rejected", "blocked"],
	]);

	for (const [key, row] of Object.entries(rows)) {
		if (key === "overage") {
			snapshot.overageStatus = readString(row, "status");
			continue;
		}

		if (!["five_hour", "seven_day", "seven_day_opus", "seven_day_sonnet", "seven_day_overage_included"].includes(key)) {
			continue;
		}

		const usage = readNumber(row, "utilization");
		const index = snapshot.windows.findIndex((window) => window.name === key);
		snapshot.windows[index === -1 ? snapshot.windows.length : index] = {
			limitId: null,
			name: key,
			minutes: key === "five_hour" ? 300 : 10080,
			scope: key === "seven_day_opus" || key === "seven_day_sonnet" ? key.slice(10) : "account",
			status: states.get(readString(row, "status") ?? "") ?? "unknown",
			usedPercent: usage === null ? null : usage * 100,
			resetAt: readReset(row),
		};
	}
}

function readCodex(snapshot: QuotaSnapshot, limits: Record<string, unknown>): void {
	const limitId = readString(limits, "limitId") || "codex";
	const slug = readString(limits, "normalModelSlug");
	let scope = limitId === "codex" ? "account" : "model:" + limitId;
	if (slug) {
		scope = "model:" + slug;
	}

	const remaining: QuotaWindow[] = [];
	for (const window of snapshot.windows) {
		if (window.limitId !== limitId) {
			remaining.push(window);
		}
	}

	snapshot.windows = remaining;
	if (Object.hasOwn(limits, "credits")) {
		const credits = readRecord(limits, "credits");
		snapshot.unlimited = typeof credits?.unlimited === "boolean" ? credits.unlimited : null;
		snapshot.balance = snapshot.unlimited ? null : readString(credits, "balance");
		snapshot.balanceUnit = snapshot.balance === null ? null : "credits";
	}

	for (const key of ["primary", "secondary"]) {
		const row = limits[key];
		const minutes = readNumber(row, "windowDurationMins");
		const usedPercent = readNumber(row, "usedPercent");

		if (!minutes || !Number.isInteger(minutes) || minutes <= 0 || usedPercent === null) {
			continue;
		}

		const names: Record<number, string> = {
			300: "five_hour",
			10080: "seven_day",
		};
		snapshot.windows.push({
			name: names[minutes] ?? key,
			minutes,
			scope,
			limitId,
			status: usedPercent >= 100 ? "blocked" : "available",
			usedPercent,
			resetAt: readReset(row),
		});
	}
}

export class QuotaWatch {
	private current: QuotaSnapshot;
	private availability: Availability = {
		status: "unknown",
		availableAt: null,
	};

	constructor(provider: string, private readonly isCurrent: () => boolean) {
		this.current = emptyQuota(provider, "cli");
	}

	get snapshot(): QuotaSnapshot {
		if (!this.isCurrent()) {
			throw createError("CONFIG_INVALID", "额度查询配置已失效");
		}

		return structuredClone(this.current);
	}

	observe(payload: Record<string, unknown>, model = ""): string[] {
		const candidate = this.snapshot;
		const values = isRecord(payload.params) ? payload.params : payload;

		if (candidate.provider === "claude_code") {
			readClaude(candidate, values);
		} else if (isRecord(values.rateLimits)) {
			readCodex(candidate, values.rateLimits);
		}

		candidate.status = "unknown";
		if (candidate.unlimited !== null || candidate.windows.length || candidate.balance !== null || candidate.overageStatus !== null) {
			candidate.status = "known";
		}

		const current = getAvailability(candidate, model);
		const events: string[] = [];

		if (!isDeepStrictEqual(candidate, this.current)) {
			events.push("quota_updated");

			if (current.status === "warning" && this.availability.status !== current.status) {
				events.push("quota_warning");
			} else if (current.status === "blocked" && this.availability.status !== current.status) {
				events.push("quota_exhausted");
			}

			candidate.observedAt = Math.floor(Date.now() / 1000);
			this.current = candidate;
		}

		if (!isDeepStrictEqual(current, this.availability)) {
			events.push("availability_changed");
			this.availability = current;
		}

		return events;
	}
}
