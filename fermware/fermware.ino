// ============================================================
// SMART ROOM LIGHTS — ESP32 FIRMWARE v3.0.0
// Board:     DOIT ESP32 DEVKIT V1
// Partition: "Minimal SPIFFS (1.9MB APP with OTA)"   <- needed for OTA
// Transport: Bluetooth Classic SPP (+ USB Serial for debugging)
// 4 strips, each with its own LED count (0-150), set from the phone
// Strip 1 + 2 = BED      Strip 3 + 4 = DESK
//
// Type HELP in Serial Monitor (115200, "Newline") or a Bluetooth
// terminal to see every command.
// ============================================================

#include <Arduino.h>
#include <BluetoothSerial.h>
#include <Adafruit_NeoPixel.h>
#include <EEPROM.h>
#include <Update.h>
#include <esp_timer.h>
#include <esp_ota_ops.h>
#include <stddef.h>

#if !defined(CONFIG_BT_ENABLED) || !defined(CONFIG_BLUEDROID_ENABLED)
#error Bluetooth is not enabled for this board. Select "DOIT ESP32 DEVKIT V1".
#endif

#if !defined(CONFIG_BT_SPP_ENABLED)
#error Serial Bluetooth (SPP) is not available for this board.
#endif

// ============================================================
// CONFIG
// ============================================================

#define FW_VERSION      "3.0.0"
#define PROTO_VERSION   3

#define NUM_STRIPS      4
#define MAX_PER_STRIP   150       // max LEDs per strip (phone can set 0..150)
#define DEFAULT_LEN     40        // default LEDs per strip on first boot
#define PIXEL_TYPE      (NEO_GRB + NEO_KHZ800)

// 0 = each strip on its own data pin (recommended)
// 1 = all four strips daisy-chained on ONE pin (order: BED1, BED2, DESK1, DESK2)
#define CHAINED         0

#define PIN_STRIP_1     25   // D25 -> BED 1
#define PIN_STRIP_2     26   // D26 -> BED 2
#define PIN_STRIP_3     27   // D27 -> DESK 1
#define PIN_STRIP_4     32   // D32 -> DESK 2
#define PIN_CHAIN       25   // only used when CHAINED = 1

#define PSU_MILLIAMPS   6000      // your 5V PSU rating in mA (leave ~20% headroom)

#define BED_STRIP_A     0
#define BED_STRIP_B     1
#define DESK_STRIP_A    2
#define DESK_STRIP_B    3

#define DEVICE_NAME     "RoomLights-ESP32"
#define FRAME_MS        20        // ~50 FPS rendering
#define REFRESH_MS      1000      // re-send unchanged strips once per second
#define CMD_LEN         64

// EEPROM layout
#define EEPROM_SIZE     512
#define EEPROM_MAGIC    0xA4      // main settings at address 0
#define CPRESET_ADDR    64        // custom presets block
#define CPRESET_MAGIC   0xC3
#define CPRESET_SLOTS   8
#define SAVE_DELAY_MS   2000

// Live stream
#define STREAM_DEFAULT_FPS 12
#define FRAME_BYTES     (MAX_PER_STRIP * NUM_STRIPS * 3)
#define FRAME_TEXT_LEN  (24 + ((FRAME_BYTES + 2) / 3) * 4)

// Strip test
#define TEST_MS         3000

// OTA
#define OTA_BLOCK       4096
#define OTA_TIMEOUT_MS  10000

// ============================================================
// ALL TYPES — must stay ABOVE every function
// (the Arduino IDE inserts auto-generated prototypes before the first function)
// ============================================================

struct Rgb { uint8_t r, g, b; };

struct Stop { uint8_t pos, r, g, b; };

enum DeskEffect : uint8_t {
  DESK_STATIC = 0,
  DESK_BREATHING,
  DESK_COLOR_FADE,
  DESK_COLOR_WAVE,
  DESK_RAINBOW,
  DESK_FIRE,
  DESK_OCEAN,
  DESK_AURORA,
  DESK_SUNSET,
  DESK_GALAXY,
  DESK_CYBERPUNK,
  DESK_CHILL,
  DESK_EFFECT_COUNT
};

struct BedState {
  bool     power      = false;
  Rgb      color      = { 255, 120, 50 };
  uint8_t  brightness = 35;      // user SETTING 0-100 (fades never touch this)
  uint16_t fadeMs     = 3000;

  float    level      = 0;       // live output 0-100
  float    fadeFrom   = 0;
  float    fadeTo     = 0;
  uint32_t fadeStart  = 0;
  uint32_t fadeDur    = 0;
  bool     fading     = false;
};

struct DeskState {
  bool       power      = false;
  Rgb        color      = { 0, 120, 255 };
  uint8_t    brightness = 50;
  DeskEffect effect     = DESK_STATIC;
  uint8_t    speed      = 40;
  uint8_t    intensity  = 60;
  float      level      = 0;     // smoothed output 0-100
};

struct SavedData {
  uint8_t  magic;
  uint8_t  bedPower;
  uint8_t  bedR, bedG, bedB;
  uint8_t  bedBrightness;
  uint16_t bedFadeMs;
  uint8_t  deskPower;
  uint8_t  deskR, deskG, deskB;
  uint8_t  deskBrightness;
  uint8_t  deskEffect;
  uint8_t  deskSpeed;
  uint8_t  deskIntensity;
  uint8_t  stripLen[NUM_STRIPS];
  uint8_t  stripRevMask;
  uint8_t  checksum;
};

struct CustomPreset {
  uint8_t used;
  char    name[13];              // a-z 0-9 _ , max 12 chars
  uint8_t effect;
  uint8_t r, g, b;
  uint8_t bright, speed, intensity;
};

struct CustomPresetStore {
  uint8_t      magic;
  CustomPreset slot[CPRESET_SLOTS];
  uint8_t      checksum;
};

struct Preset {
  const char* name;
  DeskEffect  effect;
  uint8_t r, g, b;
  uint8_t bright, speed, intensity;
};

struct LineReader {
  char    buf[CMD_LEN];
  uint8_t len      = 0;
  bool    overflow = false;
};

struct HelpEntry {
  const char* cmd;       // "#NAME" = section header
  const char* args;
  const char* desc;
  const char* example;
};

// ============================================================
// OBJECTS
// Created at MAX length so every pixel can be blanked at boot,
// then shrunk to the saved lengths.
// ============================================================

BluetoothSerial SerialBT;

#if CHAINED
Adafruit_NeoPixel chain(MAX_PER_STRIP * NUM_STRIPS, PIN_CHAIN, PIXEL_TYPE);
#else
Adafruit_NeoPixel strip1(MAX_PER_STRIP, PIN_STRIP_1, PIXEL_TYPE);
Adafruit_NeoPixel strip2(MAX_PER_STRIP, PIN_STRIP_2, PIXEL_TYPE);
Adafruit_NeoPixel strip3(MAX_PER_STRIP, PIN_STRIP_3, PIXEL_TYPE);
Adafruit_NeoPixel strip4(MAX_PER_STRIP, PIN_STRIP_4, PIXEL_TYPE);
Adafruit_NeoPixel* strips[NUM_STRIPS] = { &strip1, &strip2, &strip3, &strip4 };
#endif

// ============================================================
// GLOBAL DATA
// ============================================================

uint8_t stripLen[NUM_STRIPS] = { DEFAULT_LEN, DEFAULT_LEN, DEFAULT_LEN, DEFAULT_LEN };
bool    stripRev[NUM_STRIPS] = { false, false, false, false };

Rgb      fb[NUM_STRIPS][MAX_PER_STRIP];        // render buffer, PHYSICAL order (0 = data input)
Rgb      lastSent[NUM_STRIPS][MAX_PER_STRIP];  // what the LEDs currently show
bool     needPush[NUM_STRIPS] = { true, true, true, true };
uint32_t lastPush[NUM_STRIPS] = { 0, 0, 0, 0 };

BedState  bed;
DeskState desk;

SavedData         lastSaved;
CustomPresetStore cps;

bool      haveSaved       = false;
bool      settingsDirty   = false;
uint32_t  settingsDirtyAt = 0;
uint32_t  saveCount       = 0;

bool      stateDirty      = true;
uint32_t  lastStateSent   = 0;
uint32_t  lastFrame       = 0;

bool      btConnected     = false;
uint32_t  droppedCmds     = 0;
bool      replySerial     = false;

LineReader usbRx;
LineReader btRx;

// live stream
bool     streamOn         = false;
uint16_t streamIntervalMs = 1000 / STREAM_DEFAULT_FPS;
uint32_t lastStreamSent   = 0;
uint16_t frameSeq         = 0;
bool     frameChanged     = true;
uint8_t  frameRaw[FRAME_BYTES];
char     frameText[FRAME_TEXT_LEN];

// strip test
int8_t   testStrip = -1;
uint32_t testStart = 0;

