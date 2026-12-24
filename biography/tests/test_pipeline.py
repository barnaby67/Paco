import json
import shutil
from contextlib import nullcontext
from types import SimpleNamespace

import pytest
from anthropic.types.beta import BetaMessage

from pipeline import brief, common, research, script

PAGE = "Ehrich Weiss was born in Budapest, Hungary, on March 24, 1874, the son of a rabbi."
URL = "https://example.org/weiss"


class FakeClient:
    """Returns queued replies as real SDK messages and records each request."""
    def __init__(self, *replies):
        self.replies, self.requests = list(replies), []
        self.beta = SimpleNamespace(messages=self)

    def stream(self, **request):
        self.requests.append(json.loads(json.dumps(request, default=str)))
        reply = self.replies.pop(0)
        blocks, stop = reply if isinstance(reply, tuple) else ([], "end_turn")
        if not isinstance(reply, tuple):
            text = reply if isinstance(reply, str) else json.dumps(reply)
            blocks = [{"type": "text", "text": text, "citations": None}]
        message = BetaMessage.model_validate({
            "id": "msg_1", "type": "message", "role": "assistant", "model": request["model"],
            "content": blocks, "stop_reason": stop, "stop_sequence": None,
            "usage": {"input_tokens": 1_000_000, "output_tokens": 0},
        })
        return nullcontext(SimpleNamespace(get_final_message=lambda: message))


def fetch_block():
    return {"type": "web_fetch_tool_result", "tool_use_id": "srvtoolu_1", "content": {
        "type": "web_fetch_result", "url": URL, "retrieved_at": None, "content": {
            "type": "document", "title": None, "citations": None,
            "source": {"type": "text", "media_type": "text/plain", "data": PAGE}}}}


def claim(quote, url=URL):
    return {"claim": "Born in Budapest", "date": "1874-03-24", "source_title": "Weiss",
            "source_url": url, "source_type": "secondary", "quote": quote, "contested": False}


def beat(i, **changes):
    return {"id": f"b{i:03}", "tag": "reconstruction", "speaker": "narrator",
            "narration": " ".join(["word"] * 25), "visual": "A street", "artifact": None,
            "match_cut_from": None, "hero": False, "fact_ids": ["e1-001"]} | changes


def draft(first=None, count=100):
    items = [beat(i) for i in range(1, count + 1)]
    items[0] |= first or {}
    return {"title": "Q?", "structure": "a trial", "next_episode": 2, "lateral_episode": 3,
            "scenes": [{"title": "Open", "purpose": "hook", "beats": items}]}


def verdicts(bad=None, count=100):
    return {"verdicts": [{"beat_id": f"b{i:03}", "reason": "not in the facts",
                          "verdict": "unsupported" if i == bad else "supported"}
                         for i in range(1, count + 1)]}


@pytest.fixture
def series(tmp_path):
    (tmp_path / "houdini").mkdir()
    shutil.copy(common.ROOT / "series/houdini/series.toml", tmp_path / "houdini")
    return common.Series("houdini", tmp_path)


@pytest.fixture
def approved(series):
    common.write_json(series.dir / "facts.json", {"claims": [{"id": "e1-001", **claim(PAGE)}], "lead_checks": []})
    (series.dir / "brief.md").write_text("brief")
    common.approve(series.dir / "brief.md")
    return series


def test_quote_must_be_on_a_fetched_page():
    pages = {URL: research.normalise(PAGE)}
    good = claim("born in Budapest,\nHungary, on March 24, 1874", url="https://wrong.example")
    kept, rejected = research.verify(
        [good, claim("born in Appleton, Wisconsin, on April 6"), claim("born in Budapest"),
         claim("orn in Budapest, Hungary, on March")], pages)
    assert [k["source_url"] for k in kept] == [URL]
    assert len(rejected) == 3


def test_research_survives_a_pause_and_reports_unchecked_leads(series):
    answer = {"claims": [claim(PAGE), claim("this sentence appears on no page")], "lead_checks": []}
    client = FakeClient(([fetch_block()], "pause_turn"), answer)
    research.run(client, series, 1)
    out = json.loads((series.dir / "ep01/research.json").read_text())
    assert [c["id"] for c in out["claims"]] == ["e1-001"]
    assert len(out["rejected"]) == 1
    assert len(out["lead_checks"]) == 5
    assert client.requests[1]["messages"][-1]["role"] == "assistant"
    assert not (series.dir / "facts.json").exists()
    rows = [json.loads(x) for x in (series.dir / "costs.jsonl").read_text().splitlines()]
    assert [r["usd"] for r in rows] == [4.0, 4.0]


def test_brief_is_written_but_not_approved(series):
    common.write_json(series.dir / "facts.json", {"claims": [], "lead_checks": []})
    brief.run(FakeClient("# Brief"), series)
    assert not common.is_approved(series.dir / "brief.md")


def test_script_needs_approval_and_an_edit_voids_it(approved):
    (approved.dir / "brief.md").write_text("changed")
    with pytest.raises(SystemExit, match="not approved"):
        script.run(FakeClient(), approved, 1)


def test_rejected_beat_is_revised_then_passes(approved):
    client = FakeClient(draft(), verdicts(bad=7), draft(), verdicts())
    script.run(client, approved, 1)
    assert "b007: not in the facts" in client.requests[2]["messages"][0]["content"]
    assert client.requests[0]["model"] != client.requests[1]["model"]
    assert (approved.dir / "ep01/script.json").exists()


def test_script_that_never_passes_is_not_published(approved):
    client = FakeClient(*[draft(), verdicts(bad=1)] * 4)
    with pytest.raises(SystemExit, match="still fails"):
        script.run(client, approved, 1)
    assert not (approved.dir / "ep01/script.json").exists()
    assert (approved.dir / "ep01/script.rejected.json").exists()


@pytest.mark.parametrize("change, message", [
    ({"fact_ids": ["e9-999"]}, "does not exist"),
    ({"tag": "evidence"}, "need an artifact"),
    ({"tag": "evidence", "artifact": "photo", "hero": True}, "never go to the video model"),
    ({"match_cut_from": "b002"}, "earlier evidence beat"),
])
def test_code_checks(change, message):
    problems = script.check(script.Script.model_validate(draft(change)), {"e1-001": {}}, 1, 8)
    assert len(problems) == 1 and message in problems[0]


def test_runtime_and_missing_verdicts_are_problems(approved):
    short = script.Script.model_validate(draft(count=10))
    assert "minutes" in script.check(short, {"e1-001": {}}, 1, 8)[0]
    facts = {"e1-001": claim(PAGE)}
    assert len(script.audit(FakeClient(verdicts(count=9)), approved, 1, short, facts)) == 1
