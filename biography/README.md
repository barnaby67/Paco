# Animated biography pipeline

Stages 1 to 3 are built.

```
pip install -r requirements.txt
export ANTHROPIC_API_KEY=...

python -m pipeline research houdini 1     # once per episode; facts.json appears after the last
python -m pipeline brief houdini          # writes brief.md for you to edit
python -m pipeline approve-brief houdini  # approval 1, yours to run; later edits to brief.md void it
python -m pipeline script houdini 1       # write, audit, revise; script.json only if it passes
python -m pipeline costs houdini
pytest
```

Models, limits and prices are in `config.toml`. A new series is a folder with a `series.toml`.

```
series/houdini/
  series.toml          thesis, episodes, unverified leads
  facts.json           verified claims, from every ep*/research.json
  brief.md
  costs.jsonl          one line per model call
  ep01/research.json   claims, lead checks, and claims rejected because the quote wasn't on the page
  ep01/script.json     scenes and beats, the input to stages 4 to 8
```
