#!/usr/bin/env python3
"""UDP relay for the SSH VPN app.

Listens on loopback only; phones reach it through an SSH port forward. Each TCP
connection carries one client's datagrams, framed the way hev-socks5-tunnel does it:

    u16 data length | u8 header length (3 + address) | address | data
    address = type (1 IPv4, 3 name, 4 IPv6) | host | u16 port

Settings (environment): PORT=7313, BLOCK_PORTS=443, ALLOW_PRIVATE=0
"""
import asyncio
import ipaddress
import logging
import os
import socket
import struct

PORT = int(os.environ.get("PORT", "7313"))
# QUIC is dropped so that browsers use TCP, which is faster than QUIC inside TCP.
BLOCK_PORTS = {int(p) for p in os.environ.get("BLOCK_PORTS", "443").split(",") if p.strip()}
ALLOW_PRIVATE = os.environ.get("ALLOW_PRIVATE") == "1"

IDLE_SECONDS = 180
MAX_CLIENTS = 4000
MAX_BACKLOG = 256 * 1024  # unsent bytes per client; beyond this datagrams are dropped
MAX_DATA = 1500           # the app's receive buffer; larger replies would break its stream
MAX_WAITING = 32          # datagrams held while a name is being resolved

log = logging.getLogger("udp-relay")
clients = set()


def allowed(ip: str) -> bool:
    """Only public addresses: the relay must not expose this server's internal services."""
    if ALLOW_PRIVATE:
        return True
    a = ipaddress.ip_address(ip)
    a = getattr(a, "ipv4_mapped", None) or a
    return a.is_global and not a.is_multicast


class Udp(asyncio.DatagramProtocol):
    def __init__(self, client):
        self.client = client

    def datagram_received(self, data, addr):
        self.client.from_internet(data, addr)

    def error_received(self, exc):
        pass  # e.g. ICMP port unreachable: normal for UDP


class Client(asyncio.Protocol):
    def __init__(self):
        self.loop = asyncio.get_running_loop()
        self.buf = bytearray()
        self.socks = {}    # family -> datagram transport, or None if unavailable
        self.targets = {}  # raw address -> (family, sockaddr), None if refused, or list while resolving
        self.tasks = set()
        self.tcp = None
        self.active = self.loop.time()

    # --- phone side ---
    def connection_made(self, transport):
        self.tcp = transport
        clients.add(self)
        if len(clients) > MAX_CLIENTS:
            transport.abort()
            return
        transport.get_extra_info("socket").setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

    def connection_lost(self, exc):
        clients.discard(self)
        for t in self.tasks:
            t.cancel()
        for s in self.socks.values():
            if s:
                s.close()
        self.socks.clear()

    def data_received(self, data):
        self.active = self.loop.time()
        buf = self.buf
        buf += data
        pos = 0
        while len(buf) - pos >= 3:
            size, head = struct.unpack_from("!HB", buf, pos)
            end = pos + head + size
            if head < 3 + 5:
                self.tcp.abort()
                return
            if len(buf) < end:
                break
            self.to_internet(bytes(buf[pos + 3:pos + head]), bytes(buf[pos + head:end]))
            pos = end
        del buf[:pos]

    def to_internet(self, address, data):
        target = self.targets.get(address, False)
        if target is False:
            if len(self.targets) >= 1024:
                self.targets = {k: v for k, v in self.targets.items() if isinstance(v, list)}
            self.targets[address] = [data]
            task = self.loop.create_task(self.prepare(address))
            self.tasks.add(task)
            task.add_done_callback(self.tasks.discard)
        elif isinstance(target, list):
            if len(target) < MAX_WAITING:
                target.append(data)
        elif target is not None:
            self.send(target, data)

    async def prepare(self, address):
        """Resolves an address once, opens a socket for it and sends what was waiting."""
        target = None
        try:
            target = await self.resolve(address)
        except (OSError, ValueError, UnicodeError, struct.error):
            pass
        waiting = self.targets.get(address) or []
        self.targets[address] = target
        if target:
            for data in waiting:
                self.send(target, data)

    async def resolve(self, address):
        kind, port = address[0], struct.unpack("!H", address[-2:])[0]
        if port == 0 or port in BLOCK_PORTS:
            return None
        if kind == 1 and len(address) == 7:
            found = [(socket.AF_INET, (socket.inet_ntop(socket.AF_INET, address[1:5]), port))]
        elif kind == 4 and len(address) == 19:
            found = [(socket.AF_INET6, (socket.inet_ntop(socket.AF_INET6, address[1:17]), port, 0, 0))]
        elif kind == 3 and len(address) == 4 + address[1]:
            info = await self.loop.getaddrinfo(address[2:-2].decode("ascii"), port, type=socket.SOCK_DGRAM)
            # The app only ever sees IPv4 for names, so prefer it.
            found = sorted(((i[0], i[4]) for i in info), key=lambda f: f[0] != socket.AF_INET)
        else:
            return None
        for family, sockaddr in found:
            if allowed(sockaddr[0]) and await self.open(family):
                return family, sockaddr
        return None

    async def open(self, family):
        if family not in self.socks:
            try:
                transport, _ = await self.loop.create_datagram_endpoint(lambda: Udp(self), family=family, local_addr=(
                    "0.0.0.0" if family == socket.AF_INET else "::", 0))
            except OSError:
                transport = None
            if transport and (self.tcp.is_closing() or self.socks.get(family)):
                transport.close()  # the client left, or a parallel lookup got here first
            else:
                self.socks[family] = transport
        return self.socks.get(family) is not None

    def send(self, target, data):
        sock = self.socks.get(target[0])
        if sock:
            sock.sendto(data, target[1])

    # --- internet side ---
    def from_internet(self, data, addr):
        if self.tcp.is_closing() or len(data) > MAX_DATA or self.tcp.get_write_buffer_size() > MAX_BACKLOG:
            return
        self.active = self.loop.time()
        if len(addr) == 2:
            head = b"\x01" + socket.inet_pton(socket.AF_INET, addr[0])
        else:
            head = b"\x04" + socket.inet_pton(socket.AF_INET6, addr[0].split("%")[0])
        self.tcp.write(struct.pack("!HB", len(data), len(head) + 5) + head + struct.pack("!H", addr[1]) + data)


async def main():
    loop = asyncio.get_running_loop()
    server = await loop.create_server(Client, "127.0.0.1", PORT, backlog=512)
    log.info("listening on 127.0.0.1:%d (%s)", PORT, type(loop).__module__)
    async with server:
        while True:
            await asyncio.sleep(30)
            limit = loop.time() - IDLE_SECONDS
            for c in [c for c in clients if c.active < limit]:
                c.tcp.abort()


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    try:
        import uvloop
        run = uvloop.run
    except ImportError:  # optional speed-up
        run = asyncio.run
    try:
        run(main())
    except KeyboardInterrupt:
        pass
