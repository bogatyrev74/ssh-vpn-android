"""Starts the relay locally and checks framing, names, limits and blocking: python3 test_relay.py"""
import os, socket, struct, subprocess, sys, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))

def start(port, private):
    env = dict(os.environ, PORT=str(port), ALLOW_PRIVATE=private, BLOCK_PORTS="443")
    p = subprocess.Popen([sys.executable, HERE + "/udp_relay.py"], env=env, stderr=subprocess.DEVNULL)
    for _ in range(50):
        try: return p, socket.create_connection(("127.0.0.1", port), 5)
        except OSError: time.sleep(.1)
    raise SystemExit("relay did not start")

def frame(addr, data): return struct.pack("!HB", len(data), 3 + len(addr)) + addr + data
def v4(ip, port): return b"\1" + socket.inet_aton(ip) + struct.pack("!H", port)
def name(n, port): return b"\3" + bytes([len(n)]) + n.encode() + struct.pack("!H", port)
def exact(s, n):
    b = b""
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c: raise EOFError
        b += c
    return b
def read(s):
    n, h = struct.unpack("!HB", exact(s, 3))
    return exact(s, h - 3), exact(s, n)

echo = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); echo.bind(("127.0.0.1", 0))
echo.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 << 20)
port = echo.getsockname()[1]; seen = []
def serve():
    while True:
        d, a = echo.recvfrom(65535); seen.append(d)
        echo.sendto(b"x" * 3000 if d == b"big" else d, a)
threading.Thread(target=serve, daemon=True).start()

p, s = start(17313, "1"); q, r = start(17314, "0")
try:
    s.settimeout(3); r.settimeout(1)
    s.sendall(frame(v4("127.0.0.1", port), b"hello")); assert read(s) == (v4("127.0.0.1", port), b"hello")
    s.sendall(frame(name("localhost", port), b"a") + frame(name("localhost", port), b"b"))
    assert [read(s)[1], read(s)[1]] == [b"a", b"b"]
    f = frame(v4("127.0.0.1", port), b"z" * 1400)            # split across TCP segments
    s.sendall(f[:2]); time.sleep(.05); s.sendall(f[2:700]); time.sleep(.05); s.sendall(f[700:])
    assert read(s)[1] == b"z" * 1400
    s.sendall(frame(v4("127.0.0.1", 443), b"quic") + frame(name("no.such.invalid", 9), b"?")
              + frame(v4("127.0.0.1", port), b"big") + frame(v4("127.0.0.1", port), b"alive"))
    assert read(s)[1] == b"alive"                              # blocked, unknown and oversized are skipped
    n, t = 20000, time.time()                                  # round trips, 50 in flight
    for i in range(0, n, 50):
        s.sendall(b"".join(frame(v4("127.0.0.1", port), struct.pack("!I", j) + b"p" * 200) for j in range(i, i + 50)))
        for _ in range(50): read(s)
    print(f"{n / (time.time() - t):.0f} round trips/s")
    seen.clear(); r.sendall(frame(v4("127.0.0.1", port), b"secret") + frame(name("localhost", port), b"secret"))
    try: read(r); raise SystemExit("private address was NOT blocked")
    except TimeoutError: assert not seen
    r.sendall(b"\0\0\0"); assert r.recv(1) == b""              # malformed header drops the client
except ConnectionResetError: pass                              # the malformed client may see RST instead
finally: p.kill(); q.kill()
print("relay ok")
