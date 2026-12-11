"""Harness provider interfaces and implementations."""

from watch_bridge.providers.antigravity import AntigravityProvider
from watch_bridge.providers.base import HarnessProvider, ProviderRegistry
from watch_bridge.providers.claude_code import ClaudeCodeProvider
from watch_bridge.providers.cli_generic import CustomCliProvider, build_builtin_cli_providers

__all__ = [
    "AntigravityProvider",
    "ClaudeCodeProvider",
    "CustomCliProvider",
    "HarnessProvider",
    "ProviderRegistry",
    "build_builtin_cli_providers",
]
