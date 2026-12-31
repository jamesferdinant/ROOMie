"""A small orbit camera for the LED layout editor (the same idea as the phone's RoomView3D).

Room coordinates: (x, z, d) in centimetres. x runs along the desk, z is the height above the floor and
d runs from the back edge of the desk (0, next to the wall) towards the chair. yaw 0 / pitch 0 looks at
the room from the chair straight at the wall; the default view is a little from the left and above.
"""
from __future__ import annotations

import math

import numpy as np

DEFAULT_YAW = -28.0
DEFAULT_PITCH = 24.0

VIEWS = {                      # name -> (yaw, pitch)
    "3D": (DEFAULT_YAW, DEFAULT_PITCH),
    "Front": (0.0, 0.0),
    "Top": (0.0, 89.0),
    "Left": (-90.0, 0.0),
    "Right": (90.0, 0.0),
}


class Camera:
    def __init__(self, target=(70.0, 70.0, 30.0)):
        self.target = np.array(target, float)
        self.yaw = DEFAULT_YAW
        self.pitch = DEFAULT_PITCH
        self.zoom = 1.0
        self.size = (640, 480)

    def set_view(self, name: str):
        self.yaw, self.pitch = VIEWS[name]

    def orbit(self, dyaw: float, dpitch: float):
        self.yaw = (self.yaw + dyaw + 180) % 360 - 180
        self.pitch = max(-5.0, min(89.0, self.pitch + dpitch))

    def zoom_by(self, factor: float):
        self.zoom = max(0.3, min(6.0, self.zoom * factor))

    def look_at(self, centre, span: float):
        """Aim at the middle of the scene; span (cm) is the widest part that should fit."""
        self.target = np.array(centre, float)
        self.base = max(span, 60.0)

    def _basis(self):
        w, h = self.size
        yaw, pitch = math.radians(self.yaw), math.radians(self.pitch)
        dist = getattr(self, "base", 220.0) * 1.6 / self.zoom
        pos = self.target + dist * np.array([math.sin(yaw) * math.cos(pitch), math.sin(pitch),
                                             math.cos(yaw) * math.cos(pitch)])
        f = self.target - pos
        f /= np.linalg.norm(f)
        r = np.cross(f, np.array([0.0, 1.0, 0.0]))
        r /= np.linalg.norm(r)
        u = np.cross(r, f)
        focal = min(w, h) * 1.15 * 1.0
        return pos, r, u, f, focal

    def project(self, p):
        """Room point -> (screen x, screen y, depth). Depth is the distance along the view direction."""
        w, h = self.size
        pos, r, u, f, focal = self._basis()
        v = np.asarray(p, float) - pos
        zc = float(v @ f)
        zc = max(zc, 1.0)
        return (w / 2 + focal * float(v @ r) / zc, h / 2 - focal * float(v @ u) / zc, zc)

    def scale_at(self, p) -> float:
        """Pixels per centimetre at a room point."""
        _pos, _r, _u, _f, focal = self._basis()
        return focal / self.project(p)[2]

    def ray(self, sx: float, sy: float):
        w, h = self.size
        pos, r, u, f, focal = self._basis()
        d = f + ((sx - w / 2) / focal) * r - ((sy - h / 2) / focal) * u
        return pos, d / np.linalg.norm(d)

    def hit_plane(self, sx: float, sy: float, axis: int, value: float):
        """Where the click ray meets the plane (axis 0 = x, 1 = z, 2 = d) at `value`; None when it does not."""
        o, d = self.ray(sx, sy)
        if abs(d[axis]) < 1e-3:
            return None
        t = (value - o[axis]) / d[axis]
        if t <= 0:
            return None
        return tuple(o + d * t)
