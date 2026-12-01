# -*- coding: utf-8 -*-
"""
Prompt caching 示例：在较长的 system 文本上设置缓存断点并连续请求两次，对比缓存命中的 token
创建日期：2026-12-01
修改日期：2026-12-01
"""
import asyncio
import sys

from common_llm import CacheControl, CommonLlm, CommonLlmError, Message, ModelRequest, TextPart

SYSTEM_RULES = [
    "回答必须使用简体中文，语气专业克制，不使用比喻和口语化表达。",
    "涉及数字时给出单位与计算过程，无法确认的数据明确说明来源缺失。",
    "回答先给结论，再给依据，依据按重要程度从高到低排列。",
    "遇到含糊的问题先列出可能的理解方式，再按最常见的理解作答。",
    "不编造人名、机构名、法规条文与统计数据，不确定时说明不确定。",
]


def build_system_text() -> str:
    """
    组装超过 Anthropic 最小缓存长度（约 1024 token）的固定 system 说明
    """
    lines: list[str] = ["你是企业内部知识助手，请遵守以下规则："]
    for round_index in range(1, 21):
        for rule in SYSTEM_RULES:
            lines.append(f"第 {round_index} 组规则：{rule}")

    return "\n".join(lines)


async def ask_twice(provider: str) -> None:
    llm = CommonLlm.create()
    try:
        request = ModelRequest(
            provider=provider,
            messages=[
                Message(
                    role="system",
                    content=[
                        TextPart(text=build_system_text(), cache_control=CacheControl(type="ephemeral")),
                    ],
                ),
                Message.from_text("user", "用一句话说明你的回答原则"),
            ],
        )
        # 第二次请求的 system 前缀与第一次完全相同，应命中缓存，cached_input_tokens 大于 0
        for attempt in range(1, 3):
            response = await llm.generate(request)
            print(f"第 {attempt} 次：input_tokens={response.usage.input_tokens}，cached_input_tokens={response.usage.cached_input_tokens}")
    except CommonLlmError as error:
        print(f"调用失败：{error}")
    finally:
        await llm.close()


if __name__ == "__main__":
    asyncio.run(ask_twice(sys.argv[1] if len(sys.argv) > 1 else "anthropic"))
