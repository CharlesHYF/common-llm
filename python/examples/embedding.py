# -*- coding: utf-8 -*-
"""
Embeddings 示例：计算多条文本的向量并打印维度
创建日期：2026-11-30
修改日期：2026-11-30
"""
import asyncio
import sys

from common_llm import CommonLlm, CommonLlmError, EmbeddingRequest


async def embed(provider: str) -> None:
    llm = CommonLlm.create()
    try:
        response = await llm.embed(EmbeddingRequest(provider=provider, inputs=["上海今天天气如何", "北京明天会下雨吗"]))
        for embedding in response.embeddings:
            print(f"第 {embedding.index} 条：{len(embedding.vector)} 维")

        print(f"模型：{response.model}，输入 token：{response.usage.input_tokens}")
    except CommonLlmError as error:
        print(f"计算失败：{error}")
    finally:
        await llm.close()


if __name__ == "__main__":
    asyncio.run(embed(sys.argv[1] if len(sys.argv) > 1 else "openai"))
