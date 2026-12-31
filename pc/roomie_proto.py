"""ROOMie light protocol: discovery, TCP control link, live UDP packets.

Shared by every live mode (screen now, music later). Firmware v5.0.0.
"""
from __future__ import annotations

import re
import socket
import threading
import time
from dataclasses import dataclass, field

UDP_PORT = 4210          # discovery + live packets
TCP_PORT = 4211          # text control (same lines as the Bluetooth protocol)
DISC_REQUEST = b"RMDISC"
DISC_REPLY_PREFIX = "RMHERE|"
MDNS_HOST = "roomie.local"

PROTO_VERSION = 1
TYPE_SCREEN = 1
TYPE_MUSIC = 2           # reserved for the future music module
FLAG_START = 0x01
START_BURST = 10         # packets carrying FLAG_START after the user presses Start
MAX_PACKET = 1400
HEADER_LEN = 9
MAX_SLOTS = 8


# ---------------------------------------------------------------- discovery
@dataclass
class LightInfo:
    ip: str
    name: str = "roomie"
    version: str = "?"
    extra: str = ""
    tcp_port: int = TCP_PORT
    source: str = "discovery"

    def label(self) -> str:
        return f"{self.name} {self.version} @ {self.ip}"


def parse_disc_reply(data: bytes, ip: str) -> LightInfo | None:
    try:
        text = data.decode("ascii", "replace").strip()
    except Exception:
        return None
    if not text.startswith(DISC_REPLY_PREFIX):
        return None
    parts = text.split("|")
    info = LightInfo(ip=ip)
    if len(parts) > 1:
        info.name = parts[1] or "roomie"
    if len(parts) > 2:
        info.version = parts[2]
    if len(parts) > 3:
        info.extra = parts[3]
    if len(parts) > 4:
        try:
            info.tcp_port = int(parts[4])
        except ValueError:
            pass
    return info


def _resolve_host(host: str, timeout: float) -> str | None:
    result: list[str] = []

    def work():
        try:
            for fam, _, _, _, addr in socket.getaddrinfo(host, None, socket.AF_INET):
                result.append(addr[0])
                return
        except OSError:
            pass

    t = threading.Thread(target=work, daemon=True)
    t.start()
    t.join(timeout)
    return result[0] if result else None


def _local_hosts() -> list[str]:
    """Every other address of this PC's network (at most a /20)."""
    import ipaddress
    try:
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        probe.connect(("10.255.255.255", 9))
        me = probe.getsockname()[0]
        probe.close()
        net = ipaddress.ip_network(f"{me}/20", strict=False)
        return [str(h) for h in net.hosts() if str(h) != me]
    except OSError:
        return []


def discover(timeout: float = 1.5, extra_targets: list[str] | None = None,
             broadcast: bool = True, use_mdns: bool = True, sweep: bool = True) -> list[LightInfo]:
    """Broadcast RMDISC (and unicast it to extra_targets), collect RMHERE replies.

    Falls back to resolving roomie.local when nobody answers the broadcast.
    """
    found: dict[str, LightInfo] = {}
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.bind(("", 0))
        sock.settimeout(0.2)
        targets = []
        if broadcast:
            targets.append("255.255.255.255")
        targets += [t for t in (extra_targets or []) if t]
        for _ in range(2):  # UDP may drop; send twice
            for t in targets:
                try:
                    sock.sendto(DISC_REQUEST, (t, UDP_PORT))
                except OSError:
                    pass
            end = time.monotonic() + timeout / 2
            while time.monotonic() < end:
                try:
                    data, addr = sock.recvfrom(512)
                except socket.timeout:
                    continue
                except OSError:
                    break
                info = parse_disc_reply(data, addr[0])
                if info:
                    found[info.ip] = info
            if found:
                break
        if not found and sweep:
            # many routers do not pass broadcasts: ask every address of the local network directly
            hosts = _local_hosts()
            sock.settimeout(0.005)
            for _ in range(2):      # the first packet to an address is lost while Windows looks it up (ARP): twice
                for i, t in enumerate(hosts + [None]):      # paced, so the router does not drop the burst
                    if t:
                        try:
                            sock.sendto(DISC_REQUEST, (t, UDP_PORT))
                        except OSError:
                            pass
                    if t is None or i % 32 == 31:
                        stop_at = time.monotonic() + (1.0 if t is None else 0.004)
                        while time.monotonic() < stop_at and not found:
                            try:
                                data, addr = sock.recvfrom(512)
                            except (socket.timeout, OSError):
                                continue
                            info = parse_disc_reply(data, addr[0])
                            if info:
                                found[info.ip] = info
                    if found:
                        break
                if found:
                    break
    finally:
        sock.close()
    if not found and use_mdns:
        ip = _resolve_host(MDNS_HOST, 2.0)
        if ip:
            found[ip] = LightInfo(ip=ip, source="mdns")
    return list(found.values())


