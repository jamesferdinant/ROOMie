"""LED layout: where every LED sits around the monitor, and the screen colour each one shows.

Front view, centimetres, as seen from the chair: x runs along the desk from its left end,
z is the height above the floor. A strip is a path of points; points[0] is LED 0 (the data
input end), LED i sits at (i + 0.5) / N of the path length, the same rule as the phone app.

Each LED takes the colour of a patch of the screen next to it: its position is placed on the
screen (u, v), clamped into the picture, so an LED above the monitor shows the top edge right
above it, one below the desk shows the bottom edge, one off to the side the nearest side.

A strip can also get a hand-made screen mapping (the Screen mapping window): a path drawn on the
picture itself, in screen fractions (u, v: 0..1 from the top-left), with its own patch size. LED i
then samples at (i + 0.5) / N along that path, whatever the strip's place in the room.

The phone's desk layout (exported as JSON from the Desk builder) is a top view; it is turned
into this front view with the same surface heights the phone's 3D room view uses.
"""
from __future__ import annotations

import json
import math
from dataclasses import dataclass, field

import numpy as np

# ---------------------------------------------------------------- model
DEFAULT_DESK_W = 140.0
DEFAULT_DESK_H = 75.0


@dataclass
class MonitorRect:
    x: float = 40.0          # left edge, cm from the desk's left end
    bottom: float = 83.0     # lower edge of the screen, cm above the floor
    width: float = 60.0
    height: float = 35.0

    @property
    def top(self) -> float:
        return self.bottom + self.height

    @property
    def right(self) -> float:
        return self.x + self.width


# The surfaces a strip can be stuck to. The points of a path are 2D, in the surface's own coordinates:
#   front       (x, z)  the monitor / back-wall plane, as seen from the chair (the old front view)
#   top         (x, d)  the table top           x along the desk, d from the back edge (0) to the front
#   under       (x, d)  under the table (bottom)
#   left/right  (d, z)  the table's left / right side
#   wall_left / wall_right  (d, z)  a side wall next to the table
SURFACES = {
    "front": "Monitor / back wall",
    "top": "Table top",
    "under": "Under the table (bottom)",
    "left": "Table left side",
    "right": "Table right side",
    "wall_left": "Left side wall",
    "wall_right": "Right side wall",
}
SURFACE_BY_LABEL = {v: k for k, v in SURFACES.items()}
MONITOR_DEPTH = 8.0          # how far from the back edge the screen stands, cm
UNDER_DROP = 4.0             # a strip under the table sits this far below the top, cm


@dataclass
class StripPath:
    """One strip's place. A data pin can feed several strips one after the other (a chain): the first part is this
    object, the following parts are in `more`. `count` = LEDs on this part (None: an equal share of what is left);
    the last part always gets the rest."""
    points: list[tuple[float, float]] = field(default_factory=list)
    flipped: bool = False
    surface: str = "front"
    count: int | None = None
    more: list["StripPath"] = field(default_factory=list)

    def parts(self) -> list["StripPath"]:
        return [self] + self.more


def _strip_dict(p: "StripPath") -> dict:
    d = dict(points=[[round(x, 2), round(z, 2)] for x, z in p.points], flipped=p.flipped, surface=p.surface)
    if p.count is not None:
        d["count"] = p.count
    if p.more:
        d["more"] = [_strip_dict(m) for m in p.more if m.points]
    return d


def _strip_from_dict(v: dict) -> "StripPath":
    pts = [(float(p[0]), float(p[1])) for p in v.get("points", [])
           if math.isfinite(float(p[0])) and math.isfinite(float(p[1]))]
    surface = v.get("surface", "front")
    count = v.get("count")
    sp = StripPath(pts, bool(v.get("flipped")), surface if surface in SURFACES else "front",
                   None if count is None else max(1, int(count)))
    sp.more = [m for m in (_strip_from_dict(x) for x in v.get("more", [])) if m.points]
    return sp


