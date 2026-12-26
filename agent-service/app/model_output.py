"""Decode structured model replies independently of any workflow."""
import json
from typing import Any


def extract_json(text: str, *, strict: bool = True) -> Any:
    """模型可能包一层 ```json，这里容忍一下。"""
    cleaned = text.strip()
    if cleaned.startswith("```") and cleaned.endswith("```"):
        cleaned = cleaned[3:-3].strip()
        if cleaned[:4].lower() == "json":
            cleaned = cleaned[4:].strip()
    return json.loads(cleaned, strict=strict)
