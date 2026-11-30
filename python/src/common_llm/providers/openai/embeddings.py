# -*- coding: utf-8 -*-
"""
OpenAI embedding 适配器，经 embeddings.create 计算向量，不区分实例的 api 配置
创建日期：2026-11-30
修改日期：2026-11-30
"""
from typing import Any

from openai import AsyncOpenAI, omit

from common_llm.core.embedding_client import BaseEmbeddingClient, EmbeddingCallContext, build_vector_count_error
from common_llm.core.model_support import dump_sdk_object, read_mapping
from common_llm.core.types import Embedding, EmbeddingResponse, EmbeddingUsage
from common_llm.providers.openai.client import read_request_id

MAPPED_KEYS = (
    "model",
    "input",
    "dimensions",
    "encoding_format",
)


class OpenAiEmbeddingClient(BaseEmbeddingClient):
    """
    OpenAI embedding：显式发送 encoding_format=float，让四种语言的请求体一致
    """

    mapped_option_keys = MAPPED_KEYS
    unsupported_fields = ("task_type",)

    def map_vectors(self, response: dict[str, Any], input_count: int) -> list[Embedding]:
        """
        按 data[].index 把向量排回 inputs 顺序，下标缺失、重复、越界或未覆盖全部输入时报 PROVIDER_ERROR
        """
        vectors: list[list[float] | None] = [None] * input_count
        for item in response.get("data") or []:
            index = item.get("index")
            vector = item.get("embedding")
            if not isinstance(index, int) or index < 0 or index >= input_count:
                raise build_vector_count_error(self.name, f"OpenAI 返回的向量下标 {index} 不在 inputs 范围内")

            if vectors[index] is not None:
                raise build_vector_count_error(self.name, f"OpenAI 返回的向量下标 {index} 重复")

            if not isinstance(vector, list):
                raise build_vector_count_error(self.name, f"OpenAI 返回的第 {index} 个向量缺少 embedding")

            vectors[index] = vector

        embeddings: list[Embedding] = []
        for index, vector in enumerate(vectors):
            if vector is None:
                raise build_vector_count_error(self.name, f"OpenAI 未返回第 {index} 条输入的向量")

            embeddings.append(Embedding(index=index, vector=vector))

        return embeddings

    async def invoke_embed(self, context: EmbeddingCallContext) -> EmbeddingResponse:
        client: AsyncOpenAI = self.native_client()
        dimensions = context.request.dimensions
        raw_response = await client.embeddings.create(
            model=context.model,
            input=context.inputs,
            dimensions=dimensions if dimensions is not None else omit,
            encoding_format="float",
            extra_body=context.extra_body or None,
            timeout=context.timeout_seconds,
        )
        response = dump_sdk_object(raw_response)
        return EmbeddingResponse(
            provider=self.name,
            model=response.get("model") or context.model,
            embeddings=self.map_vectors(response, len(context.inputs)),
            usage=EmbeddingUsage(input_tokens=read_mapping(response, "usage").get("prompt_tokens")),
            trace_id=context.trace_id,
            request_id=read_request_id(raw_response),
        )