@dataclass
class SamplePath:
    """Where a strip's LEDs take their colour from: a path on the screen in fractions (u right, v down)."""
    points: list[tuple[float, float]] = field(default_factory=list)
    flipped: bool = False
    size: float | None = None       # patch size, fraction of the screen; None = the Edge depth slider


@dataclass
class Layout:
    desk_width: float = DEFAULT_DESK_W
    desk_height: float = DEFAULT_DESK_H
    monitor: MonitorRect = field(default_factory=MonitorRect)
    desk_depth: float = 70.0       # back edge to front edge
    wall_gap: float = 30.0         # side walls stand this far beyond the table's ends
    wall_height: float = 160.0
    strips: dict[int, StripPath] = field(default_factory=dict)     # slot (0-based) -> path
    sample: dict[int, SamplePath] = field(default_factory=dict)    # slot -> hand-made screen mapping

    def has(self, slot: int) -> bool:
        """The strip has a place to take colours from: a screen mapping or a position."""
        return bool(slot in self.sample and self.sample[slot].points) or bool(
            slot in self.strips and self.strips[slot].points)

    # -- json (stored in the settings file as a plain dict)
    def to_dict(self) -> dict:
        m = self.monitor
        return dict(desk_width=self.desk_width, desk_height=self.desk_height, desk_depth=self.desk_depth,
                    wall_gap=self.wall_gap, wall_height=self.wall_height,
                    monitor=dict(x=m.x, bottom=m.bottom, width=m.width, height=m.height),
                    strips={str(k): _strip_dict(p)
                            for k, p in sorted(self.strips.items()) if p.points},
                    sample={str(k): dict(points=[[round(u, 4), round(v, 4)] for u, v in p.points],
                                         flipped=p.flipped, size=p.size)
                            for k, p in sorted(self.sample.items()) if p.points})

    @classmethod
    def from_dict(cls, d: dict | None) -> "Layout":
        if not d:
            return cls()
        try:
            md = d.get("monitor") or {}
            mon = MonitorRect(float(md.get("x", 40)), float(md.get("bottom", 83)),
                              max(5.0, float(md.get("width", 60))), max(5.0, float(md.get("height", 35))))
            strips = {}
            for k, v in (d.get("strips") or {}).items():
                sp = _strip_from_dict(v)
                if sp.points:
                    strips[int(k)] = sp
            sample = {}
            for k, v in (d.get("sample") or {}).items():
                pts = [(min(1.0, max(0.0, float(p[0]))), min(1.0, max(0.0, float(p[1])))) for p in v.get("points", [])]
                size = v.get("size")
                if pts:
                    sample[int(k)] = SamplePath(pts, bool(v.get("flipped")),
                                                None if size is None else min(0.5, max(0.01, float(size))))
            return cls(float(d.get("desk_width", DEFAULT_DESK_W)), float(d.get("desk_height", DEFAULT_DESK_H)),
                       mon, max(10.0, float(d.get("desk_depth", 70))), max(0.0, float(d.get("wall_gap", 30))),
                       max(20.0, float(d.get("wall_height", 160))), strips, sample)
        except (TypeError, ValueError, AttributeError):
            return cls()


# ---------------------------------------------------------------- geometry
def path_length(points) -> float:
    return sum(math.dist(points[i - 1], points[i]) for i in range(1, len(points)))


def led_positions(path: StripPath | SamplePath, n: int, aspect: float = 1.0) -> list[tuple[float, float]]:
    """LED i at distance (i + 0.5) / n x L along the path (from the last point when flipped).

    aspect: x units per y unit when measuring lengths (screen fractions: width / height), so LEDs on a
    screen path are spaced evenly as you see them.
    """
    if n <= 0 or not path.points:
        return []
    pts = list(reversed(path.points)) if path.flipped else list(path.points)
    if aspect != 1.0:
        return [(x / aspect, y) for x, y in led_positions(StripPath([(x * aspect, y) for x, y in pts]), n)]
    if len(pts) == 1:
        return [pts[0]] * n
    total = path_length(pts)
    out = []
    seg, seg_start, seg_len = 1, 0.0, math.dist(pts[0], pts[1])
    for i in range(n):
        target = (i + 0.5) / n * total
        while seg < len(pts) - 1 and target > seg_start + seg_len:
            seg_start += seg_len
            seg += 1
            seg_len = math.dist(pts[seg - 1], pts[seg])
        (ax, az), (bx, bz) = pts[seg - 1], pts[seg]
        f = 0.0 if seg_len <= 0 else min(1.0, max(0.0, (target - seg_start) / seg_len))
        out.append((ax + (bx - ax) * f, az + (bz - az) * f))
    return out


