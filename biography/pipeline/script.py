"""Stage 3. Write a script from facts.json, then have a second model audit every beat."""
import json
from typing import Literal

from pydantic import BaseModel

from .common import CONFIG, ask, is_approved, write_json

WRITER = """You write one episode of an animated documentary biography, told as graphic-novel pages with \
real artifacts embedded in them.

Facts
- The supplied facts are the only source. Every assertion about the world, including in a visual or \
an artifact description, comes from a fact listed in that beat's `fact_ids`. If the facts do not say \
it, leave it out, even if you know it to be true.
- Lines that assert nothing (a question, a turn, a reflection) have empty `fact_ids`.
- Words in a historical figure's mouth must be a quotation in a cited fact. Never invent dialogue.
- Say so when a fact is contested, and attribute the subject's own claims to the subject.

Pictures
- `tag` is `evidence` when a real artifact is on screen, `reconstruction` when the panel is drawn. \
The viewer relies on this: framed and captioned is real, drawn is reconstruction.
- An evidence beat sets `artifact` to what to look for in an archive. A reconstruction leaves it null.
- `visual` describes the panel and its movement. Drawings are stylised illustration, never photoreal. \
On an evidence beat only the camera and page move, and the artifact itself is never altered.
- `match_cut_from` names an earlier evidence beat when a drawing takes over its pose and framing. Use \
it a few times an episode, where it means something.
- `hero` marks the few reconstruction beats worth generated video. The rest are stills with camera moves.
- Images carry the story continuously. Each beat follows from the last.

Shape
- The first scene is a cold open of about 30 seconds from the episode's most dramatic moment. The last \
scene hands off to the next chapter and to one other episode.
- Follow the narrative form the brief gives this episode. You are shown how earlier episodes were \
built: do not repeat their structure, their way of opening scenes, or their recurring devices.
- Argue the thesis through what happens. Don't recite it.

Voice
- Written to be heard. Specific nouns, active verbs, varied sentence length, dry where the material \
allows. No rhetorical "not X but Y", no triplets for rhythm, no "little did he know", no trailer copy.
- A beat is one to three sentences of narration.
- Beat ids are unique and in order: b001, b002 and so on."""

AUDITOR = """You audit a documentary script before it is recorded. Each beat comes with the full text of \
the facts it cites. Return one verdict for every beat, in order.

supported: everything the narration and visual assert is stated by the cited facts.
no_claim: the beat asserts nothing checkable about the world.
unsupported: anything goes beyond the cited facts. That includes a detail that is probably true, a \
cause or motive the facts do not give, a contested point told as settled, a quotation that differs \
from its source, and a beat with a checkable claim and no citation.

Judge only against the cited facts, not what you know. Stylistic choices in a drawing (angle, \
light, colour) are not claims; a named person, place, date, object or action is. Give the reason for \
each unsupported verdict in one sentence that tells the writer what to fix."""


class Beat(BaseModel):
    id: str
    tag: Literal["evidence", "reconstruction"]
    speaker: str  # "narrator" or a quoted figure's name
    narration: str
    visual: str
    artifact: str | None
    match_cut_from: str | None
    hero: bool
    fact_ids: list[str]


class Scene(BaseModel):
    title: str
    purpose: str
    beats: list[Beat]


class Script(BaseModel):
    title: str
    structure: str  # how this episode is built, shown to later episodes so they differ
    next_episode: int | None
    lateral_episode: int
    scenes: list[Scene]


class Verdict(BaseModel):
    beat_id: str
    verdict: Literal["supported", "no_claim", "unsupported"]
    reason: str


class Audit(BaseModel):
    verdicts: list[Verdict]


def beats(script):
    return [b for scene in script.scenes for b in scene.beats]


def minutes(script):
    return sum(len(b.narration.split()) for b in beats(script)) / CONFIG["script"]["words_per_minute"]


