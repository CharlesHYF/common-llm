# -*- coding: utf-8 -*-
"""
文件输入示例：以 base64 发送本地 PDF 并要求模型用一句话概括内容
创建日期：2026-12-01
修改日期：2026-12-01
"""
import asyncio
import base64
import sys
from pathlib import Path

from common_llm import CommonLlm, CommonLlmError, FilePart, Message, ModelRequest, TextPart


def read_pdf_base64(pdf_path: Path) -> str:
    """
    读取本地 PDF 并转换为标准 base64 字符串
    """
    return base64.b64encode(pdf_path.read_bytes()).decode("ascii")


async def summarize_file(provider: str, filename: str, encoded: str) -> None:
    llm = CommonLlm.create()
    try:
        # OpenAI 的 base64 文件必须带 filename，否则本库报 CONFIG_INVALID
        message = Message(
            role="user",
            content=[
                FilePart(mime_type="application/pdf", base64=encoded, filename=filename),
                TextPart(text="用一句话概括这份文件的内容"),
            ],
        )
        response = await llm.generate(ModelRequest(provider=provider, messages=[message]))
        print(response.text)
    except CommonLlmError as error:
        print(f"调用失败：{error}")
    finally:
        await llm.close()


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print("用法：uv run python examples/file_input.py <PDF 路径> [Provider 实例名，默认 openai]")
        sys.exit(1)

    pdf_path = Path(sys.argv[1])
    asyncio.run(summarize_file(sys.argv[2] if len(sys.argv) > 2 else "openai", pdf_path.name, read_pdf_base64(pdf_path)))
