"""Screen mode: capture backends, edge sampling and the ScreenEngine.

Capture preference: dxcam (DXGI desktop duplication) -> dxcam WinRT
(Windows.Graphics.Capture) -> GDI StretchBlt (ctypes, built in) -> mss.
Every backend returns a small RGB uint8 frame (~320 px wide) or None when
the screen has not changed.
"""
from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import os
import time
from dataclasses import dataclass

import numpy as np

from roomie_proto import LiveEngine, TYPE_SCREEN, fit_zone_counts
from roomie_layout import Layout, LayoutSampler

# Windows.Graphics.Capture (dxcam-winrt): keep the screen-capture indicator enabled,
# and no mouse pointer in the picture (it would tint the LEDs it passes)
os.environ.setdefault("DXCAM_WINRT_BORDER_REQUIRED", "1")
os.environ.setdefault("DXCAM_WINRT_CURSOR_CAPTURE", "0")

TARGET_W = 320          # downscaled frame width used for sampling
EDGES = ("off", "top", "bottom", "left", "right", "layout")   # layout: the LED positions drawn in the layout editor

user32 = ctypes.windll.user32
gdi32 = ctypes.windll.gdi32


def set_dpi_aware() -> None:
    """Work in physical pixels (call once, before any window is created)."""
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
    except Exception:
        try:
            user32.SetProcessDPIAware()
        except Exception:
            pass


# ---------------------------------------------------------------- monitors
@dataclass
class Monitor:
    index: int
    left: int
    top: int
    width: int
    height: int
    primary: bool
    device: str

    def label(self) -> str:
        return f"{self.index + 1}: {self.width}x{self.height}" + ("  (primary)" if self.primary else "")


class MONITORINFOEXW(ctypes.Structure):
    _fields_ = [("cbSize", wt.DWORD), ("rcMonitor", wt.RECT), ("rcWork", wt.RECT),
                ("dwFlags", wt.DWORD), ("szDevice", wt.WCHAR * 32)]


def list_monitors() -> list[Monitor]:
    mons: list[Monitor] = []
    proc = ctypes.WINFUNCTYPE(ctypes.c_int, wt.HMONITOR, wt.HDC, ctypes.POINTER(wt.RECT), wt.LPARAM)

    def cb(hmon, hdc, rect, lparam):
        info = MONITORINFOEXW()
        info.cbSize = ctypes.sizeof(MONITORINFOEXW)
        if user32.GetMonitorInfoW(hmon, ctypes.byref(info)):
            r = info.rcMonitor
            mons.append(Monitor(0, r.left, r.top, r.right - r.left, r.bottom - r.top,
                                bool(info.dwFlags & 1), info.szDevice))
        return 1

    user32.EnumDisplayMonitors(None, None, proc(cb), 0)
    mons.sort(key=lambda m: (not m.primary, m.left, m.top))   # primary first
    for i, m in enumerate(mons):
        m.index = i
    return mons


# ---------------------------------------------------------------- capture backends
class Capture:
    name = "?"

    def grab(self) -> np.ndarray | None:
        raise NotImplementedError

    def close(self) -> None:
        pass