// OTA
bool     otaActive      = false;
uint32_t otaSize        = 0;
uint32_t otaReceived    = 0;
uint32_t otaExpectedCrc = 0;
uint32_t otaCrc         = 0;
uint32_t otaLastData    = 0;
uint16_t otaBufLen      = 0;
uint8_t  otaBuf[OTA_BLOCK];
bool     btDraining     = false;
uint32_t btDrainLast    = 0;

// effects
float   deskPhase = 0;
float   fireAcc   = 0;
uint8_t heat[2][MAX_PER_STRIP];
uint8_t stars[2][MAX_PER_STRIP];
uint8_t sinTable[256];

const char B64[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

const char* EFFECT_NAMES[DESK_EFFECT_COUNT] = {
  "static", "breathing", "color_fade", "color_wave", "rainbow", "fire",
  "ocean", "aurora", "sunset", "galaxy", "cyberpunk", "chill"
};

// Palettes (first stop == last stop so they loop seamlessly)
const Stop PAL_FADE[]   = {{0,255,0,80},  {64,0,100,255}, {128,0,255,160}, {192,180,0,255}, {255,255,0,80}};
const Stop PAL_WAVE[]   = {{0,0,80,255},  {64,0,255,255}, {128,120,0,255}, {192,255,0,180}, {255,0,80,255}};
const Stop PAL_OCEAN[]  = {{0,0,10,60},   {80,0,60,180},  {160,0,180,255}, {210,0,255,200}, {255,0,10,60}};
const Stop PAL_AURORA[] = {{0,0,10,5},    {60,0,200,80},  {120,0,160,160}, {180,120,0,200}, {255,0,10,5}};
const Stop PAL_SUNSET[] = {{0,255,180,80},{64,255,70,20}, {128,180,20,80}, {192,50,10,100}, {255,255,180,80}};
const Stop PAL_GALAXY[] = {{0,5,0,20},    {80,60,0,140},  {160,10,20,120}, {220,120,0,160}, {255,5,0,20}};
const Stop PAL_CYBER[]  = {{0,0,220,255}, {60,0,220,255}, {100,10,0,20},   {128,255,0,150}, {188,255,0,150}, {228,10,0,20}, {255,0,220,255}};
const Stop PAL_CHILL[]  = {{0,255,40,20}, {80,255,130,40},{160,220,30,180},{210,120,20,100},{255,255,40,20}};

#define PAL(p) p, (uint8_t)(sizeof(p) / sizeof(p[0]))

// Built-in presets (r=g=b=0 -> keep the current desk colour)
const Preset PRESETS[] = {
  // NATURE
  {"ocean",        DESK_OCEAN,       0,   0,   0,  55, 25, 60},
  {"aurora",       DESK_AURORA,      0,   0,   0,  50, 20, 70},
  {"forest",       DESK_BREATHING,  30, 160,  50,  45, 12, 35},
  {"sunset",       DESK_SUNSET,      0,   0,   0,  45, 15, 60},
  {"fire",         DESK_FIRE,        0,   0,   0,  55, 60, 80},
  {"ice",          DESK_BREATHING, 140, 210, 255,  50, 15, 30},
  // ATMOSPHERIC
  {"galaxy",       DESK_GALAXY,      0,   0,   0,  40, 15, 70},
  {"midnight",     DESK_STATIC,     10,  20,  90,  20, 40, 60},
  {"purple_dream", DESK_BREATHING, 150,  40, 255,  45, 18, 50},
  {"deep_space",   DESK_GALAXY,      0,   0,   0,  25,  8, 90},
  {"neon",         DESK_CYBERPUNK,   0,   0,   0,  70, 65, 50},
  {"cyberpunk",    DESK_CYBERPUNK,   0,   0,   0,  60, 40, 80},
  // ENTERTAINMENT
  {"gaming",       DESK_COLOR_WAVE,  0,   0,   0,  75, 70, 90},
  {"movie",        DESK_GALAXY,      0,   0,   0,  15,  8, 20},
  {"party",        DESK_RAINBOW,     0,   0,   0,  80, 80, 90},
  {"arcade",       DESK_COLOR_FADE,  0,   0,   0,  70, 60, 80},
  {"chill",        DESK_CHILL,       0,   0,   0,  30, 15, 40},
  // PRODUCTIVITY
  {"focus",        DESK_STATIC,    180, 220, 255,  65, 40, 60},
  {"work",         DESK_STATIC,    255, 235, 210,  80, 40, 60},
  {"reading",      DESK_STATIC,    255, 170,  90,  60, 40, 60},
  {"calm",         DESK_BREATHING, 255, 140,  60,  35, 10, 25},
  {"night",        DESK_STATIC,     30,   0,  80,  10, 40, 60},
};
const uint8_t PRESET_COUNT = sizeof(PRESETS) / sizeof(PRESETS[0]);

// Help table (HELP / HELP <command>)
const HelpEntry HELP_TABLE[] = {
  {"#SYSTEM",         "",               "",                                    ""},
  {"HELP",            "[command]",      "List commands / details for one",     "HELP BED_COLOR"},
  {"PING",            "",               "Connection check, replies PONG",      "PING"},
  {"GET_STATE",       "",               "Current bed + desk state",            "GET_STATE"},
  {"GET_CONFIG",      "",               "Strip lengths + reverse flags",       "GET_CONFIG"},
  {"GET_INFO",        "",               "Firmware + protocol version",         "GET_INFO"},
  {"STATUS",          "",               "Uptime, memory, reset reason",        "STATUS"},
  {"LIST_EFFECTS",    "",               "Desk effect names + IDs",             "LIST_EFFECTS"},
  {"LIST_PRESETS",    "",               "Built-in preset names",               "LIST_PRESETS"},
  {"ALL_OFF",         "",               "Bed fades out, desk off",             "ALL_OFF"},
  {"FACTORY_RESET",   "",               "Erase ALL settings + presets, reboot","FACTORY_RESET"},

  {"#BED",            "",               "",                                    ""},
  {"BED_ON",          "",               "Fade bed in",                         "BED_ON"},
  {"BED_OFF",         "",               "Fade bed out",                        "BED_OFF"},
  {"BED_COLOR",       "<r> <g> <b>",    "Bed colour, 0-255 each",              "BED_COLOR 255 120 50"},
  {"BED_BRIGHTNESS",  "<0-100>",        "Bed brightness %",                    "BED_BRIGHTNESS 40"},
  {"BED_FADE",        "<ms>",           "Fade time 0-60000 ms",                "BED_FADE 3000"},

  {"#DESK",           "",               "",                                    ""},
  {"DESK_ON",         "",               "Desk on",                             "DESK_ON"},
  {"DESK_OFF",        "",               "Desk off",                            "DESK_OFF"},
  {"DESK_COLOR",      "<r> <g> <b>",    "Static colour (switches to static)",  "DESK_COLOR 0 120 255"},
  {"DESK_BRIGHTNESS", "<0-100>",        "Desk brightness %",                   "DESK_BRIGHTNESS 60"},
  {"DESK_EFFECT",     "<name>",         "Run an effect (see LIST_EFFECTS)",    "DESK_EFFECT aurora"},
  {"DESK_SPEED",      "<0-100>",        "Effect speed",                        "DESK_SPEED 50"},
  {"DESK_INTENSITY",  "<0-100>",        "Effect intensity / detail",           "DESK_INTENSITY 70"},
  {"PRESET",          "<name>",         "Apply preset (see LIST_PRESETS)",     "PRESET gaming"},

  {"#STRIPS (1=BED1 2=BED2 3=DESK1 4=DESK2)", "", "", ""},
  {"STRIP_LEN",       "<1-4> <0-150>",  "LED count of one strip",              "STRIP_LEN 3 60"},
  {"STRIP_LENS",      "<a> <b> <c> <d>","LED count of all 4 strips",           "STRIP_LENS 40 40 60 55"},
  {"STRIP_REVERSE",   "<1-4> <0|1>",    "Flip effect direction",               "STRIP_REVERSE 4 1"},
  {"TEST_STRIP",      "<1-4>",          "Red = LED 0, white chase to end, 3s", "TEST_STRIP 3"},

  {"#CUSTOM PRESETS (slots 1-8, saved on ESP32)", "", "", ""},
  {"CPRESET_SAVE",    "<slot> <name> <effId> <r> <g> <b> <bri> <spd> <int>",
                                        "Save custom preset",                  "CPRESET_SAVE 1 my_chill 11 255 80 40 30 15 40"},
  {"CPRESET_APPLY",   "<slot>",         "Apply custom preset",                 "CPRESET_APPLY 1"},
  {"CPRESET_DELETE",  "<slot>",         "Delete custom preset",                "CPRESET_DELETE 1"},
  {"CPRESET_LIST",    "",               "List all 8 slots",                    "CPRESET_LIST"},

  {"#APP / ADVANCED", "",               "",                                    ""},
  {"STREAM",          "ON [fps] | OFF", "Live LED frames to app (Bluetooth)",  "STREAM ON 12"},
  {"OTA_BEGIN",       "<size> <crc32>", "Firmware update (used by the app)",   "OTA_BEGIN 1234567 1A2B3C4D"},
};
const uint8_t HELP_COUNT = sizeof(HELP_TABLE) / sizeof(HELP_TABLE[0]);

// ============================================================
// ---------------- FUNCTIONS START HERE ----------------------
// ============================================================

// ---------- color / math helpers ----------

inline Rgb rgb(uint8_t r, uint8_t g, uint8_t b) { Rgb c = { r, g, b }; return c; }

inline uint8_t qadd8(uint8_t a, uint8_t b) { uint16_t s = a + b; return s > 255 ? 255 : s; }
inline uint8_t qsub8(uint8_t a, uint8_t b) { return a > b ? a - b : 0; }
inline uint8_t scale8(uint8_t v, uint8_t s) { return ((uint16_t)v * (s + 1)) >> 8; }

inline uint8_t scale8Video(uint8_t v, uint8_t s) {
  return (v && s) ? (((uint16_t)v * s) >> 8) + 1 : 0;
}

inline Rgb scaleVideo(Rgb c, uint8_t s) {
  return rgb(scale8Video(c.r, s), scale8Video(c.g, s), scale8Video(c.b, s));
}

inline uint8_t rand8() { return (uint8_t)random(256); }
inline uint8_t rand8(uint8_t lo, uint8_t hi) { return (hi > lo) ? (uint8_t)random(lo, hi) : lo; }

uint8_t clampPct(int v)  { return v < 0 ? 0 : (v > 100 ? 100 : v); }
uint8_t clampByte(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }

void buildSinTable() {
  for (int i = 0; i < 256; i++)
    sinTable[i] = 128 + (int)(127.0f * sinf(i * TWO_PI / 256.0f));
}
inline uint8_t sin8(uint8_t t) { return sinTable[t]; }

uint8_t pctToScale(float pct) {          // perceptual brightness 0-100% -> 0-255
  if (pct <= 0.0f)   return 0;
  if (pct >= 100.0f) return 255;
  float x = pct / 100.0f;
  return (uint8_t)(x * x * 254.0f) + 1;
}

Rgb lerpRgb(Rgb a, Rgb b, uint8_t f) {
  return rgb(
    a.r + (((int)b.r - a.r) * f) / 255,
    a.g + (((int)b.g - a.g) * f) / 255,
    a.b + (((int)b.b - a.b) * f) / 255);
}

Rgb hsv(uint8_t hue, uint8_t sat, uint8_t val) {
  uint32_t c = Adafruit_NeoPixel::ColorHSV((uint16_t)hue << 8, sat, val);
  return rgb((c >> 16) & 0xFF, (c >> 8) & 0xFF, c & 0xFF);
}

Rgb heatColor(uint8_t h) {               // black -> red -> yellow -> white
  uint8_t t192 = scale8(h, 191);
  uint8_t ramp = (t192 & 0x3F) << 2;
  if (t192 & 0x80) return rgb(255, 255, ramp);
  if (t192 & 0x40) return rgb(255, ramp, 0);
  return rgb(ramp, 0, 0);
}

Rgb paletteColor(const Stop* p, uint8_t n, uint8_t idx) {
  for (uint8_t k = 0; k < n - 1; k++) {
    if (idx <= p[k + 1].pos) {
      uint8_t span = p[k + 1].pos - p[k].pos;
      uint8_t f = span ? ((uint16_t)(idx - p[k].pos) * 255) / span : 0;
      return lerpRgb(rgb(p[k].r, p[k].g, p[k].b), rgb(p[k + 1].r, p[k + 1].g, p[k + 1].b), f);
    }
  }
  return rgb(p[n - 1].r, p[n - 1].g, p[n - 1].b);
}

// ---------- smooth noise (periodic over 65536 -> seamless time wrap) ----------

inline uint8_t hash2(uint8_t x, uint8_t y) {
  uint32_t h = (uint32_t)x * 374761393u + (uint32_t)y * 668265263u;
  h = (h ^ (h >> 13)) * 1274126177u;
  return (h ^ (h >> 16)) & 0xFF;
}

inline uint8_t ease8(uint8_t t) {
  uint32_t x = t;
  return (x * x * (765 - 2 * x)) / 65025;
}

uint8_t noise8(uint16_t x, uint16_t y) {
  uint8_t xi = x >> 8, yi = y >> 8;
  uint8_t u  = ease8(x & 0xFF);
  uint8_t v  = ease8(y & 0xFF);

  int a = hash2(xi, yi);
  int b = hash2(xi + 1, yi);
  int c = hash2(xi, yi + 1);
  int d = hash2(xi + 1, yi + 1);

  int ab = a + ((b - a) * u) / 256;
  int cd = c + ((d - c) * u) / 256;
  return ab + ((cd - ab) * v) / 256;
}

uint8_t stretchNoise(uint8_t n) {
  int v = ((int)n - 32) * 255 / 192;
  return (uint8_t)constrain(v, 0, 255);
}

// ---------- checksums ----------

uint8_t checksumBytes(const uint8_t* p, size_t n) {
  uint8_t c = 0x5A;
  for (size_t i = 0; i < n; i++)
    c = (uint8_t)((c << 1) | (c >> 7)) ^ p[i];
  return c;
}

// standard CRC32 (same as zlib / Python binascii.crc32), incremental
uint32_t crc32Update(uint32_t crc, const uint8_t* d, size_t n) {
  crc = ~crc;
  while (n--) {
    crc ^= *d++;
    for (uint8_t k = 0; k < 8; k++)
      crc = (crc >> 1) ^ (0xEDB88320u & (0u - (crc & 1u)));
  }
  return ~crc;
}

// ---------- base64 ----------

size_t base64Encode(const uint8_t* in, size_t len, char* out) {
  size_t o = 0;
  for (size_t i = 0; i < len; i += 3) {
    uint32_t v = (uint32_t)in[i] << 16;
    if (i + 1 < len) v |= (uint32_t)in[i + 1] << 8;
    if (i + 2 < len) v |= in[i + 2];
    out[o++] = B64[(v >> 18) & 63];
    out[o++] = B64[(v >> 12) & 63];
    out[o++] = (i + 1 < len) ? B64[(v >> 6) & 63] : '=';
    out[o++] = (i + 2 < len) ? B64[v & 63] : '=';
  }
  out[o] = 0;
  return o;
}

// ---------- frame buffer access ----------

inline uint8_t dlen(uint8_t s) { return stripLen[DESK_STRIP_A + s]; }   // desk strip 0/1 length

// logical index i (effect direction) -> physical pixel
inline Rgb& px(uint8_t s, uint8_t i) {
  if (stripRev[s]) i = stripLen[s] - 1 - i;
  return fb[s][i];
}

inline void deskSet(uint8_t s, uint8_t i, Rgb c) { px(DESK_STRIP_A + s, i) = c; }

void fillStrip(uint8_t s, Rgb c) {
  for (uint8_t i = 0; i < stripLen[s]; i++) fb[s][i] = c;
}

void fillDesk(Rgb c) {
  fillStrip(DESK_STRIP_A, c);
  fillStrip(DESK_STRIP_B, c);
}

// ---------- strip length / reverse ----------

uint16_t totalLeds() {
  uint16_t t = 0;
  for (uint8_t k = 0; k < NUM_STRIPS; k++) t += stripLen[k];
  return t;
}

void applyLengthsAtBoot() {
#if CHAINED
  uint16_t t = totalLeds();
  chain.updateLength(t ? t : 1);
#else
  for (uint8_t s = 0; s < NUM_STRIPS; s++)
    strips[s]->updateLength(stripLen[s] ? stripLen[s] : 1);
#endif
  for (uint8_t s = 0; s < NUM_STRIPS; s++) needPush[s] = true;
}

void setStripLen(uint8_t s, uint8_t len) {
  if (len > MAX_PER_STRIP) len = MAX_PER_STRIP;
  if (len == stripLen[s]) return;

#if CHAINED
  chain.clear();
  chain.show();
  stripLen[s] = len;
  uint16_t t = totalLeds();
  chain.updateLength(t ? t : 1);
  for (uint8_t k = 0; k < NUM_STRIPS; k++) needPush[k] = true;
#else
  strips[s]->clear();
  strips[s]->show();
  stripLen[s] = len;
  strips[s]->updateLength(len ? len : 1);
  needPush[s] = true;
#endif

  memset(fb[s], 0, sizeof(fb[s]));
  memset(lastSent[s], 0, sizeof(lastSent[s]));
  frameChanged = true;
}

// ---------- EEPROM: main settings ----------

void buildSaved(SavedData& s) {
  memset(&s, 0, sizeof(s));
  s.magic          = EEPROM_MAGIC;
  s.bedPower       = bed.power;
  s.bedR           = bed.color.r;
  s.bedG           = bed.color.g;
  s.bedB           = bed.color.b;
  s.bedBrightness  = bed.brightness;
  s.bedFadeMs      = bed.fadeMs;
  s.deskPower      = desk.power;
  s.deskR          = desk.color.r;
  s.deskG          = desk.color.g;
  s.deskB          = desk.color.b;
  s.deskBrightness = desk.brightness;
  s.deskEffect     = desk.effect;
  s.deskSpeed      = desk.speed;
  s.deskIntensity  = desk.intensity;
  for (uint8_t k = 0; k < NUM_STRIPS; k++) {
    s.stripLen[k] = stripLen[k];
    if (stripRev[k]) s.stripRevMask |= (1 << k);
  }
  s.checksum = checksumBytes((const uint8_t*)&s, offsetof(SavedData, checksum));
}

void markDirty() {
  settingsDirty   = true;
  settingsDirtyAt = millis();
}

void saveSettings() {
  SavedData s;
  buildSaved(s);
  settingsDirty = false;

  if (haveSaved && memcmp(&s, &lastSaved, sizeof(s)) == 0) return;   // nothing changed

  EEPROM.put(0, s);
  EEPROM.commit();
  lastSaved = s;
  haveSaved = true;
  saveCount++;
}

void loadSettings() {
  SavedData s;
  EEPROM.get(0, s);

  if (s.magic != EEPROM_MAGIC ||
      s.checksum != checksumBytes((const uint8_t*)&s, offsetof(SavedData, checksum))) {
    saveSettings();                      // first boot or corrupted -> defaults
    return;
  }

  bed.power       = s.bedPower;
  bed.color       = rgb(s.bedR, s.bedG, s.bedB);
  bed.brightness  = clampPct(s.bedBrightness);
  bed.fadeMs      = s.bedFadeMs > 60000 ? 60000 : s.bedFadeMs;

  desk.power      = s.deskPower;
  desk.color      = rgb(s.deskR, s.deskG, s.deskB);
  desk.brightness = clampPct(s.deskBrightness);
  desk.effect     = (DeskEffect)(s.deskEffect < DESK_EFFECT_COUNT ? s.deskEffect : 0);
  desk.speed      = clampPct(s.deskSpeed);
  desk.intensity  = clampPct(s.deskIntensity);

  for (uint8_t k = 0; k < NUM_STRIPS; k++) {
    stripLen[k] = s.stripLen[k] > MAX_PER_STRIP ? MAX_PER_STRIP : s.stripLen[k];
    stripRev[k] = (s.stripRevMask >> k) & 1;
  }

  lastSaved = s;
  haveSaved = true;
}

// ---------- EEPROM: custom presets ----------

void saveCustomPresets() {
  cps.magic    = CPRESET_MAGIC;
  cps.checksum = checksumBytes((const uint8_t*)&cps, offsetof(CustomPresetStore, checksum));
  EEPROM.put(CPRESET_ADDR, cps);
  EEPROM.commit();
  saveCount++;
}

void loadCustomPresets() {
  EEPROM.get(CPRESET_ADDR, cps);

  bool bad = (cps.magic != CPRESET_MAGIC) ||
             (cps.checksum != checksumBytes((const uint8_t*)&cps, offsetof(CustomPresetStore, checksum)));

  if (bad) {
    memset(&cps, 0, sizeof(cps));
    saveCustomPresets();
    return;
  }

  for (uint8_t i = 0; i < CPRESET_SLOTS; i++) {          // sanitise
    CustomPreset& p = cps.slot[i];
    p.name[12] = 0;
    if (p.effect >= DESK_EFFECT_COUNT) p.effect = 0;
    p.bright    = clampPct(p.bright);
    p.speed     = clampPct(p.speed);
    p.intensity = clampPct(p.intensity);
  }
}

bool validPresetName(const char* n) {
  size_t len = strlen(n);
  if (len < 1 || len > 12) return false;
  for (size_t i = 0; i < len; i++) {
    char c = n[i];
    if (!(isalnum((unsigned char)c) || c == '_')) return false;
  }
  return true;
}

// ---------- output to app / serial (every message ends with '\n') ----------

void sendRaw(const char* msg, bool echoSerial) {
  if (echoSerial) Serial.println(msg);
  if (!btConnected) return;

  char buf[224];
  int n = snprintf(buf, sizeof(buf), "%s\n", msg);
  if (n <= 0) return;
  if (n > (int)sizeof(buf) - 1) n = sizeof(buf) - 1;
  SerialBT.write((const uint8_t*)buf, n);
}

void sendAck(const char* cmd) {
  char buf[CMD_LEN + 8];
  snprintf(buf, sizeof(buf), "ACK|%s", cmd);
  sendRaw(buf, replySerial);
}

void sendError(const char* code, const char* cmd) {
  char buf[CMD_LEN + 40];
  snprintf(buf, sizeof(buf), "ERROR|%s|%s", code, cmd);
  sendRaw(buf, replySerial);
}

// STATE|BED=power,r,g,b,brightness,fadeMs,level|DESK=power,r,g,b,brightness,effect,speed,intensity|VERSION=3
void sendState(bool echoSerial) {
  char buf[180];
  snprintf(buf, sizeof(buf),
    "STATE|BED=%d,%d,%d,%d,%d,%d,%d|DESK=%d,%d,%d,%d,%d,%d,%d,%d|VERSION=%d",
    bed.power ? 1 : 0, bed.color.r, bed.color.g, bed.color.b,
    bed.brightness, (int)bed.fadeMs, (int)(bed.level + 0.5f),
    desk.power ? 1 : 0, desk.color.r, desk.color.g, desk.color.b,
    desk.brightness, (int)desk.effect, desk.speed, desk.intensity,
    PROTO_VERSION);

  sendRaw(buf, echoSerial);
  lastStateSent = millis();
  stateDirty    = false;
}

// CONFIG|LEN=bed1,bed2,desk1,desk2|REV=bed1,bed2,desk1,desk2|MAX=150
void sendConfig(bool echoSerial) {
  char buf[96];
  snprintf(buf, sizeof(buf), "CONFIG|LEN=%d,%d,%d,%d|REV=%d,%d,%d,%d|MAX=%d",
    stripLen[0], stripLen[1], stripLen[2], stripLen[3],
    stripRev[0] ? 1 : 0, stripRev[1] ? 1 : 0, stripRev[2] ? 1 : 0, stripRev[3] ? 1 : 0,
    MAX_PER_STRIP);
  sendRaw(buf, echoSerial);
}

void sendInfo() {
  char buf[128];
  bool otaOk = esp_ota_get_next_update_partition(NULL) != NULL;
  snprintf(buf, sizeof(buf), "INFO|FW=%s|PROTO=%d|OTA=%d|MAXSTRIP=%d|CPRESETS=%d",
    FW_VERSION, PROTO_VERSION, otaOk ? 1 : 0, MAX_PER_STRIP, CPRESET_SLOTS);
  sendRaw(buf, replySerial);
}

const char* resetReasonName(esp_reset_reason_t r) {
  switch (r) {
    case ESP_RST_POWERON:   return "POWERON";
    case ESP_RST_SW:        return "SOFTWARE";
    case ESP_RST_PANIC:     return "CRASH";
    case ESP_RST_INT_WDT:   return "INT_WATCHDOG";
    case ESP_RST_TASK_WDT:  return "TASK_WATCHDOG";
    case ESP_RST_WDT:       return "WATCHDOG";
    case ESP_RST_BROWNOUT:  return "BROWNOUT";
    case ESP_RST_DEEPSLEEP: return "DEEPSLEEP";
    default:                return "OTHER";
  }
}

void sendStatus() {
  char buf[200];
  snprintf(buf, sizeof(buf),
    "STATUS|UPTIME=%lu|HEAP=%u|MINHEAP=%u|RESET=%s|SAVES=%lu|DROPPED=%lu|CONN=%d",
    (unsigned long)(esp_timer_get_time() / 1000000ULL),
    (unsigned)ESP.getFreeHeap(),
    (unsigned)ESP.getMinFreeHeap(),
    resetReasonName(esp_reset_reason()),
    (unsigned long)saveCount,
    (unsigned long)droppedCmds,
    btConnected ? 1 : 0);
  sendRaw(buf, replySerial);
}

// HELP            -> full list
// HELP <command>  -> description, usage, example
void sendHelp(const char* topic) {
  char buf[200];

  if (!topic || !*topic) {
    sendRaw("HELP|=== ROOM LIGHTS v" FW_VERSION " COMMANDS ===", replySerial);
    for (uint8_t i = 0; i < HELP_COUNT; i++) {
      const HelpEntry& e = HELP_TABLE[i];
      if (e.cmd[0] == '#') {
        snprintf(buf, sizeof(buf), "HELP|--- %s ---", e.cmd + 1);
      } else {
        snprintf(buf, sizeof(buf), "HELP|%-16s %-16s %s", e.cmd, e.args, e.desc);
      }
      sendRaw(buf, replySerial);
    }
    sendRaw("HELP|Type HELP <command> for details. Not case sensitive. Use ; to chain.", replySerial);
    sendRaw("HELP_END", replySerial);
    return;
  }

  for (uint8_t i = 0; i < HELP_COUNT; i++) {
    const HelpEntry& e = HELP_TABLE[i];
    if (e.cmd[0] == '#') continue;
    if (strcasecmp(topic, e.cmd) == 0) {
      snprintf(buf, sizeof(buf), "HELP|%s", e.desc);
      sendRaw(buf, replySerial);
      snprintf(buf, sizeof(buf), "HELP|Usage:   %s %s", e.cmd, e.args);
      sendRaw(buf, replySerial);
      snprintf(buf, sizeof(buf), "HELP|Example: %s", e.example);
      sendRaw(buf, replySerial);
      sendRaw("HELP_END", replySerial);
      return;
    }
  }
  sendError("UNKNOWN_HELP_TOPIC", topic);
}

// EFFECTS|0=static,1=breathing,...
void sendEffectList() {
  char buf[200];
  size_t n = snprintf(buf, sizeof(buf), "EFFECTS|");
  for (uint8_t i = 0; i < DESK_EFFECT_COUNT; i++) {
    int w = snprintf(buf + n, sizeof(buf) - n, "%s%d=%s", i ? "," : "", i, EFFECT_NAMES[i]);
    if (w < 0 || (size_t)w >= sizeof(buf) - n) break;
    n += w;
  }
  sendRaw(buf, replySerial);
}

// PRESETS|ocean,aurora,...
void sendPresetList() {
  char buf[220];
  size_t n = snprintf(buf, sizeof(buf), "PRESETS|");
  for (uint8_t i = 0; i < PRESET_COUNT; i++) {
    int w = snprintf(buf + n, sizeof(buf) - n, "%s%s", i ? "," : "", PRESETS[i].name);
    if (w < 0 || (size_t)w >= sizeof(buf) - n) break;
    n += w;
  }
  sendRaw(buf, replySerial);
}

// CPRESET|slot|name|effectId|r|g|b|bright|speed|intensity   or   CPRESET_EMPTY|slot
void sendCustomPreset(uint8_t i) {
  char buf[96];
  const CustomPreset& p = cps.slot[i];
  if (!p.used) {
    snprintf(buf, sizeof(buf), "CPRESET_EMPTY|%d", i + 1);
  } else {
    snprintf(buf, sizeof(buf), "CPRESET|%d|%s|%d|%d|%d|%d|%d|%d|%d",
      i + 1, p.name, p.effect, p.r, p.g, p.b, p.bright, p.speed, p.intensity);
  }
  sendRaw(buf, replySerial);
}

void sendCustomPresetList() {
  for (uint8_t i = 0; i < CPRESET_SLOTS; i++) sendCustomPreset(i);
  sendRaw("CPRESET_END", replySerial);
}

// FRAME|seq|base64(strip1 RGB..., strip2..., strip3..., strip4...)  — Bluetooth only
void sendFrame() {
  if (!btConnected) return;

  size_t n = 0;
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    for (uint8_t i = 0; i < stripLen[s]; i++) {
      frameRaw[n++] = lastSent[s][i].r;
      frameRaw[n++] = lastSent[s][i].g;
      frameRaw[n++] = lastSent[s][i].b;
    }
  }

  int h = snprintf(frameText, sizeof(frameText), "FRAME|%u|", (unsigned)frameSeq++);
  if (h <= 0) return;
  size_t L = base64Encode(frameRaw, n, frameText + h);
  frameText[h + L] = '\n';
  SerialBT.write((const uint8_t*)frameText, h + L + 1);
}

