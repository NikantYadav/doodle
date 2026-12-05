"""Per-request context handed to plugins."""
from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from typing import Any, Optional

import config
import store as store_mod


@dataclass
class Ctx:
    store: Any
    base_url: str = ""

    def env(self, name: str, default: Optional[str] = None) -> Optional[str]:
        return config.env(name, default)

    def now(self) -> datetime:
        return config.now()

    @property
    def tz(self):
        return config.tz()


def make_ctx(base_url: str = "") -> Ctx:
    return Ctx(store=store_mod.get_store(), base_url=base_url)
