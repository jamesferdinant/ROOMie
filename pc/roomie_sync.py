"""ROOMie Screen Sync - PC ambilight for the ROOMie room-LED system.

    python roomie_sync.py                         # GUI
    python roomie_sync.py --ip 192.168.0.50 --headless
    python roomie_sync.py --headless              # discover the light first

Captures the screen edges and streams them to the ESP32 over UDP (firmware v5.0.0).
"""
from __future__ import annotations

import argparse
import json
import math
import os
import sys
import threading
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from roomie_proto import (ControlLink, LightInfo, StripInfo, discover, MAX_SLOTS)  # noqa: E402
from roomie_screen import (ScreenEngine, StripMap, EDGES, BACKENDS, list_monitors,  # noqa: E402
                           set_dpi_aware)
import roomie_layout as rl  # noqa: E402
from roomie_view3d import Camera, VIEWS  # noqa: E402

APP_NAME = "ROOMie Screen Sync"
SETTINGS_PATH = Path(os.environ.get("ROOMIE_SETTINGS")
                     or Path(os.environ.get("APPDATA", Path.home())) / "roomie" / "sync.json")


# ---------------------------------------------------------------- settings
class Settings:
    """Plain attribute bag read by the engine thread every frame.

    Single attribute assignments are atomic in CPython, and strip_maps is
    always replaced as a whole list, so no locking is needed.
    """
    DEFAULTS = dict(ip="", monitor=0, backend="auto", fps=60, brightness=100,
                    smoothing_ms=50, saturation=1.3, gamma=1.0, depth=0.12,
                    letterbox=True, strips={}, mode="smart", lock=0.6, area="full", speed=0.5,
                    layout={})

    def __init__(self, path: Path = SETTINGS_PATH):
        self.path = path
        for k, v in self.DEFAULTS.items():
            setattr(self, k, v if not isinstance(v, dict) else dict(v))
        self.strip_maps: list[StripMap] = []

    def load(self):
        try:
            data = json.loads(self.path.read_text("utf-8"))
        except (OSError, ValueError):
            return self
        for k in self.DEFAULTS:
            if k in data:
                setattr(self, k, data[k])
        return self

    def save(self):
        self.strips = {str(m.slot): dict(edge=m.edge, reverse=m.reverse, zones=m.zones)
                       for m in self.strip_maps}
        data = {k: getattr(self, k) for k in self.DEFAULTS}
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            self.path.write_text(json.dumps(data, indent=2), "utf-8")
        except OSError as e:
            print("could not save settings:", e)

    def build_maps(self, strips: list[StripInfo] | None) -> list[StripMap]:
        """Strip mappings from saved settings, defaults for unknown slots."""
        maps = []
        if strips is None:   # no config from the light: use saved mapping only
            for k, v in sorted(self.strips.items(), key=lambda kv: int(kv[0])):
                maps.append(StripMap(int(k), v.get("edge", "off"), bool(v.get("reverse")),
                                     int(v.get("zones", 24))))
            if not maps:
                maps = [StripMap(0, "top", False, 24), StripMap(1, "bottom", False, 24)]
            self.strip_maps = maps
            return maps
        default_edges = iter(["top", "bottom", "left", "right"])
        for st in strips:
            if not st.present:
                continue
            saved = self.strips.get(str(st.slot))
            if saved:
                m = StripMap(st.slot, saved.get("edge", "off"), bool(saved.get("reverse")),
                             int(saved.get("zones", 24)))
            elif str(st.slot) in {**(self.layout or {}).get("strips", {}), **(self.layout or {}).get("sample", {})}:
                m = StripMap(st.slot, "layout", False, st.length)     # drawn in the layout editor
            else:
                edge = next(default_edges, "off") if st.zone == "D" else "off"
                m = StripMap(st.slot, edge, False, min(st.length, 24))
            m.zones = max(1, min(m.zones, st.length, 255))
            maps.append(m)
        self.strip_maps = maps
        return maps


def parse_map_arg(text: str) -> list[StripMap]:
    """--map "2:top:24,3:bottom:24:r" -> StripMap list."""
    maps = []
    for part in text.split(","):
        f = part.strip().split(":")
        if len(f) < 2:
            continue
        m = StripMap(int(f[0]), f[1].lower(), False, 24)
        if len(f) > 2 and f[2]:
            m.zones = int(f[2])
        if len(f) > 3:
            m.reverse = f[3].lower() in ("r", "rev", "1", "true")
        if m.edge not in EDGES:
            raise ValueError(f"bad edge '{m.edge}'")
        maps.append(m)
    return maps


def find_light(manual_ip: str = "") -> LightInfo | None:
    lights = discover(extra_targets=[manual_ip] if manual_ip else None)
    if manual_ip:
        for l in lights:
            if l.ip == manual_ip:
                return l
        if lights:                                        # the saved address is old: the light is elsewhere now
            return lights[0]
        return LightInfo(ip=manual_ip, source="manual")   # trust the user
    return lights[0] if lights else None


# ---------------------------------------------------------------- headless
def run_headless(args) -> int:
    s = Settings().load()
    for k in ("fps", "brightness", "smoothing_ms", "saturation", "gamma", "depth", "backend", "monitor", "mode", "lock", "area", "speed"):
        v = getattr(args, k, None)
        if v is not None:
            setattr(s, k, v)
    if args.no_letterbox:
        s.letterbox = False
    ip = args.ip or s.ip
    print(f"[{APP_NAME}] looking for light{' at ' + ip if ip else ''} ...")
    light = find_light(ip)
    if not light:
        print("no light found (try --ip)")
        return 2
    print(f"light: {light.label()} ({light.source})")
    s.ip = light.ip

    def follow_sync(line):
        """SYNC|mode=..|area=..|lock=..|speed=.. from the light: the phone changed the settings."""
        if not line.startswith("SYNC|"):
            return
        kv = dict(part.split("=", 1) for part in line.split("|")[1:] if "=" in part)
        if kv.get("mode") in ("smart", "edges", "dominant"):
            s.mode = kv["mode"]
        if kv.get("area") in ("full", "center", "top", "bottom", "left", "right"):
            s.area = kv["area"]
        try:
            if "lock" in kv:
                s.lock = max(0.3, min(1.0, int(kv["lock"]) / 100))
            if "speed" in kv:
                s.speed = max(0.0, min(1.0, int(kv["speed"]) / 100))
        except ValueError:
            pass
        print("settings from the light:", line)

    link = ControlLink(on_line=follow_sync)
    strips = None
    if not args.no_config:
        try:
            link.connect(light.ip, light.tcp_port)
            strips = link.get_config()
            print("strips:", ", ".join(f"{t.slot}:{t.zone_name}/{t.length}" for t in strips if t.present))
        except Exception as e:
            print(f"control link unavailable ({type(e).__name__}: {e}); using saved mapping")
            link.close()
    if args.map:
        s.strip_maps = parse_map_arg(args.map)
    else:
        s.build_maps(strips)
    print("mapping:", ", ".join(f"{m.slot}:{m.edge}{'(rev)' if m.reverse else ''}x{m.zones}"
                                 for m in s.strip_maps))

    done = threading.Event()
    eng = ScreenEngine(light.ip, s, on_stopped=lambda e: done.set())
    seen_screen = False
    eng.start()
    t0 = time.time()
    try:
        while not done.wait(1.0):
            st = eng.snapshot()
            print(f"  {st.backend:11s} send {st.fps:5.1f} fps  capture {st.capture_fps:5.1f} fps  "
                  f"packets {st.packets}" + (f"  colour {st.dominant}" if st.dominant else "") + (f"  ERR {st.error}" if st.error else ""), flush=True)
            if link.live == "screen":
                seen_screen = True
            elif seen_screen and link.live in ("off", "music"):
                print("light ended live mode (LIVE_STOP)")
                break
            if args.duration and time.time() - t0 >= args.duration:
                break
    except KeyboardInterrupt:
        pass
    eng.stop()
    eng.join(3)
    link.send_line("LIVE_STOP")
    link.close()
    st = eng.snapshot()
    if st.error and st.packets == 0:
        print("ERROR:", st.error)
        return 1
    print(f"stopped; {st.packets} packets sent")
    return 0


