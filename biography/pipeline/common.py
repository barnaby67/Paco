"""Paths, config, approvals and the model call shared by every stage."""
import datetime
import hashlib
import json
import tomllib
from pathlib import Path

import anthropic

ROOT = Path(__file__).resolve().parent.parent
CONFIG = tomllib.loads((ROOT / "config.toml").read_text())


class Series:
    def __init__(self, name, root=ROOT / "series"):
        self.dir = root / name
        self.__dict__.update(tomllib.loads((self.dir / "series.toml").read_text()))
        if datetime.date.today().year - self.died <= 70:
            raise SystemExit(f"{self.subject} died in {self.died}: not more than 70 years ago.")

    def episode_dir(self, n):
        if not 1 <= n <= len(self.episodes):
            raise SystemExit(f"No episode {n}: this series has {len(self.episodes)}.")
        path = self.dir / f"ep{n:02}"
        path.mkdir(exist_ok=True)
        return path

    def facts(self):
        path = self.dir / "facts.json"
        if not path.exists():
            raise SystemExit("facts.json is missing. Run research for every episode first.")
        return json.loads(path.read_text())


def write_json(path, data):
    path.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n")


# An approval stores the file's hash, so editing the file afterwards voids it.
def approve(path):
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    write_json(path.with_name(path.name + ".approved"), {
        "sha256": digest,
        "at": datetime.datetime.now(datetime.UTC).isoformat(timespec="seconds"),
    })


def is_approved(path):
    record = path.with_name(path.name + ".approved")
    return (path.exists() and record.exists()
            and json.loads(record.read_text())["sha256"] == hashlib.sha256(path.read_bytes()).hexdigest())


def log_cost(series, stage, episode, response):
    u = response.usage
    price = CONFIG["prices"].get(response.model)
    searches = u.server_tool_use.web_search_requests if u.server_tool_use else 0
    # usd is null for a model with no price in config, so a gap is never logged as free.
    usd = price and round((
        u.input_tokens * price["input"]
        + u.output_tokens * price["output"]
        + (u.cache_creation_input_tokens or 0) * price["cache_write"]
        + (u.cache_read_input_tokens or 0) * price["cache_read"]
    ) / 1e6 + searches * CONFIG["prices"]["web_search"]["per_search"], 4)
    with open(series.dir / "costs.jsonl", "a") as f:
        f.write(json.dumps({
            "at": datetime.datetime.now(datetime.UTC).isoformat(timespec="seconds"),
            "stage": stage, "episode": episode, "model": response.model,
            "input": u.input_tokens, "output": u.output_tokens,
            "cache_write": u.cache_creation_input_tokens, "cache_read": u.cache_read_input_tokens,
            "searches": searches, "usd": usd,
        }) + "\n")


def ask(client, series, stage, episode, model, system, prompt, schema=None, tools=()):
    """One model job. Returns (result, content blocks). Result is a `schema` instance, or text."""
    messages = [{"role": "user", "content": prompt}]
    output = {"effort": "high"}
    if schema:
        output["format"] = {"type": "json_schema", "schema": anthropic.transform_schema(schema)}
    extra = {"tools": list(tools)} if tools else {}
    blocks = []
    for _ in range(10):  # server tools can pause a long turn; resume it
        with client.beta.messages.stream(
            model=CONFIG["models"][model], max_tokens=64000, system=system, messages=messages,
            output_config=output, cache_control={"type": "ephemeral"},
            betas=["server-side-fallback-2026-07-01"], fallbacks="default", **extra,
        ) as stream:
            response = stream.get_final_message()
        log_cost(series, stage, episode, response)
        blocks += response.content
        if response.stop_reason != "pause_turn":
            break
        messages.append({"role": "assistant", "content": response.content})
        if response.container:
            extra["container"] = response.container.id
    if response.stop_reason != "end_turn":
        raise RuntimeError(f"{stage}: no usable output, stop_reason={response.stop_reason}")
    texts = [b.text for b in response.content if b.type == "text"]
    if schema:
        return schema.model_validate_json(texts[-1]), blocks
    return "".join(texts), blocks
