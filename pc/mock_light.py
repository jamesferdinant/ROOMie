"""Fake ROOMie light for testing roomie_sync.py without hardware.

UDP 4210: answers RMDISC with RMHERE, validates live packets, logs fps.
TCP 4211: sends STATE/CONFIG/WIFI on connect, answers GET_CONFIG, logs LIVE_STOP.

    python mock_light.py                 # 127.0.0.1, runs until Ctrl+C
    python mock_light.py --duration 8 --report result.json
"""
from __future__ import annotations

import argparse
import json
import socket
import threading
import time

CONFIG = ("CONFIG|LEN=40,40,40,40,0,0,0,0|REV=0,0,0,0,0,0,0,0|MAX=150|PIN=25,26,27,32,0,0,0,0"
          "|ZONE=B,B,D,D,-,-,-,-|COL=-,-,-,-,-,-,-,-|BRI=100,100,100,100,100,100,100,100")
LENS = [40, 40, 40, 40, 0, 0, 0, 0]


class Stats:
    def __init__(self):
        self.lock = threading.Lock()
        self.packets = self.bad = self.start_flagged = self.seq_gaps = 0
        self.first_t = self.last_t = None
        self.last_seq = None
        self.first_flags: list[int] = []
        self.errors: list[str] = []
        self.blocks_seen: dict[int, int] = {}
        self.sizes: list[int] = []
        self.bri = self.smooth = None
        self.tcp_lines: list[str] = []
        self.disc_replies = 0
        self.sample_colors = {}


def validate(pkt: bytes, lens=LENS) -> tuple[dict | None, str | None]:
    if len(pkt) < 9:
        return None, f"too short ({len(pkt)})"
    if len(pkt) > 1400:
        return None, f"too long ({len(pkt)})"
    if pkt[0:2] != b"RM":
        return None, "bad magic"
    if pkt[2] != 1:
        return None, f"bad version {pkt[2]}"
    if pkt[3] != 1:
        return None, f"unexpected type {pkt[3]}"
    flags, seq, bri, smooth, nb = pkt[4], pkt[5], pkt[6], pkt[7], pkt[8]
    if bri > 100:
        return None, f"brightness {bri} > 100"
    i = 9
    blocks = {}
    for _ in range(nb):
        if i + 2 > len(pkt):
            return None, "truncated block header"
        slot, n = pkt[i], pkt[i + 1]
        i += 2
        if slot > 7:
            return None, f"slot {slot} > 7"
        if n < 1:
            return None, "n == 0"
        if lens[slot] == 0:
            return None, f"slot {slot} is empty on this light"
        if i + 3 * n > len(pkt):
            return None, "truncated colours"
        blocks[slot] = pkt[i:i + 3 * n]
        i += 3 * n
    if i != len(pkt):
        return None, f"{len(pkt) - i} trailing bytes"
    return dict(flags=flags, seq=seq, bri=bri, smooth=smooth, blocks=blocks), None


def udp_server(host, st: Stats, stop: threading.Event, verbose: bool):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.bind((host, 4210))
    s.settimeout(0.2)
    win_t, win_n = time.perf_counter(), 0
    while not stop.is_set():
        try:
            data, addr = s.recvfrom(2048)
        except socket.timeout:
            continue
        except OSError:
            continue
        now = time.perf_counter()
        if data == b"RMDISC":
            s.sendto(b"RMHERE|roomie|5.0.0|11|4211", addr)
            with st.lock:
                st.disc_replies += 1
            print(f"[udp] RMDISC from {addr[0]}:{addr[1]} -> RMHERE")
            continue
        p, err = validate(data)
        with st.lock:
            if err:
                st.bad += 1
                if len(st.errors) < 20:
                    st.errors.append(err)
                print("[udp] BAD packet:", err)
                continue
            st.packets += 1
            st.first_t = st.first_t or now
            st.last_t = now
            if len(st.first_flags) < 15:
                st.first_flags.append(p["flags"])
            if p["flags"] & 1:
                st.start_flagged += 1
            if st.last_seq is not None and p["seq"] != (st.last_seq + 1) & 0xFF:
                st.seq_gaps += 1
            st.last_seq = p["seq"]
            st.bri, st.smooth = p["bri"], p["smooth"]
            for slot, rgb in p["blocks"].items():
                st.blocks_seen[slot] = len(rgb) // 3
                st.sample_colors[slot] = rgb[:9].hex()
            st.sizes.append(len(data))
        win_n += 1
        if now - win_t >= 1.0:
            blocks = ", ".join(f"slot{k}:{v}" for k, v in sorted(st.blocks_seen.items()))
            print(f"[udp] {win_n / (now - win_t):5.1f} pkt/s  size {len(data)}B  bri {p['bri']} "
                  f"smooth {p['smooth'] * 2}ms  blocks [{blocks}]  seq {p['seq']}", flush=True)
            win_t, win_n = now, 0
    s.close()