def wall_x(lay: Layout, surface: str) -> float:
    """Where a surface with a fixed x sits (the table sides and the two side walls)."""
    return {"left": 0.0, "right": lay.desk_width,
            "wall_left": -lay.wall_gap, "wall_right": lay.desk_width + lay.wall_gap}[surface]


def to_world(lay: Layout, surface: str, a: float, b: float) -> tuple[float, float, float]:
    """A point of a surface -> the room: (x along the desk, z up from the floor, d from the back edge forward)."""
    h = lay.desk_height
    if surface == "top":
        return (a, h, b)
    if surface == "under":
        return (a, h - UNDER_DROP, b)
    if surface in ("left", "right", "wall_left", "wall_right"):
        return (wall_x(lay, surface), b, a)
    return (a, b, MONITOR_DEPTH)                       # front


def from_plane(lay: Layout, surface: str, x: float, z: float, d: float) -> tuple[float, float]:
    """The inverse of to_world(): a room point on the surface's plane -> the surface's own (a, b)."""
    if surface in ("top", "under"):
        return (x, d)
    if surface in ("left", "right", "wall_left", "wall_right"):
        return (d, z)
    return (x, z)


def surface_rect(lay: Layout, surface: str) -> tuple[float, float, float, float]:
    """The part of a surface that is there: (a0, a1, b0, b1) in its own coordinates."""
    if surface in ("top", "under"):
        return (0.0, lay.desk_width, 0.0, lay.desk_depth)
    if surface in ("left", "right"):
        return (0.0, lay.desk_depth, lay.desk_height - 6.0, lay.desk_height)
    if surface in ("wall_left", "wall_right"):
        return (0.0, lay.desk_depth, 0.0, lay.wall_height)
    return (-20.0, lay.desk_width + 20.0, 0.0, lay.wall_height)


def front_view_path(lay: Layout, slot: int) -> StripPath:
    """A strip's path as the front view the screen sampler works with: each point seen from the chair,
    so a strip on the table samples the bottom of the picture, one on a side wall its left or right edge."""
    sp = lay.strips[slot]
    if sp.surface == "front":
        return sp
    pts = []
    for a, b in sp.points:
        x, z, _d = to_world(lay, sp.surface, a, b)
        pts.append((x, z))
    return StripPath(pts, sp.flipped, "front")


def split_counts(sp: StripPath, n: int) -> list[int]:
    """LEDs on each drawn part of a chain: the set counts first, an equal share where none is set, the rest on
    the last part. Always adds up to n."""
    parts = [p for p in sp.parts() if p.points]
    out, left = [], max(0, n)
    for i, p in enumerate(parts):
        if i == len(parts) - 1:
            c = left
        elif p.count is not None:
            c = min(left, max(0, p.count))
        else:
            c = left // (len(parts) - i)
        out.append(c)
        left -= c
    return out


def chain_leds(sp: StripPath, n: int) -> list[tuple[StripPath, list[tuple[float, float]]]]:
    """[(part, its LEDs' places on its own surface)] along the chain; LED 0 is the first LED of the first part."""
    parts = [p for p in sp.parts() if p.points]
    return [(p, led_positions(p, c)) for p, c in zip(parts, split_counts(sp, n))]