class DxcamCapture(Capture):
    def __init__(self, mon: Monitor, backend: str = "dxgi"):
        import dxcam
        self.name = "dxcam" if backend == "dxgi" else "dxcam-winrt"
        dev, out = 0, 0
        try:  # match our monitor to dxcam's (device, output) by device name
            factory = dxcam.__dict__["__factory"]
            for di, outs in enumerate(factory.outputs):
                for oi, o in enumerate(outs):
                    if o.devicename.rstrip("\x00") == mon.device:
                        dev, out = di, oi
        except Exception:
            out = mon.index
        self.cam = dxcam.create(device_idx=dev, output_idx=out, output_color="BGRA",
                                backend=backend, max_buffer_len=2)
        self.step = None

    def grab(self):
        f = self.cam.grab(copy=False)
        if f is None:
            return None
        if self.step is None:
            self.step = max(1, f.shape[1] // TARGET_W)
        s = self.step
        return np.ascontiguousarray(f[::s, ::s, 2::-1])   # BGRA -> RGB, downscaled

    def close(self):
        try:
            self.cam.release()
        except Exception:
            pass
        self.cam = None


class BITMAPINFOHEADER(ctypes.Structure):
    _fields_ = [("biSize", wt.DWORD), ("biWidth", wt.LONG), ("biHeight", wt.LONG),
                ("biPlanes", wt.WORD), ("biBitCount", wt.WORD), ("biCompression", wt.DWORD),
                ("biSizeImage", wt.DWORD), ("biXPelsPerMeter", wt.LONG),
                ("biYPelsPerMeter", wt.LONG), ("biClrUsed", wt.DWORD), ("biClrImportant", wt.DWORD)]


class GdiCapture(Capture):
    """GDI StretchBlt straight into a small DIB: the GPU/GDI does the downscale."""
    name = "gdi"

    def __init__(self, mon: Monitor):
        user32.GetDC.restype = wt.HDC
        gdi32.CreateCompatibleDC.restype = wt.HDC
        gdi32.CreateCompatibleDC.argtypes = [wt.HDC]
        gdi32.CreateDIBSection.restype = wt.HBITMAP
        gdi32.CreateDIBSection.argtypes = [wt.HDC, ctypes.c_void_p, wt.UINT,
                                           ctypes.POINTER(ctypes.c_void_p), wt.HANDLE, wt.DWORD]
        gdi32.SelectObject.argtypes = [wt.HDC, wt.HGDIOBJ]
        gdi32.SelectObject.restype = wt.HGDIOBJ
        gdi32.StretchBlt.argtypes = [wt.HDC, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
                                     wt.HDC, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
                                     wt.DWORD]
        gdi32.SetStretchBltMode.argtypes = [wt.HDC, ctypes.c_int]
        gdi32.DeleteObject.argtypes = [wt.HGDIOBJ]
        gdi32.DeleteDC.argtypes = [wt.HDC]
        user32.ReleaseDC.argtypes = [wt.HWND, wt.HDC]
        self.mon = mon
        self.w = min(TARGET_W, mon.width)
        self.h = max(1, round(self.w * mon.height / mon.width))
        self.sdc = user32.GetDC(None)
        self.mdc = gdi32.CreateCompatibleDC(self.sdc)
        bih = BITMAPINFOHEADER(ctypes.sizeof(BITMAPINFOHEADER), self.w, -self.h, 1, 32, 0, 0, 0, 0, 0, 0)
        self.bits = ctypes.c_void_p()
        self.hbm = gdi32.CreateDIBSection(self.mdc, ctypes.byref(bih), 0, ctypes.byref(self.bits), None, 0)
        if not self.hbm:
            raise OSError("CreateDIBSection failed")
        self.old = gdi32.SelectObject(self.mdc, self.hbm)
        gdi32.SetStretchBltMode(self.mdc, 3)   # COLORONCOLOR: fast; averaging done later
        self.view = np.ctypeslib.as_array(ctypes.cast(self.bits, ctypes.POINTER(ctypes.c_uint8)),
                                          (self.h, self.w, 4))

    def grab(self):
        m = self.mon
        if not gdi32.StretchBlt(self.mdc, 0, 0, self.w, self.h, self.sdc,
                                m.left, m.top, m.width, m.height, 0x00CC0020):  # SRCCOPY
            raise OSError("StretchBlt failed")
        return self.view[:, :, 2::-1].copy()

    def close(self):
        try:
            gdi32.SelectObject(self.mdc, self.old)
            gdi32.DeleteObject(self.hbm)
            gdi32.DeleteDC(self.mdc)
            user32.ReleaseDC(None, self.sdc)
        except Exception:
            pass


class MssCapture(Capture):
    name = "mss"

    def __init__(self, mon: Monitor):
        import mss
        self.sct = (getattr(mss, "MSS", None) or mss.mss)()
        self.region = {"left": mon.left, "top": mon.top, "width": mon.width, "height": mon.height}
        self.step = max(1, mon.width // TARGET_W)

    def grab(self):
        img = self.sct.grab(self.region)
        a = np.frombuffer(img.raw, np.uint8).reshape(img.height, img.width, 4)
        s = self.step
        return np.ascontiguousarray(a[::s, ::s, 2::-1])

    def close(self):
        try:
            self.sct.close()
        except Exception:
            pass


BACKENDS = ("auto", "dxcam", "dxcam-winrt", "gdi", "mss")


def open_capture(pref: str = "auto", monitor: int = 0, log=print) -> Capture:
    mons = list_monitors()
    if not mons:
        raise RuntimeError("no monitors found")
    mon = mons[monitor] if 0 <= monitor < len(mons) else mons[0]
    order = {"auto": ["dxcam", "dxcam-winrt", "gdi", "mss"]}.get(pref, [pref])
    errors = []
    for name in order:
        try:
            if name == "dxcam":
                cap = DxcamCapture(mon, "dxgi")
            elif name == "dxcam-winrt":
                cap = DxcamCapture(mon, "winrt")
            elif name == "gdi":
                cap = GdiCapture(mon)
            elif name == "mss":
                cap = MssCapture(mon)
            else:
                raise ValueError(f"unknown backend {name}")
            # Probe: a backend that raises here is unusable on this machine.
            for _ in range(20):
                if cap.grab() is not None:
                    break
                time.sleep(0.01)
            return cap
        except Exception as e:
            errors.append(f"{name}: {type(e).__name__}: {str(e)[:80]}")
            try:
                cap.close()  # type: ignore[possibly-undefined]
            except Exception:
                pass
            cap = None
    raise RuntimeError("no capture backend works -> " + "; ".join(errors))


# ---------------------------------------------------------------- sampling
@dataclass
class StripMap:
    slot: int
    edge: str = "off"       # off/top/bottom/left/right/layout
    reverse: bool = False   # normal: top/bottom left->right, left/right top->bottom
    zones: int = 24


def _segment_means(line: np.ndarray, n: int) -> np.ndarray:
    """Average a (L,3) line of colours into n equal segments -> (n,3)."""
    L = line.shape[0]
    cs = np.vstack((np.zeros((1, 3), np.float32), np.cumsum(line, axis=0, dtype=np.float32)))
    b = np.linspace(0, L, n + 1).astype(np.int64)
    lo = np.minimum(b[:-1], L - 1)
    hi = np.clip(np.maximum(b[1:], lo + 1), 1, L)
    return (cs[hi] - cs[lo]) / (hi - lo)[:, None]


class EdgeSampler:
    def __init__(self):
        self.crop = None            # (y0, y1, x0, x1) content rect after black-bar removal
        self._cand = None
        self._cand_hits = 0
        self._frame_no = 0
        self.layout_sampler = LayoutSampler()

    def _detect_bars(self, f: np.ndarray):
        h, w = f.shape[:2]
        mx = f.max(axis=2)
        rows = mx.mean(axis=1)
        cols = mx.mean(axis=0)
        thr = 14.0
        if rows.max() < thr:          # fully dark frame: keep the old crop
            return self.crop or (0, h, 0, w)
        lim_y, lim_x = int(h * 0.3), int(w * 0.3)
        y0 = 0
        while y0 < lim_y and rows[y0] < thr:
            y0 += 1
        y1 = h
        while y1 > h - lim_y and rows[y1 - 1] < thr:
            y1 -= 1
        x0 = 0
        while x0 < lim_x and cols[x0] < thr:
            x0 += 1
        x1 = w
        while x1 > w - lim_x and cols[x1 - 1] < thr:
            x1 -= 1
        # ignore tiny bars (1-2 px of noise)
        if y0 <= 2: y0 = 0
        if h - y1 <= 2: y1 = h
        if x0 <= 2: x0 = 0
        if w - x1 <= 2: x1 = w
        return (y0, y1, x0, x1)

    def sample(self, f: np.ndarray, maps: list[StripMap], depth: float, letterbox: bool,
               saturation: float, gamma: float, layout: Layout | None = None) -> list[tuple[int, bytes]]:
        h, w = f.shape[:2]
        if letterbox:
            self._frame_no += 1
            if self.crop is None or self._frame_no % 6 == 0:
                cand = self._detect_bars(f)
                if cand == self._cand:
                    self._cand_hits += 1
                else:
                    self._cand, self._cand_hits = cand, 1
                if self.crop is None or self._cand_hits >= 3:   # must be stable ~0.3 s
                    self.crop = cand
            y0, y1, x0, x1 = self.crop
            if y1 - y0 < 8 or x1 - x0 < 8:
                y0, y1, x0, x1 = 0, h, 0, w
        else:
            y0, y1, x0, x1 = 0, h, 0, w
        ch, cw = y1 - y0, x1 - x0
        dy = max(1, int(round(ch * depth)))
        dx = max(1, int(round(cw * depth)))
        active = [m for m in maps if m.edge in EDGES[1:] and m.zones > 0
                  and (m.edge != "layout" or (layout is not None and layout.has(m.slot)))]
        counts = fit_zone_counts([m.zones for m in active])
        cache: dict[str, np.ndarray] = {}
        out = []
        placed = [(m, n) for m, n in zip(active, counts) if m.edge == "layout"]
        if placed:
            cols = self.layout_sampler.sample(f[y0:y1, x0:x1], layout, [(m.slot, n) for m, n in placed], depth)
            for (m, _), c in zip(placed, cols):
                out.append((m.slot, adjust(c, saturation, gamma)))
        for m, n in zip(active, counts):
            if m.edge == "layout":
                continue
            line = cache.get(m.edge)
            if line is None:
                if m.edge == "top":
                    band = f[y0:y0 + dy, x0:x1]
                    line = band.mean(axis=0, dtype=np.float32)
                elif m.edge == "bottom":
                    band = f[y1 - dy:y1, x0:x1]
                    line = band.mean(axis=0, dtype=np.float32)
                elif m.edge == "left":
                    band = f[y0:y1, x0:x0 + dx]
                    line = band.mean(axis=1, dtype=np.float32)
                else:
                    band = f[y0:y1, x1 - dx:x1]
                    line = band.mean(axis=1, dtype=np.float32)
                cache[m.edge] = line
            seg = _segment_means(line, n) / 255.0
            if m.reverse:
                seg = seg[::-1]
            out.append((m.slot, adjust(seg, saturation, gamma)))
        return out


_LUMA = np.array([0.299, 0.587, 0.114], np.float32)


def adjust(c: np.ndarray, saturation: float, gamma: float) -> bytes:
    """c: (n,3) float 0..1 -> saturation boost + gamma -> RGB bytes."""
    if saturation != 1.0:
        l = (c @ _LUMA)[:, None]
        c = l + (c - l) * saturation
    c = np.clip(c, 0.0, 1.0)
    if gamma != 1.0:
        c = c ** gamma
    return (c * 255.0 + 0.5).astype(np.uint8).tobytes()


# ---------------------------------------------------------------- dominant colour
class DominantSampler:
    """The whole screen -> one colour: the colour that covers most of it.

    Every pixel is sorted into one of 12 hue families (red, orange, yellow, ... 30 degrees each),
    or "neutral" (grey / white) or "dark". A family counts its two neighbours too, so a red tint
    (red with some orange / pink in it) counts as red. Shares are of the pixels that are
    not dark. When the winning family covers at least `lock` (0.6 = 60 %) of the screen, the strips
    show that colour pure and fully saturated ("mostly red -> red"); below that they show the
    family's real average colour. A new family must win by a clear margin before the colour changes,
    so busy scenes do not flicker.
    """
    BINS = 12
    DARK_V = 0.12          # darker than this: "dark"
    NEUTRAL_S = 0.22       # less saturated than this: grey / white
    SWITCH_MARGIN = 0.08   # a new family must lead the current one by this share

    def __init__(self):
        self.current = None            # family index, "neutral" or "dark"
        self.last = np.array([1.0, 1.0, 1.0], np.float32)
        self.share = 0.0
        self.label = "-"

    def pick(self, f: np.ndarray, lock: float, saturation: float, gamma: float) -> bytes:
        h, w = f.shape[:2]
        step = max(1, int(min(h, w) // 48))
        p = f[::step, ::step].reshape(-1, 3).astype(np.float32) / 255.0
        mx = p.max(axis=1)
        mn = p.min(axis=1)
        sat = np.where(mx > 0, (mx - mn) / np.maximum(mx, 1e-6), 0.0)
        dark = mx < self.DARK_V
        lit = ~dark
        n_lit = int(lit.sum())
        if n_lit < 0.08 * len(p):                      # a (nearly) black screen: a glow of the last colour
            self.current, self.share, self.label = "dark", 1.0, "dark"
            return _bytes(self.last * 0.15, gamma)

        chroma = lit & (sat >= self.NEUTRAL_S)
        hue = _hue(p)                                  # 0..1
        fam = (np.floor(((hue + 0.5 / self.BINS) % 1.0) * self.BINS)).astype(np.int64) % self.BINS
        counts = np.bincount(fam[chroma], minlength=self.BINS).astype(np.float32)
        tinted = counts + np.roll(counts, 1) + np.roll(counts, -1)   # a tint counts as the colour
        shares = {i: tinted[i] / n_lit for i in range(self.BINS)}
        exact = {i: counts[i] / n_lit for i in range(self.BINS)}   # breaks ties between neighbours
        shares["neutral"] = float((lit & ~chroma).sum()) / n_lit

        best = max(shares, key=lambda k: (round(shares[k], 3), exact.get(k, 0.0)))
        if self.current in shares and self.current != best and shares[best] < shares[self.current] + self.SWITCH_MARGIN:
            best = self.current                        # not a clear win: keep the colour
        self.current = best
        self.share = float(shares[best])

        if best == "neutral":
            sel = lit & ~chroma
            c = p[sel].mean(axis=0)
            c = c / max(float(c.max()), 1e-6)          # white at full strength, keeps a warm / cold tint
            self.label = f"white {self.share * 100:.0f}%"
        else:
            sel = chroma & (np.abs(((fam - best + self.BINS // 2) % self.BINS) - self.BINS // 2) <= 1)
            c = p[sel].mean(axis=0) if sel.any() else self.last
            if self.share >= lock:                     # it fills the screen: that colour, pure
                c = _pure(c)
                self.label = f"{FAMILY_NAMES[best]} {self.share * 100:.0f}% (locked)"
            else:
                c = c / max(float(c.max()), 1e-6)
                lum = float(c @ _LUMA)
                c = np.clip(lum + (c - lum) * saturation, 0.0, 1.0)
                self.label = f"{FAMILY_NAMES[best]} {self.share * 100:.0f}%"
        self.last = np.asarray(c, np.float32)
        return _bytes(self.last, gamma)


FAMILY_NAMES = ["red", "orange", "yellow", "lime", "green", "teal",
                "cyan", "azure", "blue", "violet", "magenta", "pink"]


def _hue(p: np.ndarray) -> np.ndarray:
    """(n,3) 0..1 -> hue 0..1."""
    r, g, b = p[:, 0], p[:, 1], p[:, 2]
    mx = p.max(axis=1)
    d = mx - p.min(axis=1) + 1e-6
    h = np.where(mx == r, ((g - b) / d) % 6.0, np.where(mx == g, (b - r) / d + 2.0, (r - g) / d + 4.0))
    return (h / 6.0) % 1.0


def _pure(c: np.ndarray) -> np.ndarray:
    """The same hue, fully saturated and at full strength."""
    h = float(_hue(c[None, :])[0]) * 6.0
    x = 1.0 - abs(h % 2.0 - 1.0)
    i = int(h) % 6
    return np.array([(1, x, 0), (x, 1, 0), (0, 1, x), (0, x, 1), (x, 0, 1), (1, 0, x)][i], np.float32)


def _bytes(c: np.ndarray, gamma: float) -> bytes:
    c = np.clip(np.asarray(c, np.float32), 0.0, 1.0)
    if gamma != 1.0:
        c = c ** gamma
    return (c * 255.0 + 0.5).astype(np.uint8).tobytes()


# ---------------------------------------------------------------- smart colour
AREAS = ("full", "center", "top", "bottom", "left", "right")


def crop_area(f: np.ndarray, area: str) -> np.ndarray:
    """The part of the screen the colour is taken from."""
    h, w = f.shape[:2]
    if area == "center":
        return f[h // 5: h - h // 5, w // 5: w - w // 5]
    if area == "top":
        return f[: h // 2]
    if area == "bottom":
        return f[h // 2:]
    if area == "left":
        return f[:, : w // 2]
    if area == "right":
        return f[:, w // 2:]
    return f


class SmartSampler:
    """The screen -> one colour for the whole room, steady on busy scenes, black on a black screen.

    Per frame:
      * every pixel votes for its hue family (24 x 15 degrees), weighted by saturation^2 x brightness,
        so vivid colours win over grey and dull ones; a family counts its neighbours, so a tint counts;
        grey / white pixels vote for "white" at a lower weight;
      * the votes are averaged over time (speed), except on a scene cut (the picture changes a lot),
        when the new votes take over at once;
      * the colour is the vote-weighted average of the winning family's pixels; when the family holds at
        least `lock` of the votes it is shown pure ("mostly red -> red");
      * the brightness follows the bright parts of the screen (85th percentile), so a black screen -> black
        and a dark scene with a bright explosion still lights up;
      * the output glides: slowly for small changes (no flicker), fast for big ones.
    """
    BINS = 24
    NEUTRAL_W = 0.30        # weight of a grey / white pixel against a fully vivid one
    CUT = 0.20              # mean colour change that counts as a scene cut

    def __init__(self):
        self.votes = None
        self.best = None                                         # the family on the strips now
        self.prev_mean = None
        self.out = np.zeros(3, np.float32)
        self.label = "-"

    def pick(self, f: np.ndarray, area: str, lock: float, speed: float,
             saturation: float, gamma: float) -> bytes:
        a = crop_area(f, area)
        h, w = a.shape[:2]
        step = max(1, int(min(h, w) // 40))
        p = a[::step, ::step].reshape(-1, 3).astype(np.float32) / 255.0
        mx = p.max(axis=1)
        mn = p.min(axis=1)
        sat = np.where(mx > 1e-6, (mx - mn) / np.maximum(mx, 1e-6), 0.0)

        # brightness of the scene: the bright parts, not the average (black bars and shadows do not dim it)
        level = float(np.percentile(mx, 85))
        level = float(np.clip((level - 0.04) / 0.5, 0.0, 1.0))
        level = level * level * (3 - 2 * level)                  # smooth knee, true black at the bottom

        # votes
        lit = mx > 0.06
        vivid = lit & (sat > 0.15)
        wv = np.where(vivid, sat * sat * mx, 0.0)
        hue = _hue(p)
        fam = (np.floor(((hue + 0.5 / self.BINS) % 1.0) * self.BINS)).astype(np.int64) % self.BINS
        votes = np.zeros(self.BINS + 1, np.float32)
        votes[: self.BINS] = np.bincount(fam, weights=wv, minlength=self.BINS)
        votes[self.BINS] = float(np.where(lit & ~vivid, mx, 0.0).sum()) * self.NEUTRAL_W

        # time: averaged, except on a scene cut
        mean = p.mean(axis=0)
        cut = self.prev_mean is None or float(np.abs(mean - self.prev_mean).max()) > self.CUT
        self.prev_mean = mean
        k = 0.12 + 0.6 * speed                                   # share of the new frame (speed 0..1)
        self.votes = votes if (cut or self.votes is None) else self.votes + (votes - self.votes) * k

        v = self.votes
        tinted = v[: self.BINS] + np.roll(v[: self.BINS], 1) + np.roll(v[: self.BINS], -1)
        total = float(v.sum()) + 1e-6
        best = int(np.argmax(tinted))
        # a busy scene must not flip the room between two colours: the family on the strips stays
        # until another one clearly leads (or the scene cuts)
        cur = self.best
        if not cut and cur is not None and cur != best and tinted[best] < tinted[cur] * 1.35:
            best = cur
        self.best = best
        if level <= 0.001:
            colour, self.label = np.zeros(3, np.float32), "black"
        elif v[self.BINS] > tinted[best]:                        # mostly grey / white
            sel = lit & ~vivid
            c = p[sel].mean(axis=0) if sel.any() else np.ones(3, np.float32)
            colour = c / max(float(c.max()), 1e-6)
            self.label = f"white {v[self.BINS] / total * 100:.0f}%"
        else:
            share = float(tinted[best]) / total
            near = np.abs(((fam - best + self.BINS // 2) % self.BINS) - self.BINS // 2) <= 1
            sel = vivid & near
            if sel.any():
                c = (p[sel] * wv[sel, None]).sum(axis=0) / max(float(wv[sel].sum()), 1e-6)
            else:
                c = self.out if self.out.max() > 0 else np.ones(3, np.float32)
            name = FAMILY_NAMES[int(float(_hue(c[None, :])[0]) * 12 + 0.5) % 12]
            if share >= lock:
                colour = _pure(c)
                self.label = f"{name} {share * 100:.0f}% (pure)"
            else:
                c = c / max(float(c.max()), 1e-6)
                lum = float(c @ _LUMA)
                colour = np.clip(lum + (c - lum) * saturation, 0.0, 1.0)
                self.label = f"{name} {share * 100:.0f}%"
        target = colour * level

        # glide at the chosen speed; a scene cut jumps at once
        g = 1.0 if cut else 0.10 + 0.45 * speed
        self.out = self.out + (target - self.out) * g
        return _bytes(self.out, gamma)


# ---------------------------------------------------------------- engine
class ScreenEngine(LiveEngine):
    """Captures the screen and streams edge colours as SCREEN packets.

    settings must provide: fps, brightness, smoothing_ms, saturation, gamma,
    depth, letterbox, backend, monitor, strip_maps (list[StripMap]),
    mode ("edges" or "dominant") and lock (share for a pure colour, dominant mode).
    """
    PTYPE = TYPE_SCREEN

    def setup(self):
        self.cap = open_capture(self.settings.backend, self.settings.monitor)
        self.sampler = EdgeSampler()
        self.dominant = DominantSampler()
        self.smart = SmartSampler()
        self.last_ok = time.perf_counter()
        with self._lock:
            self.stats.backend = self.cap.name

    def step(self):
        try:
            f = self.cap.grab()
        except Exception:
            # output lost (resolution change, UAC, exclusive fullscreen...): reopen
            self.cap.close()
            time.sleep(0.5)
            self.cap = open_capture(self.settings.backend, self.settings.monitor)
            with self._lock:
                self.stats.backend = self.cap.name
            return None
        if f is None:
            return None
        s = self.settings
        mode = getattr(s, "mode", "smart")
        if mode == "smart":
            rgb = self.smart.pick(f, getattr(s, "area", "full"), float(getattr(s, "lock", 0.6)),
                                  float(getattr(s, "speed", 0.5)), s.saturation, s.gamma)
            with self._lock:
                self.stats.dominant = self.smart.label
            return [(m.slot, rgb) for m in s.strip_maps if m.edge != "off"] or None
        if mode == "dominant":
            # one colour for every strip that is not switched off
            rgb = self.dominant.pick(f, float(getattr(s, "lock", 0.6)), s.saturation, s.gamma)
            with self._lock:
                self.stats.dominant = self.dominant.label
            return [(m.slot, rgb) for m in s.strip_maps if m.edge != "off"] or None
        blocks = self.sampler.sample(f, list(s.strip_maps), s.depth, s.letterbox,
                                     s.saturation, s.gamma, self._layout())
        return blocks or None

    def _layout(self) -> Layout:
        """settings.layout is a plain dict, replaced as a whole when the editor changes it."""
        d = getattr(self.settings, "layout", None) or {}
        if getattr(self, "_layout_src", None) is not d:
            self._layout_src = d
            self._layout_obj = Layout.from_dict(d)
        return self._layout_obj

    def smoothing_units(self) -> int:
        """Whole-room colour changes look calmer with a slower glide (at least 300 ms)."""
        ms = int(self.settings.smoothing_ms)
        if getattr(self.settings, "mode", "edges") == "dominant":
            ms = max(ms, 300)
        return ms // 2

    def teardown(self):
        cap = getattr(self, "cap", None)
        if cap:
            cap.close()
