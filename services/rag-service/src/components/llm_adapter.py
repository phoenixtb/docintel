"""
LLM Engine Adapter
==================

Thin adapter layer that normalises engine-specific details so the rest of the
codebase stays engine-agnostic.

Three responsibilities:
  1. build_streaming_generator — constructs a ThinkingAwareChatGenerator with the
     correct engine-agnostic parameters (think mode in extra_body, max_tokens cap).
  2. extract_reasoning_content — pulls reasoning content out of a StreamingChunk.
  3. complete_once — one short, non-streaming completion for the service's own use.

Supported engines (zero code changes, just configure LLM_CHAT_URL):
  LMForge  — think: true/false at top level, delta.reasoning_content in stream
  Ollama   — think: true/false at top level, delta.reasoning_content in stream
  vLLM     — thinking not supported; think goes in extra_body and is ignored
  LM Studio— same as vLLM; extra_body fields are silently ignored

num_ctx is intentionally NOT sent. It is an Ollama-specific per-request extension
(KV-cache size) that LMForge/oMLX/vLLM do not recognise. Context window size is a
model-load-time property in OpenAI-compatible engines. max_tokens is the correct
per-request knob for limiting generation length (incl. reasoning chains).

Haystack's OpenAIChatGenerator reads only delta.content: reasoning_content and LMForge's
lifecycle field are dropped before the streaming callback. ThinkingAwareChatGenerator puts
both into chunk.meta by overriding _convert_chat_completion_chunk_to_streaming_chunk, the
method Haystack documents for subclasses that extract additional content. If a Haystack
release stopped calling it, thinking tokens would disappear without an error:
check_thinking_adapter() runs a chunk through the generator at start-up for that reason.
"""

from __future__ import annotations

import re
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

import httpx
from haystack.components.generators.chat.openai import OpenAIChatGenerator
from haystack.dataclasses import ComponentInfo, StreamingChunk
from haystack.utils import Secret
from openai.types.chat import ChatCompletionChunk


def _extension_field(model: Any, name: str) -> Any:
    """A field outside the OpenAI schema; the SDK keeps those in `model_extra`."""
    return (getattr(model, "model_extra", None) or {}).get(name)


class ThinkingAwareChatGenerator(OpenAIChatGenerator):
    """
    OpenAIChatGenerator that keeps two fields the OpenAI schema does not have:
    delta.reasoning_content as chunk.meta["reasoning_content"] and lmforge.status as
    chunk.meta["lmforge_status"].
    """

    def _convert_chat_completion_chunk_to_streaming_chunk(
        self,
        chunk: ChatCompletionChunk,
        previous_chunks: list[StreamingChunk],
        component_info: ComponentInfo | None = None,
    ) -> StreamingChunk:
        converted = super()._convert_chat_completion_chunk_to_streaming_chunk(
            chunk=chunk, previous_chunks=previous_chunks, component_info=component_info
        )
        delta = chunk.choices[0].delta if chunk.choices else None

        reasoning = _extension_field(delta, "reasoning_content")
        if reasoning:
            converted.meta["reasoning_content"] = reasoning

        # LMForge may put `lmforge` at the top level of the event or inside delta.
        lmforge = _extension_field(chunk, "lmforge") or _extension_field(delta, "lmforge")
        if isinstance(lmforge, dict) and lmforge.get("status"):
            converted.meta["lmforge_status"] = lmforge["status"]

        return converted


def check_thinking_adapter() -> None:
    """Raise when reasoning content does not reach the streaming callback."""
    received: list[StreamingChunk] = []
    generator = ThinkingAwareChatGenerator(api_key=Secret.from_token("none"), model="self-test")
    chunk = ChatCompletionChunk.model_validate(
        {
            "id": "self-test",
            "object": "chat.completion.chunk",
            "created": 0,
            "model": "self-test",
            "choices": [{"index": 0, "delta": {"reasoning_content": "thinking"}}],
        }
    )
    generator._handle_stream_response([chunk], received.append)  # type: ignore[arg-type]
    if [extract_reasoning_content(c) for c in received] != ["thinking"]:
        raise RuntimeError(
            "Haystack's OpenAIChatGenerator no longer calls the method "
            "ThinkingAwareChatGenerator overrides: thinking tokens would be dropped. "
            "Update src/components/llm_adapter.py or pin haystack-ai to the previous release."
        )