def led_front_positions(lay: Layout, slot: int, n: int) -> list[tuple[float, float]]:
    """Every LED of a (chained) strip as the front view (x, z) the screen sampler uses."""
    out = []
    for part, pos in chain_leds(lay.strips[slot], n):
        for a, b in pos:
            x, z, _d = to_world(lay, part.surface, a, b)
            out.append((x, z))
    return out


STANDARD_DENSITIES = (30, 60, 144)


def strip_info(n: int, length_cm: float) -> str:
    """'40 LEDs · 0.60 m · 67 LED/m' (+ a hint when the density is not a usual strip)."""
    if length_cm <= 0:
        return f"{n} LEDs · not drawn"
    d = n / (length_cm / 100)
    odd = all(abs(d - s) > s * 0.15 for s in STANDARD_DENSITIES)
    return f"{n} LEDs · {length_cm / 100:.2f} m · {d:.0f} LED/m" + ("  (check the length)" if odd else "")


PRESETS = ("Monitor top", "Monitor bottom", "Monitor left", "Monitor right",
           "Around the monitor", "Desk back edge", "Desk front underside")


SURFACE_PRESETS = {
    "front": PRESETS,
    "top": ("Back edge", "Front edge", "Left edge", "Right edge", "Around the table"),
    "under": ("Back edge", "Front edge", "Left edge", "Right edge", "Around the table"),
    "left": ("Along the edge",),
    "right": ("Along the edge",),
    "wall_left": ("Up the wall (front)", "Up the wall (back)", "Along the top", "Along the table height",
                  "Along the floor"),
    "wall_right": ("Up the wall (front)", "Up the wall (back)", "Along the top", "Along the table height",
                   "Along the floor"),
}


def surface_preset_path(name: str, lay: Layout, surface: str) -> list[tuple[float, float]]:
    """A ready path on any surface, in the surface's own coordinates (see SURFACES)."""
    if surface == "front":
        return preset_path(name, lay)
    a0, a1, b0, b1 = surface_rect(lay, surface)
    if surface in ("top", "under"):
        return {
            "Back edge": [(a0, b0), (a1, b0)],
            "Front edge": [(a0, b1), (a1, b1)],
            "Left edge": [(a0, b0), (a0, b1)],
            "Right edge": [(a1, b0), (a1, b1)],
            "Around the table": [(a0, b0), (a1, b0), (a1, b1), (a0, b1), (a0, b0)],
        }.get(name, [])
    if surface in ("left", "right"):
        z = lay.desk_height - 2.0
        return [(a0, z), (a1, z)]
    h = lay.desk_height
    return {
        "Up the wall (front)": [(a1, b0), (a1, b1)],
        "Up the wall (back)": [(a0, b0), (a0, b1)],
        "Along the top": [(a0, b1), (a1, b1)],
        "Along the table height": [(a0, h), (a1, h)],
        "Along the floor": [(a0, b0), (a1, b0)],
    }.get(name, [])


def snap_on(surface: str, p: tuple[float, float], lay: Layout, radius: float) -> tuple[float, float]:
    """Snap a point on a surface: the front plane keeps its monitor snapping, the others snap to the surface's
    corners, then its edges, else a 0.5 cm grid; always kept on the surface."""
    if surface == "front":
        return snap(p, lay, radius)
    a0, a1, b0, b1 = surface_rect(lay, surface)
    a, b = min(a1, max(a0, p[0])), min(b1, max(b0, p[1]))
    corners = [(a0, b0), (a1, b0), (a1, b1), (a0, b1)]
    c = min(corners, key=lambda q: math.dist((a, b), q))
    if math.dist((a, b), c) <= radius:
        return c
    if abs(a - a0) <= radius:
        a = a0
    elif abs(a - a1) <= radius:
        a = a1
    else:
        a = round(a * 2) / 2
    if abs(b - b0) <= radius:
        b = b0
    elif abs(b - b1) <= radius:
        b = b1
    else:
        b = round(b * 2) / 2
    return (a, b)


