# -*- coding: utf-8 -*-
"""
读取厂商公开额度证据并按窗口和模型族判断可用性
创建日期：2026-12-31
修改日期：2026-12-31
"""
import time
from collections.abc import Callable
from typing import Any

from pydantic import Field

from common_llm.core.contract import ContractModel
from common_llm.core.errors import ErrorCategory, build_error


class QuotaWindow(ContractModel):
    limit_id: str | None = None
    name: str
    minutes: int | None = None
    scope: str = "account"
    status: str
    used_percent: float | None = None
    reset_at: int | None = None


class Availability(ContractModel):
    status: str = "unknown"
    available_at: int | None = None


class QuotaSnapshot(ContractModel):
    provider: str
    source_type: str = "cli"
    status: str = "unknown"
    observed_at: int = Field(default_factory=lambda: int(time.time()))
    windows: list[QuotaWindow] = Field(default_factory=list)
    unlimited: bool | None = None
    balance: str | None = None
    balance_unit: str | None = None
    overage_status: str | None = None
    is_using_overage: bool | None = None
    error: str | None = None

    def get_availability(self, model: str = "") -> Availability:
        result = Availability()
        now = time.time()
        for window in self.windows:
            if window.scope.startswith("model:"):
                if window.scope[6:] != model:
                    continue
            elif window.scope != "account" and window.scope not in model.lower().replace(".", "-").split("-"):
                continue

            if window.reset_at is not None and window.reset_at <= now:
                continue

            if window.status == "blocked":
                if result.status != "blocked":
                    result = Availability(status="blocked", available_at=window.reset_at)
                elif result.available_at is None or window.reset_at is None:
                    result.available_at = None
                else:
                    result.available_at = max(result.available_at, window.reset_at)
            elif result.status != "blocked" and window.status == "warning":
                result.status = "warning"
            elif result.status == "unknown" and window.status == "available":
                result.status = "available"

        return result


def _reset(value: Any) -> int | None:
    if type(value) not in (int, float) or value <= 0:
        return None

    return int(value / 1000) if value > 100_000_000_000 else int(value)


def _claude(snapshot: QuotaSnapshot, payload: dict[str, Any]) -> None:
    info = payload.get("rate_limit_info", payload)
    if not isinstance(info, dict):
        return

    if isinstance(info.get("overageStatus"), str):
        snapshot.overage_status = info["overageStatus"]

    if isinstance(info.get("isUsingOverage"), bool):
        snapshot.is_using_overage = info["isUsingOverage"]

    entries = info.get("unifiedWindows")
    rows = dict(entries) if isinstance(entries, dict) else {}
    if isinstance(info.get("rateLimitType"), str):
        name = info["rateLimitType"]
        row = rows.get(name)
        rows[name] = {**row, **info} if isinstance(row, dict) else info

    statuses = {"rejected": "blocked", "allowed_warning": "warning", "allowed": "available"}
    by_name: dict[str, QuotaWindow] = {}
    for window in snapshot.windows:
        by_name[window.name] = window

    for name, row in rows.items():
        if not isinstance(row, dict) or name not in ("five_hour", "seven_day", "seven_day_opus", "seven_day_sonnet", "seven_day_overage_included", "overage"):
            continue

        if name == "overage":
            snapshot.overage_status = row.get("status")
            continue

        usage = row.get("utilization")
        by_name[name] = QuotaWindow(
            name=name, minutes=300 if name == "five_hour" else 10080,
            scope=name.removeprefix("seven_day_") if name in ("seven_day_opus", "seven_day_sonnet") else "account",
            status=statuses.get(str(row.get("status")), "unknown"),
            used_percent=usage * 100 if isinstance(usage, (int, float)) and not isinstance(usage, bool) else None,
            reset_at=_reset(row.get("resetsAt")),
        )

    snapshot.windows = list(by_name.values())


def _codex(snapshot: QuotaSnapshot, payload: dict[str, Any]) -> None:
    limits = payload.get("rateLimits")
    if not isinstance(limits, dict):
        return

    limit_id = str(limits.get("limitId") or "codex")
    slug = limits.get("normalModelSlug")
    scope = "account" if limit_id == "codex" else "model:" + limit_id
    if isinstance(slug, str) and slug:
        scope = "model:" + slug

    remaining: list[QuotaWindow] = []
    for window in snapshot.windows:
        if window.limit_id != limit_id:
            remaining.append(window)

    snapshot.windows = remaining
    if "credits" in limits:
        credits = limits["credits"]
        balance = credits.get("balance") if isinstance(credits, dict) else None
        unlimited = credits.get("unlimited") if isinstance(credits, dict) else None
        snapshot.unlimited = unlimited if isinstance(unlimited, bool) else None
        snapshot.balance = balance if isinstance(balance, str) and not snapshot.unlimited else None
        snapshot.balance_unit = "credits" if snapshot.balance is not None else None

    for key in ("primary", "secondary"):
        row = limits.get(key)
        if not isinstance(row, dict):
            continue

        minutes = row.get("windowDurationMins")
        usage = row.get("usedPercent")
        if type(minutes) is not int or minutes <= 0 or not isinstance(usage, (int, float)) or isinstance(usage, bool):
            continue

        snapshot.windows.append(QuotaWindow(
            scope=scope, limit_id=limit_id,
            name={300: "five_hour", 10080: "seven_day"}.get(minutes, key),
            minutes=minutes, status="blocked" if usage >= 100 else "available",
            used_percent=usage, reset_at=_reset(row.get("resetsAt")),
        ))


class QuotaWatch:
    """
    按一次订阅合并额度，拒绝在重载或关闭后读取和写入旧状态
    """

    def __init__(self, provider: str, is_current: Callable[[], bool]) -> None:
        self._is_current = is_current
        self._snapshot = QuotaSnapshot(provider=provider)
        self._availability = Availability()

    @property
    def snapshot(self) -> QuotaSnapshot:
        if not self._is_current():
            raise build_error(ErrorCategory.CONFIG_INVALID, "额度查询配置已失效")

        return self._snapshot.model_copy(deep=True)

    def observe(self, payload: dict[str, Any], model: str = "") -> list[str]:
        candidate = self.snapshot
        values = payload.get("params", payload)
        if not isinstance(values, dict):
            return []

        if candidate.provider == "claude_code":
            _claude(candidate, values)
        else:
            _codex(candidate, values)

        candidate.status = "unknown"
        if candidate.unlimited is not None or candidate.windows or candidate.balance is not None or candidate.overage_status is not None:
            candidate.status = "known"

        current = candidate.get_availability(model)
        events: list[str] = []
        if candidate != self._snapshot:
            events.append("quota_updated")
            if current.status == "warning" and self._availability.status != current.status:
                events.append("quota_warning")
            elif current.status == "blocked" and self._availability.status != current.status:
                events.append("quota_exhausted")

            candidate.observed_at = int(time.time())
            self._snapshot = candidate

        if self._availability != current:
            events.append("availability_changed")
            self._availability = current

        return events