# ---------------------------------------------------------------- config
@dataclass
class StripInfo:
    slot: int
    length: int = 0
    reverse: bool = False
    pin: int = 0
    zone: str = "-"          # B = bed, D = desk, '-' = empty
    brightness: int = 100

    @property
    def present(self) -> bool:
        return self.length > 0 and self.zone != "-"

    @property
    def zone_name(self) -> str:
        return {"B": "Bed", "D": "Desk"}.get(self.zone, self.zone)


def _csv(fields: dict, key: str) -> list[str]:
    return [v.strip() for v in fields.get(key, "").split(",")] if key in fields else []


def parse_config(line: str) -> list[StripInfo]:
    """Parse 'CONFIG|LEN=..|REV=..|MAX=..|PIN=..|ZONE=..|COL=..|BRI=..'."""
    line = line.strip()
    if not line.startswith("CONFIG|"):
        raise ValueError("not a CONFIG line")
    fields = {}
    for part in line.split("|")[1:]:
        if "=" in part:
            k, v = part.split("=", 1)
            fields[k.strip().upper()] = v
    lens, revs, pins = _csv(fields, "LEN"), _csv(fields, "REV"), _csv(fields, "PIN")
    zones, bris = _csv(fields, "ZONE"), _csv(fields, "BRI")

    def num(lst, i, default=0):
        try:
            return int(lst[i])
        except (IndexError, ValueError):
            return default

    strips = []
    for i in range(MAX_SLOTS):
        strips.append(StripInfo(
            slot=i,
            length=num(lens, i),
            reverse=num(revs, i) != 0,
            pin=num(pins, i),
            zone=(zones[i] if i < len(zones) and zones[i] else "-").upper(),
            brightness=num(bris, i, 100),
        ))
    return strips


LIVE_RE = re.compile(r"\bLIVE=(\w+)")


def parse_live_state(line: str) -> str | None:
    """Return the LIVE= value of a STATE line (off/screen/music) or None."""
    if not line.startswith("STATE"):
        return None
    m = LIVE_RE.search(line)
    return m.group(1).lower() if m else None


