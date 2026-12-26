import json
import os
import shutil
import sys
from pathlib import Path

import pytest

from finances_assistant import claude

SIGNED_IN = {"loggedIn": True, "authMethod": "claude.ai", "email": "owner@finances.invalid"}


class Fake:
    """The stand-in `claude`, first on PATH, and what it says it was given."""

    def __init__(self, folder: Path) -> None:
        self.path = folder / "claude"
        source = (Path(__file__).parent / "fake_claude.py").read_text()
        self.path.write_text(f"#!{sys.executable}\n{source}")
        self.path.chmod(0o755)
        self.auth(SIGNED_IN)

    def auth(self, said) -> None:
        (self.path.parent / "auth.json").write_text(json.dumps(said))

    @property
    def was_asked(self) -> bool:
        return (self.path.parent / "record.json").exists()

    @property
    def given(self) -> dict:
        return json.loads((self.path.parent / "record.json").read_text())


@pytest.fixture
def fake(tmp_path, monkeypatch):
    folder = tmp_path / "bin"
    folder.mkdir()
    monkeypatch.setenv("PATH", f"{folder}{os.pathsep}{os.environ['PATH']}")
    monkeypatch.delenv("ASSISTANT_CLAUDE", raising=False)
    made = Fake(folder)
    assert shutil.which("claude") == str(made.path)
    return made


@pytest.fixture
def asker(tmp_path):
    return claude.Asker(data=tmp_path / "data", api_url="http://api.test", ping=0.1)
