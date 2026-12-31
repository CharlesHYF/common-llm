# -*- coding: utf-8 -*-
"""
解析恢复时间并按错误证据选择操作，不执行重试或付费
创建日期：2026-12-31
修改日期：2026-12-31
"""
import time
from email.utils import parsedate_to_datetime
from typing import TYPE_CHECKING

from common_llm.core.contract import ContractModel

if TYPE_CHECKING:
    from common_llm.core.errors import ErrorInfo

_CATEGORIES = {
    "AUTH_FAILED": "relogin",
    "AUTH_MISSING": "relogin",
    "PERMISSION_DENIED": "contact_admin",
    "RATE_LIMITED": "retry_later",
    "QUOTA_EXCEEDED": "check_quota",
    "CONFIG_INVALID": "check_config",
    "MODEL_UNAVAILABLE": "choose_model",
    "CLI_NOT_FOUND": "install_cli",
    "CLI_VERSION_UNSUPPORTED": "update_cli",
    "TIMEOUT": "retry_later",
    "NETWORK_ERROR": "retry_later",
    "CANCELLED": "none",
}

_CODES = {
    "credit_balance_exhausted": "check_billing",
    "insufficient_balance": "check_billing",
    "billing_error": "check_billing",
    "organization_spend_limit_exceeded": "check_organization_budget",
    "organization_usage_limit_exceeded": "check_organization_budget",
    "project_spend_limit_exceeded": "check_project_budget",
    "api_key_spend_limit_exceeded": "check_key_budget",
    "context_length_exceeded": "reduce_input",
    "invalid_signature": "check_context",
    "content_filter": "change_input",
    "usage_limit_reached": "wait_for_reset",
    "five_hour": "wait_for_reset",
    "seven_day": "wait_for_reset",
    "seven_day_overage_included": "wait_for_reset",
    "seven_day_opus": "wait_for_reset",
    "seven_day_sonnet": "wait_for_reset",
}


class Recovery(ContractModel):
    reason: str
    action: str
    available_at: int | None
    auto_retry_allowed: bool


def retry_after(value: str | None) -> int | None:
    if not value:
        return None

    try:
        if value.strip().isdigit():
            seconds = int(value)
            return seconds if seconds <= 2_147_483_647 else None

        return max(0, int(parsedate_to_datetime(value).timestamp()) - int(time.time()))
    except (ValueError, OverflowError, TypeError, OSError):
        return None


def get_recovery(info: "ErrorInfo", has_output: bool = False) -> Recovery:
    reason = info.limit or info.vendor_code or info.category.value.lower()
    action = _CODES.get(reason.lower(), _CATEGORIES.get(info.category.value, "inspect"))
    if info.category.value == "QUOTA_EXCEEDED" and info.status_code == 402 and action == "check_quota":
        action = "check_billing"

    return Recovery(
        reason=reason, action=action, available_at=info.available_at,
        auto_retry_allowed=not has_output and not info.execution.has_output and info.execution.usage is None and info.retriable and info.category.value == "RATE_LIMITED"
        and (info.available_at is None or info.available_at <= time.time() + 60),
    )


def is_login_error(message: str) -> bool:
    for phrase in ("login expired", "not logged in", "authentication expired", "please run /login", "token expired", "session has expired", "please run codex login"):
        if phrase in message.lower():
            return True

    return False
