"""Release signatures in the Python update: client/internal/update/signature_test.go and
tools/dist/sign_test.go, with signatures made by `cryptography` (the server's dependency) to check
the verifier here, which has none."""

from __future__ import annotations

import base64
import hashlib

import httpx
import pytest

ed25519 = pytest.importorskip("cryptography.hazmat.primitives.asymmetric.ed25519")
from cryptography.hazmat.primitives import serialization  # noqa: E402

from agent_py import release, update  # noqa: E402


def keypair():
    private = ed25519.Ed25519PrivateKey.generate()
    public = private.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    return private, public


def test_the_verifier_agrees_with_cryptography():
    private, public = keypair()
    for message in (b"", b"x", b"ai-control-mesh release 1\n1.0.0\npython/a.whl\n" + b"0" * 64 + b"\n", bytes(range(256)) * 9):
        signature = private.sign(message)
        assert release.verify(public, message, signature)
        assert not release.verify(public, message + b"!", signature)
        tampered = bytearray(signature)
        tampered[5] ^= 1
        assert not release.verify(public, message, bytes(tampered))
        assert not release.verify(keypair()[1], message, signature)
    assert not release.verify(public, b"m", b"short") and not release.verify(b"short", b"m", private.sign(b"m"))
    # A scalar past the group order is refused, not reduced (RFC 8032's malleability check).
    signature = private.sign(b"m")
    scalar = int.from_bytes(signature[32:], "little") + 2**252 + 27742317777372353535851937790883648493
    assert scalar < 2**256 and not release.verify(public, b"m", signature[:32] + scalar.to_bytes(32, "little"))


def test_a_wheel_with_a_release_key_installs_only_releases_signed_with_it(monkeypatch):
    private, public = keypair()
    key = base64.b64encode(public).decode()
    data = b"the wheel"
    sha = hashlib.sha256(data).hexdigest()
    path = "python/ai_proxy_agent_py-2.0.0-py3-none-any.whl"

    def signature(version="2.0.0", file=path, by=private):
        return base64.b64encode(by.sign(release.signed_message(version, file, sha))).decode() + "\n"

    def run(sig, signed=True, built_in=key):
        monkeypatch.setattr(release, "release_key", lambda: built_in)
        files = [{"path": path, "url": "/downloads/2.0.0/" + path, "sha256": sha}]
        if signed:
            files.append({"path": path + ".sig", "url": "/downloads/2.0.0/" + path + ".sig"})
        transport = httpx.MockTransport(lambda request: httpx.Response(200, text=sig))
        monkeypatch.setattr(update.common, "client", lambda timeout, program: httpx.Client(transport=transport))
        update.checked("http://server.test", {"version": "2.0.0", "files": files}, files[0], sha, "agent")

    run(signature())
    run("anything", signed=False, built_in="")  # a checkout or a build without a key: as before
    for why, kwargs in {
        "isn't signed": {"sig": "", "signed": False},
        "isn't signed with": {"sig": signature(by=keypair()[0])},
        "isn't signed with ": {"sig": signature(version="1.0.0")},
        "isn't signed with  ": {"sig": signature(file="python/other.whl")},
        "malformed": {"sig": signature(), "built_in": "not a key"},
    }.items():
        with pytest.raises(update.UpdateError, match=why.strip()):
            run(**kwargs)