// ---------- bed ----------

void bedFadeTo(float target, uint32_t durMs) {
  bed.fadeFrom  = bed.level;
  bed.fadeTo    = target;
  bed.fadeStart = millis();
  bed.fadeDur   = durMs;
  bed.fading    = true;
}

uint32_t bedScaledFade(float target) {
  if (bed.brightness == 0) return 0;
  float frac = fabsf(target - bed.level) / (float)bed.brightness;
  if (frac > 1.0f) frac = 1.0f;
  return (uint32_t)(bed.fadeMs * frac);
}

void updateBedFade() {
  if (!bed.fading) return;

  uint32_t elapsed = millis() - bed.fadeStart;    // overflow-safe

  if (bed.fadeDur == 0 || elapsed >= bed.fadeDur) {
    bed.level  = bed.fadeTo;
    bed.fading = false;
    stateDirty = true;
    return;
  }

  float p = (float)elapsed / (float)bed.fadeDur;
  p = p * p * (3.0f - 2.0f * p);
  bed.level = bed.fadeFrom + (bed.fadeTo - bed.fadeFrom) * p;
}

void renderBed() {
  updateBedFade();
  Rgb c = scaleVideo(bed.color, pctToScale(bed.level));
  fillStrip(BED_STRIP_A, c);
  fillStrip(BED_STRIP_B, c);
}

