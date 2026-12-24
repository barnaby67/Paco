import argparse
import json

import anthropic

from . import brief, research, script
from .common import Series, approve


def main():
    parser = argparse.ArgumentParser(prog="python -m pipeline")
    parser.add_argument("stage", choices=["research", "brief", "approve-brief", "script", "costs"])
    parser.add_argument("series")
    parser.add_argument("episode", type=int, nargs="?")
    args = parser.parse_args()
    series = Series(args.series)

    if args.stage in ("research", "script"):
        if args.episode is None:
            parser.error(f"{args.stage} needs an episode number")
        series.episode_dir(args.episode)
        stage = research if args.stage == "research" else script
        stage.run(anthropic.Anthropic(), series, args.episode)
    elif args.stage == "brief":
        brief.run(anthropic.Anthropic(), series)
    elif args.stage == "approve-brief":
        approve(series.dir / "brief.md")
        print("Brief approved.")
    else:
        totals = {}
        for line in (series.dir / "costs.jsonl").read_text().splitlines():
            row = json.loads(line)
            if row["usd"] is None:
                print(f"No price in config.toml for {row['model']}; its calls are not in these totals.")
                continue
            key = row["episode"] or "series"
            totals[key] = totals.get(key, 0) + row["usd"]
        for key, usd in totals.items():
            print(f"{key}: ${usd:.2f}")


main()