def preset_path(name: str, lay: Layout) -> list[tuple[float, float]]:
    """A ready path; top / bottom run left to right, sides bottom to top, the loop goes clockwise."""
    m = lay.monitor
    b, t, l, r = m.bottom, m.top, m.x, m.right
    h = lay.desk_height
    return {
        "Monitor top": [(l, t), (r, t)],
        "Monitor bottom": [(l, b), (r, b)],
        "Monitor left": [(l, b), (l, t)],
        "Monitor right": [(r, b), (r, t)],
        "Around the monitor": [(l, b), (l, t), (r, t), (r, b), (l, b)],
        "Desk back edge": [(0.0, h), (lay.desk_width, h)],
        "Desk front underside": [(0.0, h - 4), (lay.desk_width, h - 4)],
    }.get(name, [])


SCREEN_PRESETS = ("Top edge", "Bottom edge", "Left edge", "Right edge", "Around the screen",
                  "Top half", "Bottom half", "Whole screen (diagonal)")


def screen_preset(name: str) -> list[tuple[float, float]]:
    """Top / bottom run left to right, sides bottom to top, the loop clockwise from the bottom-left."""
    return {
        "Top edge": [(0.0, 0.0), (1.0, 0.0)],
        "Bottom edge": [(0.0, 1.0), (1.0, 1.0)],
        "Left edge": [(0.0, 1.0), (0.0, 0.0)],
        "Right edge": [(1.0, 1.0), (1.0, 0.0)],
        "Around the screen": [(0.0, 1.0), (0.0, 0.0), (1.0, 0.0), (1.0, 1.0), (0.0, 1.0)],
        "Top half": [(0.0, 0.25), (1.0, 0.25)],
        "Bottom half": [(0.0, 0.75), (1.0, 0.75)],
        "Whole screen (diagonal)": [(0.0, 0.0), (1.0, 1.0)],
    }.get(name, [])


def placed_uv(lay: Layout, slot: int, n: int) -> list[tuple[float, float]]:
    """Where the LEDs of a strip placed in the LED layout sample now (screen fractions, as the sampler does)."""
    m = lay.monitor
    return [(min(1.0, max(0.0, (x - m.x) / m.width)), min(1.0, max(0.0, (m.top - z) / m.height)))
            for x, z in led_front_positions(lay, slot, n)]


def sample_from_layout(lay: Layout, slot: int) -> SamplePath:
    """A placed strip's path as a screen path to adjust: its points put on the screen and kept inside it,
    with a corner wherever it leaves the picture."""
    m = lay.monitor
    sp = front_view_path(lay, slot)
    uv = [((x - m.x) / m.width, (m.top - z) / m.height) for x, z in sp.points]
    pts = uv[:1]
    for a, b in zip(uv, uv[1:]):
        ts = sorted(t for k in (0, 1) for edge in (0.0, 1.0)
                    if a[k] != b[k] and 0.0 < (t := (edge - a[k]) / (b[k] - a[k])) < 1.0)
        pts += [(a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t) for t in ts] + [b]
    out = []
    for u, v in pts:
        p = (round(min(1.0, max(0.0, u)), 4), round(min(1.0, max(0.0, v)), 4))
        if not out or p != out[-1]:
            out.append(p)
    if len(out) == 1:
        out.append(out[0])
    return SamplePath(out, sp.flipped)


def snap_screen(p: tuple[float, float], radius_u: float, radius_v: float) -> tuple[float, float]:
    """Clamp into the screen; snap to an edge, a corner or the middle lines when close."""
    u, v = min(1.0, max(0.0, p[0])), min(1.0, max(0.0, p[1]))
    for t in (0.0, 0.5, 1.0):
        if abs(u - t) <= radius_u:
            u = t
        if abs(v - t) <= radius_v:
            v = t
    return (u, v)