def build_streaming_generator(
    *,
    model: str,
    chat_url: str,
    api_key: str,
    streaming_callback: Callable[[StreamingChunk], None],
    think: bool | None,
    max_tokens: int,
    temperature: float,
    top_p: float | None = None,
    frequency_penalty: float = 0.0,
    presence_penalty: float | None = None,
    repetition_penalty: float | None = None,
    top_k: int | None = None,
    min_p: float | None = None,
    thinking_budget: int | None = None,
    stream_reasoning_deltas: bool | None = None,
    timeout: float | None = None,
    max_retries: int | None = None,
) -> ThinkingAwareChatGenerator:
    """
    Return a ThinkingAwareChatGenerator configured for a single streaming request.

    think goes in extra_body — LMForge/Ollama honour it; vLLM/LM Studio ignore it.
    max_tokens is always set (OpenAI spec). Use llm_thinking_max_tokens for thinking
    mode instead of None — an absent max_tokens gives the engine an unlimited budget
    which causes infinite reasoning loops on extended-thinking models.
    temperature and top_p are mode-specific — callers must pass llm_thinking_temperature
    (≥0.6) for thinking mode; near-greedy temps lock Qwen3 into a deterministic
    repetition cycle inside <think> and prevent </think> from ever being emitted.
    num_ctx is intentionally omitted: it is Ollama-specific and not part of the
    OpenAI API. Context window size is a model-load-time property in LMForge/oMLX.

    Extra-body params (LMForge oMLX / Qwen3 spec):
      top_k, min_p — passed in extra_body; silently ignored by vLLM/LM Studio.
      repetition_penalty — passed in extra_body; LMForge oMLX uses it directly
        (wins over derived value); llamacpp/SGLang receive it in extra_body and
        may handle natively.
      thinking_budget — LMForge two-call enforcement; only sent when think=True.
        LMForge strips it before forwarding to the engine so non-LMForge engines
        are unaffected.
      stream_reasoning_deltas — only sent when think=True. Enables LMForge's
        live per-token forwarding of delta.reasoning_content during call 1 so the
        user sees thinking tokens immediately rather than as a bulk dump after
        call 1 completes. Non-LMForge engines ignore unknown extra_body keys.
    presence_penalty is OpenAI-standard and goes into generation_kwargs directly.
    """
    extra: dict[str, Any] = {}
    if think is not None:
        extra["think"] = think
    # thinking_budget and stream_reasoning_deltas only relevant in thinking mode
    if think and thinking_budget is not None:
        extra["thinking_budget"] = thinking_budget
    if think and stream_reasoning_deltas is not None:
        extra["stream_reasoning_deltas"] = stream_reasoning_deltas
    if top_k is not None:
        extra["top_k"] = top_k
    if min_p is not None:
        extra["min_p"] = min_p
    if repetition_penalty is not None:
        extra["repetition_penalty"] = repetition_penalty

    generation_kwargs: dict[str, Any] = {
        "temperature": temperature,
        "max_tokens": max_tokens,
        # OpenAI-standard: asks the engine to emit a trailing usage-only chunk.
        # Ignored by engines that don't support it — usage then simply never
        # appears on any chunk (see extract_usage).
        "stream_options": {"include_usage": True},
    }
    if top_p is not None:
        generation_kwargs["top_p"] = top_p
    if frequency_penalty:
        generation_kwargs["frequency_penalty"] = frequency_penalty
    if presence_penalty:
        generation_kwargs["presence_penalty"] = presence_penalty
    if extra:
        generation_kwargs["extra_body"] = extra

    return ThinkingAwareChatGenerator(
        model=model,
        api_base_url=chat_url,
        api_key=Secret.from_token(api_key),
        streaming_callback=streaming_callback,
        generation_kwargs=generation_kwargs,
        timeout=timeout,
        max_retries=max_retries,
    )


def split_thinking(raw: str) -> tuple[str, str]:
    """
    (thinking, answer) of a reply whose reasoning stands in the text as <think>…</think>: an
    engine that ignores `think` and has no reasoning parser sends it so. An unclosed block was
    cut off while thinking: there is no answer.
    """
    closed = re.search(r"<think>(.*?)</think>(.*)", raw, re.DOTALL)
    if closed:
        return closed.group(1).strip(), closed.group(2).strip()
    opened = re.search(r"<think>(.*)$", raw, re.DOTALL)
    if opened:
        return opened.group(1).strip(), ""
    return "", raw.strip()


@dataclass(frozen=True)
class Completion:
    text: str
    prompt_tokens: int = 0
    completion_tokens: int = 0


async def complete_once(
    *,
    chat_url: str,
    api_key: str,
    model: str,
    prompt: str,
    max_tokens: int,
    temperature: float,
    timeout_s: float,
) -> Completion:
    """One answer without streaming, thinking or retries. Raises when there is none."""
    async with httpx.AsyncClient(timeout=timeout_s) as client:
        response = await client.post(
            f"{chat_url.rstrip('/')}/chat/completions",
            headers={"Authorization": f"Bearer {api_key}"},
            json={
                "model": model,
                "messages": [{"role": "user", "content": prompt}],
                "stream": False,
                "temperature": temperature,
                "max_tokens": max_tokens,
                "think": False,
            },
        )
    response.raise_for_status()
    body = response.json()
    _, text = split_thinking(body["choices"][0]["message"]["content"] or "")
    if not text:
        raise ValueError("the model returned no text")
    usage = body.get("usage") or {}
    return Completion(
        text=text,
        prompt_tokens=usage.get("prompt_tokens") or 0,
        completion_tokens=usage.get("completion_tokens") or 0,
    )


def extract_reasoning_content(chunk: StreamingChunk) -> str | None:
    """
    Extract the reasoning content ThinkingAwareChatGenerator stored in chunk.meta.
    """
    return chunk.meta.get("reasoning_content")


def extract_lmforge_status(chunk: StreamingChunk) -> str | None:
    """
    Extract LMForge lifecycle status from a StreamingChunk.

    Returns the value of lmforge.status from the raw SSE event when present
    (e.g. "call2_prefill"), or None for all other chunks and all non-LMForge engines.
    """
    return chunk.meta.get("lmforge_status")


def extract_usage(chunk: StreamingChunk) -> dict[str, Any] | None:
    """
    Extract token usage from a StreamingChunk.

    Only the trailing usage-only chunk (sent when the engine honours
    stream_options.include_usage) carries this — returns None for every
    other chunk and for engines that don't support it at all.
    """
    return chunk.meta.get("usage")


__all__ = [
    "build_streaming_generator",
    "check_thinking_adapter",
    "complete_once",
    "Completion",
    "split_thinking",
    "extract_reasoning_content",
    "extract_lmforge_status",
    "extract_usage",
    "ThinkingAwareChatGenerator",
]
