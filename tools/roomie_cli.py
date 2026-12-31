"""ROOMie command line: talk to the light over Bluetooth or Wi-Fi, flash firmware.

  python roomie_cli.py cmd "GET_INFO" "STATUS"        # Bluetooth (default)
  python roomie_cli.py --wifi 192.168.0.50 cmd PING   # Wi-Fi (TCP 4211)
  python roomie_cli.py ota firmware.bin               # firmware update over Bluetooth
  python roomie_cli.py find                           # who is on the home network (UDP 4210)
  python roomie_cli.py wifi                           # hand the PC's Wi-Fi to the light (see --help)
"""
import argparse
import binascii
import socket
import sys
import time

BT_ADDR = "00:00:00:00:00:00"  # Set your own paired lighting controller address.
TCP_PORT = 4211
UDP_PORT = 4210


class Link:
    def __init__(self, wifi=None, timeout=8.0):
        if wifi:
            self.s = socket.create_connection((wifi, TCP_PORT), timeout=timeout)
        else:
            self.s = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM)
            self.s.settimeout(timeout)
            self.s.connect((BT_ADDR, 1))
        self.buf = b""

    def send(self, line):
        self.s.sendall(line.encode() + b"\n")

    def line(self, timeout=5.0):
        end = time.time() + timeout
        while b"\n" not in self.buf:
            left = end - time.time()
            if left <= 0:
                return None
            self.s.settimeout(left)
            try:
                d = self.s.recv(4096)
            except socket.timeout:
                return None
            if not d:
                raise ConnectionError("closed")
            self.buf += d
        l, self.buf = self.buf.split(b"\n", 1)
        return l.decode(errors="replace").strip()

    def drain(self, secs=1.0, show=True):
        end = time.time() + secs
        while time.time() < end:
            l = self.line(end - time.time())
            if l is None:
                break
            if show and not l.startswith("FRAME|"):
                print("<", l)

    def wait(self, prefix, timeout=10.0, show=True):
        end = time.time() + timeout
        while time.time() < end:
            l = self.line(end - time.time())
            if l is None:
                break
            if show and not l.startswith(("FRAME|", "OTA|PROG")):
                print("<", l)
            if l.startswith(prefix) or l.startswith("OTA|ERROR") or l.startswith("ERROR|"):
                return l
        return None


def cmd(args):
    k = Link(args.wifi)
    k.drain(1.0)
    for c in args.commands:
        print(">", c)
        k.send(c)
        k.drain(args.wait)


def ota(args):
    data = open(args.bin, "rb").read()
    crc = binascii.crc32(data) & 0xFFFFFFFF
    k = Link(args.wifi)
    k.drain(1.0, show=False)
    print(f"Sending {len(data)} bytes, crc {crc:08X}")
    k.send(f"OTA_BEGIN {len(data)} {crc:08X}")
    r = k.wait("OTA|READY", 10)
    if not r or not r.startswith("OTA|READY"):
        sys.exit(f"no READY: {r}")
    block = int(r.split("|")[2])
    t0 = time.time()
    sent = 0
    while sent < len(data):
        part = data[sent:sent + block]
        k.s.sendall(part)
        sent += len(part)
        while True:
            l = k.line(15)
            if l is None:
                sys.exit("timeout waiting for PROG")
            if l.startswith("OTA|ERROR"):
                sys.exit(l)
            if l.startswith("OTA|PROG|") and int(l.split("|")[2]) >= sent:
                break
        pct = sent * 100 // len(data)
        print(f"\r{pct:3d}%  {sent // 1024} KB  {sent / 1024 / (time.time() - t0):.1f} KB/s", end="", flush=True)
    print()
    print(k.wait("OTA|OK", 30))


def find(args):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    s.settimeout(0.5)
    for _ in range(3):
        s.sendto(b"RMDISC", ("255.255.255.255", UDP_PORT))
        try:
            while True:
                d, a = s.recvfrom(256)
                print(a[0], d.decode())
                return
        except socket.timeout:
            pass
    print("nothing answered")


def wifi(args):
    ssid = args.ssid.encode().hex().upper()
    pw = args.password.encode().hex().upper() if args.password else ""
    k = Link(args.wifi)
    k.drain(1.0, show=False)
    k.send(f"WIFI_SET {ssid} {pw}".strip())
    print(k.wait("ACK|WIFI_SET", 5, show=False))
    end = time.time() + 30
    while time.time() < end:
        l = k.line(end - time.time())
        if l and l.startswith("WIFI|"):
            print("<", l)
            if l.split("|")[1] in ("CONNECTED", "BAD_PASSWORD", "NOT_FOUND"):
                return


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--wifi", help="IP of the light: use Wi-Fi instead of Bluetooth")
    sub = p.add_subparsers(dest="what", required=True)
    c = sub.add_parser("cmd")
    c.add_argument("commands", nargs="+")
    c.add_argument("--wait", type=float, default=0.8)
    c.set_defaults(fn=cmd)
    o = sub.add_parser("ota")
    o.add_argument("bin")
    o.set_defaults(fn=ota)
    f = sub.add_parser("find")
    f.set_defaults(fn=find)
    w = sub.add_parser("wifi")
    w.add_argument("ssid")
    w.add_argument("password", nargs="?")
    w.set_defaults(fn=wifi)
    a = p.parse_args()
    a.fn(a)


if __name__ == "__main__":
    main()
