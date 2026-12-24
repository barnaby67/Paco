"""Stage 2. The series brief the owner approves."""
import json

from .common import ask

SYSTEM = """You write the series brief for an animated documentary biography. The owner reads it, edits \
it and approves it, and every script is then written from it.

Use only the facts supplied, citing fact ids in square brackets. The thesis belongs to the owner: \
argue it, never replace it, and say plainly where the evidence cuts against it.

Write Markdown with these sections:
1. Thesis, as given, then the strongest evidence for and against it.
2. Corrections: every lead that research corrected, contested or could not find, and what that \
changes in the plan.
3. Episodes. For each: the title phrased as a question people search for; its own argument in service \
of the thesis; its cold-open scene; its narrative form; the arc in a paragraph; the key fact ids; the \
real artifacts to feature; the lateral link to another episode. The hub episode links to every other.
   The narrative form must differ in kind from episode to episode (a trial, a dual biography, a \
countdown, an investigation, a con told from the inside), not only in topic. No two may share a \
skeleton.
4. Decisions for the owner, each with your recommendation.

Write plainly and concretely, with no promotional language."""


def run(client, series):
    prompt = json.dumps({
        "subject": series.subject, "thesis": series.thesis, "episodes": series.episodes,
        "open_decisions": series.open_decisions, "traps": series.traps, "facts": series.facts(),
    }, ensure_ascii=False)
    text, _ = ask(client, series, "brief", None, "brief", SYSTEM, prompt)
    (series.dir / "brief.md").write_text(text + "\n")
    print(f"Read and edit {series.dir / 'brief.md'}, then approve it.")