// ---------- desk effects ----------

void advancePhase() {
  deskPhase += 0.2f + desk.speed * 0.08f;
  if (deskPhase >= 65536.0f) deskPhase -= 65536.0f;
}

void effectBreathing(uint8_t t8) {
  uint8_t depth = map(desk.intensity, 0, 100, 40, 235);
  uint8_t wave  = sin8(t8);
  uint8_t scale = 255 - scale8(255 - wave, depth);
  fillDesk(scaleVideo(desk.color, scale));
}

void effectColorFade(uint8_t t8) {
  uint8_t spread = desk.intensity / 25;
  for (uint8_t s = 0; s < 2; s++)
    for (uint8_t i = 0; i < dlen(s); i++)
      deskSet(s, i, paletteColor(PAL(PAL_FADE), t8 + i * spread + s * 10));
}

void effectColorWave(uint8_t t8) {
  uint8_t spread = 2 + desk.intensity / 8;
  for (uint8_t s = 0; s < 2; s++)
    for (uint8_t i = 0; i < dlen(s); i++)
      deskSet(s, i, paletteColor(PAL(PAL_WAVE), t8 + i * spread + s * 128));
}

void effectRainbow(uint8_t t8) {
  uint8_t spread = 1 + desk.intensity / 10;
  for (uint8_t s = 0; s < 2; s++)
    for (uint8_t i = 0; i < dlen(s); i++)
      deskSet(s, i, hsv(t8 + i * spread + s * 64, 255, 255));
}

