"""Small helpers over the tables: upserts in either dialect, and the key-value tables (meta, settings, secrets).

The secrets table (the interception CA's key, link keys, the audit signing key, containers' keys, the
console's cookie key) is sealed with the server's vault key when one is configured (AI_PROXY_VAULT_KEYS,
provider_accounts.Vault): a copy of the database or a backup alone then holds none of them. Without a vault
key they're kept as they are, as before; with one, older plain values are sealed at start (seal_secrets)
and re-sealed under the newest key by `agent-server vault rotate`. A sealed value that no configured key
opens is an error, never a fresh secret in its place.
"""

from __future__ import annotations

import base64
import json
from typing import Any

from sqlalchemy import Table, select
from sqlalchemy.dialects import postgresql, sqlite
from sqlalchemy.engine import Connection

from . import schema


def upsert(connection: Connection, table: Table, values: dict[str, Any]) -> None:
    """Insert the row, or replace the one with the same primary key."""
    keys = [column.name for column in table.primary_key.columns]
    dialect = sqlite if connection.dialect.name == "sqlite" else postgresql
    statement = dialect.insert(table).values(**values)
    changes = {name: statement.excluded[name] for name in values if name not in keys}
    statement = statement.on_conflict_do_update(index_elements=keys, set_=changes) if changes else statement.on_conflict_do_nothing(index_elements=keys)
    connection.execute(statement)


def upsert_absent(connection: Connection, table: Table, values: dict[str, Any]) -> None:
    """Insert the row unless one with the same primary key is there (then leave it as it is)."""
    keys = [column.name for column in table.primary_key.columns]
    dialect = sqlite if connection.dialect.name == "sqlite" else postgresql
    connection.execute(dialect.insert(table).values(**values).on_conflict_do_nothing(index_elements=keys))


def increment(connection: Connection, table: Table, keys: dict[str, Any], amounts: dict[str, int]) -> None:
    """Add amounts to the row with these keys' counters, making it (from zero) if it isn't there."""
    dialect = sqlite if connection.dialect.name == "sqlite" else postgresql
    statement = dialect.insert(table).values(**keys, **amounts)
    changes = {name: table.c[name] + statement.excluded[name] for name in amounts}
    connection.execute(statement.on_conflict_do_update(index_elements=list(keys), set_=changes))


def get(connection: Connection, table: Table, key: str, default: Any = None) -> Any:
    column = table.c.value
    found = connection.execute(select(column).where(table.primary_key.columns[0] == key)).first()
    return found[0] if found else default


def put(connection: Connection, table: Table, key: str, value: Any) -> None:
    name = table.primary_key.columns[0].name
    upsert(connection, table, {name: key, "value": value})


def remove(connection: Connection, table: Table, key: str) -> None:
    connection.execute(table.delete().where(table.primary_key.columns[0] == key))


def get_meta(connection: Connection, key: str, default: Any = None) -> Any:
    return get(connection, schema.meta, key, default)


def put_meta(connection: Connection, key: str, value: Any) -> None:
    put(connection, schema.meta, key, value)


def secret(db: Any, name: str, create: bool = False) -> str | None:
    """A generated secret kept in the secrets table (made on first use with create)."""
    import secrets as random

    with db.write() if create else db.read() as connection:
        stored = get_secret(connection, name)
        if stored is None and create:
            stored = random.token_urlsafe(32).encode()
            put_secret(connection, name, stored)
    return bytes(stored).decode() if stored is not None else None


# A sealed value: this prefix, then {"v": key version, "n": nonce, "c": ciphertext} (base64), the AES-GCM
# encryption of the value (base64) bound to its name, so a value copied to another name doesn't open.
SEALED = b"sealed:"


def _vault(vault: Any = None) -> Any:
    if vault is not None:
        return vault
    from ..provider_accounts import Vault

    return Vault.from_environment()


def _aad(name: str) -> bytes:
    return b"secret:" + name.encode()


def sealed(value: Any) -> bool:
    return value is not None and bytes(value).startswith(SEALED)


def seal(name: str, value: bytes, vault: Any = None) -> bytes:
    """The value as it's stored: sealed with the vault's newest key, or as it is without a vault key."""
    vault = _vault(vault)
    if not vault.configured:
        return bytes(value)
    version, nonce, ciphertext = vault.encrypt(base64.b64encode(bytes(value)).decode("ascii"), _aad(name))
    record = {"v": version, "n": base64.b64encode(nonce).decode("ascii"), "c": base64.b64encode(ciphertext).decode("ascii")}
    return SEALED + json.dumps(record).encode()


def unseal(name: str, stored: Any, vault: Any = None) -> bytes:
    """A stored value as it was put: opened when sealed (VaultError when no configured key opens it)."""
    stored = bytes(stored)
    if not stored.startswith(SEALED):
        return stored
    record = json.loads(stored[len(SEALED):])
    text = _vault(vault).decrypt(int(record["v"]), base64.b64decode(record["n"]), base64.b64decode(record["c"]), _aad(name))
    return base64.b64decode(text)


def get_secret(connection: Connection, name: str, vault: Any = None) -> bytes | None:
    stored = get(connection, schema.secrets, name)
    return None if stored is None else unseal(name, stored, vault)


def put_secret(connection: Connection, name: str, value: bytes, vault: Any = None) -> None:
    put(connection, schema.secrets, name, seal(name, value, vault))


def seal_secrets(db: Any, vault: Any = None) -> int:
    """Seals every secret stored in the clear, and re-seals those under an older key, with the vault's newest
    key; returns how many changed. Nothing without a vault key."""
    vault = _vault(vault)
    if not vault.configured:
        return 0
    done = 0
    with db.write() as connection:
        for name, stored in connection.execute(select(schema.secrets.c.name, schema.secrets.c.value)).all():
            stored = bytes(stored)
            if sealed(stored) and int(json.loads(stored[len(SEALED):])["v"]) == vault.current:
                continue
            put(connection, schema.secrets, name, seal(name, unseal(name, stored, vault), vault))
            done += 1
    return done
