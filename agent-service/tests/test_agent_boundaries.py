"""Guard the imports and tool permissions of the non-teaching agents."""
from pathlib import Path
import subprocess
import sys

from app.note_reads import NoteReads
from app.teaching_api import prerequisite_reader
from app.tool_harness import StudyToolHarness


def test_conversation_and_profile_import_without_teaching_runtime():
    subprocess.run([sys.executable, "-c", """
import sys
for module in ("service", "tool_harness", "study_workflow", "teaching_api", "teaching_store"):
    sys.modules["app." + module] = None
from app import dialogue_api, note_memory, profile_analysis, profile_recall, situation
"""], check=True, cwd=Path(__file__).resolve().parents[1])


def test_note_and_prerequisite_capabilities_are_not_interchangeable(monkeypatch):
    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://test")
    assert prerequisite_reader(None) is None
    assert callable(prerequisite_reader("teaching"))
    reader = StudyToolHarness("dialogue_node", "teaching", "http://test")
    notes = NoteReads("notes", "http://test")
    for name in ("lookup_prerequisite", "lookup_planning_dependencies"):
        assert notes.lookup(name, "topic")[1]["status"] == "denied"
    assert reader.lookup("search_notes", "topic")[1]["status"] == "denied"
