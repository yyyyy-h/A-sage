"""提示词加载：文件即版本，改内容必须新建文件并升版本号。"""

from __future__ import annotations

from pathlib import Path

PROMPT_DIR = Path(__file__).parent / "prompts"

PROPOSER_VERSION = "proposer-system-v6"
JUDGE_VERSION = "judge-system-v1"
RUBRIC_VERSION = "judge-rubric-v2"
PLAN_VERSION = "plan-system-v6"
GENERAL_VERSION = "conversation-v17"
NODE_VERSION = "dialogue-node-v31"
ASK_VERSION = "ask-system-v11"
AUDIT_VERSION = "audit-system-v1"
NOTE_VERSION = "note-system-v2"
PROFILE_ANALYSIS_ROLE = "profile_analysis"


def render_system(template: str) -> str:
    dimensions = "{{profile-dimensions-v1}}"
    if dimensions in template:
        template = template.replace(dimensions, (PROMPT_DIR / "profile-dimensions-v1.md").read_text(encoding="utf-8").rstrip())
    marker = "{{personal-evidence-v1}}"
    if marker not in template:
        return template
    rules = (PROMPT_DIR / "personal-evidence-v1.md").read_text(encoding="utf-8")
    return template.replace(marker, rules.rstrip())


def _read(name: str) -> str:
    return render_system((PROMPT_DIR / f"{name}.md").read_text(encoding="utf-8"))


def proposer_system() -> str:
    return _read(PROPOSER_VERSION)


def judge_system() -> str:
    return _read(JUDGE_VERSION)


def judge_rubric() -> str:
    return _read(RUBRIC_VERSION)


def plan_system() -> str:
    return _read(PLAN_VERSION)


def ask_system() -> str:
    return _read(ASK_VERSION)


def audit_system() -> str:
    return _read(AUDIT_VERSION)


def note_system() -> str:
    return _read(NOTE_VERSION)