def snap(p: tuple[float, float], lay: Layout, radius: float) -> tuple[float, float]:
    """Corners of the monitor / desk win, then the nearest monitor edge or the desk top; else 0.5 cm grid."""
    m = lay.monitor
    corners = [(m.x, m.bottom), (m.x, m.top), (m.right, m.top), (m.right, m.bottom),
               (0.0, lay.desk_height), (lay.desk_width, lay.desk_height)]
    c = min(corners, key=lambda q: math.dist(p, q))
    if math.dist(p, c) <= radius:
        return c
    segs = [(corners[i], corners[(i + 1) % 4]) for i in range(4)] + [(corners[4], corners[5])]
    best, bd = p, radius
    for a, bb in segs:
        q = _nearest_on_segment(p, a, bb)
        d = math.dist(p, q)
        if d <= bd:
            best, bd = q, d
    if best is not p:
        return best
    return (round(p[0] * 2) / 2, round(p[1] * 2) / 2)


def _nearest_on_segment(p, a, b):
    dx, dz = b[0] - a[0], b[1] - a[1]
    l2 = dx * dx + dz * dz
    if l2 == 0:
        return a
    t = min(1.0, max(0.0, ((p[0] - a[0]) * dx + (p[1] - a[1]) * dz) / l2))
    return (a[0] + dx * t, a[1] + dz * t)


# ---------------------------------------------------------------- phone import
# Heights per surface, the same as the phone's RoomView3D.ledWorld()
def _phone_height(surface: str, desk_h: float, monitor_h: float, shelf_h: float) -> float:
    return {
        "TOP_BACK_EDGE": desk_h, "TOP_FRONT_EDGE": desk_h,
        "FRONT_UNDERSIDE": desk_h - 4, "REAR_UNDERSIDE": desk_h - 4,
        "LEFT_EDGE": desk_h - 2, "RIGHT_EDGE": desk_h - 2,
        "MONITOR_BACK": desk_h + 8 + monitor_h / 2,
        "SHELF_EDGE": desk_h + shelf_h,
        "WALL": desk_h + 35,
    }.get(surface, desk_h)


def from_phone_json(text: str) -> tuple[Layout, list[str]]:
    """The phone's exported DeskLayout JSON -> (front-view Layout, notes for the user)."""
    d = json.loads(text)
    desk_w = float(d.get("widthCm", DEFAULT_DESK_W))
    desk_h = float(d.get("heightCm", DEFAULT_DESK_H))
    pm = d.get("monitor") or {}
    mw, mh = float(pm.get("widthCm", 60)), float(pm.get("heightCm", 35))
    mx = float(pm.get("xCm", (desk_w - mw) / 2))
    shelf_h = float((d.get("shelf") or {}).get("heightCm", 30))
    lay = Layout(desk_w, desk_h, MonitorRect(mx, desk_h + 8, mw, mh))
    notes = [] if d.get("monitor") else ["no monitor in the phone layout: placed a 60 x 35 cm one"]
    lay.desk_depth = float(d.get("depthCm", lay.desk_depth))
    lay.wall_gap = float(d.get("wallGapCm", lay.wall_gap))
    lay.wall_height = float(d.get("wallHeightCm", lay.wall_height))

    def part(sp: dict) -> StripPath | None:
        """One strip (or one part of a chain) of the phone's layout -> a PC StripPath."""
        phone_surface = sp.get("surface", "")
        raw = [(float(p["x"]), float(p.get("y", 0.0))) for p in sp.get("points", [])]
        if not raw:
            return None
        flipped = bool(sp.get("flipped"))
        if phone_surface in ("TOP_BACK_EDGE", "TOP_FRONT_EDGE"):
            out = StripPath(raw, flipped, "top")
        elif phone_surface in ("FRONT_UNDERSIDE", "REAR_UNDERSIDE"):
            out = StripPath(raw, flipped, "under")
        elif phone_surface in ("LEFT_EDGE", "RIGHT_EDGE"):
            side = "left" if phone_surface == "LEFT_EDGE" else "right"
            out = StripPath([(y, desk_h - 2.0) for _x, y in raw], flipped, side)
        elif phone_surface == "LEFT_WALL":       # (depth, height) like the PC's side walls
            out = StripPath(raw, flipped, "wall_left")
        elif phone_surface == "RIGHT_WALL":
            out = StripPath(raw, flipped, "wall_right")
        elif phone_surface == "BACK_PLANE":      # (across, height)
            out = StripPath(raw, flipped, "front")
        else:                                    # monitor back, shelf, wall: a line on the back plane
            z = _phone_height(phone_surface, desk_h, mh, shelf_h)
            out = StripPath([(x, z) for x, _y in raw], flipped, "front")
        count = sp.get("count")
        out.count = None if count is None else max(1, int(count))
        return out

    for key, sp in (d.get("strips") or {}).items():
        slot = int(key) - 1                      # the phone keys strips by protocol number (1-based)
        first = part(sp)
        if first is None:
            continue
        first.more = [m for m in (part(x) for x in sp.get("more", [])) if m is not None]
        lay.strips[slot] = first
    return lay, notes


