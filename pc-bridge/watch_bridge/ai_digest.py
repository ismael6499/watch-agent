"""LangGraph-powered Watch Digest & Quick-Reply Extractor with deterministic fallback."""

from __future__ import annotations

import logging
import re
from typing import Literal, TypedDict

from langgraph.graph import END, START, StateGraph
from pydantic import BaseModel, Field

from watch_bridge.models import WatchDigest

logger = logging.getLogger(__name__)


class WatchDigestSchema(BaseModel):
    """Structured LLM output schema optimized for circular Wear OS screens."""

    summary: str = Field(description="1-2 concise sentences summarizing the outcome.")
    bullets: list[str] = Field(
        default_factory=list,
        description="Up to 3 short bullet points (max 80 chars each).",
    )
    status_hint: Literal["done", "waiting_input", "blocked_error", "needs_approval"] = Field(
        default="done"
    )
    quick_replies: list[str] = Field(
        default_factory=list,
        description="Up to 3 short follow-up prompt chips (max 24 chars each).",
    )


class DigestState(TypedDict):
    raw_text: str
    cleaned_text: str
    use_llm: bool
    min_chars: int
    gemini_api_key: str
    gemini_model: str
    route: Literal["llm", "deterministic"]
    result: WatchDigest | None


def strip_markdown_for_watch(text: str) -> str:
    """Converts verbose Markdown/XML agent output into readable plain text for small screens."""
    if not text:
        return ""
    cleaned = text.strip()
    cleaned = re.sub(r"</?(?:USER_REQUEST|ADDITIONAL_METADATA|USER_SETTINGS_CHANGE)>", "", cleaned)
    cleaned = re.sub(r"```[a-zA-Z0-9_-]*\n(.*?)```", lambda m: f"\n[code]\n{m.group(1).strip()}\n", cleaned, flags=re.S)
    cleaned = re.sub(r"!\[([^\]]*)\]\([^)]+\)", r"[\1]", cleaned)
    cleaned = re.sub(r"\[([^\]]+)\]\((?:file://|https?://)[^)]+\)", r"\1", cleaned)
    cleaned = re.sub(r"^#{1,6}\s+", "", cleaned, flags=re.M)
    cleaned = re.sub(r"\*\*([^*]+)\*\*", r"\1", cleaned)
    cleaned = re.sub(r"`([^`]+)`", r"\1", cleaned)
    cleaned = re.sub(r"\n{3,}", "\n\n", cleaned)
    return cleaned.strip()


def _detect_status_hint(text: str) -> Literal["done", "waiting_input", "blocked_error", "needs_approval"]:
    lower = text.lower()
    if any(k in lower for k in ("approve", "permission", "confirm", "deseas continuar", "querés que")):
        return "needs_approval"
    if any(k in lower for k in ("error", "exception", "failed", "traceback", "falló")):
        return "blocked_error"
    if text.rstrip().endswith("?") or any(k in lower for k in ("which option", "let me know", "decime", "elegí")):
        return "waiting_input"
    return "done"


def _suggest_quick_replies(status_hint: str) -> list[str]:
    if status_hint == "blocked_error":
        return ["Fix the error", "Explain why", "Run tests"]
    if status_hint == "needs_approval":
        return ["Yes, proceed", "Show details", "Cancel"]
    if status_hint == "waiting_input":
        return ["Use recommended", "Explain options", "Skip for now"]
    return ["Run tests", "Summarize diff", "Next step"]


def _classify_and_clean_node(state: DigestState) -> dict[str, object]:
    cleaned = strip_markdown_for_watch(state["raw_text"])
    can_use_llm = (
        state["use_llm"]
        and bool(state["gemini_api_key"].strip())
        and len(cleaned) >= state["min_chars"]
    )
    return {
        "cleaned_text": cleaned,
        "route": "llm" if can_use_llm else "deterministic",
    }


def _route_digest(state: DigestState) -> Literal["llm", "deterministic"]:
    return state["route"]


def _deterministic_digest_node(state: DigestState) -> dict[str, object]:
    cleaned = state["cleaned_text"]
    lines = [ln.strip(" -*\t") for ln in cleaned.splitlines() if ln.strip()]
    summary = lines[0][:180] if lines else ""
    if len(lines) > 1 and len(summary) < 90:
        summary = f"{summary} {lines[1]}"[:200]
    bullets = [ln[:90] for ln in lines[1:4] if ln]
    status_hint = _detect_status_hint(cleaned)
    return {
        "result": WatchDigest(
            summary=summary or cleaned[:180],
            bullets=bullets,
            status_hint=status_hint,
            quick_replies=_suggest_quick_replies(status_hint),
            used_llm=False,
        )
    }


def _llm_digest_node(state: DigestState) -> dict[str, object]:
    try:
        from langchain_core.messages import HumanMessage, SystemMessage
        from langchain_google_genai import ChatGoogleGenerativeAI

        llm = ChatGoogleGenerativeAI(
            model=state["gemini_model"],
            google_api_key=state["gemini_api_key"],
            temperature=0.1,
            max_output_tokens=320,
        )
        structured = llm.with_structured_output(WatchDigestSchema)
        output: WatchDigestSchema = structured.invoke(
            [
                SystemMessage(
                    content=(
                        "You compress coding-agent replies for a tiny circular smartwatch screen. "
                        "Keep the same language as the input. Be concrete, terse, and accurate."
                    )
                ),
                HumanMessage(content=state["cleaned_text"][:6000]),
            ]
        )
        return {
            "result": WatchDigest(
                summary=output.summary[:220],
                bullets=[b[:95] for b in output.bullets[:3]],
                status_hint=output.status_hint,
                quick_replies=[q[:28] for q in output.quick_replies[:3]],
                used_llm=True,
            )
        }
    except Exception as exc:
        logger.warning("LangGraph LLM digest failed, falling back deterministically: %s", exc)
        return _deterministic_digest_node(state)


class WatchDigestGraph:
    """Compiled LangGraph pipeline for condensing long IDE responses for Wear OS."""

    def __init__(self) -> None:
        builder = StateGraph(DigestState)
        builder.add_node("classify_and_clean", _classify_and_clean_node)
        builder.add_node("llm_digest", _llm_digest_node)
        builder.add_node("deterministic_digest", _deterministic_digest_node)
        builder.add_edge(START, "classify_and_clean")
        builder.add_conditional_edges(
            "classify_and_clean",
            _route_digest,
            {
                "llm": "llm_digest",
                "deterministic": "deterministic_digest",
            },
        )
        builder.add_edge("llm_digest", END)
        builder.add_edge("deterministic_digest", END)
        self._graph = builder.compile()

    def build_digest(
        self,
        text: str,
        use_llm: bool = True,
        min_chars: int = 280,
        gemini_api_key: str = "",
        gemini_model: str = "gemini-2.5-flash",
    ) -> WatchDigest:
        out = self._graph.invoke(
            {
                "raw_text": text,
                "cleaned_text": "",
                "use_llm": use_llm,
                "min_chars": min_chars,
                "gemini_api_key": gemini_api_key,
                "gemini_model": gemini_model,
                "route": "deterministic",
                "result": None,
            }
        )
        assert out["result"] is not None
        return out["result"]
