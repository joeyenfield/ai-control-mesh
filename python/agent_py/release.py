"""Release signatures (client/internal/update/signature.go, tools/dist/sign.go): a wheel tools/dist built
with a release key carries the key's public half (RELEASE_KEY in _version.py), and then takes an update only
when the wheel comes with a signature by that key over its version, path and SHA-256. A checkout, or a
build without a key, has none and checks the server's SHA-256 only, as before.

Ed25519 verification is RFC 8032's reference algorithm (section 6), here so the programs need no compiled
package for it. It only verifies public data, so its speed and timing don't matter.
"""

from __future__ import annotations

import base64
import hashlib
from typing import Optional, Tuple

# Keeps a release signature from meaning anything else.
CONTEXT = "ai-control-mesh release 1\n"

_P = 2**255 - 19
_D = -121665 * pow(121666, _P - 2, _P) % _P
_Q = 2**252 + 27742317777372353535851937790883648493
_SQRT_M1 = pow(2, (_P - 1) // 4, _P)

Point = Tuple[int, int, int, int]


def release_key() -> str:
    """The public half this wheel was built with, or "" (a checkout, or a build without a key)."""
    try:
        from ._version import RELEASE_KEY  # type: ignore[attr-defined]
    except ImportError:
        return ""
    return str(RELEASE_KEY)


def signed_message(version: str, path: str, sha: str) -> bytes:
    return (CONTEXT + version + "\n" + path + "\n" + sha.lower() + "\n").encode()


def _add(a: Point, b: Point) -> Point:
    first = (a[1] - a[0]) * (b[1] - b[0]) % _P
    second = (a[1] + a[0]) * (b[1] + b[0]) % _P
    third = 2 * a[3] * b[3] * _D % _P
    fourth = 2 * a[2] * b[2] % _P
    e, f, g, h = second - first, fourth - third, fourth + third, second + first
    return (e * f % _P, g * h % _P, f * g % _P, e * h % _P)


def _multiply(scalar: int, point: Point) -> Point:
    result: Point = (0, 1, 1, 0)
    while scalar > 0:
        if scalar & 1:
            result = _add(result, point)
        point = _add(point, point)
        scalar >>= 1
    return result


def _equal(a: Point, b: Point) -> bool:
    return (a[0] * b[2] - b[0] * a[2]) % _P == 0 and (a[1] * b[2] - b[1] * a[2]) % _P == 0


def _recover_x(y: int, sign: int) -> Optional[int]:
    if y >= _P:
        return None
    x2 = (y * y - 1) * pow(_D * y * y + 1, _P - 2, _P)
    if x2 == 0:
        return None if sign else 0
    x = pow(x2, (_P + 3) // 8, _P)
    if (x * x - x2) % _P != 0:
        x = x * _SQRT_M1 % _P
    if (x * x - x2) % _P != 0:
        return None
    if (x & 1) != sign:
        x = _P - x
    return x


def _decompress(data: bytes) -> Optional[Point]:
    if len(data) != 32:
        return None
    y = int.from_bytes(data, "little")
    sign = y >> 255
    y &= (1 << 255) - 1
    x = _recover_x(y, sign)
    return None if x is None else (x, y, 1, x * y % _P)


_GY = 4 * pow(5, _P - 2, _P) % _P
_GX = _recover_x(_GY, 0)
assert _GX is not None
_G: Point = (_GX, _GY, 1, _GX * _GY % _P)


def verify(public: bytes, message: bytes, signature: bytes) -> bool:
    """Whether signature is public's Ed25519 signature over message (RFC 8032, 5.1.7)."""
    if len(public) != 32 or len(signature) != 64:
        return False
    key = _decompress(public)
    commitment = _decompress(signature[:32])
    if key is None or commitment is None:
        return False
    scalar = int.from_bytes(signature[32:], "little")
    if scalar >= _Q:
        return False
    challenge = int.from_bytes(hashlib.sha512(signature[:32] + public + message).digest(), "little") % _Q
    return _equal(_multiply(scalar, _G), _add(commitment, _multiply(challenge, key)))


def check(key: str, version: str, path: str, sha: str, signature: str) -> Optional[str]:
    """Why a file's release signature doesn't hold, or None when it does."""
    try:
        public = base64.b64decode(key, validate=True)
    except ValueError:
        return "this program's built-in release key is malformed; reinstall it"
    if len(public) != 32:
        return "this program's built-in release key is malformed; reinstall it"
    try:
        raw = base64.b64decode(signature.strip(), validate=True)
    except ValueError:
        raw = b""
    if not verify(public, signed_message(version, path, sha), raw):
        return f"{path} isn't signed with this program's release key; nothing was installed"
    return None