class ControlLink:
    """Optional TCP text link to the light (port 4211).

    Used to read the strip config, follow STATE (LIVE=...) and send LIVE_STOP.
    A background reader thread delivers every received line to on_line.
    """

    def __init__(self, on_line=None, on_close=None):
        self.on_line = on_line
        self.on_close = on_close
        self.sock: socket.socket | None = None
        self.config_line: str | None = None
        self.live: str | None = None
        self._cfg_event = threading.Event()
        self._lock = threading.Lock()
        self._reader: threading.Thread | None = None

    @property
    def connected(self) -> bool:
        return self.sock is not None

    def connect(self, ip: str, port: int = TCP_PORT, timeout: float = 2.0) -> None:
        self.close()
        s = socket.create_connection((ip, port), timeout=timeout)
        s.settimeout(None)
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.sock = s
        self._cfg_event.clear()
        self._reader = threading.Thread(target=self._read_loop, args=(s,), daemon=True)
        self._reader.start()

    def _read_loop(self, s: socket.socket) -> None:
        buf = b""
        try:
            while True:
                chunk = s.recv(4096)
                if not chunk:
                    break
                buf += chunk
                while b"\n" in buf:
                    raw, buf = buf.split(b"\n", 1)
                    line = raw.decode("utf-8", "replace").strip()
                    if not line:
                        continue
                    if line.startswith("CONFIG|"):
                        self.config_line = line
                        self._cfg_event.set()
                    live = parse_live_state(line)
                    if live is not None:
                        self.live = live
                    if self.on_line:
                        try:
                            self.on_line(line)
                        except Exception:
                            pass
                if len(buf) > 65536:
                    buf = b""
        except OSError:
            pass
        finally:
            with self._lock:
                if self.sock is s:
                    self.sock = None
            try:
                s.close()
            except OSError:
                pass
            if self.on_close:
                try:
                    self.on_close()
                except Exception:
                    pass

    def send_line(self, line: str) -> bool:
        with self._lock:
            s = self.sock
        if not s:
            return False
        try:
            s.sendall((line.rstrip("\n") + "\n").encode("utf-8"))
            return True
        except OSError:
            return False

    def get_config(self, timeout: float = 3.0) -> list[StripInfo]:
        self._cfg_event.clear()
        self.config_line = None
        if not self.send_line("GET_CONFIG"):
            raise ConnectionError("control link not connected")
        if not self._cfg_event.wait(timeout):
            raise TimeoutError("no CONFIG reply")
        return parse_config(self.config_line or "")

    def close(self) -> None:
        with self._lock:
            s, self.sock = self.sock, None
        if s:
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            s.close()


# ---------------------------------------------------------------- live packets
def build_packet(ptype: int, flags: int, seq: int, brightness: int,
                 smoothing_units: int, blocks: list[tuple[int, bytes]]) -> bytes:
    """Live packet: 'R','M',ver,type,flags,seq,bri,smooth,nblocks, then
    per block: slot, n, n*(R,G,B)."""
    out = bytearray(b"RM")
    out += bytes((PROTO_VERSION, ptype & 0xFF, flags & 0xFF, seq & 0xFF,
                  max(0, min(100, int(brightness))),
                  max(0, min(255, int(smoothing_units))),
                  len(blocks)))
    for slot, rgb in blocks:
        n = len(rgb) // 3
        if not (0 <= slot < MAX_SLOTS) or not (1 <= n <= 255):
            raise ValueError(f"bad block slot={slot} n={n}")
        out += bytes((slot, n))
        out += rgb[: n * 3]
    if len(out) > MAX_PACKET:
        raise ValueError(f"packet too large ({len(out)} bytes)")
    return bytes(out)


