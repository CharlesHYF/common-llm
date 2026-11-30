# -*- coding: utf-8 -*-
"""
Gemini embedding 适配器，经 embed_content 调用 batchEmbedContents，每条输入对应一个 Content
创建日期：2026-11-30
修改日期：2026-11-30
"""
from google import genai
from google.genai import types

from common_llm.core.embedding_client import BaseEmbeddingClient, EmbeddingCallContext, build_vector_count_error
from common_llm.core.types import Embedding, EmbeddingResponse, EmbeddingUsage

MAPPED_KEYS = ("requests",)


def build_contents(inputs: list[str]) -> list[types.Content]:
    """
    每条输入组装为只含一个 text 片段的 Content，避免 SDK 对 gemini-embedding-2 合并相邻字符串
    """
    contents: list[types.Content] = []
    for input_text in inputs:
        contents.append(types.Content(role="user", parts=[types.Part(text=input_text)]))

    return contents


class GeminiEmbeddingClient(BaseEmbeddingClient):
    """
    Gemini embedding：taskType 转为大写，dimensions 映射为 outputDimensionality
    """

    mapped_option_keys = MAPPED_KEYS

    def build_config(self, context: EmbeddingCallContext) -> types.EmbedContentConfig:
        """
        组装 EmbedContentConfig，单次超时与 extra_body 经 http_options 传入
        """
        task_type: str | None = None
        if context.request.task_type is not None:
            task_type = context.request.task_type.upper()

        return types.EmbedContentConfig(
            task_type=task_type,
            output_dimensionality=context.request.dimensions,
            http_options=types.HttpOptions(timeout=int(context.timeout_seconds * 1000), extra_body=context.extra_body or None),
        )

    def map_vectors(self, response: types.EmbedContentResponse, input_count: int) -> list[Embedding]:
        """
        embeddings[i] 对应 inputs[i]，数量不符或缺少 values 时报 PROVIDER_ERROR
        """
        content_embeddings = response.embeddings or []
        if len(content_embeddings) != input_count:
            raise build_vector_count_error(self.name, f"Gemini 返回 {len(content_embeddings)} 个向量，inputs 共 {input_count} 条")

        embeddings: list[Embedding] = []
        for index, content_embedding in enumerate(content_embeddings):
            if content_embedding.values is None:
                raise build_vector_count_error(self.name, f"Gemini 返回的第 {index} 个向量缺少 values")

            embeddings.append(Embedding(index=index, vector=content_embedding.values))

        return embeddings

    async def invoke_embed(self, context: EmbeddingCallContext) -> EmbeddingResponse:
        client: genai.Client = self.native_client()
        response = await client.aio.models.embed_content(model=context.model, contents=build_contents(context.inputs), config=self.build_config(context))
        # Gemini 响应不返回模型名与请求 ID，model 取请求使用的模型名并去掉 models/ 前缀，用量为保持四语言一致不映射
        return EmbeddingResponse(
            provider=self.name,
            model=context.model.removeprefix("models/"),
            embeddings=self.map_vectors(response, len(context.inputs)),
            usage=EmbeddingUsage(input_tokens=None),
            trace_id=context.trace_id,
            request_id=None,
        )