void effectFire() {
  fireAcc += 0.25f + desk.speed * 0.01f;
  if (fireAcc > 4.0f) fireAcc = 4.0f;
  uint8_t cooling  = map(desk.intensity, 0, 100, 90, 45);
  uint8_t sparking = map(desk.intensity, 0, 100, 60, 190);

  while (fireAcc >= 1.0f) {
    fireAcc -= 1.0f;

    for (uint8_t s = 0; s < 2; s++) {
      uint8_t len = dlen(s);
      if (len < 3) continue;

      uint16_t coolMax = (cooling * 10) / len + 2;
      if (coolMax > 255) coolMax = 255;

      for (uint8_t i = 0; i < len; i++)
        heat[s][i] = qsub8(heat[s][i], rand8(0, (uint8_t)coolMax));

      for (int k = len - 1; k >= 2; k--)
        heat[s][k] = (heat[s][k - 1] + heat[s][k - 2] + heat[s][k - 2]) / 3;

      if (rand8() < sparking) {
        uint8_t y = rand8(0, len < 7 ? len : 7);
        heat[s][y] = qadd8(heat[s][y], rand8(160, 255));
      }
    }
  }

  for (uint8_t s = 0; s < 2; s++)
    for (uint8_t i = 0; i < dlen(s); i++)
      deskSet(s, i, heatColor(heat[s][i]));
}

void effectNoise(const Stop* pal, uint8_t n, uint16_t t, uint8_t curtainDepth) {
  uint16_t zoom = 15 + desk.intensity * 6 / 10;
  uint16_t z    = t * 2;

  for (uint8_t s = 0; s < 2; s++) {
    for (uint8_t i = 0; i < dlen(s); i++) {
      uint8_t v = stretchNoise(noise8(i * zoom + s * 4000, z));
      Rgb c = paletteColor(pal, n, v);

      if (curtainDepth) {
        uint8_t m = stretchNoise(noise8(i * (zoom / 2) + 20000 + s * 4000, (uint16_t)(z + 12345)));
        c = scaleVideo(c, 255 - scale8(255 - m, curtainDepth));
      }
      deskSet(s, i, c);
    }
  }
}

void effectSunset(uint16_t t) {
  for (uint8_t s = 0; s < 2; s++)
    for (uint8_t i = 0; i < dlen(s); i++)
      deskSet(s, i, paletteColor(PAL(PAL_SUNSET), (uint8_t)((t >> 1) + i * 2 + s * 20)));
}

void effectGalaxy(uint16_t t) {
  effectNoise(PAL(PAL_GALAXY), t, 0);

  uint8_t density = 4 + desk.intensity * 6 / 10;

  for (uint8_t s = 0; s < 2; s++)
    for (uint8_t i = 0; i < dlen(s); i++)
      stars[s][i] = qsub8(stars[s][i], 6);

  if (rand8() < density) {
    uint8_t s = rand8(0, 2);
    if (dlen(s) > 0) stars[s][rand8(0, dlen(s))] = 255;
  }

  for (uint8_t s = 0; s < 2; s++) {
    for (uint8_t i = 0; i < dlen(s); i++) {
      uint8_t st = stars[s][i];
      if (!st) continue;
      Rgb& p = px(DESK_STRIP_A + s, i);
      p.r = qadd8(p.r, scale8(st, 200));
      p.g = qadd8(p.g, scale8(st, 180));
      p.b = qadd8(p.b, st);
    }
  }
}