def tcp_server(host, st: Stats, stop: threading.Event):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((host, 4211))
    srv.listen(4)
    srv.settimeout(0.2)
    while not stop.is_set():
        try:
            c, addr = srv.accept()
        except socket.timeout:
            continue
        print(f"[tcp] client {addr[0]}:{addr[1]}")
        threading.Thread(target=tcp_client, args=(c, st, stop), daemon=True).start()
    srv.close()


def tcp_client(c: socket.socket, st: Stats, stop: threading.Event):
    def send(line):
        c.sendall((line + "\n").encode())
    try:
        send("STATE|ON=1|MODE=solid|BRI=80|LIVE=off")
        send(CONFIG)
        send("WIFI|SSID=mock|IP=127.0.0.1|RSSI=-50")
        c.settimeout(0.2)
        buf = b""
        live_sent = False
        while not stop.is_set():
            try:
                chunk = c.recv(1024)
            except socket.timeout:
                with st.lock:
                    streaming = st.packets > 0
                if streaming and not live_sent:   # like the real light: report live state
                    send("STATE|ON=1|MODE=solid|BRI=80|LIVE=screen")
                    live_sent = True
                continue
            if not chunk:
                break
            buf += chunk
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                line = line.decode().strip()
                print(f"[tcp] <- {line}")
                with st.lock:
                    st.tcp_lines.append(line)
                if line == "GET_CONFIG":
                    send(CONFIG)
                elif line == "LIVE_STOP":
                    send("STATE|ON=1|MODE=solid|BRI=80|LIVE=off")
    except OSError:
        pass
    finally:
        c.close()
        print("[tcp] client closed")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--duration", type=float, default=0)
    ap.add_argument("--report")
    ap.add_argument("--verbose", action="store_true")
    a = ap.parse_args()
    st, stop = Stats(), threading.Event()
    threads = [threading.Thread(target=udp_server, args=(a.host, st, stop, a.verbose), daemon=True),
               threading.Thread(target=tcp_server, args=(a.host, st, stop), daemon=True)]
    for t in threads:
        t.start()
    print(f"mock ROOMie light on {a.host} (UDP 4210, TCP 4211)")
    t0 = time.time()
    try:
        while not a.duration or time.time() - t0 < a.duration:
            time.sleep(0.2)
    except KeyboardInterrupt:
        pass
    stop.set()
    for t in threads:
        t.join(1)
    with st.lock:
        span = (st.last_t - st.first_t) if st.first_t and st.last_t else 0
        rep = dict(packets=st.packets, bad=st.bad, errors=st.errors,
                   avg_fps=round((st.packets - 1) / span, 1) if span > 0 else 0,
                   start_flagged=st.start_flagged, first_flags=st.first_flags,
                   seq_gaps=st.seq_gaps, blocks=st.blocks_seen, brightness=st.bri,
                   smoothing_units=st.smooth,
                   max_size=max(st.sizes) if st.sizes else 0, disc_replies=st.disc_replies,
                   tcp_lines=st.tcp_lines, sample_colors=st.sample_colors)
    print(json.dumps(rep, indent=2))
    if a.report:
        with open(a.report, "w") as f:
            json.dump(rep, f, indent=2)


if __name__ == "__main__":
    main()
