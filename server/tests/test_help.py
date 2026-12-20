"""The documentation the console's Docs page shows: docs/ served at /help-files/, public, and nothing else."""

from __future__ import annotations

from fastapi.testclient import TestClient

from agent_server.app import create_app
from agent_server.auth import UserStore
from agent_server.config import Backend, Settings


def help_app(tmp_path, accounts: bool = False, ui_dir=None):
    docs = tmp_path / "docs"
    (docs / "screenshots").mkdir(parents=True)
    (docs / "index.md").write_text("# Hello\n\nSee [Agents](agents.md).\n", encoding="utf-8")
    (docs / "screenshots" / "overview.png").write_bytes(b"\x89PNG fake")
    (docs / "notes.txt").write_text("not a page", encoding="utf-8")
    (tmp_path / "secret.md").write_text("outside docs", encoding="utf-8")
    settings = Settings(
        log_dir=tmp_path / "logs", docs_dir=docs,
        default_backend="t", backends={"t": Backend("t", "http://ollama.test")},
        **({"ui_dir": ui_dir} if ui_dir else {}),
    )
    if accounts:
        UserStore(settings.open_database()).add_user("dave", "correct horse")
    return create_app(settings)


def test_the_docs_pages_and_pictures_are_served(tmp_path):
    with TestClient(help_app(tmp_path)) as client:
        page = client.get("/help-files/index.md")
        assert page.status_code == 200 and page.text.startswith("# Hello") and page.headers["content-type"].startswith("text/markdown")
        picture = client.get("/help-files/screenshots/overview.png")
        assert picture.status_code == 200 and picture.headers["content-type"] == "image/png"
        # Only pages and pictures, and only inside docs/.
        for path in ("/help-files/notes.txt", "/help-files/missing.md", "/help-files/%2e%2e/secret.md", "/help-files/..%2fsecret.md"):
            assert client.get(path).status_code == 404, path
        # A plain ".." is resolved by the client before it's sent, and lands on the console, never the file.
        assert "outside docs" not in client.get("/help-files/../secret.md").text
        # The console's own page is a client-side route.
        assert client.get("/help/agents").status_code in (200, 404)


def test_the_console_and_docs_are_checked_again_and_the_assets_kept(tmp_path):
    """An index.html a browser kept from before an update names chunks the rebuild removed (mermaid.js among them)."""
    ui = tmp_path / "ui"
    (ui / "assets").mkdir(parents=True)
    (ui / "index.html").write_text("<html>console</html>", encoding="utf-8")
    (ui / "assets" / "index-abc123.js").write_text("console()", encoding="utf-8")
    with TestClient(help_app(tmp_path, ui_dir=ui)) as client:
        for path in ("/", "/help/networking", "/index.html", "/help-files/index.md"):
            answer = client.get(path)
            assert answer.status_code == 200 and answer.headers["cache-control"] == "no-cache", path
            if not path.startswith("/help-files/"):
                assert "frame-ancestors 'none'" in answer.headers["content-security-policy"]
                assert answer.headers["x-frame-options"] == "DENY"
                assert answer.headers["x-content-type-options"] == "nosniff"
        asset = client.get("/assets/index-abc123.js")
        assert asset.status_code == 200 and "immutable" in asset.headers["cache-control"]


def test_the_docs_need_no_sign_in(tmp_path):
    with TestClient(help_app(tmp_path, accounts=True)) as client:
        assert client.get("/api/status").status_code == 401
        assert client.get("/help-files/index.md").status_code == 200


def test_api_only_mode_never_serves_console_files_or_spa_routes(tmp_path):
    ui = tmp_path / "ui"
    (ui / "assets").mkdir(parents=True)
    (ui / "index.html").write_text("<html>console</html>", encoding="utf-8")
    (ui / "assets" / "app.js").write_text("console()", encoding="utf-8")
    app = help_app(tmp_path, ui_dir=ui)
    settings = app.state.runtime.settings
    settings.serve_ui = False
    with TestClient(create_app(settings)) as client:
        for path in ("/", "/machines", "/index.html", "/assets/app.js"):
            assert client.get(path).status_code == 404, path
        assert client.get("/health").status_code == 200
        assert client.get("/downloads/index.json").status_code == 200
        assert client.get("/help-files/index.md").status_code == 200


def test_every_docs_page_is_in_the_consoles_docs_list():
    """A page in docs/ that ui/src/pages/Docs.tsx doesn't list can't be opened under /help, and links to it break."""
    import re

    from agent_server.config import ROOT

    listed = set(re.findall(r'id: "([a-z0-9-]+)"', (ROOT / "ui" / "src" / "pages" / "Docs.tsx").read_text(encoding="utf-8")))
    pages = {path.stem for path in (ROOT / "docs").glob("*.md")}
    assert pages - listed == set(), "add these to DOC_SECTIONS in ui/src/pages/Docs.tsx"
    assert listed - pages == set(), "DOC_SECTIONS names pages docs/ doesn't have"


def test_the_console_runs_only_its_own_scripts(tmp_path):
    """Scripts only from the server, and index.html's inline theme script by its hash: markup that slips into
    a page (a Markdown file, a model's answer) can't run. A rebuilt index.html gets its new hash."""
    import base64
    import hashlib
    import os

    ui = tmp_path / "ui"
    ui.mkdir()
    index = ui / "index.html"
    index.write_text("<html><script>setTheme()</script><script type=\"module\" src=\"/assets/a.js\"></script></html>", encoding="utf-8")

    def digest(script: str) -> str:
        return "'sha256-" + base64.b64encode(hashlib.sha256(script.encode()).digest()).decode() + "'"

    with TestClient(help_app(tmp_path, ui_dir=ui)) as client:
        policy = client.get("/").headers["content-security-policy"]
        assert policy.startswith(f"script-src 'self' {digest('setTheme()')};") and "unsafe-inline" not in policy
        index.write_text("<html><script>otherTheme()</script></html>", encoding="utf-8")
        os.utime(index, ns=(index.stat().st_atime_ns, index.stat().st_mtime_ns + 1_000_000_000))
        assert digest("otherTheme()") in client.get("/sessions").headers["content-security-policy"]


def test_replies_without_their_own_policy_run_nothing(tmp_path):
    """Anything but the console's page (a docs file, an API reply, a refusal, a reply relayed from a machine's
    model or MCP server with its own Content-Type) runs no script if a browser opens it on this origin."""
    ui = tmp_path / "ui"
    ui.mkdir()
    (ui / "index.html").write_text("<html></html>", encoding="utf-8")
    with TestClient(help_app(tmp_path, accounts=True, ui_dir=ui)) as client:
        for reply in (client.get("/help-files/index.md"), client.get("/api/sessions")):
            assert reply.headers["x-content-type-options"] == "nosniff"
            assert reply.headers["content-security-policy"] == "default-src 'none'; frame-ancestors 'none'; sandbox"
        page = client.get("/")
        assert page.headers["content-security-policy"].startswith("script-src 'self'")
        assert page.headers.get_list("content-security-policy") == [page.headers["content-security-policy"]]
        # FastAPI's Swagger UI loads its scripts from a CDN: it keeps working.
        assert "content-security-policy" not in client.get("/docs").headers
