"""UDP LAN discovery responder for WatchAgent PC Bridge."""

from __future__ import annotations

import asyncio
import json
import logging
import socket
from collections.abc import Callable

logger = logging.getLogger(__name__)

DISCOVERY_MAGIC = "WATCHAGENT_DISCOVER_V1"


class _DiscoveryProtocol(asyncio.DatagramProtocol):
    """Responds to LAN broadcast discovery probes without exposing secrets."""

    def __init__(self, payload_factory: Callable[[], dict[str, object]]) -> None:
        self._payload_factory = payload_factory
        self.transport: asyncio.DatagramTransport | None = None

    def connection_made(self, transport: asyncio.BaseTransport) -> None:
        self.transport = transport  # type: ignore[assignment]

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        message = data.decode("utf-8", errors="ignore").strip()
        if not message.startswith(DISCOVERY_MAGIC):
            return
        if self.transport is None:
            return
        payload = self._payload_factory()
        encoded = json.dumps(payload).encode("utf-8")
        try:
            self.transport.sendto(encoded, addr)
        except OSError as exc:
            logger.debug("Discovery reply failed to %s: %s", addr, exc)


class UdpDiscoveryService:
    """Lifecycle wrapper around the asyncio UDP discovery socket."""

    def __init__(
        self,
        discovery_port: int,
        api_port: int,
        provider_ids_fn: Callable[[], list[str]],
    ) -> None:
        self._discovery_port = discovery_port
        self._api_port = api_port
        self._provider_ids_fn = provider_ids_fn
        self._transport: asyncio.DatagramTransport | None = None

    def _build_payload(self) -> dict[str, object]:
        return {
            "service": "watchagent-bridge",
            "version": "1.0.0",
            "hostname": socket.gethostname(),
            "port": self._api_port,
            "providers": self._provider_ids_fn(),
        }

    async def start(self) -> None:
        loop = asyncio.get_running_loop()
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.bind(("0.0.0.0", self._discovery_port))
        sock.setblocking(False)
        transport, _ = await loop.create_datagram_endpoint(
            lambda: _DiscoveryProtocol(self._build_payload),
            sock=sock,
        )
        self._transport = transport
        logger.info("UDP discovery listening on 0.0.0.0:%d", self._discovery_port)

    async def stop(self) -> None:
        if self._transport is not None:
            self._transport.close()
            self._transport = None
