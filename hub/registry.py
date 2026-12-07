"""Plugin base class + auto-discovery of `plugins/<name>/`.

A plugin is a package `plugins/<name>/__init__.py` (or a single `plugins/<name>.py`) that defines
a class/instance called `Plugin`. Names starting with "_" are skipped (e.g. `_template`).
"""
from __future__ import annotations

import importlib
import inspect
import pkgutil
import traceback
from dataclasses import dataclass, field
from typing import Any, Optional

import config
import device_tools


class BasePlugin:
    name: str = ""
    description: str = ""
    # Plugin is auto-disabled (and reported in /api/health) when any of these env vars is unset.
    required_env: list[str] = []
    # Function declarations: {"name","description","parameters": <JSON Schema>}
    tools: list[dict] = []
    # Optional FastAPI APIRouter, mounted at /api/<name> (for OAuth callbacks etc.).
    router: Any = None
    # Guest mode (X-Frizz-Guest: 1): "all" = the whole plugin is off (tools, prompt snippet, facts); or a set of tool names.
    guest_blocked: Any = None

    def blocks_in_guest(self, tool: str) -> bool:
        gb = self.guest_blocked
        return gb == "all" or (isinstance(gb, (set, frozenset, list, tuple)) and tool in gb)

    def missing_config(self) -> list[str]:
        return [e for e in self.required_env if not config.env(e)]

    async def call(self, name: str, args: dict, ctx) -> dict:  # pragma: no cover - interface
        raise NotImplementedError

    async def system_prompt_snippet(self, ctx) -> Optional[str]:
        return None


@dataclass
class PluginStatus:
    name: str
    enabled: bool
    tools: list[str] = field(default_factory=list)
    missing_env: list[str] = field(default_factory=list)
    error: Optional[str] = None


class Registry:
    def __init__(self) -> None:
        self.plugins: dict[str, BasePlugin] = {}
        self.failed: dict[str, str] = {}
        self._tool_owner: dict[str, str] = {}  # tool name -> plugin name
        self._tools: dict[str, dict] = {}

    # ------------------------------------------------------------------ discovery
    def discover(self, package: str = "plugins") -> "Registry":
        pkg = importlib.import_module(package)
        for mod in pkgutil.iter_modules(pkg.__path__):
            if mod.name.startswith("_"):
                continue
            try:
                m = importlib.import_module(f"{package}.{mod.name}")
                p = getattr(m, "Plugin")
                inst = p() if inspect.isclass(p) else p
                if not inst.name:
                    inst.name = mod.name
                self.register(inst)
            except Exception as e:  # a broken plugin must never take the hub down
                self.failed[mod.name] = f"{type(e).__name__}: {e}"
                traceback.print_exc()
        return self

    def register(self, plugin: BasePlugin) -> None:
        if plugin.name in self.plugins:
            raise ValueError(f"duplicate plugin name {plugin.name}")
        names = [t["name"] for t in plugin.tools]
        for n in names:
            if n in self._tools or any(d["name"] == n for d in device_tools.DEVICE_TOOLS):
                raise ValueError(f"duplicate tool name {n} (plugin {plugin.name})")
        self.plugins[plugin.name] = plugin
        for t in plugin.tools:
            self._tools[t["name"]] = t
            self._tool_owner[t["name"]] = plugin.name

    # ------------------------------------------------------------------ queries
    def enabled_plugins(self) -> list[BasePlugin]:
        return [p for p in self.plugins.values() if not p.missing_config()]

    def hub_tools(self, guest: bool = False) -> list[dict]:
        out = []
        for p in self.enabled_plugins():
            for t in p.tools:
                if guest and p.blocks_in_guest(t["name"]):
                    continue
                out.append({**t, "target": "hub", "plugin": p.name})
        return out

    def device_tools(self) -> list[dict]:
        return [{**t, "target": "device"} for t in device_tools.DEVICE_TOOLS]

    def all_tools(self, guest: bool = False) -> list[dict]:
        return self.hub_tools(guest) + self.device_tools()

    def tool_targets(self, guest: bool = False) -> dict[str, str]:
        return {t["name"]: t["target"] for t in self.all_tools(guest)}

    def owner_of(self, tool: str) -> Optional[BasePlugin]:
        pn = self._tool_owner.get(tool)
        return self.plugins.get(pn) if pn else None

    def is_device_tool(self, tool: str) -> bool:
        return any(t["name"] == tool for t in device_tools.DEVICE_TOOLS)

    def status(self) -> list[PluginStatus]:
        out = []
        for p in self.plugins.values():
            miss = p.missing_config()
            out.append(PluginStatus(p.name, not miss, [t["name"] for t in p.tools], miss))
        for n, err in self.failed.items():
            out.append(PluginStatus(n, False, [], [], err))
        return out


_registry: Optional[Registry] = None


def get_registry() -> Registry:
    global _registry
    if _registry is None:
        _registry = Registry().discover()
    return _registry


def reset_registry() -> None:
    global _registry
    _registry = None
