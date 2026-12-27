import json
from collections.abc import Callable
from typing import Annotated, TypedDict

from langgraph.graph import END, START, StateGraph
from pydantic import BaseModel, ConfigDict, Field, StringConstraints


BriefText = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=500)]
SourceId = Annotated[str, StringConstraints(min_length=1, max_length=30)]


class Claim(BaseModel):
    model_config = ConfigDict(extra="forbid")
    text: BriefText
    sources: list[SourceId] = Field(min_length=1, max_length=4)


class Draft(BaseModel):
    model_config = ConfigDict(extra="forbid")
    observations: list[Claim] = Field(min_length=1, max_length=4)
    hypotheses: list[Claim] = Field(max_length=3)
    gaps: list[BriefText] = Field(max_length=3)
    next_step: BriefText


class BriefState(TypedDict, total=False):
    evidence: dict
    sources: dict
    draft: Draft
    text: str


def fields(value, *keys):
    if not isinstance(value, dict):
        return {}
    return {key: value[key] for key in keys if key in value and type(value[key]) in (str, int, float)}


def ground(state: BriefState):
    evidence = state["evidence"]
    deployment_id = evidence.get("deploymentId")
    if not isinstance(deployment_id, str) or not deployment_id.strip():
        raise ValueError("Deployment ID is required")

    sources = {"release": {
        "deploymentId": deployment_id,
        **fields(evidence.get("release"), "version", "serviceKey", "environmentKey"),
    }}
    baseline = fields(evidence.get("baseline"), "version", "deployedAt")
    if baseline:
        sources["baseline"] = baseline
    count = evidence.get("changedFileCount")
    if type(count) is int and count >= 0:
        sources["changes"] = {"changedFileCount": count}

    telemetry = evidence.get("telemetry")
    if isinstance(telemetry, dict) and telemetry:
        sources["telemetry"] = fields(telemetry, "status", "windowSeconds")
        for window in ("before", "after"):
            measurements = fields(telemetry.get(window), "requestCount", "serverErrorRate", "p95LatencySeconds")
            if measurements:
                sources["telemetry"][window] = measurements

    regression = evidence.get("regression")
    if isinstance(regression, dict) and regression:
        sources["regression"] = fields(regression, "status", "reason", "baselineRate", "releaseRate", "minimumRequests")
        signals = regression.get("signals")
        if isinstance(signals, dict):
            for key in ("serverErrorRate", "p95Latency"):
                signal = fields(signals.get(key), "status", "reason", "method", "zScore",
                                "absoluteIncrease", "baselineSeconds", "releaseSeconds")
                if signal:
                    sources["regression"][key] = signal

    rca = evidence.get("rootCauseAnalysis")
    if isinstance(rca, dict):
        status = fields(rca, "status", "reason", "rankingMethod")
        if status:
            sources["trace-analysis"] = status
        candidates = rca.get("candidates")
        if isinstance(candidates, list):
            for rank, candidate in enumerate(candidates[:10], 1):
                details = fields(candidate, "operation", "signal", "baselineTraceCount", "releaseTraceCount")
                if details:
                    sources[f"candidate-{rank}"] = details

    incidents = evidence.get("historicalIncidents")
    if isinstance(incidents, list):
        for rank, incident in enumerate(incidents[:5], 1):
            details = fields(incident, "deploymentId", "version", "deployedAt", "operation", "signal")
            if details:
                sources[f"prior-incident-{rank}"] = details
    return {"sources": sources}


def format_brief(state: BriefState):
    draft = state["draft"]
    sources = state["sources"]

    def cited(claims):
        lines = []
        for claim in claims:
            if any(source not in sources for source in claim.sources):
                raise ValueError("Model cited unavailable evidence")
            references = ", ".join(dict.fromkeys(claim.sources))
            lines.append(f"- {claim.text} [{references}]")
        return "\n".join(lines)

    sections = [
        "Observations\n" + cited(draft.observations),
        "Unconfirmed hypotheses\n" + (cited(draft.hypotheses) or "No hypothesis proposed."),
        "Gaps\n" + ("\n".join(f"- {gap}" for gap in draft.gaps) or "No gaps reported."),
        "Next verification step\n" + draft.next_step,
    ]
    return {"text": "\n\n".join(sections)}


def build_workflow(generate: Callable[[str, dict], str]):
    def draft(state: BriefState):
        content = generate(json.dumps(state["sources"], allow_nan=False), Draft.model_json_schema())
        return {"draft": Draft.model_validate_json(content)}

    workflow = StateGraph(BriefState)
    workflow.add_node("ingest_evidence", ground)
    workflow.add_node("draft_brief", draft)
    workflow.add_node("validate_citations", format_brief)
    workflow.add_edge(START, "ingest_evidence")
    workflow.add_edge("ingest_evidence", "draft_brief")
    workflow.add_edge("draft_brief", "validate_citations")
    workflow.add_edge("validate_citations", END)
    return workflow.compile()
