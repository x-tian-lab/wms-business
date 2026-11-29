"""Generate local Compose secrets without replacing an existing environment file."""
import os
from pathlib import Path
import secrets
import sys

root = Path(__file__).resolve().parent
if not (root / "compose.yaml").exists():
    root = root.parent
target = root / ".env"
values = {
    "DB_PASSWORD": secrets.token_urlsafe(28),
    "AGENT_DB_PASSWORD": secrets.token_urlsafe(28),
    "MYSQL_ROOT_PASSWORD": secrets.token_urlsafe(32),
    "JWT_SECRET": secrets.token_urlsafe(40),
    "ADMIN_PASSWORD": secrets.token_urlsafe(20),
    "LLM_MODE": "offline",
    "LLM_BASE_URL": "https://api.deepseek.com",
    "LLM_MODEL": "deepseek-chat",
    "LLM_API_KEY": "",
}
try:
    descriptor = os.open(target, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w", encoding="utf-8", newline="\n") as file:
        file.write("\n".join(f"{k}={v}" for k, v in values.items()) + "\n")
    print(f"Generated {target}. Credentials were not printed. Keep this file private.")
except FileExistsError:
    print(f"{target} already exists; nothing was changed.", file=sys.stderr)
    sys.exit(1)