void effectCyberpunk(uint8_t t8) {
  uint8_t spread = 3 + desk.intensity / 20;

  for (uint8_t i = 0; i < dlen(0); i++)
    deskSet(0, i, paletteColor(PAL(PAL_CYBER), (uint8_t)(t8 + i * spread)));

  for (uint8_t i = 0; i < dlen(1); i++)
    deskSet(1, i, paletteColor(PAL(PAL_CYBER), (uint8_t)(0 - t8 + i * spread)));

  if (rand8() < desk.intensity / 6) {             // occasional glitch flash (intended)
    uint8_t s = rand8(0, 2);
    if (dlen(s) >= 4) {
      uint8_t p = rand8(0, dlen(s) - 3);
      for (uint8_t j = 0; j < 3; j++) deskSet(s, p + j, rgb(255, 255, 255));
    }
  }
}

void renderDesk() {
  float target = desk.power ? desk.brightness : 0;
  desk.level += (target - desk.level) * 0.12f;
  if (fabsf(target - desk.level) < 0.3f) desk.level = target;

  if (desk.level <= 0.0f) {
    fillDesk(rgb(0, 0, 0));
    return;
  }

  advancePhase();
  uint16_t t  = (uint16_t)deskPhase;
  uint8_t  t8 = (uint8_t)t;

  switch (desk.effect) {
    case DESK_STATIC:     fillDesk(desk.color);                                                  break;
    case DESK_BREATHING:  effectBreathing(t8);                                                   break;
    case DESK_COLOR_FADE: effectColorFade(t8);                                                   break;
    case DESK_COLOR_WAVE: effectColorWave(t8);                                                   break;
    case DESK_RAINBOW:    effectRainbow(t8);                                                     break;
    case DESK_FIRE:       effectFire();                                                          break;
    case DESK_OCEAN:      effectNoise(PAL(PAL_OCEAN), t, 0);                                     break;
    case DESK_AURORA:     effectNoise(PAL(PAL_AURORA), t, map(desk.intensity, 0, 100, 60, 220)); break;
    case DESK_SUNSET:     effectSunset(t);                                                       break;
    case DESK_GALAXY:     effectGalaxy(t);                                                       break;
    case DESK_CYBERPUNK:  effectCyberpunk(t8);                                                   break;
    case DESK_CHILL:      effectNoise(PAL(PAL_CHILL), t, 0);                                     break;
    default:              fillDesk(desk.color);                                                  break;
  }

  uint8_t sc = pctToScale(desk.level);
  for (uint8_t s = DESK_STRIP_A; s <= DESK_STRIP_B; s++)
    for (uint8_t i = 0; i < stripLen[s]; i++)
      fb[s][i] = scaleVideo(fb[s][i], sc);
}

// ---------- strip test: LED 0 red, white chase from LED 0 to the end ----------

void renderTest() {
  if (testStrip < 0) return;

  uint32_t el = millis() - testStart;
  if (el >= TEST_MS) {
    testStrip = -1;
    return;
  }

  uint8_t s   = (uint8_t)testStrip;
  uint8_t len = stripLen[s];
  for (uint8_t i = 0; i < len; i++) fb[s][i] = rgb(0, 0, 0);
  if (!len) return;

  int head = (int)((uint32_t)el * len / TEST_MS);
  for (int k = 0; k < 6; k++) {
    int p = head - k;
    if (p < 0) break;
    if (p >= len) continue;
    uint8_t v = 160 >> k;
    fb[s][p] = rgb(v, v, v);
  }
  fb[s][0] = rgb(160, 0, 0);       // physical LED 0 (data input end) is always red
}

// ---------- OTA progress on DESK 1 (blue bar) ----------

void renderOta() {
  for (uint8_t s = 0; s < NUM_STRIPS; s++) fillStrip(s, rgb(0, 0, 0));

  uint8_t len = stripLen[DESK_STRIP_A];
  if (!len || !otaSize) return;

  uint16_t lit = (uint16_t)((uint64_t)otaReceived * len / otaSize);
  for (uint16_t i = 0; i < lit && i < len; i++) fb[DESK_STRIP_A][i] = rgb(0, 30, 90);
  if (lit < len) fb[DESK_STRIP_A][lit] = ((millis() / 250) & 1) ? rgb(0, 90, 255) : rgb(0, 0, 0);
}

// ---------- output to strips (power limiter + only send what changed) ----------

uint8_t powerScale() {
  uint32_t sum = 0;
  for (uint8_t s = 0; s < NUM_STRIPS; s++)
    for (uint8_t i = 0; i < stripLen[s]; i++)
      sum += fb[s][i].r + fb[s][i].g + fb[s][i].b;

  uint32_t idle = totalLeds();
  uint32_t mA   = sum * 20 / 255 + idle;          // ~20 mA/channel at full, ~1 mA idle/LED
  if (mA <= PSU_MILLIAMPS || PSU_MILLIAMPS <= idle) return 255;
  return (uint8_t)((uint32_t)(PSU_MILLIAMPS - idle) * 255 / (mA - idle));
}

bool stageStrip(uint8_t s, uint8_t lim) {
  bool dirty = false;
  for (uint8_t i = 0; i < stripLen[s]; i++) {
    Rgb c = fb[s][i];
    if (lim < 255) c = rgb(scale8(c.r, lim), scale8(c.g, lim), scale8(c.b, lim));
    Rgb& o = lastSent[s][i];
    if (c.r != o.r || c.g != o.g || c.b != o.b) {
      o = c;
      dirty = true;
    }
  }
  return dirty;
}

void showFrame() {
  uint32_t now = millis();
  uint8_t  lim = powerScale();

#if CHAINED
  bool dirty = false;
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    if (stageStrip(s, lim)) dirty = true;
    if (needPush[s]) dirty = true;
  }
  if (dirty) frameChanged = true;

  if (dirty || now - lastPush[0] >= REFRESH_MS) {
    uint16_t off = 0;
    for (uint8_t s = 0; s < NUM_STRIPS; s++) {
      for (uint8_t i = 0; i < stripLen[s]; i++)
        chain.setPixelColor(off + i, lastSent[s][i].r, lastSent[s][i].g, lastSent[s][i].b);
      off += stripLen[s];
      needPush[s] = false;
    }
    chain.show();
    lastPush[0] = now;
  }
#else
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    bool dirty = stageStrip(s, lim) || needPush[s];
    if (dirty) frameChanged = true;

    if (dirty || now - lastPush[s] >= REFRESH_MS) {
      for (uint8_t i = 0; i < stripLen[s]; i++)
        strips[s]->setPixelColor(i, lastSent[s][i].r, lastSent[s][i].g, lastSent[s][i].b);
      strips[s]->show();
      lastPush[s] = now;
      needPush[s] = false;
    }
  }
#endif
}

// ---------- OTA ----------

void otaFail(const char* reason) {
  Update.abort();
  otaActive  = false;
  otaBufLen  = 0;

  char buf[64];
  snprintf(buf, sizeof(buf), "OTA|ERROR|%s", reason);
  sendRaw(buf, true);

  // throw away any binary data still arriving, then return to command mode
  btDraining  = true;
  btDrainLast = millis();
}

void otaBegin(const char* cmd, const char* args) {
  if (!btConnected) { sendError("BT_ONLY", cmd); return; }

  unsigned long size = 0;
  char crcHex[16];
  if (sscanf(args, "%lu %15s", &size, crcHex) != 2 || size == 0) {
    sendError("BAD_ARGS", cmd);
    return;
  }

  if (esp_ota_get_next_update_partition(NULL) == NULL) {
    sendRaw("OTA|ERROR|NO_OTA_PARTITION", true);
    return;
  }

  if (!Update.begin(size, U_FLASH)) {
    sendRaw("OTA|ERROR|TOO_BIG_OR_BEGIN_FAILED", true);
    return;
  }

  saveSettings();                       // flush pending settings first

  otaActive      = true;
  otaSize        = size;
  otaReceived    = 0;
  otaCrc         = 0;
  otaExpectedCrc = strtoul(crcHex, nullptr, 16);
  otaBufLen      = 0;
  otaLastData    = millis();
  streamOn       = false;
  testStrip      = -1;

  char buf[32];
  snprintf(buf, sizeof(buf), "OTA|READY|%d", OTA_BLOCK);
  sendRaw(buf, true);
}

void otaFinish() {
  if (otaCrc != otaExpectedCrc) { otaFail("CRC_MISMATCH"); return; }
  if (!Update.end(true))        { otaFail("VERIFY_FAILED"); return; }

  sendRaw("OTA|OK|REBOOTING", true);
  delay(500);
  ESP.restart();
}

