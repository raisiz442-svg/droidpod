"""Check the recorded client contract independently of the Go validator.

Run with uv run --with jsonschema scripts/check-mcp-schema.py.
"""

import json
from pathlib import Path

from jsonschema import Draft202012Validator


def cases(schema, args):
    """Change one option at a time, preserving its enclosing mode."""
    yield args, True
    defaults = {k: prop["default"] for k, prop in schema["properties"].items() if "default" in prop}
    if defaults.keys() - args.keys():
        yield {**defaults, **args}, True
    yield {**args, "unexpected": None}, False
    for key in schema.get("required", []):
        yield {k: v for k, v in args.items() if k != key}, False
    for key, value in args.items():
        prop = schema["properties"][key]
        if "default" in prop and not Draft202012Validator(prop).is_valid(prop["default"]):
            raise ValueError(f"invalid default for {key}")
        yield {**args, key: None}, False
        yield {**args, key: []}, False
        if "enum" in prop:
            yield {**args, key: "unexpected"}, False
        if "minimum" in prop:
            lo, hi = prop["minimum"], prop["maximum"]
            for n in (lo - 1, lo, hi, hi + 1):
                yield {**args, key: n}, lo <= n <= hi
            if prop["type"] == "integer":
                yield {**args, key: lo + 0.5}, False
        if isinstance(value, dict) and "properties" in prop:
            for obj, valid in cases(prop, value):
                yield {**args, key: obj}, valid


def main():
    root = Path(__file__).resolve().parents[1] / "contract"
    tools = json.loads((root / "mcp-tools.json").read_text())["result"]["tools"]
    examples = json.loads((root / "mcp-inputs.json").read_text())
    count = 0
    validators = {}
    for tool in tools:
        name, schema = tool["name"], tool["inputSchema"]
        Draft202012Validator.check_schema(schema)
        validator = Draft202012Validator(schema)
        validators[name] = validator
        for example in examples["valid"][name]:
            for args, valid in cases(schema, example):
                if validator.is_valid(args) != valid:
                    raise ValueError(f"{name} expected valid={valid} for {args}")
                count += 1
    for case in examples["invalid"]:
        if validators[case["name"]].is_valid(case["args"]):
            raise ValueError(f"schema accepted invalid call {case}")
        count += 1
    print(f"Checked {count} inputs across {len(tools)} tool schemas.")


if __name__ == "__main__":
    main()
