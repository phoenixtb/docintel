"""
A Redis connection that the other side reset while it was idle: the next event must still be
published. Under uvloop, uvicorn's event loop, a write to such a connection raises a
RuntimeError, which redis-py does not repeat by itself.
"""

import asyncio
import socket
import struct
from threading import Event, Thread

import pytest
import uvloop
from docintel_common.messaging import RedisStreamBus
from fakeredis import TcpFakeServer

from src.stream_publisher import TOPIC_FILES_AVAILABLE, StreamPublisher


class ResettingProxy:
    """A TCP proxy in front of Redis that can reset every connection made so far.

    On plain sockets: an event loop's transport may end the connection with a FIN, which the
    client notices and handles.
    """

    def __init__(self, upstream: tuple[str, int]) -> None:
        self._upstream = upstream
        self._listener = socket.create_server(("127.0.0.1", 0))
        self.port: int = self._listener.getsockname()[1]
        self._pairs: list[tuple[socket.socket, socket.socket]] = []
        self._pumps: list[Thread] = []
        self._stopping = Event()
        Thread(target=self._accept, daemon=True).start()

    def _accept(self) -> None:
        while True:
            try:
                client, _ = self._listener.accept()
            except OSError:
                return  # closed
            server = socket.create_connection(self._upstream)
            self._pairs.append((client, server))
            for source, target in ((client, server), (server, client)):
                source.settimeout(0.02)
                pump = Thread(target=self._pump, args=(source, target), daemon=True)
                self._pumps.append(pump)
                pump.start()

    def _pump(self, source: socket.socket, target: socket.socket) -> None:
        while not self._stopping.is_set():
            try:
                data = source.recv(65536)
                if not data:
                    return
                target.sendall(data)
            except TimeoutError:
                continue
            except OSError:
                return

    def reset(self) -> None:
        # No thread may be reading a socket when it is closed: what is sent then depends on the
        # operating system.
        self._stopping.set()
        for pump in self._pumps:
            pump.join()
        for client, server in self._pairs:
            # Closing with a zero linger time sends RST instead of FIN.
            client.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
            client.close()
            server.close()
        self._pairs.clear()
        self._pumps.clear()
        self._stopping.clear()

    def close(self) -> None:
        self._listener.close()
        self.reset()


@pytest.fixture
def redis_server():
    server = TcpFakeServer(("127.0.0.1", 0), server_type="redis")
    Thread(target=server.serve_forever, daemon=True).start()
    yield server.server_address
    server.shutdown()
    server.server_close()


async def _publish_around_a_reset(upstream: tuple[str, int], connect, publish) -> list[str]:
    proxy = ResettingProxy(upstream)
    client = connect(proxy.port)
    try:
        await publish(client, "before.txt")
        (idle,) = client._redis.connection_pool._available_connections
        transport = idle._writer.transport
        proxy.reset()
        # Until the event loop has seen the reset and closed the connection.
        async with asyncio.timeout(5):
            while "closed=True" not in repr(transport):
                await asyncio.sleep(0)
        await publish(client, "after.txt")
        entries = await client._redis.xrange(TOPIC_FILES_AVAILABLE)
    finally:
        await client.close()
        proxy.close()
    return [fields["payload"] for _, fields in entries]


CLIENTS = {
    "data-loader's publisher": (
        lambda port: StreamPublisher(host="127.0.0.1", port=port),
        lambda client, name: client.publish_file_available({"filename": name}),
    ),
    "the shared bus": (
        lambda port: RedisStreamBus(host="127.0.0.1", port=port),
        lambda client, name: client.publish(TOPIC_FILES_AVAILABLE, {"filename": name}),
    ),
}


@pytest.mark.parametrize("client", CLIENTS)
def test_an_event_is_published_after_the_idle_connection_was_reset(redis_server, client):
    published = uvloop.run(_publish_around_a_reset(redis_server, *CLIENTS[client]))

    assert published == ['{"filename": "before.txt"}', '{"filename": "after.txt"}']