# ---------------------------------------------------------------- sampling
class LayoutSampler:
    """Per-LED colours from the positions: one box average per LED, from an integral image."""

    def __init__(self):
        self._key = None
        self._boxes = None       # (y0, y1, x0, x1) int arrays over all LEDs
        self._split = []         # LED counts per block

    def _prepare(self, lay: Layout, jobs, h, w, depth):
        m = lay.monitor
        ys0, ys1, xs0, xs1, split = [], [], [], [], []
        for slot, n in jobs:
            sp = lay.sample.get(slot)
            size = depth
            if sp and sp.points:                                # drawn on the screen
                pos = led_positions(sp, n, aspect=w / h)
                u = np.array([p[0] for p in pos], np.float32)
                v = np.array([p[1] for p in pos], np.float32)
                size = sp.size or depth
            else:                                               # from the LED's place around the monitor
                pos = led_front_positions(lay, slot, n)
                u = np.array([(x - m.x) / m.width for x, _ in pos], np.float32)
                v = np.array([(m.top - z) / m.height for _, z in pos], np.float32)
            dy = max(1, int(round(h * size)))
            dx = max(1, int(round(w * size)))
            # a patch of depth x depth next to the LED, kept inside the picture
            cx = np.clip(u * w, dx / 2, w - dx / 2)
            cy = np.clip(v * h, dy / 2, h - dy / 2)
            x0 = np.clip(np.round(cx - dx / 2).astype(np.int64), 0, w - 1)
            y0 = np.clip(np.round(cy - dy / 2).astype(np.int64), 0, h - 1)
            xs0.append(x0)
            ys0.append(y0)
            xs1.append(np.minimum(x0 + dx, w))
            ys1.append(np.minimum(y0 + dy, h))
            split.append(n)
        cat = (lambda a: np.concatenate(a) if a else np.zeros(0, np.int64))
        self._boxes = (cat(ys0), cat(ys1), cat(xs0), cat(xs1))
        self._split = split

    def sample(self, content: np.ndarray, lay: Layout, jobs, depth: float) -> list[np.ndarray]:
        """content: the picture (letterbox removed); jobs: [(slot, n)] -> [(n,3) float 0..1]."""
        h, w = content.shape[:2]
        key = (id(lay), tuple(jobs), h, w, round(depth, 4))
        if key != self._key:
            self._prepare(lay, jobs, h, w, depth)
            self._key = key
        ii = np.zeros((h + 1, w + 1, 3), np.float32)
        np.cumsum(np.cumsum(content, axis=0, dtype=np.float32), axis=1, out=ii[1:, 1:])
        y0, y1, x0, x1 = self._boxes
        sums = ii[y1, x1] - ii[y0, x1] - ii[y1, x0] + ii[y0, x0]
        area = ((y1 - y0) * (x1 - x0)).astype(np.float32)[:, None]
        cols = sums / np.maximum(area, 1.0) / 255.0
        out, o = [], 0
        for n in self._split:
            out.append(cols[o:o + n])
            o += n
        return out