void otaPoll() {
  if (!btConnected) { otaFail("DISCONNECTED"); return; }

  uint32_t now    = millis();
  uint16_t budget = 2048;

  while (budget-- && otaBufLen < OTA_BLOCK &&
         (otaReceived + otaBufLen) < otaSize && SerialBT.available() > 0) {
    int ch = SerialBT.read();
    if (ch < 0) break;
    otaBuf[otaBufLen++] = (uint8_t)ch;
    otaLastData = now;
  }

  bool blockFull = (otaBufLen == OTA_BLOCK);
  bool lastBlock = (otaReceived + otaBufLen) == otaSize;

  if (otaBufLen && (blockFull || lastBlock)) {
    if (Update.write(otaBuf, otaBufLen) != otaBufLen) { otaFail("WRITE_FAILED"); return; }
    otaCrc       = crc32Update(otaCrc, otaBuf, otaBufLen);
    otaReceived += otaBufLen;
    otaBufLen    = 0;

    char buf[40];
    snprintf(buf, sizeof(buf), "OTA|PROG|%lu", (unsigned long)otaReceived);
    sendRaw(buf, false);

    if (otaReceived == otaSize) otaFinish();
    return;
  }

  if (now - otaLastData > OTA_TIMEOUT_MS) otaFail("TIMEOUT");
}

void drainBt() {
  uint32_t now    = millis();
  uint16_t budget = 2048;
  while (budget-- && SerialBT.available() > 0) {
    SerialBT.read();
    btDrainLast = now;
  }
  if (now - btDrainLast >= 500) btDraining = false;
}

// ---------- commands (fixed buffers only — no heap use) ----------

char* trimInPlace(char* s) {
  while (*s && isspace((unsigned char)*s)) s++;
  char* e = s + strlen(s);
  while (e > s && isspace((unsigned char)e[-1])) *--e = 0;
  return s;
}

inline bool is(const char* up, const char* kw)     { return strcmp(up, kw) == 0; }
inline bool starts(const char* up, const char* kw) { return strncmp(up, kw, strlen(kw)) == 0; }

const char* argAfter(const char* up, const char* kw) {
  const char* a = up + strlen(kw);
  while (*a == ' ') a++;
  return a;
}

void changed(const char* cmd) {
  markDirty();
  stateDirty = true;
  sendAck(cmd);
}

void configChanged(const char* cmd) {
  markDirty();
  sendAck(cmd);
  sendConfig(replySerial);
}

void startStream(int fps) {
  if (fps < 1)  fps = 1;
  if (fps > 20) fps = 20;
  streamIntervalMs = 1000 / fps;
  streamOn         = true;
  frameChanged     = true;
  lastStreamSent   = 0;
}

void processCommand(const char* raw, bool fromSerial) {
  replySerial = fromSerial;

  char orig[CMD_LEN];
  strncpy(orig, raw, sizeof(orig) - 1);
  orig[sizeof(orig) - 1] = 0;
  char* cmd = trimInPlace(orig);
  if (!*cmd) return;

  char up[CMD_LEN];
  size_t n = 0;
  for (; cmd[n] && n < sizeof(up) - 1; n++) up[n] = toupper((unsigned char)cmd[n]);
  up[n] = 0;

  if (otaActive) { sendError("BUSY", cmd); return; }

  int a, b, c, d;

  // ---------- help / info ----------
  if (is(up, "HELP") || is(up, "?")) { sendHelp("");                        return; }
  if (starts(up, "HELP "))           { sendHelp(argAfter(up, "HELP "));     return; }
  if (is(up, "LIST_EFFECTS"))        { sendEffectList();                    return; }
  if (is(up, "LIST_PRESETS"))        { sendPresetList();                    return; }
  if (is(up, "PING"))                { sendRaw("PONG", replySerial);        return; }
  if (is(up, "GET_STATE"))           { sendState(replySerial);              return; }
  if (is(up, "GET_CONFIG"))          { sendConfig(replySerial);             return; }
  if (is(up, "GET_INFO"))            { sendInfo();                          return; }
  if (is(up, "STATUS"))              { sendStatus();                        return; }

  // ---------- system ----------
  if (is(up, "FACTORY_RESET")) {
    EEPROM.write(0, 0);
    EEPROM.write(CPRESET_ADDR, 0);
    EEPROM.commit();
    sendAck(cmd);
    delay(200);
    ESP.restart();
    return;
  }

  if (is(up, "ALL_OFF")) {
    if (bed.power) {
      bed.power = false;
      bedFadeTo(0, bedScaledFade(0));
    }
    desk.power = false;
    changed(cmd);
    return;
  }

  // ---------- stream ----------
  if (is(up, "STREAM OFF")) { streamOn = false; sendAck(cmd); return; }
  if (is(up, "STREAM ON"))  { startStream(STREAM_DEFAULT_FPS); sendAck(cmd); return; }
  if (starts(up, "STREAM ON ")) {
    if (sscanf(argAfter(up, "STREAM ON "), "%d", &a) != 1) { sendError("BAD_ARGS", cmd); return; }
    startStream(a);
    sendAck(cmd);
    return;
  }

  // ---------- OTA ----------
  if (starts(up, "OTA_BEGIN ")) { otaBegin(cmd, argAfter(up, "OTA_BEGIN ")); return; }

  // ---------- strip setup ----------
  if (starts(up, "STRIP_LEN ")) {
    if (sscanf(argAfter(up, "STRIP_LEN "), "%d %d", &a, &b) != 2 || a < 1 || a > NUM_STRIPS) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    setStripLen(a - 1, (uint8_t)constrain(b, 0, MAX_PER_STRIP));
    configChanged(cmd);
    return;
  }

  if (starts(up, "STRIP_LENS ")) {
    if (sscanf(argAfter(up, "STRIP_LENS "), "%d %d %d %d", &a, &b, &c, &d) != 4) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    setStripLen(0, (uint8_t)constrain(a, 0, MAX_PER_STRIP));
    setStripLen(1, (uint8_t)constrain(b, 0, MAX_PER_STRIP));
    setStripLen(2, (uint8_t)constrain(c, 0, MAX_PER_STRIP));
    setStripLen(3, (uint8_t)constrain(d, 0, MAX_PER_STRIP));
    configChanged(cmd);
    return;
  }

  if (starts(up, "STRIP_REVERSE ")) {
    if (sscanf(argAfter(up, "STRIP_REVERSE "), "%d %d", &a, &b) != 2 || a < 1 || a > NUM_STRIPS) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    stripRev[a - 1] = (b != 0);
    needPush[a - 1] = true;
    configChanged(cmd);
    return;
  }

  if (starts(up, "TEST_STRIP ")) {
    if (sscanf(argAfter(up, "TEST_STRIP "), "%d", &a) != 1 || a < 1 || a > NUM_STRIPS) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    testStrip = a - 1;
    testStart = millis();
    sendAck(cmd);
    return;
  }

  // ---------- custom presets ----------
  if (starts(up, "CPRESET_SAVE ")) {
    int slot, eff, r, g, bl, br, sp, in;
    char nm[16];
    if (sscanf(argAfter(up, "CPRESET_SAVE "), "%d %15s %d %d %d %d %d %d %d",
               &slot, nm, &eff, &r, &g, &bl, &br, &sp, &in) != 9 ||
        slot < 1 || slot > CPRESET_SLOTS ||
        eff < 0 || eff >= DESK_EFFECT_COUNT ||
        !validPresetName(nm)) {
      sendError("BAD_ARGS", cmd);
      return;
    }

    CustomPreset& p = cps.slot[slot - 1];
    memset(&p, 0, sizeof(p));
    p.used = 1;
    for (uint8_t i = 0; i < 12 && nm[i]; i++) p.name[i] = tolower((unsigned char)nm[i]);
    p.effect    = (uint8_t)eff;
    p.r         = clampByte(r);
    p.g         = clampByte(g);
    p.b         = clampByte(bl);
    p.bright    = clampPct(br);
    p.speed     = clampPct(sp);
    p.intensity = clampPct(in);

    saveCustomPresets();
    sendAck(cmd);
    sendCustomPreset(slot - 1);
    return;
  }

  if (starts(up, "CPRESET_APPLY ")) {
    if (sscanf(argAfter(up, "CPRESET_APPLY "), "%d", &a) != 1 || a < 1 || a > CPRESET_SLOTS) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    const CustomPreset& p = cps.slot[a - 1];
    if (!p.used) { sendError("UNKNOWN_SLOT", cmd); return; }

    desk.power      = true;
    desk.effect     = (DeskEffect)p.effect;
    desk.color      = rgb(p.r, p.g, p.b);
    desk.brightness = p.bright;
    desk.speed      = p.speed;
    desk.intensity  = p.intensity;
    changed(cmd);
    return;
  }

  if (starts(up, "CPRESET_DELETE ")) {
    if (sscanf(argAfter(up, "CPRESET_DELETE "), "%d", &a) != 1 || a < 1 || a > CPRESET_SLOTS) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    memset(&cps.slot[a - 1], 0, sizeof(CustomPreset));
    saveCustomPresets();
    sendAck(cmd);
    sendCustomPreset(a - 1);
    return;
  }

  if (is(up, "CPRESET_LIST")) { sendCustomPresetList(); return; }

  // ---------- bed ----------
  if (is(up, "BED_ON")) {
    if (!bed.power) {
      bed.power = true;
      bedFadeTo(bed.brightness, bedScaledFade(bed.brightness));
    }
    changed(cmd);
    return;
  }

  if (is(up, "BED_OFF")) {
    if (bed.power) {
      bed.power = false;
      bedFadeTo(0, bedScaledFade(0));
    }
    changed(cmd);
    return;
  }

  if (starts(up, "BED_COLOR ")) {
    if (sscanf(argAfter(up, "BED_COLOR "), "%d %d %d", &a, &b, &c) != 3) { sendError("BAD_ARGS", cmd); return; }
    bed.color = rgb(clampByte(a), clampByte(b), clampByte(c));
    changed(cmd);
    return;
  }

  if (starts(up, "BED_BRIGHTNESS ")) {
    if (sscanf(argAfter(up, "BED_BRIGHTNESS "), "%d", &a) != 1) { sendError("BAD_ARGS", cmd); return; }
    bed.brightness = clampPct(a);
    if (bed.power) bedFadeTo(bed.brightness, 150);
    changed(cmd);
    return;
  }

  if (starts(up, "BED_FADE ")) {
    if (sscanf(argAfter(up, "BED_FADE "), "%d", &a) != 1) { sendError("BAD_ARGS", cmd); return; }
    bed.fadeMs = constrain(a, 0, 60000);
    changed(cmd);
    return;
  }

  // ---------- desk ----------
  if (is(up, "DESK_ON"))  { desk.power = true;  changed(cmd); return; }
  if (is(up, "DESK_OFF")) { desk.power = false; changed(cmd); return; }

  if (starts(up, "DESK_COLOR ")) {
    if (sscanf(argAfter(up, "DESK_COLOR "), "%d %d %d", &a, &b, &c) != 3) { sendError("BAD_ARGS", cmd); return; }
    desk.color  = rgb(clampByte(a), clampByte(b), clampByte(c));
    desk.effect = DESK_STATIC;
    changed(cmd);
    return;
  }

  if (starts(up, "DESK_BRIGHTNESS ")) {
    if (sscanf(argAfter(up, "DESK_BRIGHTNESS "), "%d", &a) != 1) { sendError("BAD_ARGS", cmd); return; }
    desk.brightness = clampPct(a);
    changed(cmd);
    return;
  }

  if (starts(up, "DESK_SPEED ")) {
    if (sscanf(argAfter(up, "DESK_SPEED "), "%d", &a) != 1) { sendError("BAD_ARGS", cmd); return; }
    desk.speed = clampPct(a);
    changed(cmd);
    return;
  }

  if (starts(up, "DESK_INTENSITY ")) {
    if (sscanf(argAfter(up, "DESK_INTENSITY "), "%d", &a) != 1) { sendError("BAD_ARGS", cmd); return; }
    desk.intensity = clampPct(a);
    changed(cmd);
    return;
  }

  if (starts(up, "DESK_EFFECT ")) {
    const char* name = argAfter(up, "DESK_EFFECT ");
    for (uint8_t i = 0; i < DESK_EFFECT_COUNT; i++) {
      if (strcasecmp(name, EFFECT_NAMES[i]) == 0) {
        desk.effect = (DeskEffect)i;
        changed(cmd);
        return;
      }
    }
    sendError("UNKNOWN_EFFECT", cmd);
    return;
  }

  // ---------- built-in presets ----------
  if (starts(up, "PRESET ")) {
    const char* name = argAfter(up, "PRESET ");
    for (uint8_t i = 0; i < PRESET_COUNT; i++) {
      const Preset& p = PRESETS[i];
      if (strcasecmp(name, p.name) == 0) {
        desk.power      = true;
        desk.effect     = p.effect;
        if (p.r || p.g || p.b) desk.color = rgb(p.r, p.g, p.b);
        desk.brightness = p.bright;
        desk.speed      = p.speed;
        desk.intensity  = p.intensity;
        changed(cmd);
        return;
      }
    }
    sendError("UNKNOWN_PRESET", cmd);
    return;
  }

  sendError("UNKNOWN_COMMAND", cmd);
}