def check(script, facts, n, episodes):
    """Problems code can find without a model."""
    problems = []
    seen = {}
    for b in beats(script):
        if b.id in seen:
            problems.append(f"{b.id}: duplicate beat id")
        for fact_id in b.fact_ids:
            if fact_id not in facts:
                problems.append(f"{b.id}: cites {fact_id}, which does not exist")
        if (b.tag == "evidence") != bool(b.artifact):
            problems.append(f"{b.id}: evidence beats need an artifact and reconstruction beats must not have one")
        if b.hero and b.tag == "evidence":
            problems.append(f"{b.id}: a real artifact can never go to the video model")
        if b.match_cut_from and (b.tag != "reconstruction" or seen.get(b.match_cut_from) != "evidence"):
            problems.append(f"{b.id}: match_cut_from must link a reconstruction to an earlier evidence beat")
        seen[b.id] = b.tag
    low, high = CONFIG["script"]["min_minutes"], CONFIG["script"]["max_minutes"]
    if not low <= minutes(script) <= high:
        problems.append(f"runs {minutes(script):.1f} minutes, must be {low} to {high}")
    if script.next_episode != (n + 1 if n < episodes else None):
        problems.append("next_episode must be the following chapter, or null for the last one")
    if not 1 <= script.lateral_episode <= episodes or script.lateral_episode in (n, script.next_episode):
        problems.append("lateral_episode must be an episode other than this one and the next")
    return problems


def audit(client, series, n, script, facts):
    payload = [{
        "beat_id": b.id, "speaker": b.speaker, "narration": b.narration, "visual": b.visual,
        "artifact": b.artifact,
        "facts": [{k: facts[f][k] for k in ("claim", "date", "quote", "contested")}
                  for f in b.fact_ids if f in facts],
    } for b in beats(script)]
    result, _ = ask(client, series, "audit", n, "auditor", AUDITOR,
                    json.dumps(payload, ensure_ascii=False), Audit)
    verdicts = {v.beat_id: v for v in result.verdicts}
    problems = []
    for b in beats(script):
        v = verdicts.get(b.id)
        if v is None:
            problems.append(f"{b.id}: the auditor returned no verdict")
        elif v.verdict == "unsupported":
            problems.append(f"{b.id}: {v.reason}")
    return problems


def run(client, series, n):
    brief = series.dir / "brief.md"
    if not is_approved(brief):
        raise SystemExit("brief.md is not approved, or was edited after approval.")
    facts = {c["id"]: c for c in series.facts()["claims"]}
    out = series.episode_dir(n)
    earlier = []
    for i in range(1, len(series.episodes) + 1):
        path = series.episode_dir(i) / "script.json"
        if i != n and path.exists():
            s = json.loads(path.read_text())
            earlier.append({"episode": i, "structure": s["structure"],
                            "scenes": [{"title": x["title"], "purpose": x["purpose"],
                                        "opens_with": x["beats"][0]["narration"] if x["beats"] else ""}
                                       for x in s["scenes"]]})
    low, high = CONFIG["script"]["min_minutes"], CONFIG["script"]["max_minutes"]
    target = (low + high) / 2
    prompt = (f"<facts>\n{json.dumps(list(facts.values()), ensure_ascii=False)}\n</facts>\n\n"
              f"<brief>\n{brief.read_text()}\n</brief>\n\n"
              f"<episodes_already_scripted>\n{json.dumps(earlier, ensure_ascii=False)}\n"
              f"</episodes_already_scripted>\n\n"
              f"Write episode {n} of {len(series.episodes)}. Aim for about "
              f"{int(target * CONFIG['script']['words_per_minute'])} words of narration "
              f"({target:g} minutes).")
    script, _ = ask(client, series, "script", n, "writer", WRITER, prompt, Script)

    for revision in range(CONFIG["script"]["max_revisions"] + 1):
        problems = check(script, facts, n, len(series.episodes)) + audit(client, series, n, script, facts)
        print(f"Episode {n}, draft {revision + 1}: {len(problems)} problems, {minutes(script):.1f} minutes.")
        if not problems:
            write_json(out / "script.json", {"episode": n, **script.model_dump()})
            (out / "script.rejected.json").unlink(missing_ok=True)
            print(f"Passed the audit: {out / 'script.json'}")
            return
        if revision < CONFIG["script"]["max_revisions"]:
            script, _ = ask(client, series, "revise", n, "writer", WRITER, prompt + (
                f"\n\n<draft>\n{script.model_dump_json()}\n</draft>\n\n"
                "The audit rejected this draft. Return the whole script with these problems fixed and "
                "every other beat unchanged. Cut a claim the facts cannot support; don't soften it "
                "until it slips through.\n" + "\n".join(problems)), Script)
    write_json(out / "script.rejected.json", {"problems": problems, "script": script.model_dump()})
    raise SystemExit(f"Episode {n} still fails the audit. See {out / 'script.rejected.json'}.")