# ---------------------------------------------------------------- GUI
def run_gui(args) -> int:
    import tkinter as tk
    from tkinter import ttk

    BG, PANEL, PANEL2, FG, MUTED, ACCENT, GOOD, BAD, LINE = (
        "#0b0c10", "#14161c", "#1c1f27", "#f3f4f7", "#9aa1ad", "#ff9b85", "#59d499", "#ff6161", "#272b34")
    FONT = ("Segoe UI", 10)

    s = Settings().load()
    if args.ip:
        s.ip = args.ip
    state = dict(light=None, engine=None, strips=None, seen_screen=False)
    link = ControlLink()
    ui_queue: list = []                    # callables posted from worker threads

    def post(fn):
        ui_queue.append(fn)

    root = tk.Tk()
    root.title(APP_NAME)
    root.configure(bg=BG)
    root.minsize(540, 420)

    # the logo: window icon and header
    head_img = None
    try:
        from PIL import Image, ImageTk
        base = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
        logo = Image.open(base / "roomie_logo.png").convert("RGBA")
        icon_img = ImageTk.PhotoImage(logo.resize((64, 64), Image.LANCZOS))
        head_img = ImageTk.PhotoImage(logo.resize((52, 52), Image.LANCZOS))
        root.iconphoto(True, icon_img)
        root._logo_refs = (icon_img, head_img)            # keep the pictures alive
    except Exception as e:                                # the app works without its logo
        print("logo not loaded:", e)

    st = ttk.Style(root)
    st.theme_use("clam")
    st.configure(".", background=BG, foreground=FG, fieldbackground=PANEL2, font=FONT,
                 bordercolor=LINE, lightcolor=PANEL2, darkcolor=PANEL2, troughcolor=LINE,
                 selectbackground=ACCENT, selectforeground="#1a0d09", insertcolor=FG)
    st.configure("TFrame", background=BG)
    st.configure("Panel.TFrame", background=PANEL)
    st.configure("TLabel", background=BG, foreground=FG)
    st.configure("Panel.TLabel", background=PANEL)
    st.configure("Muted.TLabel", background=BG, foreground=MUTED)
    st.configure("PMuted.TLabel", background=PANEL, foreground=MUTED)
    st.configure("Title.TLabel", font=("Segoe UI Semibold", 21))
    st.configure("Big.TLabel", background=PANEL, font=("Segoe UI Semibold", 12))
    st.configure("Status.TLabel", background=PANEL, font=("Segoe UI Semibold", 13))
    st.configure("TButton", background=PANEL2, foreground=FG, padding=(14, 7), relief="flat",
                 borderwidth=0)
    st.map("TButton", background=[("active", "#272b36"), ("disabled", PANEL)],
           foreground=[("disabled", MUTED)])
    st.configure("Accent.TButton", background=ACCENT, foreground="#1a0d09", padding=(18, 10),
                 font=("Segoe UI Semibold", 12), borderwidth=0)
    st.map("Accent.TButton", background=[("active", "#ffb09e"), ("disabled", LINE)],
           foreground=[("disabled", MUTED)])
    st.configure("Stop.TButton", background=BAD, foreground="#1f0b0b", padding=(18, 10),
                 font=("Segoe UI Semibold", 12), borderwidth=0)
    st.map("Stop.TButton", background=[("active", "#ff8282")])
    st.configure("Seg.TButton", background=PANEL2, foreground=MUTED, padding=(8, 10), borderwidth=0,
                 font=("Segoe UI", 10))
    st.map("Seg.TButton", background=[("active", "#272b36")], foreground=[("active", FG)])
    st.configure("SegOn.TButton", background="#343946", foreground=FG, padding=(8, 10), borderwidth=0,
                 font=("Segoe UI Semibold", 10))
    st.map("SegOn.TButton", background=[("active", "#343946")])
    st.configure("Link.TButton", background=BG, foreground=MUTED, padding=(0, 4), borderwidth=0)
    st.map("Link.TButton", background=[("active", BG)], foreground=[("active", FG)])
    for sty in ("TButton", "Seg.TButton", "SegOn.TButton", "Link.TButton", "TCheckbutton"):
        st.configure(sty, focuscolor=ACCENT, focusthickness=2)      # a visible ring on keyboard focus
    st.configure("Accent.TButton", focuscolor=FG, focusthickness=2)
    st.configure("Stop.TButton", focuscolor=FG, focusthickness=2)
    st.configure("TEntry", fieldbackground=PANEL2, foreground=FG, padding=5)
    st.configure("TCombobox", fieldbackground=PANEL2, background=PANEL2, foreground=FG,
                 arrowcolor=FG, padding=4)
    st.map("TCombobox", fieldbackground=[("readonly", PANEL2)], foreground=[("readonly", FG)],
           selectbackground=[("readonly", PANEL2)], selectforeground=[("readonly", FG)])
    root.option_add("*TCombobox*Listbox.background", PANEL2)
    root.option_add("*TCombobox*Listbox.foreground", FG)
    root.option_add("*TCombobox*Listbox.selectBackground", ACCENT)
    root.option_add("*TCombobox*Listbox.selectForeground", "#1a0d09")
    st.configure("TCheckbutton", background=PANEL, foreground=FG, indicatorbackground=PANEL2,
                 indicatorforeground=ACCENT)
    st.map("TCheckbutton", background=[("active", PANEL)],
           indicatorbackground=[("selected", ACCENT)], indicatorforeground=[("selected", "#1a0d09")])
    st.configure("Horizontal.TScale", background=ACCENT, troughcolor=LINE, sliderthickness=16,
                 borderwidth=0)
    st.configure("TSpinbox", fieldbackground=PANEL2, foreground=FG, arrowcolor=FG, padding=3)

    outer = ttk.Frame(root, padding=(28, 22, 28, 24))
    outer.pack(fill="both", expand=True)
    tk.Frame(outer, width=500, height=1, bg=BG).pack()        # the window is at least this wide

    class FlatSlider(tk.Canvas):
        """A slim slider: a track, the filled part in the accent colour, a round handle."""
        flat = True

        def __init__(self, parent, lo, hi, variable, command):
            super().__init__(parent, height=28, bg=PANEL, highlightthickness=0, cursor="hand2", takefocus=True)
            self.lo, self.hi, self.var, self.cmd = lo, hi, variable, command
            self.bind("<Configure>", lambda e: self.draw())
            self.bind("<Button-1>", lambda e: (self.focus_set(), self.pick(e)))
            self.bind("<B1-Motion>", self.pick)
            self.bind("<FocusIn>", lambda e: self.draw())
            self.bind("<FocusOut>", lambda e: self.draw())
            # keyboard: arrows nudge by 2 %, Page Up / Down by 10 %, Home / End jump to the ends
            for key, step in (("<Left>", -0.02), ("<Down>", -0.02), ("<Right>", 0.02), ("<Up>", 0.02),
                              ("<Prior>", 0.10), ("<Next>", -0.10)):
                self.bind(key, lambda e, st=step: self.nudge(st))
            self.bind("<Home>", lambda e: self.nudge(-1.0))
            self.bind("<End>", lambda e: self.nudge(1.0))
            variable.trace_add("write", lambda *_: self.draw())

        def draw(self):
            self.delete("all")
            w, h, pad = max(self.winfo_width(), 40), 28, 10
            try:
                frac = (float(self.var.get()) - self.lo) / (self.hi - self.lo)
            except (tk.TclError, ValueError):
                frac = 0.0
            frac = min(1.0, max(0.0, frac))
            x = pad + frac * (w - 2 * pad)
            self.create_line(pad, h / 2, w - pad, h / 2, fill=LINE, width=6, capstyle="round")
            if x > pad:
                self.create_line(pad, h / 2, x, h / 2, fill=ACCENT, width=6, capstyle="round")
            if self.focus_get() is self:                      # a visible focus ring for keyboard users
                self.create_oval(x - 13, h / 2 - 13, x + 13, h / 2 + 13, outline=ACCENT, width=2)
            self.create_oval(x - 9, h / 2 - 9, x + 9, h / 2 + 9, fill=FG, outline="")

        def nudge(self, step):
            try:
                frac = (float(self.var.get()) - self.lo) / (self.hi - self.lo)
            except (tk.TclError, ValueError):
                frac = 0.0
            frac = min(1.0, max(0.0, frac + step))
            self.var.set(self.lo + frac * (self.hi - self.lo))
            self.cmd()
            if link.sock:
                push_sync()

        def pick(self, e):
            w, pad = max(self.winfo_width(), 40), 10
            frac = min(1.0, max(0.0, (e.x - pad) / (w - 2 * pad)))
            self.var.set(self.lo + frac * (self.hi - self.lo))
            self.cmd()

    def card(parent, pady=(14, 0), pad=20):
        f = ttk.Frame(parent, style="Panel.TFrame", padding=pad)
        f.pack(fill="x", pady=pady)
        return f

    # -- header: logo and name
    head = ttk.Frame(outer)
    head.pack(fill="x")
    if head_img:
        tk.Label(head, image=head_img, bg=BG, bd=0).pack(side="left", padx=(0, 14))
    names = ttk.Frame(head)
    names.pack(side="left")
    ttk.Label(names, text="ROOMie", style="Title.TLabel").pack(anchor="w")
    ttk.Label(names, text="Your screen, lighting the room", style="Muted.TLabel").pack(anchor="w")
    fps_var = tk.StringVar(value="")
    ttk.Label(head, textvariable=fps_var, style="Muted.TLabel").pack(side="right", anchor="n")

    # -- the one thing: is it connected, and Start
    hero = card(outer, pady=(20, 0), pad=22)
    status_row = ttk.Frame(hero, style="Panel.TFrame")
    status_row.pack(fill="x")
    dot = tk.Canvas(status_row, width=14, height=14, bg=PANEL, highlightthickness=0)
    dot.pack(side="left", padx=(0, 10))
    dot_id = dot.create_oval(2, 2, 12, 12, fill=MUTED, outline="")
    status_var = tk.StringVar(value="Looking for your light…")
    ttk.Label(status_row, textvariable=status_var, style="Status.TLabel", wraplength=440,
              justify="left").pack(side="left", fill="x", expand=True)
    start_btn = ttk.Button(hero, text="Start Syncing", style="Accent.TButton")
    start_btn.pack(fill="x", pady=(18, 0), ipady=6)

    def set_status(text, color=MUTED):
        status_var.set(text)
        dot.itemconfigure(dot_id, fill=color)

    # -- how it looks: brightness and style
    look = card(outer)

    def slider(parent, label, lo, hi, value, fmt, apply):
        var = tk.DoubleVar(value=value)
        txt = tk.StringVar(value=fmt(value))
        row = ttk.Frame(parent, style="Panel.TFrame")
        row.pack(fill="x", pady=(0, 12))
        top = ttk.Frame(row, style="Panel.TFrame")
        top.pack(fill="x")
        ttk.Label(top, text=label, style="Panel.TLabel").pack(side="left")
        ttk.Label(top, textvariable=txt, style="PMuted.TLabel").pack(side="right")

        def changed(_=None):
            v = var.get()
            txt.set(fmt(v))
            apply(v)
        FlatSlider(row, lo, hi, var, changed).pack(fill="x", pady=(4, 0))
        return var

    slider(look, "Brightness", 0, 100, s.brightness, lambda v: f"{v:.0f}%",
           lambda v: setattr(s, "brightness", int(v)))

    # smart colour settings; the phone can change them too (they travel through the light: SYNC_SET / SYNC)
    def push_sync():
        link.send_line(f"SYNC_SET mode={s.mode} area={s.area} lock={int(round(s.lock * 100))} "
                       f"speed={int(round(s.speed * 100))}")

    mode_names = {"smart": "Smart colour (whole strip)", "edges": "Screen edges (ambilight)",
                  "dominant": "Dominant colour (old)"}
    mode_short = {"edges": "Ambilight", "smart": "Smart Colour", "dominant": "One Colour"}
    mode_var = tk.StringVar(value=mode_names.get(s.mode, mode_names["smart"]))
    ttk.Label(look, text="Style", style="Panel.TLabel").pack(anchor="w")
    seg = ttk.Frame(look, style="Panel.TFrame")
    seg.pack(fill="x", pady=(6, 0))
    seg_btns = {}

    def mode_picked(_e=None):
        s.mode = next(k for k, v in mode_names.items() if v == mode_var.get())
        push_sync()

    def refresh_seg(*_):
        cur = next((k for k, v in mode_names.items() if v == mode_var.get()), "smart")
        for k, b in seg_btns.items():
            b.configure(style="SegOn.TButton" if k == cur else "Seg.TButton")

    def pick_mode(k):
        mode_var.set(mode_names[k])
        mode_picked()

    for i, k in enumerate(("edges", "smart", "dominant")):
        b = ttk.Button(seg, text=mode_short[k], style="Seg.TButton", command=lambda k=k: pick_mode(k))
        b.grid(row=0, column=i, sticky="ew", padx=(0 if i == 0 else 4, 0))
        seg.columnconfigure(i, weight=1, uniform="seg")
        seg_btns[k] = b
    mode_var.trace_add("write", refresh_seg)
    refresh_seg()
    ttk.Button(look, text="Set Up Your LEDs…", command=lambda: open_layout_editor()).pack(
        fill="x", pady=(16, 0))

    # -- everything else, out of the way
    toggle = ttk.Button(outer, text="More Settings…", style="Link.TButton")
    toggle.pack(anchor="w", pady=(16, 0))

    # the rest lives in its own window with a scroll bar, so the main window stays small
    adv_win = tk.Toplevel(root)
    adv_win.title("Settings — " + APP_NAME)
    adv_win.configure(bg=BG)
    adv_win.withdraw()
    adv_win.protocol("WM_DELETE_WINDOW", adv_win.withdraw)
    adv_cv = tk.Canvas(adv_win, bg=BG, highlightthickness=0)
    adv_sb = ttk.Scrollbar(adv_win, orient="vertical", command=adv_cv.yview)
    adv_cv.configure(yscrollcommand=adv_sb.set)
    adv = ttk.Frame(adv_cv, padding=(24, 20, 24, 24))
    adv_cv.create_window((0, 0), window=adv, anchor="nw", tags="inner")
    adv.bind("<Configure>", lambda e: adv_cv.configure(scrollregion=adv_cv.bbox("all")))
    adv_cv.bind("<Configure>", lambda e: adv_cv.itemconfigure("inner", width=e.width))
    adv_cv.pack(side="left", fill="both", expand=True)
    adv_sb.pack(side="right", fill="y")
    adv_cv.bind_all("<MouseWheel>", lambda e: adv_cv.yview_scroll(-1 * (e.delta // 120), "units")
                    if adv_win.winfo_viewable() and str(e.widget).startswith(str(adv_win)) else None, add="+")
    tk.Frame(adv, width=520, height=1, bg=BG).pack()

    def toggle_adv():
        adv_win.deiconify()
        adv_win.lift()
        adv_win.update_idletasks()
        h = min(adv.winfo_reqheight() + 8, adv_win.winfo_screenheight() - 140)
        adv_win.geometry(f"{adv.winfo_reqwidth() + 24}x{h}")
    toggle.configure(command=toggle_adv)

    conn = card(adv, pady=(8, 0), pad=18)
    ttk.Label(conn, text="Your Light", style="Big.TLabel").grid(row=0, column=0, columnspan=4, sticky="w")
    ttk.Label(conn, text="Address", style="PMuted.TLabel").grid(row=1, column=0, sticky="w", pady=(10, 0))
    ip_var = tk.StringVar(value=s.ip)
    ip_entry = ttk.Entry(conn, textvariable=ip_var, width=16)
    ip_entry.grid(row=1, column=1, padx=8, pady=(10, 0), sticky="w")
    find_btn = ttk.Button(conn, text="Find")
    find_btn.grid(row=1, column=2, padx=(0, 6), pady=(10, 0))
    conn_btn = ttk.Button(conn, text="Connect")
    conn_btn.grid(row=1, column=3, pady=(10, 0))
    ttk.Label(conn, text="Monitor", style="PMuted.TLabel").grid(row=2, column=0, sticky="w", pady=(10, 0))
    mons = list_monitors()
    mon_labels = [m.label() for m in mons] or ["1: primary"]
    mon_var = tk.StringVar(value=mon_labels[min(int(s.monitor), len(mon_labels) - 1)])
    mon_box = ttk.Combobox(conn, textvariable=mon_var, values=mon_labels, state="readonly", width=22)
    mon_box.grid(row=2, column=1, columnspan=2, padx=8, pady=(10, 0), sticky="w")
    ttk.Label(conn, text="Capture", style="PMuted.TLabel").grid(row=3, column=0, sticky="w", pady=(10, 0))
    be_var = tk.StringVar(value=s.backend if s.backend in BACKENDS else "auto")
    be_box = ttk.Combobox(conn, textvariable=be_var, values=BACKENDS, state="readonly", width=11)
    be_box.grid(row=3, column=1, padx=8, pady=(10, 0), sticky="w")
    conn.columnconfigure(4, weight=1)

    sl = card(adv, pady=(10, 0), pad=18)
    ttk.Label(sl, text="Fine Tuning", style="Big.TLabel").pack(anchor="w", pady=(0, 10))
    slider(sl, "Smoothing", 0, 500, s.smoothing_ms, lambda v: f"{int(v) // 2 * 2} ms",
           lambda v: setattr(s, "smoothing_ms", int(v) // 2 * 2))
    slider(sl, "Saturation", 0.5, 2.5, s.saturation, lambda v: f"{v * 100:.0f}%",
           lambda v: setattr(s, "saturation", round(v, 2)))
    slider(sl, "Gamma", 0.6, 2.6, s.gamma, lambda v: f"{v:.2f}",
           lambda v: setattr(s, "gamma", round(v, 2)))
    slider(sl, "Edge depth", 0.04, 0.30, s.depth, lambda v: f"{v * 100:.0f}%",
           lambda v: setattr(s, "depth", round(v, 3)))
    speed_var = slider(sl, "Speed", 0.0, 1.0, s.speed,
                       lambda v: "calm" if v < 0.34 else ("fast" if v > 0.66 else "normal"),
                       lambda v: setattr(s, "speed", round(v, 2)))
    lock_var = slider(sl, "Pure colour from", 0.3, 1.0, s.lock, lambda v: f"{v * 100:.0f}% of screen",
                      lambda v: setattr(s, "lock", round(v, 2)))
    ttk.Label(sl, text="Screen area", style="Panel.TLabel").pack(anchor="w")
    area_names = {"full": "Full screen", "center": "Centre", "top": "Top half", "bottom": "Bottom half",
                  "left": "Left half", "right": "Right half"}
    area_var = tk.StringVar(value=area_names.get(s.area, "Full screen"))
    area_box = ttk.Combobox(sl, textvariable=area_var, values=list(area_names.values()), state="readonly", width=18)
    area_box.pack(anchor="w", pady=(6, 12))

    def area_picked(_e=None):
        s.area = next(k for k, v in area_names.items() if v == area_var.get())
        push_sync()
    area_box.bind("<<ComboboxSelected>>", area_picked)
    root.bind_all("<ButtonRelease-1>", lambda e: push_sync() if getattr(e.widget, "flat", False) and link.sock else None, add="+")

    def apply_sync(line: str):
        """SYNC|mode=smart|area=full|lock=60|speed=50 from the light (the phone changed something)."""
        kv = dict(part.split("=", 1) for part in line.split("|")[1:] if "=" in part)
        if kv.get("mode") in mode_names:
            s.mode = kv["mode"]
            mode_var.set(mode_names[s.mode])
        if kv.get("area") in area_names:
            s.area = kv["area"]
            area_var.set(area_names[s.area])
        try:
            if "lock" in kv:
                s.lock = max(0.3, min(1.0, int(kv["lock"]) / 100))
                lock_var.set(s.lock)
            if "speed" in kv:
                s.speed = max(0.0, min(1.0, int(kv["speed"]) / 100))
                speed_var.set(s.speed)
        except ValueError:
            pass
    lb_var = tk.BooleanVar(value=bool(s.letterbox))
    ttk.Checkbutton(sl, text="Ignore black bars (letterbox)", variable=lb_var,
                    command=lambda: setattr(s, "letterbox", lb_var.get())).pack(anchor="w")

    # -- strips
    strip_panel = ttk.Frame(adv, style="Panel.TFrame", padding=18)
    strip_panel.pack(fill="both", expand=True, pady=(10, 0))
    previews: dict[int, tuple] = {}     # slot -> (canvas, [rect ids])

    def edge_hint(edge, rev, slot=None):
        if edge == "layout":
            if str(slot) in s.layout.get("sample", {}):
                return "mapped"
            return "placed" if str(slot) in s.layout.get("strips", {}) else "not set"
        if edge in ("top", "bottom"):
            return "R → L" if rev else "L → R"
        if edge in ("left", "right"):
            return "B → T" if rev else "T → B"
        return ""

    def rebuild_strips():
        for w in strip_panel.winfo_children():
            w.destroy()
        previews.clear()
        ttk.Label(strip_panel, text="Strips", style="Big.TLabel").grid(row=0, column=0, sticky="w",
                                                                     columnspan=3)
        src = "from light" if state["strips"] is not None else "saved mapping (no config read)"
        ttk.Label(strip_panel, text=src, style="PMuted.TLabel").grid(row=0, column=3, columnspan=2,
                                                                     sticky="e")
        btns = ttk.Frame(strip_panel, style="Panel.TFrame")
        btns.grid(row=0, column=5, sticky="e")
        ttk.Button(btns, text="LED layout…", command=open_layout_editor).pack(side="left", padx=(0, 6))
        ttk.Button(btns, text="Screen mapping…", command=open_mapping).pack(side="left")
        info = {t.slot: t for t in (state["strips"] or [])}
        for r, m in enumerate(s.strip_maps, start=1):
            t = info.get(m.slot)
            name = f"Slot {m.slot}" + (f" · {t.zone_name} · {t.length} LEDs" if t else "")
            ttk.Label(strip_panel, text=name, style="Panel.TLabel", width=22).grid(
                row=r, column=0, sticky="w", pady=4)
            ev = tk.StringVar(value=m.edge)
            rv = tk.BooleanVar(value=m.reverse)
            zv = tk.IntVar(value=m.zones)
            hint = tk.StringVar(value=edge_hint(m.edge, m.reverse, m.slot))
            maxz = min(255, t.length) if t else 255

            def apply(_=None, m=m, ev=ev, rv=rv, zv=zv, hint=hint, maxz=maxz):
                try:
                    z = int(zv.get())
                except (tk.TclError, ValueError):
                    return
                cur = next((x for x in s.strip_maps if x.slot == m.slot), m)
                if ev.get() == "layout" and cur.edge != "layout":
                    z = maxz                                # positions: one colour per LED
                    zv.set(z)
                new = StripMap(m.slot, ev.get(), rv.get(), max(1, min(z, maxz)))
                s.strip_maps = [new if x.slot == m.slot else x for x in s.strip_maps]
                hint.set(edge_hint(new.edge, new.reverse, new.slot))
                if new.edge == "layout":
                    use_layout_mode()

            cb = ttk.Combobox(strip_panel, textvariable=ev, values=EDGES, state="readonly", width=8)
            cb.grid(row=r, column=1, padx=6)
            cb.bind("<<ComboboxSelected>>", apply)
            ttk.Checkbutton(strip_panel, text="Reverse", variable=rv, command=apply).grid(
                row=r, column=2, padx=6)
            ttk.Label(strip_panel, textvariable=hint, style="PMuted.TLabel", width=9).grid(
                row=r, column=3)
            sp = ttk.Spinbox(strip_panel, from_=1, to=maxz, textvariable=zv, width=4, command=apply)
            sp.grid(row=r, column=4, padx=6)
            sp.bind("<KeyRelease>", apply)
            cv = tk.Canvas(strip_panel, height=16, width=200, bg=BG, highlightthickness=0)
            cv.grid(row=r, column=5, sticky="ew", padx=(6, 0))
            previews[m.slot] = (cv, [])
        if not s.strip_maps:
            ttk.Label(strip_panel, text="No strips. Press Find / Connect to read the light's config.",
                      style="PMuted.TLabel").grid(row=1, column=0, columnspan=6, sticky="w", pady=6)
        strip_panel.columnconfigure(5, weight=1)

    def draw_preview(slot, rgb: bytes | None):
        cv, rects = previews[slot]
        n = len(rgb) // 3 if rgb else 0
        w = max(cv.winfo_width(), 40)
        if len(rects) != n or (rects and cv.coords(rects[-1])[2] < w - 3):
            cv.delete("all")
            rects.clear()
            for i in range(n):
                x0 = i * w / n
                x1 = (i + 1) * w / n
                rects.append(cv.create_rectangle(x0 + 1, 1, x1 - 1, 15, outline="", fill="#000"))
        for i, rid in enumerate(rects):
            cv.itemconfigure(rid, fill="#%02x%02x%02x" % tuple(rgb[i * 3:i * 3 + 3]))

    # -- LED layout editor: where each LED sits around the monitor (front view, cm)
    editor: dict = {}

    def use_layout_mode():
        """Positions only matter in edge mode; smart / dominant give every LED one colour."""
        if s.mode != "edges":
            s.mode = "edges"
            mode_var.set(mode_names["edges"])
            push_sync()

    def open_layout_editor():
        if editor.get("win") and editor["win"].winfo_exists():
            editor["win"].lift()
            return
        lay = rl.Layout.from_dict(s.layout)
        info = {t.slot: t for t in (state["strips"] or []) if t.present}
        slots = sorted(set(info) | {m.slot for m in s.strip_maps} | set(lay.strips))
        COLORS = ["#7c6cff", "#3ecf8e", "#e0b341", "#4fb3ff", "#ef5f5f", "#c77dff", "#ff9f43", "#2ed1c4"]
        first = sorted(lay.strips) or [t for t in slots if info.get(t) and info[t].zone == "D"] or slots or [0]
        ed = dict(sel=first[0], part=0, drawing=False, drag=None, orbit=None, move=None, colours={}, surf={})
        cam = Camera()
        win = tk.Toplevel(root)
        win.title("LED layout — " + APP_NAME)
        win.configure(bg=BG)
        win.minsize(900, 540)
        editor.update(win=win, ed=ed, cam=cam, lay=lay)

        def n_leds(slot):
            if slot in info:
                return info[slot].length
            m = next((x for x in s.strip_maps if x.slot == slot), None)
            return m.zones if m else 40

        def commit():
            """Store the layout (a new dict: the engine picks it up next frame) and map drawn strips to it."""
            s.layout = {**lay.to_dict(), "sample": s.layout.get("sample", {})}    # the mapping window owns "sample"
            changed = False
            maps = []
            for m in s.strip_maps:
                if m.slot in lay.strips and lay.strips[m.slot].points and m.edge != "layout":
                    m = StripMap(m.slot, "layout", m.reverse, n_leds(m.slot))
                    changed = True
                maps.append(m)
            s.strip_maps = maps
            if changed:
                rebuild_strips()
                use_layout_mode()
            redraw()

        # canvas on the left, controls on the right
        body = ttk.Frame(win, padding=14)
        body.pack(fill="both", expand=True)
        cv = tk.Canvas(body, bg=BG, highlightthickness=1, highlightbackground=LINE, width=700, height=520,
                       cursor="fleur")
        cv.pack(side="left", fill="both", expand=True)
        side = ttk.Frame(body, style="Panel.TFrame", padding=12)
        side.pack(side="right", fill="y", padx=(12, 0))

        ttk.Label(side, text="Strip", style="Big.TLabel").pack(anchor="w")
        sel_var = tk.IntVar(value=ed["sel"])
        for slot in slots:
            t = info.get(slot)
            label = f"Slot {slot}" + (f" · {t.zone_name} · {t.length} LEDs" if t else "")
            tk.Radiobutton(side, text=label, variable=sel_var, value=slot, bg=PANEL, fg=COLORS[slot % 8],
                           selectcolor=BG, activebackground=PANEL, activeforeground=FG, anchor="w",
                           font=FONT, highlightthickness=0, bd=0,
                           command=lambda: (ed.update(sel=sel_var.get(), drawing=False, part=0), sync_surface_ui(), redraw())
                           ).pack(fill="x", pady=1)
        strip_info_var = tk.StringVar()
        ttk.Label(side, textvariable=strip_info_var, style="PMuted.TLabel", wraplength=250).pack(
            anchor="w", pady=(4, 8))

        # A data pin can feed several strips one after the other (a chain): a strip has parts, each on its own
        # surface with its own path. ed["part"] is the part being edited.
        def cur_part(create=False):
            sp = lay.strips.get(ed["sel"])
            if sp is None:
                if not create:
                    return None
                sp = lay.strips[ed["sel"]] = rl.StripPath(surface=ed["surf"].get(ed["sel"], "front"))
            parts = sp.parts()
            return parts[min(ed["part"], len(parts) - 1)]

        def path():
            return cur_part(True)

        def surface_of(slot):
            p = cur_part() if slot == ed["sel"] else None
            if p is not None and p.points:
                return p.surface
            sp = lay.strips.get(slot)
            if p is None and sp and sp.points:
                return sp.surface
            return ed["surf"].get(slot, "front")

        surface_var = tk.StringVar()
        preset_var = tk.StringVar(value="Pick a place…")
        part_var = tk.StringVar()
        count_var = tk.IntVar(value=0)

        def sync_surface_ui():
            """Show the selected part's surface, the ready-made places that fit it, and the chain's parts."""
            surf = surface_of(ed["sel"])
            surface_var.set(rl.SURFACES[surf])
            pb.configure(values=rl.SURFACE_PRESETS[surf])
            preset_var.set("Pick a place…")
            sp = lay.strips.get(ed["sel"])
            parts = [p for p in sp.parts()] if sp else []
            ed["part"] = min(ed["part"], max(0, len(parts) - 1))
            part_box.configure(values=[f"Part {i + 1}" for i in range(max(1, len(parts)))])
            part_var.set(f"Part {ed['part'] + 1}")
            counts = rl.split_counts(sp, n_leds(ed["sel"])) if sp and sp.points else []
            last = ed["part"] >= len(parts) - 1
            count_var.set(counts[ed["part"]] if ed["part"] < len(counts) else n_leds(ed["sel"]))
            count_spin.configure(state="disabled" if last else "normal")
            count_note.set("the rest of the strip" if last else "LEDs on this part")
            sync_pos_ui()

        def pick_part(_e=None):
            try:
                ed["part"] = int(part_var.get().split()[-1]) - 1
            except ValueError:
                return
            ed["drawing"] = False
            sync_surface_ui()
            redraw()

        def add_part():
            """The same data pin feeds one more strip: a new part on another surface."""
            sp = lay.strips.get(ed["sel"])
            if not sp or not sp.points:
                return
            surf = "under" if sp.parts()[-1].surface == "top" else "top"
            pts = rl.surface_preset_path(rl.SURFACE_PRESETS[surf][0], lay, surf)
            sp.more.append(rl.StripPath(pts, False, surf))
            ed["part"] = len(sp.more)
            ed["drawing"] = False
            sync_surface_ui()
            commit()
            show_surface_view(surf)

        def remove_part():
            sp = lay.strips.get(ed["sel"])
            if not sp:
                return
            idx = min(ed["part"], len(sp.parts()) - 1)
            if idx == 0:
                if sp.more:                              # the next part becomes the first
                    nxt = sp.more[0]
                    nxt.more = sp.more[1:]
                    lay.strips[ed["sel"]] = nxt
                else:
                    lay.strips.pop(ed["sel"], None)
            else:
                del sp.more[idx - 1]
            ed["part"] = max(0, idx - 1)
            ed["drawing"] = False
            sync_surface_ui()
            commit()

        def set_count(_e=None):
            sp = lay.strips.get(ed["sel"])
            try:
                v = int(count_var.get())
            except (tk.TclError, ValueError):
                return
            if sp and ed["part"] < len(sp.parts()) - 1:
                sp.parts()[ed["part"]].count = max(1, min(n_leds(ed["sel"]) - 1, v))
                commit()
                sync_surface_ui()

        def set_surface(_e=None):
            """The part goes to another surface (table, side, bottom, wall): it gets that surface's first
            ready place, so it shows at once; move it from there."""
            surf = rl.SURFACE_BY_LABEL.get(surface_var.get(), "front")
            slot = ed["sel"]
            part = cur_part()
            ed["surf"][slot] = surf
            ed["drawing"] = False
            if part is None or not part.points or part.surface != surf:
                pts = rl.surface_preset_path(rl.SURFACE_PRESETS[surf][0], lay, surf)
                part = cur_part(True)
                part.points, part.surface = pts, surf
            sync_surface_ui()
            commit()
            show_surface_view(surf)

        def show_surface_view(surf):
            """Turn the camera to face the surface when it is seen edge-on, so points can be placed on it."""
            facing = {"front": "Front", "top": "Top", "under": "Top", "left": "Left", "right": "Right",
                      "wall_left": "Left", "wall_right": "Right"}[surf]
            yaw, pitch = VIEWS[facing]
            yr, pr = math.radians(cam.yaw), math.radians(cam.pitch)
            toward = (math.sin(yr) * math.cos(pr), math.sin(pr), math.cos(yr) * math.cos(pr))   # (x, z, d)
            axis = plane_of(surf)[0]
            if abs(toward[axis]) < 0.35:                    # seen edge-on
                cam.yaw, cam.pitch = yaw, pitch
            redraw()

        def start_draw():
            path().points.clear()
            ed["drawing"] = True
            show_surface_view(path().surface)

        def finish_draw(_e=None):
            ed["drawing"] = False
            if not path().points:
                remove_part()
            else:
                commit()

        def flip():
            if path().points:
                path().flipped = not path().flipped
                commit()

        def clear():
            remove_part()

        def apply_preset(_e=None):
            surf = surface_of(ed["sel"])
            pts = rl.surface_preset_path(preset_var.get(), lay, surf)
            if pts:
                part = cur_part(True)
                part.points, part.surface = pts, surf
                ed["drawing"] = False
                commit()

        def plane_of(surf):
            """The plane of a surface in the room: (axis, value); axis 0 = x, 1 = z, 2 = d."""
            if surf in ("top",):
                return 1, lay.desk_height
            if surf == "under":
                return 1, lay.desk_height - rl.UNDER_DROP
            if surf in ("left", "right", "wall_left", "wall_right"):
                return 0, rl.wall_x(lay, surf)
            return 2, rl.MONITOR_DEPTH

        row = ttk.Frame(side, style="Panel.TFrame")
        row.pack(fill="x")
        draw_btn = ttk.Button(row, text="Draw", command=start_draw)
        draw_btn.pack(side="left")
        ttk.Button(row, text="Flip", command=flip).pack(side="left", padx=4)
        ttk.Button(row, text="Clear", command=clear).pack(side="left")
        ttk.Label(side, text="Chain: one data pin, several strips", style="PMuted.TLabel").pack(anchor="w", pady=(10, 0))
        prow = ttk.Frame(side, style="Panel.TFrame")
        prow.pack(fill="x")
        part_box = ttk.Combobox(prow, textvariable=part_var, values=["Part 1"], state="readonly", width=8)
        part_box.pack(side="left")
        part_box.bind("<<ComboboxSelected>>", pick_part)
        ttk.Button(prow, text="+ Part", width=7, command=add_part).pack(side="left", padx=4)
        ttk.Button(prow, text="− Part", width=7, command=remove_part).pack(side="left")
        crow = ttk.Frame(side, style="Panel.TFrame")
        crow.pack(fill="x", pady=(4, 0))
        count_spin = ttk.Spinbox(crow, from_=1, to=600, increment=1, textvariable=count_var, width=6,
                                 command=set_count)
        count_spin.pack(side="left")
        count_spin.bind("<KeyRelease>", set_count)
        count_note = tk.StringVar()
        ttk.Label(crow, textvariable=count_note, style="PMuted.TLabel").pack(side="left", padx=6)
        ttk.Label(side, text="Sits on", style="PMuted.TLabel").pack(anchor="w", pady=(10, 0))
        sb_ = ttk.Combobox(side, textvariable=surface_var, values=list(rl.SURFACES.values()), state="readonly",
                           width=26)
        sb_.pack(anchor="w")
        sb_.bind("<<ComboboxSelected>>", set_surface)
        ttk.Label(side, text="Place", style="PMuted.TLabel").pack(anchor="w", pady=(6, 0))
        pb = ttk.Combobox(side, textvariable=preset_var, values=rl.PRESETS, state="readonly", width=26)
        pb.pack(anchor="w")
        pb.bind("<<ComboboxSelected>>", apply_preset)
        ttk.Label(side, text="Position of the start (cm)", style="PMuted.TLabel").pack(anchor="w", pady=(6, 0))
        posrow = ttk.Frame(side, style="Panel.TFrame")
        posrow.pack(fill="x")
        pos_a_name, pos_b_name = tk.StringVar(value="across"), tk.StringVar(value="up")
        pos_a, pos_b = tk.DoubleVar(value=0.0), tk.DoubleVar(value=0.0)
        ttk.Label(posrow, textvariable=pos_a_name, style="PMuted.TLabel", width=9).pack(side="left")
        spin_a = ttk.Spinbox(posrow, from_=-500, to=900, increment=1, textvariable=pos_a, width=7,
                             command=lambda: set_position())
        spin_a.pack(side="left", padx=(0, 8))
        ttk.Label(posrow, textvariable=pos_b_name, style="PMuted.TLabel", width=7).pack(side="left")
        spin_b = ttk.Spinbox(posrow, from_=-500, to=900, increment=1, textvariable=pos_b, width=7,
                             command=lambda: set_position())
        spin_b.pack(side="left")
        for w_ in (spin_a, spin_b):
            w_.bind("<Return>", lambda e: set_position())
            w_.bind("<FocusOut>", lambda e: set_position())
        ttk.Label(side, text="Click a strip to select it, drag to move it. Drag a square to move one point, "
                             "right-click it to delete. Drag empty space to turn, scroll to zoom.",
                  style="PMuted.TLabel", wraplength=330, justify="left").pack(anchor="w", pady=(8, 6))
        views = ttk.Frame(side, style="Panel.TFrame")
        views.pack(fill="x", pady=(0, 6))
        for name in VIEWS:
            ttk.Button(views, text=name, width=6,
                       command=lambda n=name: (cam.set_view(n), redraw())).pack(side="left", padx=(0, 3))

        # monitor and desk sizes
        ttk.Label(side, text="Monitor & desk (cm)", style="Big.TLabel").pack(anchor="w", pady=(4, 2))
        grid = ttk.Frame(side, style="Panel.TFrame")
        grid.pack(fill="x")
        fields = [("Screen width", lay.monitor, "width", 10, 200), ("Screen height", lay.monitor, "height", 5, 150),
                  ("Screen left", lay.monitor, "x", -100, 500), ("Screen bottom", lay.monitor, "bottom", 0, 250),
                  ("Desk width", lay, "desk_width", 20, 600), ("Desk height", lay, "desk_height", 20, 200),
                  ("Desk depth", lay, "desk_depth", 20, 300), ("Wall gap (sides)", lay, "wall_gap", 0, 300),
                  ("Wall height", lay, "wall_height", 50, 400)]
        for i, (label, obj, attr, lo, hi) in enumerate(fields):
            ttk.Label(grid, text=label, style="PMuted.TLabel").grid(row=i // 3 * 2, column=i % 3, sticky="w",
                                                                   padx=(0, 8))
            var = tk.DoubleVar(value=round(getattr(obj, attr), 1))

            def changed(_e=None, obj=obj, attr=attr, var=var, lo=lo, hi=hi):
                try:
                    v = float(var.get())
                except (tk.TclError, ValueError):
                    return
                setattr(obj, attr, max(lo, min(hi, v)))
                commit()
            sp = ttk.Spinbox(grid, from_=lo, to=hi, increment=1, textvariable=var, width=7, command=changed)
            sp.grid(row=i // 3 * 2 + 1, column=i % 3, sticky="w", padx=(0, 8), pady=(0, 6))
            sp.bind("<KeyRelease>", changed)

        def import_phone():
            from tkinter import filedialog, messagebox
            fn = filedialog.askopenfilename(parent=win, title="Desk layout exported from the phone app",
                                            filetypes=[("Layout JSON", "*.json"), ("All files", "*.*")])
            if not fn:
                return
            try:
                new, notes = rl.from_phone_json(Path(fn).read_text("utf-8"))
            except Exception as e:
                messagebox.showerror("Import", f"Not a phone desk layout:\n{e}", parent=win)
                return
            lay.desk_width, lay.desk_height, lay.monitor = new.desk_width, new.desk_height, new.monitor
            lay.desk_depth = new.desk_depth
            lay.strips.update(new.strips)
            commit()
            win.destroy()                       # reopen so the size fields show the imported values
            open_layout_editor()
            got = ", ".join(f"slot {k}" for k in sorted(new.strips)) or "no strips"
            messagebox.showinfo("Import", f"Imported {got}." + ("\n\n" + "\n".join(notes) if notes else ""),
                                parent=editor["win"])

        ttk.Button(side, text="Import phone layout…", command=import_phone).pack(fill="x", pady=(8, 4))
        ttk.Button(side, text="Done", style="Accent.TButton", command=lambda: close()).pack(fill="x", pady=(4, 0))

        # -- the room in 3D: an orbit camera, surfaces drawn far to near
        SURF_COLOURS = dict(floor="#0d0f13", wall="#14171d", side="#10131a", desk="#262a33", edge="#343945")

        def world(sp, p):
            return rl.to_world(lay, sp.surface, p[0], p[1])

        def fit_camera():
            xs = [0.0, lay.desk_width, lay.monitor.x, lay.monitor.right]
            walls = any(p.surface.startswith("wall") for sp in lay.strips.values() for p in sp.parts())
            if walls:
                xs += [-lay.wall_gap, lay.desk_width + lay.wall_gap]
            span = max(max(xs) - min(xs), lay.desk_depth * 1.3, 80.0)
            cam.look_at(((min(xs) + max(xs)) / 2, lay.desk_height * 0.55 + 12, lay.desk_depth / 2), span)

        def quad(pts, fill, outline="", width=1, dash=None):
            """A flat surface from four room points; returns its distance for far-to-near drawing."""
            pr = [cam.project(p) for p in pts]
            return (sum(q[2] for q in pr) / len(pr), pr, fill, outline, width, dash)

        def scene_polys():
            W, H, D = lay.desk_width, lay.desk_height, lay.desk_depth
            g, wh = lay.wall_gap, lay.wall_height
            m = lay.monitor
            sel_surface = surface_of(ed["sel"])
            polys = []
            x0, x1 = -g - 25, W + g + 25
            polys.append(quad([(x0, 0, 0), (x1, 0, 0), (x1, 0, D + 45), (x0, 0, D + 45)], SURF_COLOURS["floor"]))
            polys.append(quad([(x0, 0, 0), (x1, 0, 0), (x1, wh, 0), (x0, wh, 0)], SURF_COLOURS["wall"],
                              ""))
            for name, xw in (("wall_left", -g), ("wall_right", W + g)):
                on = sel_surface == name
                polys.append(quad([(xw, 0, 0), (xw, wh, 0), (xw, wh, D), (xw, 0, D)], SURF_COLOURS["side"],
                                  ACCENT if on else SURF_COLOURS["edge"], 2 if on else 1))
            # table: top, front edge, sides
            polys.append(quad([(0, H, 0), (W, H, 0), (W, H, D), (0, H, D)], SURF_COLOURS["desk"],
                              ACCENT if sel_surface == "top" else SURF_COLOURS["edge"], 2 if sel_surface == "top" else 1))
            polys.append(quad([(0, H - 3, D), (W, H - 3, D), (W, H, D), (0, H, D)], "#1c1f26", SURF_COLOURS["edge"]))
            for name, xs_ in (("left", 0), ("right", W)):
                on = sel_surface == name
                polys.append(quad([(xs_, H - 3, 0), (xs_, H, 0), (xs_, H, D), (xs_, H - 3, D)], "#1c1f26",
                                  ACCENT if on else SURF_COLOURS["edge"], 2 if on else 1))
            for lx in (3, W - 3):                                  # legs
                for ld in (3, D - 3):
                    polys.append(quad([(lx - 1.5, 0, ld - 1.5), (lx + 1.5, 0, ld - 1.5), (lx + 1.5, H - 3, ld - 1.5),
                                       (lx - 1.5, H - 3, ld - 1.5)], "#181b21"))
            if sel_surface == "under":
                polys.append(quad([(0, H - rl.UNDER_DROP, 0), (W, H - rl.UNDER_DROP, 0), (W, H - rl.UNDER_DROP, D),
                                   (0, H - rl.UNDER_DROP, D)], "", ACCENT, 2, (4, 3)))
            # monitor: stand and screen
            md = rl.MONITOR_DEPTH
            polys.append(quad([(m.x + m.width / 2 - 3, H, md), (m.x + m.width / 2 + 3, H, md),
                               (m.x + m.width / 2 + 3, m.bottom, md), (m.x + m.width / 2 - 3, m.bottom, md)], "#2a2e37"))
            on = sel_surface == "front"
            polys.append(quad([(m.x, m.bottom, md), (m.right, m.bottom, md), (m.right, m.top, md), (m.x, m.top, md)],
                              "#0b0c0f", ACCENT if on else "#4a4f5a", 2))
            polys.sort(key=lambda q: -q[0])
            return polys

        def redraw():
            if not cv.winfo_exists():
                return
            cam.size = (max(cv.winfo_width(), 200), max(cv.winfo_height(), 200))
            if ed["drag"] is None and not ed["drawing"] and ed["orbit"] is None and ed["move"] is None:
                fit_camera()
            cv.delete("all")
            for _d, pr, fill, outline, width, dash in scene_polys():
                cv.create_polygon(*[c for q in pr for c in q[:2]], fill=fill, outline=outline, width=width,
                                  dash=dash) if fill else cv.create_line(
                    *[c for q in pr + pr[:1] for c in q[:2]], fill=outline, width=width, dash=dash)
            m = lay.monitor
            sx, sy, _ = cam.project(((m.x + m.right) / 2, (m.top + m.bottom) / 2, rl.MONITOR_DEPTH))
            cv.create_text(sx, sy, text=f"screen\n{m.width:.0f} × {m.height:.0f} cm", fill=MUTED,
                           font=("Segoe UI", 9), justify="center")
            # strips, the selected one on top
            for slot in sorted(lay.strips, key=lambda x: x == ed["sel"]):
                sp0 = lay.strips[slot]
                if not sp0.points:
                    continue
                selected = slot == ed["sel"]
                col = COLORS[slot % 8]
                n = n_leds(slot)
                live = ed["colours"].get(slot)
                offset, prev_end = 0, None
                for pi, (sp, leds) in enumerate(rl.chain_leds(sp0, n)):
                    current = selected and pi == ed["part"]
                    px = [cam.project(world(sp, p)) for p in sp.points]
                    if len(px) > 1:
                        cv.create_line(*[c for q in px for c in q[:2]], fill=col if selected else "#4a4f5a",
                                       width=4 if current else (3 if selected else 2), capstyle="round",
                                       joinstyle="round")
                    for i, p in enumerate(leds):
                        x, y, depth = cam.project(world(sp, p))
                        r = max(2.5, min(7.0, cam.scale_at(world(sp, p)) * 0.9))
                        k = offset + i
                        fill = ("#%02x%02x%02x" % tuple(live[k * 3:k * 3 + 3])
                                if live and len(live) >= 3 * n else col)
                        cv.create_oval(x - r, y - r, x + r, y + r, fill=fill, outline=col if live else "")
                    if leds:
                        x, y, _ = cam.project(world(sp, leds[0]))
                        if pi == 0:                                # LED 1: where the data wire goes in
                            cv.create_oval(x - 9, y - 9, x + 9, y + 9, outline=col, width=2)
                            cv.create_text(x, y - 17, text=f"{slot} · IN", fill=col, font=("Segoe UI Semibold", 8))
                        else:                                      # the chain carries on here: wire from the last part
                            cv.create_text(x, y - 14, text=f"{slot} · part {pi + 1}", fill=col,
                                           font=("Segoe UI Semibold", 8))
                            if prev_end:
                                cv.create_line(prev_end[0], prev_end[1], x, y, fill=col, dash=(3, 4))
                        ex, ey, _ = cam.project(world(sp, leds[-1]))
                        prev_end = (ex, ey)
                    offset += len(leds)
                    if current:
                        for x, y, _ in px:
                            cv.create_rectangle(x - 5, y - 5, x + 5, y + 5, outline=FG, fill=BG, width=1.5)
            sp0 = lay.strips.get(ed["sel"])
            part = cur_part()
            txt = rl.strip_info(n_leds(ed["sel"]), sum(rl.path_length(p.points) for p in sp0.parts())
                                if sp0 else 0)
            if part and part.points:
                label = rl.SURFACES[part.surface]
                if len(sp0.parts()) > 1:
                    label = f"Part {ed['part'] + 1} of {len(sp0.parts())} · {label}"
                txt = label + " · " + txt
            if ed["drawing"]:
                txt = "Drawing — click the points, right-click or Enter to finish.\n" + txt
            strip_info_var.set(txt)
            draw_btn.configure(text="Finish" if ed["drawing"] else "Draw",
                               command=finish_draw if ed["drawing"] else start_draw)

        def hit(x, y):
            sp = cur_part()
            if not sp:
                return None
            for i, p in enumerate(sp.points):
                px, py, _ = cam.project(world(sp, p))
                if abs(px - x) <= 9 and abs(py - y) <= 9:
                    return i
            return None

        def seg_dist(px, py, ax, ay, bx, by):
            dx, dy = bx - ax, by - ay
            l2 = dx * dx + dy * dy
            t = 0.0 if l2 == 0 else max(0.0, min(1.0, ((px - ax) * dx + (py - ay) * dy) / l2))
            return math.hypot(px - (ax + dx * t), py - (ay + dy * t))

        def hit_part(x, y):
            """The strip part under the mouse (any strip): (slot, part index), the one being edited first."""
            best = None
            for slot, sp0 in lay.strips.items():
                for pi, part in enumerate(sp0.parts()):
                    if not part.points:
                        continue
                    pr = [cam.project(world(part, p)) for p in part.points]
                    if len(pr) == 1:
                        d = math.hypot(pr[0][0] - x, pr[0][1] - y)
                    else:
                        d = min(seg_dist(x, y, a[0], a[1], b[0], b[1]) for a, b in zip(pr, pr[1:]))
                    if slot == ed["sel"] and pi == ed["part"]:
                        d -= 4                                   # a tie goes to the part being edited
                    if d <= 10 and (best is None or d < best[0]):
                        best = (d, slot, pi)
            return best[1:] if best else None

        def select_part(slot, pi):
            ed.update(sel=slot, part=pi, drawing=False)
            sel_var.set(slot)
            sync_surface_ui()
            redraw()

        def plane_point(x, y):
            """The (a, b) under the mouse on the selected part's surface, not snapped; None when it misses."""
            surf = surface_of(ed["sel"])
            axis, value = plane_of(surf)
            h_ = cam.hit_plane(x, y, axis, value)
            if h_ is None:
                return None
            a, b = rl.from_plane(lay, surf, h_[0], h_[1], h_[2])
            return float(a), float(b)

        def translate(part, orig, da, db):
            """Move a part to its original points shifted by (da, db), kept on its surface."""
            a0, a1, b0, b1 = rl.surface_rect(lay, part.surface)
            da = max(a0 - min(p[0] for p in orig), min(a1 - max(p[0] for p in orig), da))
            db = max(b0 - min(p[1] for p in orig), min(b1 - max(p[1] for p in orig), db))
            da, db = round(da * 2) / 2, round(db * 2) / 2
            part.points = [(p[0] + da, p[1] + db) for p in orig]

        def sync_pos_ui():
            part = cur_part()
            surf = surface_of(ed["sel"])
            names = {"top": ("across", "depth"), "under": ("across", "depth"), "front": ("across", "height")}.get(
                surf, ("depth", "height"))
            pos_a_name.set(names[0])
            pos_b_name.set(names[1])
            if part and part.points:
                pos_a.set(round(part.points[0][0], 1))
                pos_b.set(round(part.points[0][1], 1))

        def set_position(_e=None):
            """Typed position of the part's first point: the whole part moves there."""
            part = cur_part()
            if not part or not part.points:
                return
            try:
                ta, tb = float(pos_a.get()), float(pos_b.get())
            except (tk.TclError, ValueError):
                return
            first = part.points[0]
            if abs(ta - first[0]) < 0.05 and abs(tb - first[1]) < 0.05:
                return
            translate(part, list(part.points), ta - first[0], tb - first[1])
            commit()
            sync_pos_ui()

        def snapped(x, y):
            """The point on the selected part's surface under the mouse, or None when the click misses it."""
            surf = surface_of(ed["sel"])
            axis, value = plane_of(surf)
            hit_ = cam.hit_plane(x, y, axis, value)
            if hit_ is None:
                return None
            px_cm = 1.0 / max(cam.scale_at(hit_), 1e-3)
            a, b = rl.from_plane(lay, surf, hit_[0], hit_[1], hit_[2])
            return rl.snap_on(surf, (float(a), float(b)), lay, radius=10 * px_cm)

        def on_press(e):
            if ed["drawing"]:
                p = snapped(e.x, e.y)
                if p is not None:
                    path().points.append(p)
                redraw()
                return
            i = hit(e.x, e.y)
            if i is not None:                                   # a point of the part being edited: move that point
                ed["drag"] = i
                return
            hp = hit_part(e.x, e.y)
            if hp is not None:                                  # a strip: select it, drag moves all of it
                if hp != (ed["sel"], ed["part"]):
                    select_part(*hp)
                p0 = plane_point(e.x, e.y)
                part = cur_part()
                if p0 is not None and part:
                    ed["move"] = (p0, list(part.points))
                return
            ed["orbit"] = (e.x, e.y)

        def on_motion(e):
            if ed["move"] is not None:
                p = plane_point(e.x, e.y)
                part = cur_part()
                if p is not None and part:
                    p0, orig = ed["move"]
                    translate(part, orig, p[0] - p0[0], p[1] - p0[1])
                    redraw()
            elif ed["drag"] is not None:
                p = snapped(e.x, e.y)
                if p is not None:
                    path().points[ed["drag"]] = p
                    redraw()
            elif ed["orbit"] is not None:
                ox, oy = ed["orbit"]
                cam.orbit(-(e.x - ox) * 0.4, (e.y - oy) * 0.4)
                ed["orbit"] = (e.x, e.y)
                redraw()

        def on_release(_e):
            ed["orbit"] = None
            if ed["move"] is not None or ed["drag"] is not None:
                ed["move"] = None
                ed["drag"] = None
                commit()
                sync_pos_ui()

        def on_right(e):
            if ed["drawing"]:
                finish_draw()
                return
            i = hit(e.x, e.y)
            if i is not None:
                del path().points[i]
                if not path().points:
                    remove_part()
                else:
                    commit()

        def on_wheel(e):
            cam.zoom_by(1.1 if e.delta > 0 else 1 / 1.1)
            redraw()

        cv.bind("<ButtonPress-1>", on_press)
        cv.bind("<B1-Motion>", on_motion)
        cv.bind("<ButtonRelease-1>", on_release)
        cv.bind("<Button-3>", on_right)
        cv.bind("<MouseWheel>", on_wheel)
        cv.bind("<Configure>", lambda e: redraw())
        sync_surface_ui()
        win.bind("<Return>", finish_draw)
        win.bind("<Escape>", finish_draw)

        def close():
            if ed["drawing"]:
                finish_draw()
            s.save()
            win.destroy()
        win.protocol("WM_DELETE_WINDOW", close)
        editor["redraw"] = redraw
        strip_info_var.set("two lines of room\nfor the hint")
        win.update_idletasks()                  # fix the size, so a longer hint never resizes the canvas
        win.geometry(f"{win.winfo_reqwidth()}x{win.winfo_reqheight() + 36}")
        win.after(50, redraw)

    # -- Screen mapping: where on the picture each strip's LEDs take their colour from
    mapping: dict = {}

    def open_mapping():
        if mapping.get("win") and mapping["win"].winfo_exists():
            mapping["win"].lift()
            return
        from PIL import Image, ImageGrab, ImageTk
        lay = rl.Layout.from_dict(s.layout)
        info = {t.slot: t for t in (state["strips"] or []) if t.present}
        slots = sorted(set(info) | {m.slot for m in s.strip_maps} | set(lay.sample) | set(lay.strips))
        mapped = [x for x in slots if lay.has(x)]
        desk = [x for x in slots if info.get(x) and info[x].zone == "D"]
        ms = dict(sel=(mapped or desk or slots or [0])[0], drawing=False, drag=None, colours={}, photo=None,
                  img_box=(0, 0, 1, 1))
        mon_i = max(0, mon_labels.index(mon_var.get())) if mon_var.get() in mon_labels else 0
        mon = mons[mon_i] if mon_i < len(mons) else None

        win = tk.Toplevel(root)
        win.title("Screen mapping — " + APP_NAME)
        win.configure(bg=BG)
        win.minsize(1000, 600)
        mapping.update(win=win, ms=ms)

        def n_leds(slot):
            if slot in info:
                return info[slot].length
            m = next((x for x in s.strip_maps if x.slot == slot), None)
            return m.zones if m else 40

        def sp():
            return lay.sample.setdefault(ms["sel"], rl.SamplePath())

        def placed(slot):
            """In the LED layout but not mapped here: shown where it samples now."""
            return slot not in lay.sample and slot in lay.strips and bool(lay.strips[slot].points)

        def adopt():
            """Start adjusting a placed strip here: its layout path becomes its screen mapping."""
            if placed(ms["sel"]):
                lay.sample[ms["sel"]] = rl.sample_from_layout(lay, ms["sel"])

        def commit():
            """Only the "sample" part is ours; the layout editor owns the rest."""
            s.layout = {**s.layout, "sample": lay.to_dict()["sample"]}
            changed = False
            maps = []
            for m in s.strip_maps:
                if m.slot in lay.sample and lay.sample[m.slot].points and m.edge != "layout":
                    m = StripMap(m.slot, "layout", m.reverse, n_leds(m.slot))
                    changed = True
                maps.append(m)
            s.strip_maps = maps
            rebuild_strips()
            if changed:
                use_layout_mode()
            redraw()

        body = ttk.Frame(win, padding=14)
        body.pack(fill="both", expand=True)
        cv = tk.Canvas(body, bg="#000", highlightthickness=0, width=760, height=480, cursor="crosshair")
        cv.pack(side="left", fill="both", expand=True)
        side = ttk.Frame(body, style="Panel.TFrame", padding=12)
        side.pack(side="right", fill="y", padx=(12, 0))

        ttk.Label(side, text="Strip", style="Big.TLabel").pack(anchor="w")
        sel_var = tk.IntVar(value=ms["sel"])
        for slot in slots:
            t = info.get(slot)
            label = f"Slot {slot}" + (f" · {t.zone_name} · {t.length} LEDs" if t else "")
            tk.Radiobutton(side, text=label, variable=sel_var, value=slot, bg=PANEL, fg=FG, selectcolor=BG,
                           activebackground=PANEL, activeforeground=FG, anchor="w", font=FONT,
                           highlightthickness=0, bd=0,
                           command=lambda: (ms.update(sel=sel_var.get(), drawing=False), sync_size(), redraw())
                           ).pack(fill="x", pady=1)
        hint_var = tk.StringVar()
        ttk.Label(side, textvariable=hint_var, style="PMuted.TLabel", wraplength=260).pack(anchor="w", pady=(4, 8))

        def start_draw():
            sp().points.clear()
            ms["drawing"] = True
            redraw()

        def finish_draw(_e=None):
            ms["drawing"] = False
            if not sp().points:
                lay.sample.pop(ms["sel"], None)
            commit()

        def flip():
            adopt()
            if sp().points:
                sp().flipped = not sp().flipped
                commit()

        def clear():
            lay.sample.pop(ms["sel"], None)
            ms["drawing"] = False
            commit()

        def apply_preset(_e=None):
            pts = rl.screen_preset(preset_var.get())
            if pts:
                size = lay.sample[ms["sel"]].size if ms["sel"] in lay.sample else None
                lay.sample[ms["sel"]] = rl.SamplePath(pts, False, size)
                ms["drawing"] = False
                commit()

        row = ttk.Frame(side, style="Panel.TFrame")
        row.pack(fill="x")
        draw_btn = ttk.Button(row, text="Draw", command=start_draw)
        draw_btn.pack(side="left")
        ttk.Button(row, text="Flip", command=flip).pack(side="left", padx=4)
        ttk.Button(row, text="Clear", command=clear).pack(side="left")
        ttk.Label(side, text="Preset", style="PMuted.TLabel").pack(anchor="w", pady=(10, 0))
        preset_var = tk.StringVar(value="Pick an area…")
        pb = ttk.Combobox(side, textvariable=preset_var, values=rl.SCREEN_PRESETS, state="readonly", width=26)
        pb.pack(anchor="w")
        pb.bind("<<ComboboxSelected>>", apply_preset)

        ttk.Label(side, text="Sample size", style="PMuted.TLabel").pack(anchor="w", pady=(12, 0))
        size_txt = tk.StringVar()
        ttk.Label(side, textvariable=size_txt, style="Panel.TLabel").pack(anchor="e")
        size_var = tk.DoubleVar(value=s.depth)

        def size_changed(_=None):
            v = round(float(size_var.get()), 3)
            size_txt.set(f"{v * 100:.0f}% of the screen")
            if placed(ms["sel"]) and abs(v - s.depth) > 0.004:
                adopt()
            if ms["sel"] in lay.sample and lay.sample[ms["sel"]].points:
                lay.sample[ms["sel"]].size = v
                redraw()
        ttk.Scale(side, from_=0.02, to=0.40, variable=size_var, command=size_changed, length=240).pack(anchor="w")
        ttk.Label(side, text="Each LED averages an area this big around its point.", style="PMuted.TLabel",
                  wraplength=260).pack(anchor="w")

        def sync_size():
            cur = lay.sample.get(ms["sel"])
            size_var.set(cur.size if cur and cur.size else s.depth)
            size_txt.set(f"{size_var.get() * 100:.0f}% of the screen")

        show_var = tk.BooleanVar(value=True)
        ttk.Checkbutton(side, text="Show sample areas", variable=show_var, command=lambda: redraw()).pack(
            anchor="w", pady=(10, 0))
        ttk.Label(side, text="Drag a side (its line or LEDs) to move that side; Shift+drag moves the whole "
                             "strip. Drag a white square to move that corner or end. Double-click the line "
                             "to add a bend, right-click a square to remove it. Draw: click from where LED 1 (the data-in end) should look to "
                             "where the last LED should look, right-click to finish. Clear hands a strip "
                             "back to the LED layout.",
                  style="PMuted.TLabel", wraplength=260, justify="left").pack(anchor="w", pady=(10, 10))
        ttk.Button(side, text="Done", style="Accent.TButton", command=lambda: close()).pack(
            side="bottom", fill="x")

        # -- the picture: a fresh screenshot twice a second
        def grab():
            if not win.winfo_exists():
                return
            W, H = max(cv.winfo_width(), 200), max(cv.winfo_height(), 200)
            if mon:
                try:
                    img = ImageGrab.grab((mon.left, mon.top, mon.left + mon.width, mon.top + mon.height),
                                         all_screens=True)
                except Exception:
                    img = Image.new("RGB", (16, 9))
            else:
                img = Image.new("RGB", (16, 9))
            pad = 28                                # room around the picture to grab its edges and corners
            k = min((W - 2 * pad) / img.width, (H - 2 * pad) / img.height)
            w, h = max(1, int(img.width * k)), max(1, int(img.height * k))
            ms["photo"] = ImageTk.PhotoImage(img.resize((w, h), Image.BILINEAR))
            x0, y0 = (W - w) // 2, (H - h) // 2
            ms["img_box"] = (x0, y0, w, h)
            redraw()
            win.after(500, grab)

        def to_px(p):
            x0, y0, w, h = ms["img_box"]
            return x0 + p[0] * w, y0 + p[1] * h

        def to_uv(x, y):
            x0, y0, w, h = ms["img_box"]
            return (x - x0) / w, (y - y0) / h

        def redraw():
            if not cv.winfo_exists():
                return
            cv.delete("all")
            x0, y0, w, h = ms["img_box"]
            if ms["photo"]:
                cv.create_image(x0, y0, image=ms["photo"], anchor="nw")
            aspect = w / max(h, 1)
            shown = set(lay.sample) | {x for x in lay.strips if placed(x)}
            for slot in sorted(shown, key=lambda x: x == ms["sel"]):
                from_layout = placed(slot)
                path = rl.sample_from_layout(lay, slot) if from_layout else lay.sample[slot]
                if not path.points:
                    continue
                selected = slot == ms["sel"]
                n = n_leds(slot)
                leds = rl.placed_uv(lay, slot, n) if from_layout else rl.led_positions(path, n, aspect=aspect)
                size = path.size or s.depth
                hw, hh = size * w / 2, size * h / 2
                live = ms["colours"].get(slot)
                px = [to_px(p) for p in path.points]
                if len(px) > 1:
                    cv.create_line(*[c for p in px for c in p], fill="#ffffff" if selected else "#8b919c",
                                   width=2 if selected else 1, dash=() if selected else (4, 3))
                # the area an LED averages, kept inside the picture: drawn for LEDs far enough apart to tell
                # the boxes apart, always for the first and the last
                gap = max((math.dist(to_px(leds[i - 1]), to_px(leds[i])) for i in range(1, len(leds))), default=1)
                every = max(1, math.ceil(min(hw, hh) * 2 / max(gap, 1)))
                for i, p in enumerate(leds):
                    x, y = to_px(p)
                    if selected and show_var.get() and (i % every == 0 or i == len(leds) - 1):
                        cx = min(max(x, x0 + hw), x0 + w - hw)
                        cy = min(max(y, y0 + hh), y0 + h - hh)
                        cv.create_rectangle(cx - hw, cy - hh, cx + hw, cy + hh, outline="#000000", width=3)
                        cv.create_rectangle(cx - hw, cy - hh, cx + hw, cy + hh, outline="#ffffff", width=1)
                    fill = ("#%02x%02x%02x" % tuple(live[i * 3:i * 3 + 3])) if live and len(live) >= 3 * n else "#ffffff"
                    r = 5 if selected else 3
                    cv.create_oval(x - r, y - r, x + r, y + r, fill=fill, outline="#000000")
                if leds:
                    x, y = to_px(leds[0])
                    label = f"Slot {slot} · LED 1" + (" · from LED layout" if from_layout else "")
                    tid = cv.create_text(x + 12, y - 12, text=label, fill="#ffffff", anchor="w",
                                         font=("Segoe UI Semibold", 9))
                    bx = cv.bbox(tid)
                    cv.tag_lower(cv.create_rectangle(bx[0] - 4, bx[1] - 2, bx[2] + 4, bx[3] + 2, fill="#000000",
                                                     outline=""), tid)
                if selected:
                    for x, y in px:
                        cv.create_rectangle(x - 7, y - 7, x + 7, y + 7, outline="#000000", fill="#ffffff", width=2)
            cur = lay.sample.get(ms["sel"])
            if ms["drawing"]:
                hint_var.set("Drawing — click points on the picture, right-click or Enter to finish.")
            elif cur and cur.points:
                hint_var.set(f"{n_leds(ms['sel'])} LEDs mapped to the screen.")
            elif placed(ms["sel"]):
                hint_var.set("From the LED layout: the dots show where its LEDs sample now. Drag a point, "
                             "Flip or change the size to adjust it here.")
            else:
                hint_var.set("Not mapped yet: pick a preset or Draw.")
            draw_btn.configure(text="Finish" if ms["drawing"] else "Draw",
                               command=finish_draw if ms["drawing"] else start_draw)

        def shown(slot):
            """The path as drawn on the picture (a placed strip: its layout path put on the screen)."""
            return rl.sample_from_layout(lay, slot) if placed(slot) else lay.sample.get(slot)

        def hit(x, y):
            """Index of the selected strip's point under the mouse."""
            cur = shown(ms["sel"])
            if not cur:
                return None
            for i, p in enumerate(cur.points):
                px, py = to_px(p)
                if abs(px - x) <= 12 and abs(py - y) <= 12:
                    return i
            return None

        def on_strip(slot, x, y):
            """Distance in px from the mouse to a strip's line or LED dots, or None when it has none."""
            cur = shown(slot)
            if not cur or not cur.points:
                return None
            px = [to_px(p) for p in cur.points]
            d = min((seg_dist((x, y), a, b) for a, b in zip(px, px[1:])), default=math.dist((x, y), px[0]))
            _, _, w, h = ms["img_box"]
            n = n_leds(slot)
            leds = rl.placed_uv(lay, slot, n) if placed(slot) else rl.led_positions(cur, n, aspect=w / max(h, 1))
            return min([d] + [math.dist((x, y), to_px(p)) for p in leds])

        def seg_dist(p, a, b):
            q = rl._nearest_on_segment(p, a, b)
            return math.dist(p, q)

        def strip_at(x, y):
            """The strip under the mouse, the selected one first."""
            order = [ms["sel"]] + [t for t in sorted(set(lay.sample) | set(lay.strips)) if t != ms["sel"]]
            for t in order:
                d = on_strip(t, x, y)
                if d is not None and d <= 10:
                    return t
            return None

        def select(slot):
            if slot != ms["sel"]:
                ms["sel"] = slot
                sel_var.set(slot)
                sync_size()

        def snapped(x, y):
            _, _, w, h = ms["img_box"]
            return rl.snap_screen(to_uv(x, y), 10 / max(w, 1), 10 / max(h, 1))

        def with_twins(pts, idx):
            """The points to move together: a loop's start and end sit on the same spot and stay joined."""
            return sorted({j for j, q in enumerate(pts) for i in idx if q == pts[i]})

        def start_move(e, idx):
            adopt()
            pts = list(sp().points)
            ms["drag"] = "move"
            ms["move_from"] = (to_uv(e.x, e.y), pts, with_twins(pts, idx))
            win.configure(cursor="fleur")
            redraw()

        def on_press(e):
            if ms["drawing"]:
                sp().points.append(snapped(e.x, e.y))
                redraw()
                return
            shift = bool(e.state & 0x0001)
            i = hit(e.x, e.y)
            if i is not None and not shift:         # a white square: that corner / end
                adopt()
                ms["drag"] = i
                ms["twins"] = with_twins(sp().points, [i])
                return
            t = strip_at(e.x, e.y)
            if t is None:
                return
            select(t)
            pts = shown(t).points
            if shift or len(pts) < 2:               # Shift: the whole strip
                start_move(e, range(len(pts)))
                return
            px = [to_px(q) for q in pts]            # the side under the mouse (or the LED's side)
            k = min(range(len(px) - 1), key=lambda j: seg_dist((e.x, e.y), px[j], px[j + 1]))
            if len(pts) == 2:
                start_move(e, [0, 1])
            else:
                start_move(e, [k, k + 1])

        def on_motion(e):
            if ms["drag"] == "move":
                (u0, v0), pts, idx = ms["move_from"]
                u1, v1 = to_uv(e.x, e.y)
                moving = [pts[j] for j in idx]
                # the moved points stay on the picture
                du = min(max(u1 - u0, -min(q[0] for q in moving)), 1 - max(q[0] for q in moving))
                dv = min(max(v1 - v0, -min(q[1] for q in moving)), 1 - max(q[1] for q in moving))
                sp().points = [(round(q[0] + du, 4), round(q[1] + dv, 4)) if j in idx else q
                               for j, q in enumerate(pts)]
                redraw()
            elif ms["drag"] is not None:
                q = snapped(e.x, e.y)
                for j in ms.get("twins") or [ms["drag"]]:
                    sp().points[j] = q
                redraw()

        def on_release(_e):
            if ms["drag"] is not None:
                ms["drag"] = None
                win.configure(cursor="")
                commit()

        def on_hover(e):
            if ms["drawing"] or ms["drag"] is not None:
                return
            if hit(e.x, e.y) is not None:
                cv.configure(cursor="sizing")
            elif strip_at(e.x, e.y) is not None:
                cv.configure(cursor="fleur")
            else:
                cv.configure(cursor="crosshair")

        def on_double(e):
            """Double-click on the selected line: a new point there, to bend it."""
            if ms["drawing"]:
                return
            cur = shown(ms["sel"])
            if not cur or len(cur.points) < 2 or (on_strip(ms["sel"], e.x, e.y) or 99) > 10:
                return
            adopt()
            pts = sp().points
            px = [to_px(p) for p in pts]
            k = min(range(len(px) - 1), key=lambda i: seg_dist((e.x, e.y), px[i], px[i + 1]))
            pts.insert(k + 1, snapped(e.x, e.y))
            commit()

        def on_right(e):
            if ms["drawing"]:
                finish_draw()
                return
            i = hit(e.x, e.y)
            if i is not None:
                adopt()
                del sp().points[i]
                if not sp().points:
                    lay.sample.pop(ms["sel"], None)
                commit()

        cv.bind("<ButtonPress-1>", on_press)
        cv.bind("<B1-Motion>", on_motion)
        cv.bind("<ButtonRelease-1>", on_release)
        cv.bind("<Button-3>", on_right)
        cv.bind("<Motion>", on_hover)
        cv.bind("<Double-Button-1>", on_double)
        win.bind("<Return>", finish_draw)
        win.bind("<Escape>", finish_draw)
        root.bind_all("<ButtonRelease-1>", lambda e: commit() if str(e.widget).startswith(str(side)) and
                      isinstance(e.widget, ttk.Scale) and win.winfo_exists() else None, add="+")

        def close():
            if ms["drawing"]:
                finish_draw()
            commit()
            s.save()
            win.destroy()
        win.protocol("WM_DELETE_WINDOW", close)
        mapping["redraw"] = redraw
        sync_size()
        hint_var.set("\n".join(["room for the longest hint"] * 5))
        win.update_idletasks()                  # fix the size, so a shorter hint never moves the picture
        win.geometry(f"{win.winfo_reqwidth()}x{win.winfo_reqheight()}")
        win.after(80, grab)

    def mapping_colours(preview: dict):
        ms = mapping.get("ms")
        if not ms or not mapping["win"].winfo_exists():
            return
        ms["colours"] = dict(preview)
        if ms["drag"] is None:
            mapping["redraw"]()

    def editor_colours(preview: dict):
        ed = editor.get("ed")
        if not ed or not editor["win"].winfo_exists():
            return
        ed["colours"] = dict(preview)
        if ed["drag"] is None:
            editor["redraw"]()

    # -- actions
    def on_link_line(line):
        if line.startswith("STATE"):
            post(check_live)
        elif line.startswith("SYNC|"):
            post(lambda: apply_sync(line))

    def check_live():
        eng = state["engine"]
        if not eng:
            return
        if link.live == "screen":
            state["seen_screen"] = True
        elif state["seen_screen"] and link.live in ("off", "music"):
            stop(send_stop=False)
            set_status(f"Light ended live mode ({link.live}). Press Start to take over again.", BAD)

    link.on_line = on_link_line
    link.on_close = lambda: post(lambda: None)

    def connect_to(light: LightInfo):
        """Worker thread: read the config over TCP, then update the UI."""
        strips, err = None, None
        try:
            link.connect(light.ip, light.tcp_port)
            strips = link.get_config()
        except Exception as e:
            err = f"{type(e).__name__}: {e}"

        def done():
            state["light"] = light
            s.ip = light.ip
            ip_var.set(light.ip)
            state["strips"] = strips
            s.build_maps(strips)
            rebuild_strips()
            find_btn.state(["!disabled"])
            conn_btn.state(["!disabled"])
            if err:
                set_status(f"Light at {light.ip} — config not read ({err}); using saved mapping",
                           "#e0b341")
            else:
                n = sum(1 for t in strips if t.present)
                set_status(f"Connected · {n} strips", GOOD)
            if args.start and not state["engine"]:
                args.start = False
                start()
        post(done)

    def busy(text):
        set_status(text, ACCENT)
        find_btn.state(["disabled"])
        conn_btn.state(["disabled"])

    def do_find():
        busy("Looking for your light…")
        manual = ip_var.get().strip()

        def work():
            lights = discover(extra_targets=[manual] if manual else None)
            if lights:
                connect_to(lights[0])
            else:
                def fail():
                    set_status("Can’t find your light. Open More Settings and enter its address.", BAD)
                    find_btn.state(["!disabled"])
                    conn_btn.state(["!disabled"])
                post(fail)
        threading.Thread(target=work, daemon=True).start()

    def do_connect():
        ip = ip_var.get().strip()
        if not ip:
            do_find()
            return
        busy("Connecting…")
        threading.Thread(target=lambda: connect_to(find_light(ip)), daemon=True).start()

    def engine_stopped(eng):
        def ui():
            if state["engine"] is eng:
                state["engine"] = None
                start_btn.configure(text="Start Syncing", style="Accent.TButton")
                snap = eng.snapshot()
                if snap.error and snap.packets == 0:
                    set_status("Capture failed: " + snap.error, BAD)
        post(ui)

    def start():
        ip = ip_var.get().strip() or (state["light"].ip if state["light"] else "")
        if not ip:
            set_status("Find the light or enter its IP first.", BAD)
            return
        if not any(m.edge != "off" for m in s.strip_maps):
            set_status("All strips are off — map at least one strip to a screen edge.", BAD)
            return
        s.ip = ip
        s.monitor = max(0, mon_labels.index(mon_var.get())) if mon_var.get() in mon_labels else 0
        s.backend = be_var.get()
        state["seen_screen"] = False
        eng = ScreenEngine(ip, s, on_stopped=engine_stopped)
        state["engine"] = eng
        eng.start()                         # START flag burst happens on every start
        start_btn.configure(text="Stop Syncing", style="Stop.TButton")
        set_status("Syncing your screen", GOOD)

    def stop(send_stop=True):
        eng = state["engine"]
        state["engine"] = None
        if eng:
            eng.stop()
            eng.join(2)
            if send_stop:
                link.send_line("LIVE_STOP")
        start_btn.configure(text="Start Syncing", style="Accent.TButton")
        fps_var.set("")
        if send_stop:
            set_status("Stopped", MUTED)

    find_btn.configure(command=do_find)
    conn_btn.configure(command=do_connect)
    start_btn.configure(command=lambda: stop() if state["engine"] else start())
    ip_entry.bind("<Return>", lambda e: do_connect())

    def tick():
        while ui_queue:
            try:
                ui_queue.pop(0)()
            except Exception as e:
                print("ui error:", e)
        eng = state["engine"]
        if eng:
            snap = eng.snapshot()
            fps_var.set(f"{snap.backend}  ·  {snap.fps:.0f} fps"
                        + (f"  ·  capture {snap.capture_fps:.0f}" if snap.capture_fps < snap.fps - 1 else "")
                        + (f"  ·  {snap.dominant}" if snap.dominant else ""))
            for slot, rgb in snap.preview.items():
                if slot in previews:
                    draw_preview(slot, rgb)
            editor["frame"] = editor.get("frame", 0) + 1
            if editor["frame"] % 3 == 0:                # ~7 fps is plenty for the editor
                editor_colours(snap.preview)
                mapping_colours(snap.preview)
            if snap.error:
                set_status("Warning: " + snap.error, "#e0b341")
        root.after(50, tick)

    def on_close():
        stop()
        s.save()
        link.close()
        root.destroy()

    root.protocol("WM_DELETE_WINDOW", on_close)
    s.build_maps(None)
    rebuild_strips()
    root.after(50, tick)
    if args.advanced:                     # testing aid: start with "More settings" open
        root.after(100, toggle_adv)
    if args.open_layout:    # testing aid: open the LED layout window and screenshot that
        root.after(300, open_layout_editor)
        if args.selftest_move:      # testing aid: click strip 1 and drag it 60 px to the right
            def selftest():
                def canvases(w):
                    for c in w.winfo_children():
                        if isinstance(c, tk.Canvas):
                            yield c
                        yield from canvases(c)
                cv_ = next(canvases(editor["win"]))
                lay_, cam_, ed_ = editor["lay"], editor["cam"], editor["ed"]
                part = lay_.strips[1].parts()[0]
                a, b = part.points[0], part.points[1]
                mid = ((a[0] + b[0]) / 2, (a[1] + b[1]) / 2)
                sx, sy, _ = cam_.project(rl.to_world(lay_, part.surface, *mid))
                before = list(part.points)
                cv_.event_generate("<ButtonPress-1>", x=int(sx), y=int(sy))
                for k in range(1, 7):
                    cv_.event_generate("<B1-Motion>", x=int(sx) + 10 * k, y=int(sy))
                cv_.event_generate("<ButtonRelease-1>", x=int(sx) + 60, y=int(sy))
                root.update()
                print("selftest sel", ed_["sel"], "part", ed_["part"])
                print("selftest before", before[:2])
                print("selftest after ", editor["lay"].strips[1].parts()[0].points[:2])
            root.after(1200, selftest)
    if args.screenshot:     # testing aid: capture the window then exit
        def shot():
            from PIL import ImageGrab
            tgt = editor["win"] if args.open_layout and editor.get("win") else (adv_win if args.advanced else root)
            tgt.attributes("-topmost", True)
            tgt.lift()
            root.update()
            time.sleep(0.4)
            root.update()
            x, y = tgt.winfo_rootx(), tgt.winfo_rooty()
            w, h = tgt.winfo_width(), tgt.winfo_height()
            ImageGrab.grab((x, y, x + w, y + h), all_screens=True).save(args.screenshot)
            on_close()
        root.after(int(args.screenshot_delay * 1000), shot)
    if s.ip or args.ip:
        root.after(200, do_connect)
    else:
        root.after(200, do_find)
    root.mainloop()
    return 0


# ---------------------------------------------------------------- main
def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=APP_NAME)
    p.add_argument("--ip", help="light IP (skip discovery)")
    p.add_argument("--headless", action="store_true", help="no window, print stats")
    p.add_argument("--duration", type=float, default=0, help="headless: stop after N seconds")
    p.add_argument("--backend", choices=BACKENDS, help="capture backend (default auto)")
    p.add_argument("--monitor", type=int, help="monitor index (0 = primary)")
    p.add_argument("--fps", type=int)
    p.add_argument("--brightness", type=int)
    p.add_argument("--smoothing-ms", dest="smoothing_ms", type=int)
    p.add_argument("--saturation", type=float)
    p.add_argument("--gamma", type=float)
    p.add_argument("--depth", type=float, help="edge band depth, fraction of screen (0.12)")
    p.add_argument("--no-letterbox", action="store_true")
    p.add_argument("--mode", choices=["smart", "edges", "dominant"], help="smart = one steady colour for the room (default), edges = copy each screen edge")
    p.add_argument("--area", choices=["full", "center", "top", "bottom", "left", "right"], help="smart mode: the part of the screen the colour comes from")
    p.add_argument("--speed", type=float, help="smart mode: 0 = calm .. 1 = fast")
    p.add_argument("--lock", type=float, help="dominant mode: share (0.6 = 60%%) from which the colour is shown pure")
    p.add_argument("--no-config", action="store_true", help="don't read config over TCP")
    p.add_argument("--map", help='strip mapping, e.g. "2:top:24,3:bottom:24:r"')
    p.add_argument("--start", action="store_true", help="GUI: start syncing once the light is found")
    p.add_argument("--list-monitors", action="store_true")
    p.add_argument("--open-layout", action="store_true", help=argparse.SUPPRESS)
    p.add_argument("--selftest-move", action="store_true", help=argparse.SUPPRESS)
    p.add_argument("--advanced", action="store_true", help=argparse.SUPPRESS)
    p.add_argument("--screenshot", help=argparse.SUPPRESS)
    p.add_argument("--screenshot-delay", type=float, default=3.0, help=argparse.SUPPRESS)
    args = p.parse_args(argv)
    set_dpi_aware()
    if args.list_monitors:
        for m in list_monitors():
            print(m.label(), m.device, f"at {m.left},{m.top}")
        return 0
    if args.headless:
        return run_headless(args)
    return run_gui(args)


if __name__ == "__main__":
    sys.exit(main())