// ---------- line reader (USB Serial + Bluetooth Serial) ----------

void resetReader(LineReader& r) {
  r.len = 0;
  r.overflow = false;
}

void pollStream(Stream& s, LineReader& r, bool fromSerial, uint16_t budget) {
  while (budget-- && s.available() > 0) {
    int ch = s.read();
    if (ch < 0) break;

    if (ch == '\n' || ch == '\r' || ch == ';') {
      if (r.len && !r.overflow) {
        r.buf[r.len] = 0;
        processCommand(r.buf, fromSerial);
      } else if (r.overflow) {
        droppedCmds++;
      }
      resetReader(r);
      if (otaActive) return;          // binary data follows OTA_BEGIN — stop text parsing
    } else if (r.len < sizeof(r.buf) - 1) {
      r.buf[r.len++] = (char)ch;
    } else {
      r.overflow = true;
    }
  }
}

// ============================================================
// SETUP
// ============================================================

void setup() {
  // 1. Blank EVERY possible pixel (MAX length) before anything else
#if CHAINED
  chain.begin();
  chain.clear();
  chain.show();
#else
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    strips[s]->begin();
    strips[s]->clear();
    strips[s]->show();
  }
#endif

  // 2. USB Serial: never waits for a PC
  Serial.begin(115200);

  buildSinTable();
  EEPROM.begin(EEPROM_SIZE);
  loadSettings();
  loadCustomPresets();
  applyLengthsAtBoot();

  // 3. Restore lights. Power-up / brownout: full soft fade. Watchdog recovery: quick.
  esp_reset_reason_t rr = esp_reset_reason();
  bool coldStart = (rr == ESP_RST_POWERON || rr == ESP_RST_BROWNOUT || rr == ESP_RST_UNKNOWN);

  if (bed.power) {
    bed.level = 0;
    bedFadeTo(bed.brightness, coldStart ? bed.fadeMs : 300);
  }

  // 4. Bluetooth Classic
  if (!SerialBT.begin(DEVICE_NAME)) {
    Serial.println("Bluetooth init FAILED");
  }

  // 5. Loop watchdog: if loop() ever stalls > ~5 s, the ESP32 reboots and restores
  enableLoopWDT();

  Serial.println();
  Serial.println("==============================");
  Serial.println(" Smart Room Lights ESP32 v" FW_VERSION);
  Serial.println(" Bluetooth: " DEVICE_NAME);
  Serial.print  (" Reset reason: ");
  Serial.println(resetReasonName(rr));
  Serial.print  (" Strip lengths: ");
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    Serial.print(stripLen[s]);
    Serial.print(s < NUM_STRIPS - 1 ? ", " : "\n");
  }
  Serial.print  (" OTA partition: ");
  Serial.println(esp_ota_get_next_update_partition(NULL) ? "YES" : "NO (change Partition Scheme)");
  Serial.println(" Type HELP for all commands");
  Serial.println("==============================");
}

// ============================================================
// LOOP  (never blocks)
// ============================================================

void loop() {
  uint32_t now = millis();

  // 1. Connection tracking
  bool nowConnected = SerialBT.hasClient();

  if (nowConnected && !btConnected) {
    btConnected = true;
    resetReader(btRx);
    sendState(false);
    sendConfig(false);
  } else if (!nowConnected && btConnected) {
    btConnected = false;
    streamOn    = false;
    resetReader(btRx);
  }

  // 2. Input
  if (otaActive) {
    otaPoll();
  } else if (btDraining) {
    drainBt();
    if (!btDraining) resetReader(btRx);
  } else {
    pollStream(SerialBT, btRx, false, 256);
  }
  pollStream(Serial, usbRx, true, 64);

  // 3. Render
  if (now - lastFrame >= FRAME_MS) {
    lastFrame = now;
    if (otaActive) {
      renderOta();
    } else {
      renderBed();
      renderDesk();
      renderTest();
    }
    showFrame();
  }

  // 4. Messages to the app
  if (btConnected && !otaActive) {
    // state: live during bed fades, and after every change
    if (bed.fading) {
      if (now - lastStateSent >= 100) sendState(false);
    } else if (stateDirty && now - lastStateSent >= 60) {
      sendState(false);
    }

    // live LED frames: when changed (max fps), and at least once per second
    if (streamOn) {
      uint32_t since = now - lastStreamSent;
      if ((frameChanged && since >= streamIntervalMs) || since >= 1000) {
        sendFrame();
        lastStreamSent = now;
        frameChanged   = false;
      }
    }
  }

  // 5. Debounced EEPROM save
  if (!otaActive && settingsDirty && now - settingsDirtyAt >= SAVE_DELAY_MS) {
    saveSettings();
  }
}