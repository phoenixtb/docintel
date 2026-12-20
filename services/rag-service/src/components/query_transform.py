"""
Query Transformation Components
================================

FollowUpRewriter turns a follow-up question into one that can be searched for on its own.
QueryExpander adds synonyms to bridge a vocabulary gap (off by default).

Pipeline position:
  Query → FollowUpRewriter (conversations only) → QueryExpander → Embedder / Retriever
"""

import logging
import os
import re
from dataclasses import replace
from typing import Any

import litellm
from haystack import component

from ..prompts import FOLLOW_UP_PROMPT, QUERY_EXPANSION_PROMPT
from .llm_adapter import Completion, complete_once

logger = logging.getLogger(__name__)


@component
class QueryExpander:
    """
    Expands user query with synonyms and related terms via LLM.

    Addresses vocabulary gap: "WFH" vs "remote work".
    Disabled by default — enable with use_query_expansion=True in settings.

    Uses the generic openai/ LiteLLM prefix so any OpenAI-compatible engine
    (LMForge, Ollama, vLLM, LM Studio) works without code changes.

    Callers (RAGService.stream) are responsible for the hard wall-clock
    timeout — this component makes a single synchronous LLM call with no
    internal retry, so it degrades cleanly when wrapped in asyncio.wait_for.
    """

    def __init__(self, llm_model: str | None = None, enabled: bool = True):
        # Use openai/ prefix — LiteLLM routes to any OpenAI-compatible base URL
        env_model = os.getenv("LLM_EXPANSION_MODEL", "qwen3:1.7b:4bit")
        base_model = llm_model or env_model
        self.llm_model = (
            f"openai/{base_model}" if not base_model.startswith("openai/") else base_model
        )
        self.enabled = enabled
        self.api_base = os.getenv("LLM_CHAT_URL", "http://host.docker.internal:11434/v1")
        # LiteLLM's OpenAI-compatible client requires a non-empty api_key even
        # against local engines that ignore it (LMForge/Ollama/vLLM) — omitting
        # it raises "Missing credentials" before the request is even sent.
        self.api_key = os.getenv("LLM_API_KEY", "none")

    @component.output_types(
        original_query=str,
        expanded_query=str,
        search_terms=list[str],
    )
    def run(self, query: str) -> dict[str, Any]:
        if not self.enabled:
            return {
                "original_query": query,
                "expanded_query": query,
                "search_terms": [query],
            }

        prompt = QUERY_EXPANSION_PROMPT.format(query=query)

        try:
            response = litellm.completion(
                model=self.llm_model,
                messages=[{"role": "user", "content": prompt}],
                temperature=0.3,
                max_tokens=40,
                api_base=self.api_base,
                api_key=self.api_key,
            )

            alternatives = response.choices[0].message.content.strip()
            terms = [t.strip() for t in alternatives.split(",") if t.strip()]

            return {
                "original_query": query,
                "expanded_query": f"{query} {' '.join(terms)}",
                "search_terms": [query] + terms,
            }
        except Exception as e:
            logger.warning("Query expansion failed, using original: %s", e)
            return {
                "original_query": query,
                "expanded_query": query,
                "search_terms": [query],
            }


class FollowUpRewriter:
    """
    "What about part-timers?" finds nothing by itself: the subject is in the conversation.
    Rewrites such a message as a question that names its subject.

    The result is only searched for. The conversation contains text from documents, so a
    document could steer the rewriting; what it can reach is still what the caller may read,
    and the answer is still written from the user's own words.
    """

    # A longer message describes its subject itself, and would cost a long completion.
    MAX_QUESTION_CHARS = 500
    # Enough of an earlier answer to see what it is about.
    _MAX_MESSAGE_CHARS = 600

    def __init__(self, *, chat_url: str, api_key: str, timeout_s: float):
        self._chat_url = chat_url
        self._api_key = api_key
        self._timeout_s = timeout_s

    def applies_to(self, question: str, history: list[dict[str, Any]] | None) -> bool:
        return bool(history) and len(question) <= self.MAX_QUESTION_CHARS

    async def run(self, *, question: str, history: list[dict[str, Any]], model: str) -> Completion:
        """Its text is the question to search for. Raises when the model gives no usable one."""
        lines = [
            f"{message['role']}: {str(message['content'])[: self._MAX_MESSAGE_CHARS]}"
            for message in history
        ]
        last = max((i for i, m in enumerate(history) if m["role"] == "user"), default=0)
        reply = await complete_once(
            chat_url=self._chat_url,
            api_key=self._api_key,
            model=model,
            prompt=FOLLOW_UP_PROMPT.format(
                earlier="\n".join(lines[:last]) or "(nothing)",
                last_exchange="\n".join(lines[last:]),
                question=question,
            ),
            max_tokens=200,
            temperature=0.0,
            timeout_s=self._timeout_s,
        )
        # A model that goes on explaining does so below the question.
        first_line = reply.text.splitlines()[0].strip()
        rewritten = re.sub(r"^(search )?question:\s*", "", first_line, flags=re.IGNORECASE).strip(
            '"'
        )
        # "Here is the question:" announces one and is none; a code fence has no words.
        if (
            not re.search(r"\w", rewritten)
            or rewritten.endswith(":")
            or len(rewritten) > self.MAX_QUESTION_CHARS
        ):
            raise ValueError("the model returned no usable question")
        return replace(reply, text=rewritten)


__all__ = ["FollowUpRewriter", "QueryExpander"]
