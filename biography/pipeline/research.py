"""Stage 1. Sourced claims, each backed by a quote that code finds in the fetched page."""
import json
import re
import unicodedata
from typing import Literal

from pydantic import BaseModel

from .common import CONFIG, ask, write_json

SYSTEM = """You research historical biography for a documentary series. Everything the series says \
must trace back to what you record here, so a missing fact costs little and a wrong one costs a lot.

Search, then fetch the pages you rely on. Record a claim only if a page you fetched states it.
- `quote` is copied character for character from the fetched page, one continuous passage of at \
least five words, with no ellipses or corrections. Code checks it against the page text and discards \
the claim if it is not there. Search snippets do not count, only fetched pages.
- `quote` must establish the whole claim on its own, including any date, place or number in it. \
Split a claim that needs two quotes.
- Prefer primary sources and holding institutions (newspapers of the time, archives, court and \
government records, museums, university presses). Use encyclopedias and fan sites only for what you \
cannot find elsewhere. Prefer HTML or plain-text pages to PDFs, which the check cannot read.
- Set `contested` when credible sources disagree, and record each side as its own claim.
- Record scene material as well as dates: what a room looked like, what someone said, what a ticket \
cost, how a newspaper described the crowd. Attribute the subject's own accounts to the subject, \
because he exaggerated.
- Note photographs, posters, film, recordings and documents that exist, with the holding institution.

`lead_checks` has one entry for every lead you were given. The leads were written from memory and \
some are wrong. If you could not settle one, say not_found."""


class Claim(BaseModel):
    claim: str
    date: str
    source_title: str
    source_url: str
    source_type: Literal["primary", "secondary", "reference"]
    quote: str
    contested: bool


class LeadCheck(BaseModel):
    lead: str
    status: Literal["confirmed", "corrected", "contested", "not_found"]
    note: str


class Research(BaseModel):
    claims: list[Claim]
    lead_checks: list[LeadCheck]


def normalise(text):
    text = unicodedata.normalize("NFKC", text)
    return " ".join(re.sub(r"[\W_]+", " ", text).lower().split())


def fetched_pages(blocks):
    """URL -> normalised text for every page the model fetched."""
    pages = {}
    for block in blocks:
        if block.type == "web_fetch_tool_result" and block.content.type == "web_fetch_result":
            source = block.content.content.source
            if source.type == "text":
                pages[block.content.url] = normalise(source.data)
    return pages


def verify(claims, pages):
    """Split claims by whether the quote is on a fetched page. The URL becomes the page it is on."""
    kept, rejected = [], []
    for claim in claims:
        quote = normalise(claim["quote"])
        urls = [url for url, text in pages.items() if f" {quote} " in f" {text} "]
        if len(quote.split()) < 5 or not urls:
            rejected.append(claim)
        else:
            url = claim["source_url"] if claim["source_url"] in urls else urls[0]
            kept.append(claim | {"source_url": url})
    return kept, rejected


def run(client, series, n):
    episode = series.episodes[n - 1]
    limits = CONFIG["research"]
    web = {"allowed_callers": ["direct"], "blocked_domains": limits["blocked_domains"]}
    tools = [
        {"type": "web_search_20260318", "name": "web_search", "max_uses": limits["max_searches"], **web},
        # Direct calls keep the full page text in the response, which verify() needs.
        {"type": "web_fetch_20260318", "name": "web_fetch", "max_uses": limits["max_fetches"],
         "max_content_tokens": limits["max_page_tokens"], **web},
    ]
    prompt = f"""Subject: {series.subject}
Series thesis: {series.thesis}
Episode {n}: {episode['title']}

Leads to check:
{chr(10).join('- ' + lead for lead in episode['leads'])}

Known traps: {' '.join(series.traps)}

Aim for 40 to 70 claims, enough for an 18-minute episode. Look for evidence against the thesis too."""
    result, blocks = ask(client, series, "research", n, "research", SYSTEM, prompt, Research, tools)
    kept, rejected = verify([c.model_dump() for c in result.claims], fetched_pages(blocks))
    kept = [{"id": f"e{n}-{i:03}", **c} for i, c in enumerate(kept, 1)]
    checked = {c.lead for c in result.lead_checks}
    checks = [c.model_dump() for c in result.lead_checks] + [
        {"lead": lead, "status": "not_found", "note": "Research returned no check for this lead."}
        for lead in episode["leads"] if lead not in checked
    ]
    write_json(series.episode_dir(n) / "research.json",
               {"claims": kept, "lead_checks": checks, "rejected": rejected})
    print(f"Episode {n}: {len(kept)} claims kept, {len(rejected)} rejected (quote not on a fetched page).")
    merge(series)


def merge(series):
    """Write facts.json once every episode is researched."""
    paths = [series.episode_dir(n) / "research.json" for n in range(1, len(series.episodes) + 1)]
    if not all(p.exists() for p in paths):
        return
    parts = [json.loads(p.read_text()) for p in paths]
    write_json(series.dir / "facts.json", {
        "claims": [c for p in parts for c in p["claims"]],
        "lead_checks": [c for p in parts for c in p["lead_checks"]],
    })
    print("facts.json written.")
