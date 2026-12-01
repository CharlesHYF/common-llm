# -*- coding: utf-8 -*-
"""
思考示例：开启思考并返回思考内容，按顺序打印思考片段与正文及推理 token
创建日期：2026-12-01
修改日期：2026-12-01
"""
import asyncio
import sys

from common_llm import CommonLlm, CommonLlmError, Message, ModelRequest, Reasoning, ReasoningPart, TextPart


async def reason(provider: str) -> None:
    llm = CommonLlm.create()
    try:
        response = await llm.generate(
            ModelRequest(
                provider=provider,
                messages=[
                    Message.from_text("user", "一个笼子里有鸡和兔共 35 只，脚共 94 只，鸡和兔各有多少只"),
                ],
                reasoning=Reasoning(effort="medium", include_content=True),
            )
        )
        for part in response.content_parts:
            if isinstance(part, ReasoningPart):
                # 跳过厂商加密后不可读的思考片段
                if part.redacted or not part.text:
                    continue

                print(f"[思考] {part.text}")
            elif isinstance(part, TextPart):
                print(part.text)

        print(f"推理 token：{response.usage.reasoning_tokens}")
    except CommonLlmError as error:
        print(f"调用失败：{error}")
    finally:
        await llm.close()


if __name__ == "__main__":
    asyncio.run(reason(sys.argv[1] if len(sys.argv) > 1 else "anthropic"))