def fit_zone_counts(counts: list[int], budget: int = MAX_PACKET) -> list[int]:
    """Scale zone counts down so the packet stays under the size budget."""
    counts = [max(1, min(255, int(c))) for c in counts]
    avail = budget - HEADER_LEN - 2 * len(counts)
    total = sum(counts)
    if total * 3 <= avail or total == 0:
        return counts
    scale = (avail // 3) / total
    return [max(1, int(c * scale)) for c in counts]


class LiveSender:
    """UDP sender for live packets. Handles seq numbering and the START burst."""

    def __init__(self, ip: str, port: int = UDP_PORT):
        self.addr = (ip, port)
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.seq = 0
        self.burst_left = 0
        self.packets = 0
        self.bytes = 0
        self.errors = 0

    def start_burst(self, n: int = START_BURST) -> None:
        self.burst_left = n

    def send(self, ptype: int, blocks: list[tuple[int, bytes]],
             brightness: int, smoothing_units: int) -> bool:
        flags = 0
        if self.burst_left > 0:
            flags |= FLAG_START
            self.burst_left -= 1
        pkt = build_packet(ptype, flags, self.seq, brightness, smoothing_units, blocks)
        self.seq = (self.seq + 1) & 0xFF
        try:
            self.sock.sendto(pkt, self.addr)
        except OSError:
            self.errors += 1
            return False
        self.packets += 1
        self.bytes += len(pkt)
        return True

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


# ---------------------------------------------------------------- engine base
@dataclass
class EngineStats:
    fps: float = 0.0             # packets per second actually sent
    capture_fps: float = 0.0     # new frames per second (screen mode)
    packets: int = 0
    backend: str = ""
    error: str = ""
    preview: dict = field(default_factory=dict)   # slot -> bytes (RGB)
    dominant: str = ""                            # dominant mode: the colour it picked, e.g. "red 72% (locked)"


class LiveEngine(threading.Thread):
    """Base class for a live mode streaming packets of one type to the light.

    Subclasses implement setup(), step() -> blocks|None, teardown().
    step() returning None means "nothing new"; the base resends the last
    blocks every KEEPALIVE seconds so the light does not time out (2 s).
    """
    PTYPE = 0
    KEEPALIVE = 0.1

    def __init__(self, ip: str, settings, on_stopped=None):
        super().__init__(daemon=True)
        self.ip = ip
        self.settings = settings          # object with .brightness, .smoothing_ms, .fps
        self.on_stopped = on_stopped
        self.sender = LiveSender(ip)
        self._stop_evt = threading.Event()
        self.stats = EngineStats()
        self._lock = threading.Lock()

    # -- to override
    def setup(self) -> None: ...
    def smoothing_units(self) -> int:
        """Smoothing byte of the packets (units of 2 ms)."""
        return int(self.settings.smoothing_ms) // 2

    def step(self): return None
    def teardown(self) -> None: ...

    def stop(self) -> None:
        self._stop_evt.set()

    @property
    def stopping(self) -> bool:
        return self._stop_evt.is_set()

    def snapshot(self) -> EngineStats:
        with self._lock:
            s = self.stats
            return EngineStats(s.fps, s.capture_fps, s.packets, s.backend, s.error, dict(s.preview), s.dominant)

    def run(self) -> None:
        try:
            self.setup()
        except Exception as e:  # capture could not start
            with self._lock:
                self.stats.error = f"{type(e).__name__}: {e}"
            self.sender.close()
            if self.on_stopped:
                self.on_stopped(self)
            return
        self.sender.start_burst()
        last_blocks = None
        last_send = 0.0
        win_start = time.perf_counter()
        win_pk = win_frames = 0
        next_t = time.perf_counter()
        try:
            while not self._stop_evt.is_set():
                period = 1.0 / max(5, min(240, int(getattr(self.settings, "fps", 60))))
                now = time.perf_counter()
                blocks = None
                try:
                    blocks = self.step()
                except Exception as e:
                    with self._lock:
                        self.stats.error = f"{type(e).__name__}: {e}"
                    time.sleep(0.2)
                now = time.perf_counter()
                if blocks is not None:
                    win_frames += 1
                    last_blocks = blocks
                if last_blocks and (blocks is not None or now - last_send >= self.KEEPALIVE):
                    if self.sender.send(self.PTYPE, last_blocks,
                                        self.settings.brightness,
                                        self.smoothing_units()):
                        win_pk += 1
                    last_send = now
                    if blocks is not None:
                        with self._lock:
                            self.stats.preview = {s: b for s, b in last_blocks}
                if now - win_start >= 1.0:
                    dt = now - win_start
                    with self._lock:
                        self.stats.fps = win_pk / dt
                        self.stats.capture_fps = win_frames / dt
                        self.stats.packets = self.sender.packets
                    win_start, win_pk, win_frames = now, 0, 0
                next_t += period
                delay = next_t - time.perf_counter()
                if delay > 0:
                    # time.sleep uses a high-resolution timer on Windows (3.11+);
                    # Event.wait would round to the 15.6 ms system tick.
                    time.sleep(delay)
                else:
                    next_t = time.perf_counter()   # running late: don't try to catch up
        finally:
            try:
                self.teardown()
            finally:
                self.sender.close()
                if self.on_stopped:
                    self.on_stopped(self)
