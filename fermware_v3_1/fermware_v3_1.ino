// ============================================================
// SMART ROOM LIGHTS — ESP32 FIRMWARE v3.2.0
// Board:     DOIT ESP32 DEVKIT V1
// Partition: "Minimal SPIFFS (1.9MB APP with OTA)"   <- needed for OTA
// Transport: Bluetooth Classic SPP (+ USB Serial for debugging)
// Up to 8 strips. Each strip has its own data pin, LED count (0-150)
// and zone (BED or DESK), all set from the phone:
//   STRIP_ADD <pin> <leds> <BED|DESK>      STRIP_DEL <strip>
//   STRIP_PIN <strip> <pin>                STRIP_ZONE <strip> <BED|DESK>
// Every DESK strip can run its own effect:  STRIP_FX <strip> <effect|OFF> [speed intensity]
// First boot: BED on D25 + D26, DESK on D27 + D32 (same as v3.0.0).
// Settings saved by v3.0.0 are carried over.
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

#define FW_VERSION      "3.5.0"
#define PROTO_VERSION   9         // 7 = mood light (MOOD_COLORS / MOOD_PLAY / MOOD_OFF, MOOD in STATE)
                                  // 8 = own brightness per strip (STRIP_BRIGHT, BRI in CONFIG)
                                  // 9 = the mood is for the desk; MOOD_BED lets the bed follow (MOODBED in STATE)

#define NUM_STRIPS      8         // strip slots (the ESP32 can drive 8 strips at once)
#define MAX_PER_STRIP   150       // max LEDs per strip (phone can set 0..150)
#define DEFAULT_LEN     40        // default LEDs per strip on first boot
#define PIXEL_TYPE      (NEO_GRB + NEO_KHZ800)

// First boot only — afterwards the phone decides (STRIP_ADD / STRIP_DEL)
#define PIN_STRIP_1     25   // D25 -> BED
#define PIN_STRIP_2     26   // D26 -> BED
#define PIN_STRIP_3     27   // D27 -> DESK
#define PIN_STRIP_4     32   // D32 -> DESK

#define PSU_MILLIAMPS   6000      // your 5V PSU rating in mA (leave ~20% headroom)

#define DEVICE_NAME     "RoomLights-ESP32"
#define FRAME_MS        20        // time unit of the effect speeds (do not change: speeds scale with it)
#define RENDER_MS       1         // wait between renders (1 = as fast as the strips allow)

// Smooth transitions
#define XFADE_MS        400       // blend time when an effect or preset changes
#define SMOOTH_DITHER   1         // 1 = show in-between brightness levels by dithering over frames, 0 = off
#define DITHER_MAX_US   12000     // dithering rests when one full refresh of all strips takes longer
#define REFRESH_MS      1000      // re-send unchanged strips once per second
#define CMD_LEN         64

// EEPROM layout
#define EEPROM_SIZE     512
#define EEPROM_MAGIC    0xA5      // main settings at address 0
#define EEPROM_MAGIC_V30 0xA4     // layout written by firmware v3.0.0 (4 fixed strips)
#define CPRESET_ADDR    64        // custom presets block
#define CPRESET_MAGIC   0xC3
#define CPRESET_SLOTS   8
#define STRIPFX_ADDR    256       // per-strip effects block (after the custom presets)
#define STRIPFX_MAGIC   0x5F
#define FX_FOLLOW       0xFF      // strip runs the effect of the whole desk
#define MOOD_ADDR       320       // mood light block (after the per-strip effects)
#define MOOD_MAGIC      0x4D
#define MOOD_MAX_COLORS 6
#define MOOD_OFF_MS     800       // blend back to bed + desk when the mood ends
#define STRIPBRI_ADDR   360       // own brightness per strip (after the mood light)
#define STRIPBRI_MAGIC  0xB7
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
  bool     glide      = false;   // true = follow the target (brightness slider), false = timed fade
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
  uint8_t  stripPin[NUM_STRIPS];   // 0 = empty slot
  uint8_t  stripLen[NUM_STRIPS];
  uint8_t  stripDeskMask;          // bit set = DESK, clear = BED
  uint8_t  stripRevMask;
  uint8_t  stripOwnMask;           // bit set = strip has its own colour
  uint8_t  stripRgb[NUM_STRIPS][3];
  uint8_t  checksum;
};

// what firmware v3.0.0 saved: strips 1+2 = BED on D25/D26, strips 3+4 = DESK on D27/D32
struct SavedDataV30 {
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
  uint8_t  stripLen[4];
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

// own effect per strip slot, stored in its own EEPROM block (the main block is full)
struct StripFxStore {
  uint8_t magic;
  uint8_t fx[NUM_STRIPS];          // effect id, or FX_FOLLOW
  uint8_t speed[NUM_STRIPS];
  uint8_t intensity[NUM_STRIPS];
  uint8_t checksum;
};

// Mood light: one look for the desk strips, sent by the app with MOOD_COLORS + MOOD_PLAY.
// The bed strips join in while MOOD_BED is 1.
// To add an effect: a new id here, its name in MOOD_NAMES, its drawing in renderMood.
enum MoodEffect : uint8_t {
  MOOD_SOLID = 0,
  MOOD_FADE,            // the whole strip moves through the colours
  MOOD_GRADIENT,        // the colours spread along the strip, standing still
  MOOD_BREATHING,
  MOOD_PULSE,
  MOOD_FIRE,
  MOOD_OCEAN,
  MOOD_RAINBOW,
  MOOD_CYCLE,           // the colours travel along the strip
  MOOD_EFFECT_COUNT
};

struct MoodStore {
  uint8_t  magic;
  uint8_t  active;
  uint16_t id;                     // the app's number for the preset (reported in STATE)
  uint8_t  effect;
  uint8_t  brightness;             // 0-100
  uint8_t  speed;                  // 0-100
  uint8_t  saturation;             // 0-100
  uint16_t transitionMs;
  uint8_t  count;                  // colours in use, 1..MOOD_MAX_COLORS
  uint8_t  rgb[MOOD_MAX_COLORS][3];
  uint8_t  checksum;
};

// own brightness per strip slot: a share (0-100 %) of the brightness of its zone or mood
struct StripBriStore {
  uint8_t magic;
  uint8_t bri[NUM_STRIPS];
  uint8_t checksum;
};

// everything an effect needs to draw ONE desk strip
struct Fx {
  uint8_t  d;                      // place among the desk strips (0 = first)
  uint8_t  slot;                   // strip slot
  uint8_t  len;
  uint8_t  speed, intensity;
  Rgb      color;
  uint16_t t;                      // running phase
  uint8_t  t8;
  uint8_t  frac;                   // part of the phase below one step, in 1/256
  float    breath;                 // breathing angle, 0..2*PI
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

// the main settings must end before the custom presets start
static_assert(sizeof(SavedData) <= CPRESET_ADDR, "SavedData overlaps the custom presets");
static_assert(CPRESET_ADDR + sizeof(CustomPresetStore) <= STRIPFX_ADDR, "custom presets overlap the strip effects");
static_assert(STRIPFX_ADDR + sizeof(StripFxStore) <= MOOD_ADDR, "strip effects overlap the mood light");
static_assert(MOOD_ADDR + sizeof(MoodStore) <= STRIPBRI_ADDR, "mood light overlaps the strip brightness");
static_assert(STRIPBRI_ADDR + sizeof(StripBriStore) <= EEPROM_SIZE, "strip brightness does not fit the EEPROM");

// ============================================================
// OBJECTS
// One NeoPixel object per used slot, created once at boot (createStrips).
// Adding or removing a strip saves the new setup and restarts the ESP32.
// ============================================================

BluetoothSerial SerialBT;

Adafruit_NeoPixel* strips[NUM_STRIPS] = { nullptr };

// ============================================================
// GLOBAL DATA
// ============================================================

// data pins a strip may use on the DOIT DevKit (no boot, flash, serial or input-only pins)
const uint8_t ALLOWED_PINS[] = { 4, 13, 14, 16, 17, 18, 19, 21, 22, 23, 25, 26, 27, 32, 33 };

uint8_t stripPin[NUM_STRIPS]  = { PIN_STRIP_1, PIN_STRIP_2, PIN_STRIP_3, PIN_STRIP_4 };   // 0 = empty slot
uint8_t stripLen[NUM_STRIPS]  = { DEFAULT_LEN, DEFAULT_LEN, DEFAULT_LEN, DEFAULT_LEN };
bool    stripDesk[NUM_STRIPS] = { false, false, true, true };                             // false = BED
bool    stripRev[NUM_STRIPS]  = { false };
bool    stripOwn[NUM_STRIPS]  = { false };     // true = shows stripColor instead of the BED / DESK colour
Rgb     stripColor[NUM_STRIPS];

// own effect of a DESK strip (FX_FOLLOW = the effect of the whole desk), with its own speed and intensity
uint8_t stripFx[NUM_STRIPS]        = { FX_FOLLOW, FX_FOLLOW, FX_FOLLOW, FX_FOLLOW, FX_FOLLOW, FX_FOLLOW, FX_FOLLOW, FX_FOLLOW };
uint8_t stripSpeed[NUM_STRIPS]     = { 40, 40, 40, 40, 40, 40, 40, 40 };
uint8_t stripIntensity[NUM_STRIPS] = { 60, 60, 60, 60, 60, 60, 60, 60 };

uint8_t deskIdx[NUM_STRIPS];                   // slots of the DESK strips, in order (rebuildZones)
uint8_t deskCount = 0;

Rgb      fb[NUM_STRIPS][MAX_PER_STRIP];        // render buffer, PHYSICAL order (0 = data input)
Rgb      lastSent[NUM_STRIPS][MAX_PER_STRIP];  // what the LEDs currently show
bool     needPush[NUM_STRIPS];
uint32_t lastPush[NUM_STRIPS];

BedState  bed;
DeskState desk;

SavedData         lastSaved;
StripFxStore      lastFxSaved;
CustomPresetStore cps;

bool      haveSaved       = false;
bool      haveFxSaved     = false;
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
// Phases run on real time, not on frames, so a late frame never makes the motion stutter.
// Index 0..7 = a strip with its own effect, index NUM_STRIPS = the whole desk.
float    fxPhase[NUM_STRIPS + 1]  = { 0 };
float    fxBreath[NUM_STRIPS + 1] = { 0 };
float    fireAcc[NUM_STRIPS]      = { 0 };
float    stripGain[NUM_STRIPS];              // extra dimming an effect asks for (breathing), 0..1
uint32_t lastDeskRender = 0;
uint8_t heat[NUM_STRIPS][MAX_PER_STRIP];

// smooth transitions
// fb holds the colours at FULL brightness; the brightness of a strip is applied in the
// output stage (stripScale), where the levels between two LED steps are still known.
uint32_t stripScale[NUM_STRIPS];                       // 0..65536
uint8_t  ditherErr[NUM_STRIPS][MAX_PER_STRIP][3];      // remainder carried to the next frame, in 1/8 LED steps
bool     ditherOn = false;
float    liveColor[NUM_STRIPS][3];                     // colour a strip shows on its way to the colour asked for
bool     liveColorReady  = false;
uint32_t lastColorUpdate = 0;
uint32_t lastBedUpdate   = 0;
uint8_t  shownFx[NUM_STRIPS];                          // effect a DESK strip drew in the last frame
float    xfade[NUM_STRIPS] = { 0 };                    // 1 -> 0 while a changed effect blends in
float    xfadeGain[NUM_STRIPS];
Rgb      xfadeFrom[NUM_STRIPS][MAX_PER_STRIP];

// Whole-picture transition: the LEDs blend from what they really showed (transFrom)
// to whatever is rendered now. Used when a mood starts, changes or ends.
Rgb      transFrom[NUM_STRIPS][MAX_PER_STRIP];
uint32_t transStart = 0;
uint32_t transDur   = 0;
bool     transOn    = false;
float    transMix   = 0;                               // share of the old picture, 1 -> 0

// own brightness per strip (STRIP_BRIGHT): stripBri is the setting, stripBriLive glides to it
uint8_t       stripBri[NUM_STRIPS] = { 100, 100, 100, 100, 100, 100, 100, 100 };
float         stripBriLive[NUM_STRIPS];
uint32_t      lastBriUpdate = 0;
StripBriStore lastBriSaved;
bool          haveBriSaved  = false;

// mood light
MoodStore mood;
bool      moodBed = false;                             // false = the mood is for the desk, the bed stays the bed
MoodStore lastMoodSaved;
bool      haveMoodSaved    = false;
uint8_t   moodPending[MOOD_MAX_COLORS][3];             // colours of MOOD_COLORS, waiting for MOOD_PLAY
uint8_t   moodPendingCount = 0;
float     moodPhase        = 0;                        // in colours; wraps at 60 (divisible by 1..6)
float     moodNoise        = 0;
uint32_t  lastMoodRender   = 0;

const char* const MOOD_NAMES[MOOD_EFFECT_COUNT] = {
  "solid", "fade", "gradient", "breathing", "pulse", "fire", "ocean", "rainbow", "cycle"
};
uint8_t stars[NUM_STRIPS][MAX_PER_STRIP];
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

  {"#STRIPS (slots 1-8, GET_CONFIG shows them)", "", "", ""},
  {"STRIP_ADD",       "<pin> <0-150> <BED|DESK>", "Add a strip, then restart", "STRIP_ADD 33 60 DESK"},
  {"STRIP_DEL",       "<1-8>",          "Remove a strip, then restart",        "STRIP_DEL 5"},
  {"STRIP_PIN",       "<1-8> <pin>",     "Change a strip's pin, then restart", "STRIP_PIN 2 33"},
  {"STRIP_ZONE",      "<1-8> <BED|DESK>","Move a strip to BED or DESK",        "STRIP_ZONE 2 DESK"},
  {"STRIP_COLOR",     "<1-8> <r> <g> <b> | <1-8> OFF", "Own colour for one strip / follow its zone again", "STRIP_COLOR 3 255 0 80"},
  {"STRIP_FX",        "<1-8> <effect> [speed intensity] | <1-8> OFF", "Own effect for one desk strip / run the desk effect again", "STRIP_FX 4 fire 40 70"},
  {"STRIP_LEN",       "<1-8> <0-150>",  "LED count of one strip",              "STRIP_LEN 3 60"},
  {"STRIP_LENS",      "<a> <b> <c> <d>","LED count of strips 1-4",             "STRIP_LENS 40 40 60 55"},
  {"STRIP_BRIGHT",    "<1-8> <0-100>",  "Own brightness of one strip, % of its zone", "STRIP_BRIGHT 2 50"},
  {"STRIP_REVERSE",   "<1-8> <0|1>",    "Flip effect direction",               "STRIP_REVERSE 4 1"},
  {"TEST_STRIP",      "<1-8>",          "Red = LED 0, white chase to end, 3s", "TEST_STRIP 3"},

  {"#CUSTOM PRESETS (slots 1-8, saved on ESP32)", "", "", ""},
  {"CPRESET_SAVE",    "<slot> <name> <effId> <r> <g> <b> <bri> <spd> <int>",
                                        "Save custom preset",                  "CPRESET_SAVE 1 my_chill 11 255 80 40 30 15 40"},
  {"CPRESET_APPLY",   "<slot>",         "Apply custom preset",                 "CPRESET_APPLY 1"},
  {"CPRESET_DELETE",  "<slot>",         "Delete custom preset",                "CPRESET_DELETE 1"},
  {"CPRESET_LIST",    "",               "List all 8 slots",                    "CPRESET_LIST"},

  {"#MOOD LIGHT (desk strips; a DESK command ends it)", "", "", ""},
  {"MOOD_BED",        "<0|1>",          "1 = the bed strips play the mood too", "MOOD_BED 1"},
  {"MOOD_COLORS",     "<RRGGBB> [.. up to 6]", "Colours for the next MOOD_PLAY", "MOOD_COLORS FF6B35 FF3D81 6C2BD9"},
  {"MOOD_PLAY",       "<id> <effect> <bri> <ms> <spd> <sat>",
                                        "Blend to the mood in <ms> (solid fade gradient breathing pulse fire ocean rainbow cycle)",
                                                                               "MOOD_PLAY 1 gradient 65 4000 50 100"},
  {"MOOD_OFF",        "",               "Back to bed + desk",                  "MOOD_OFF"},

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

uint32_t pctToScale(float pct) {         // perceptual brightness 0-100% -> 0-65536
  if (pct <= 0.0f)   return 0;
  if (pct >= 100.0f) return 65536;
  float x = pct / 100.0f;
  return (uint32_t)(x * x * 65535.0f) + 1;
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

Rgb hsv16(uint16_t hue, uint8_t sat, uint8_t val) {   // hue in 1/256 steps
  uint32_t c = Adafruit_NeoPixel::ColorHSV(hue, sat, val);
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

// same palette with the position in 1/256 steps, so a slow effect glides instead of ticking
Rgb paletteColor16(const Stop* p, uint8_t n, uint16_t idx) {
  uint8_t hi = idx >> 8;
  for (uint8_t k = 0; k < n - 1; k++) {
    if (hi < p[k + 1].pos) {
      uint16_t span = (uint16_t)(p[k + 1].pos - p[k].pos) << 8;
      uint8_t f = span ? ((uint32_t)(idx - ((uint16_t)p[k].pos << 8)) * 255) / span : 0;
      return lerpRgb(rgb(p[k].r, p[k].g, p[k].b), rgb(p[k + 1].r, p[k + 1].g, p[k + 1].b), f);
    }
  }
  return rgb(p[n - 1].r, p[n - 1].g, p[n - 1].b);
}

// position of one LED in an effect: the running phase plus its own offset, in 1/256 steps
inline uint16_t fxPos(const Fx& f, uint8_t offset) {
  return ((uint16_t)(uint8_t)(f.t8 + offset) << 8) | f.frac;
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

inline uint8_t dlen(uint8_t s) { return stripLen[deskIdx[s]]; }   // length of the s-th desk strip

// logical index i (effect direction) -> physical pixel
inline Rgb& px(uint8_t s, uint8_t i) {
  if (stripRev[s]) i = stripLen[s] - 1 - i;
  return fb[s][i];
}

inline void deskSet(uint8_t s, uint8_t i, Rgb c) { px(deskIdx[s], i) = c; }

void fillStrip(uint8_t s, Rgb c) {
  for (uint8_t i = 0; i < stripLen[s]; i++) fb[s][i] = c;
}

void fillDesk(Rgb c) {
  for (uint8_t s = 0; s < deskCount; s++) fillStrip(deskIdx[s], c);
}

// ---------- strip setup: pins / zones / length ----------

bool pinAllowed(int pin) {
  for (uint8_t k = 0; k < sizeof(ALLOWED_PINS); k++)
    if (ALLOWED_PINS[k] == pin) return true;
  return false;
}

int8_t slotOfPin(int pin) {
  for (uint8_t s = 0; s < NUM_STRIPS; s++)
    if (stripPin[s] && stripPin[s] == pin) return s;
  return -1;
}

// drops unusable or doubled pins, keeps empty slots at length 0
void sanitiseStrips() {
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    if (stripPin[s] && (!pinAllowed(stripPin[s]) || slotOfPin(stripPin[s]) != s)) stripPin[s] = 0;
    if (!stripPin[s]) {
      stripLen[s]  = 0;
      stripDesk[s] = false;
      stripRev[s]  = false;
      stripOwn[s]  = false;
      stripFx[s]   = FX_FOLLOW;
    }
    if (stripFx[s] != FX_FOLLOW && stripFx[s] >= DESK_EFFECT_COUNT) stripFx[s] = FX_FOLLOW;
    stripSpeed[s]     = clampPct(stripSpeed[s]);
    stripIntensity[s] = clampPct(stripIntensity[s]);
    if (stripLen[s] > MAX_PER_STRIP) stripLen[s] = MAX_PER_STRIP;
  }
}

void rebuildZones() {
  deskCount = 0;
  for (uint8_t s = 0; s < NUM_STRIPS; s++)
    if (stripPin[s] && stripDesk[s]) deskIdx[deskCount++] = s;
  memset(heat, 0, sizeof(heat));
  memset(stars, 0, sizeof(stars));
}

uint16_t totalLeds() {
  uint16_t t = 0;
  for (uint8_t k = 0; k < NUM_STRIPS; k++) t += stripLen[k];
  return t;
}

// Boot only. Each strip is created at MAX length so every pixel can be blanked,
// then shrunk to its saved length.
void createStrips() {
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    needPush[s] = true;
    lastPush[s] = 0;
    stripScale[s] = 0;
    stripBriLive[s] = stripBri[s];
    shownFx[s]    = 0xFE;                      // no effect drawn yet
    // every LED starts at another point of the dither cycle, so they never flicker together
    for (uint8_t i = 0; i < MAX_PER_STRIP; i++)
      for (uint8_t c = 0; c < 3; c++) ditherErr[s][i][c] = (i * 3 + c * 5 + s) & 7;
    if (!stripPin[s]) continue;
    strips[s] = new Adafruit_NeoPixel(MAX_PER_STRIP, stripPin[s], PIXEL_TYPE);
    strips[s]->begin();
    strips[s]->clear();
    strips[s]->show();
    strips[s]->updateLength(stripLen[s] ? stripLen[s] : 1);
  }
}

void setStripLen(uint8_t s, uint8_t len) {
  if (!strips[s]) return;
  if (len > MAX_PER_STRIP) len = MAX_PER_STRIP;
  if (len == stripLen[s]) return;

  strips[s]->clear();
  strips[s]->show();
  stripLen[s] = len;
  strips[s]->updateLength(len ? len : 1);
  needPush[s] = true;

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
    s.stripPin[k] = stripPin[k];
    s.stripLen[k] = stripLen[k];
    if (stripDesk[k]) s.stripDeskMask |= (1 << k);
    if (stripRev[k])  s.stripRevMask  |= (1 << k);
    if (stripOwn[k])  s.stripOwnMask  |= (1 << k);
    s.stripRgb[k][0] = stripColor[k].r;
    s.stripRgb[k][1] = stripColor[k].g;
    s.stripRgb[k][2] = stripColor[k].b;
  }
  s.checksum = checksumBytes((const uint8_t*)&s, offsetof(SavedData, checksum));
}

void markDirty() {
  settingsDirty   = true;
  settingsDirtyAt = millis();
}

void buildFxSaved(StripFxStore& f) {
  memset(&f, 0, sizeof(f));
  f.magic = STRIPFX_MAGIC;
  for (uint8_t k = 0; k < NUM_STRIPS; k++) {
    f.fx[k]        = stripFx[k];
    f.speed[k]     = stripSpeed[k];
    f.intensity[k] = stripIntensity[k];
  }
  f.checksum = checksumBytes((const uint8_t*)&f, offsetof(StripFxStore, checksum));
}

void saveSettings() {
  SavedData s;
  StripFxStore f;
  buildSaved(s);
  buildFxSaved(f);
  settingsDirty = false;

  bool wrote = false;
  if (!haveSaved || memcmp(&s, &lastSaved, sizeof(s)) != 0) {
    EEPROM.put(0, s);
    lastSaved = s;
    haveSaved = true;
    wrote     = true;
  }
  if (!haveFxSaved || memcmp(&f, &lastFxSaved, sizeof(f)) != 0) {
    EEPROM.put(STRIPFX_ADDR, f);
    lastFxSaved = f;
    haveFxSaved = true;
    wrote       = true;
  }
  MoodStore m = mood;
  m.magic    = MOOD_MAGIC;
  m.active   = (mood.active ? 1 : 0) | (moodBed ? 2 : 0);            // bit 1 = the bed follows the mood
  m.checksum = checksumBytes((const uint8_t*)&m, offsetof(MoodStore, checksum));
  if (!haveMoodSaved || memcmp(&m, &lastMoodSaved, sizeof(m)) != 0) {
    EEPROM.put(MOOD_ADDR, m);
    lastMoodSaved = m;
    haveMoodSaved = true;
    wrote         = true;
  }
  StripBriStore b;
  b.magic = STRIPBRI_MAGIC;
  memcpy(b.bri, stripBri, sizeof(b.bri));
  b.checksum = checksumBytes((const uint8_t*)&b, offsetof(StripBriStore, checksum));
  if (!haveBriSaved || memcmp(&b, &lastBriSaved, sizeof(b)) != 0) {
    EEPROM.put(STRIPBRI_ADDR, b);
    lastBriSaved = b;
    haveBriSaved = true;
    wrote        = true;
  }
  if (!wrote) return;                                                // nothing changed

  EEPROM.commit();
  saveCount++;
}

// A block that is missing or damaged (first boot after updating from v3.3)
// leaves every strip at 100 %.
void loadStripBri() {
  StripBriStore b;
  EEPROM.get(STRIPBRI_ADDR, b);
  if (b.magic != STRIPBRI_MAGIC ||
      b.checksum != checksumBytes((const uint8_t*)&b, offsetof(StripBriStore, checksum))) return;

  for (uint8_t k = 0; k < NUM_STRIPS; k++) stripBri[k] = clampPct(b.bri[k]);
  lastBriSaved = b;
  haveBriSaved = (memcmp(b.bri, stripBri, sizeof(b.bri)) == 0);
}

// The mood that was playing. A block that is missing or damaged (first boot after
// updating from v3.2) simply means: no mood, bed and desk as before.
void loadMood() {
  MoodStore m;
  EEPROM.get(MOOD_ADDR, m);
  memset(&mood, 0, sizeof(mood));
  if (m.magic != MOOD_MAGIC ||
      m.checksum != checksumBytes((const uint8_t*)&m, offsetof(MoodStore, checksum))) return;
  if (m.count < 1 || m.count > MOOD_MAX_COLORS || m.effect >= MOOD_EFFECT_COUNT) return;

  mood = m;
  mood.active     = m.active & 1;          // stored: bit 0 = playing, bit 1 = the bed follows
  moodBed         = (m.active & 2) != 0;
  mood.brightness = clampPct(m.brightness);
  mood.speed      = clampPct(m.speed);
  mood.saturation = clampPct(m.saturation);
  lastMoodSaved   = m;
  haveMoodSaved   = true;
}

// The per-strip effects. A block that is missing or damaged (first boot after
// updating from v3.1) simply leaves every strip following the desk.
void loadStripFx() {
  StripFxStore f;
  EEPROM.get(STRIPFX_ADDR, f);
  if (f.magic != STRIPFX_MAGIC ||
      f.checksum != checksumBytes((const uint8_t*)&f, offsetof(StripFxStore, checksum))) return;

  for (uint8_t k = 0; k < NUM_STRIPS; k++) {
    stripFx[k]        = f.fx[k];
    stripSpeed[k]     = f.speed[k];
    stripIntensity[k] = f.intensity[k];
  }
  sanitiseStrips();
  buildFxSaved(lastFxSaved);
  haveFxSaved = (memcmp(&f, &lastFxSaved, sizeof(f)) == 0);
}

// Settings written by firmware v3.0.0: keep colours, brightness and LED counts.
// The four strips stay where they were (BED on D25/D26, DESK on D27/D32).
bool loadSettingsV30() {
  SavedDataV30 o;
  EEPROM.get(0, o);
  if (o.magic != EEPROM_MAGIC_V30 ||
      o.checksum != checksumBytes((const uint8_t*)&o, offsetof(SavedDataV30, checksum))) return false;

  bed.power       = o.bedPower;
  bed.color       = rgb(o.bedR, o.bedG, o.bedB);
  bed.brightness  = clampPct(o.bedBrightness);
  bed.fadeMs      = o.bedFadeMs > 60000 ? 60000 : o.bedFadeMs;

  desk.power      = o.deskPower;
  desk.color      = rgb(o.deskR, o.deskG, o.deskB);
  desk.brightness = clampPct(o.deskBrightness);
  desk.effect     = (DeskEffect)(o.deskEffect < DESK_EFFECT_COUNT ? o.deskEffect : 0);
  desk.speed      = clampPct(o.deskSpeed);
  desk.intensity  = clampPct(o.deskIntensity);

  for (uint8_t k = 0; k < 4; k++) {
    stripLen[k] = o.stripLen[k];
    stripRev[k] = (o.stripRevMask >> k) & 1;
  }
  sanitiseStrips();
  return true;
}

void loadSettings() {
  SavedData s;
  EEPROM.get(0, s);

  if (s.magic != EEPROM_MAGIC ||
      s.checksum != checksumBytes((const uint8_t*)&s, offsetof(SavedData, checksum))) {
    loadSettingsV30();                   // updated from v3.0.0 -> keep its settings
    saveSettings();                      // otherwise first boot or corrupted -> defaults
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
    stripPin[k]  = s.stripPin[k];
    stripLen[k]  = s.stripLen[k];
    stripDesk[k] = (s.stripDeskMask >> k) & 1;
    stripRev[k]  = (s.stripRevMask >> k) & 1;
    stripOwn[k]  = (s.stripOwnMask >> k) & 1;
    stripColor[k] = rgb(s.stripRgb[k][0], s.stripRgb[k][1], s.stripRgb[k][2]);
  }
  sanitiseStrips();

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

  char buf[364];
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

// STATE|BED=power,r,g,b,brightness,fadeMs,level|DESK=power,r,g,b,brightness,effect,speed,intensity|VERSION=3|MOOD=id|MOODBED=0
// MOOD: the id of the mood that is playing on the desk, 0 = none. MOODBED: 1 = the bed plays it too
void sendState(bool echoSerial) {
  char buf[180];
  snprintf(buf, sizeof(buf),
    "STATE|BED=%d,%d,%d,%d,%d,%d,%d|DESK=%d,%d,%d,%d,%d,%d,%d,%d|VERSION=%d|MOOD=%u|MOODBED=%d",
    bed.power ? 1 : 0, bed.color.r, bed.color.g, bed.color.b,
    bed.brightness, (int)bed.fadeMs, (int)(bed.level + 0.5f),
    desk.power ? 1 : 0, desk.color.r, desk.color.g, desk.color.b,
    desk.brightness, (int)desk.effect, desk.speed, desk.intensity,
    PROTO_VERSION, mood.active ? (unsigned)mood.id : 0u, moodBed ? 1 : 0);

  sendRaw(buf, echoSerial);
  lastStateSent = millis();
  stateDirty    = false;
}

// One value per slot 1-8. PIN 0 = empty slot. ZONE: B = bed, D = desk, - = empty.
// COL: the strip's own colour as RRGGBB, or - when it follows the BED / DESK colour.
// CONFIG|LEN=40,40,60,55,0,0,0,0|REV=0,0,0,1,0,0,0,0|MAX=150|PIN=25,26,27,32,0,0,0,0|ZONE=B,B,D,D,-,-,-,-|COL=-,FF0000,-,-,-,-,-,-
void sendConfig(bool echoSerial) {
  char buf[360];
  size_t n = 0;
  auto add = [&](const char* fmt, int v) {
    if (n < sizeof(buf)) n += snprintf(buf + n, sizeof(buf) - n, fmt, v);
  };

  n = snprintf(buf, sizeof(buf), "CONFIG|LEN=");
  for (uint8_t s = 0; s < NUM_STRIPS; s++) add(s ? ",%d" : "%d", stripLen[s]);
  add("|REV=%d", stripRev[0] ? 1 : 0);
  for (uint8_t s = 1; s < NUM_STRIPS; s++) add(",%d", stripRev[s] ? 1 : 0);
  add("|MAX=%d", MAX_PER_STRIP);
  add("|PIN=%d", stripPin[0]);
  for (uint8_t s = 1; s < NUM_STRIPS; s++) add(",%d", stripPin[s]);
  add("|ZONE=%c", !stripPin[0] ? '-' : (stripDesk[0] ? 'D' : 'B'));
  for (uint8_t s = 1; s < NUM_STRIPS; s++) add(",%c", !stripPin[s] ? '-' : (stripDesk[s] ? 'D' : 'B'));
  add("|COL%c", '=');
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    if (s) add("%c", ',');
    if (stripOwn[s]) add("%06X", ((int)stripColor[s].r << 16) | ((int)stripColor[s].g << 8) | stripColor[s].b);
    else             add("%c", '-');
  }
  // FX: the strip's own effect as id:speed:intensity, or - when it runs the desk effect
  add("|FX%c", '=');
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    if (s) add("%c", ',');
    if (stripFx[s] == FX_FOLLOW) { add("%c", '-'); continue; }
    add("%d", stripFx[s]);
    add(":%d", stripSpeed[s]);
    add(":%d", stripIntensity[s]);
  }
  // BRI: the strip's own brightness, % of its zone
  add("|BRI=%d", stripBri[0]);
  for (uint8_t s = 1; s < NUM_STRIPS; s++) add(",%d", stripBri[s]);

  sendRaw(buf, echoSerial);
}

void sendInfo() {
  char buf[128];
  bool otaOk = esp_ota_get_next_update_partition(NULL) != NULL;
  snprintf(buf, sizeof(buf), "INFO|FW=%s|PROTO=%d|OTA=%d|MAXSTRIP=%d|CPRESETS=%d|SLOTS=%d",
    FW_VERSION, PROTO_VERSION, otaOk ? 1 : 0, MAX_PER_STRIP, CPRESET_SLOTS, NUM_STRIPS);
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
  bed.glide     = false;
}

// brightness slider: keep moving towards the newest value, never start over
void bedGlideTo(float target) {
  bed.fadeTo = target;
  bed.fading = true;
  bed.glide  = true;
}

uint32_t bedScaledFade(float target) {
  if (bed.brightness == 0) return 0;
  float frac = fabsf(target - bed.level) / (float)bed.brightness;
  if (frac > 1.0f) frac = 1.0f;
  return (uint32_t)(bed.fadeMs * frac);
}

void updateBedFade() {
  uint32_t now = millis();
  float dt = (float)(now - lastBedUpdate) / (float)FRAME_MS;
  lastBedUpdate = now;
  if (dt > 5.0f) dt = 5.0f;

  if (!bed.fading) return;

  if (bed.glide) {
    bed.level += (bed.fadeTo - bed.level) * (1.0f - powf(0.88f, dt));
    if (fabsf(bed.fadeTo - bed.level) < 0.05f) {
      bed.level  = bed.fadeTo;
      bed.fading = false;
      stateDirty = true;
    }
    return;
  }

  uint32_t elapsed = now - bed.fadeStart;         // overflow-safe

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

// ---------- own brightness per strip ----------

void updateStripBri() {
  uint32_t now = millis();
  float dt = (float)(now - lastBriUpdate) / (float)FRAME_MS;
  lastBriUpdate = now;
  if (dt > 5.0f) dt = 5.0f;
  float k = 1.0f - powf(0.88f, dt);

  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    float d = stripBri[s] - stripBriLive[s];
    stripBriLive[s] = (fabsf(d) < 0.05f) ? (float)stripBri[s] : stripBriLive[s] + d * k;
  }
}

// the brightness of the zone (or mood), cut down to the strip's own share
inline uint32_t ownScale(uint8_t s, uint32_t sc) {
  if (stripBriLive[s] >= 100.0f) return sc;
  float b = stripBriLive[s] / 100.0f;
  return (uint32_t)(sc * b * b);                   // perceptual, like every brightness here
}

// ---------- smooth colour changes ----------

Rgb targetColor(uint8_t s) {
  if (stripOwn[s]) return stripColor[s];
  return stripDesk[s] ? desk.color : bed.color;
}

// Every strip glides from the colour it shows now to the colour that was asked for.
// A new colour in the middle of a glide simply becomes the new destination.
void updateLiveColors() {
  uint32_t now = millis();
  float dt = (float)(now - lastColorUpdate) / (float)FRAME_MS;
  lastColorUpdate = now;
  if (dt > 5.0f) dt = 5.0f;

  float k = liveColorReady ? 1.0f - powf(0.90f, dt) : 1.0f;   // first call: start on the saved colour
  liveColorReady = true;

  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    Rgb t = targetColor(s);
    float goal[3] = { (float)t.r, (float)t.g, (float)t.b };
    for (uint8_t c = 0; c < 3; c++) {
      float d = goal[c] - liveColor[s][c];
      liveColor[s][c] = (fabsf(d) < 0.5f) ? goal[c] : liveColor[s][c] + d * k;
    }
  }
}

inline Rgb liveRgb(uint8_t s) {
  return rgb((uint8_t)(liveColor[s][0] + 0.5f), (uint8_t)(liveColor[s][1] + 0.5f), (uint8_t)(liveColor[s][2] + 0.5f));
}

void renderBed() {
  updateBedFade();
  uint32_t sc = pctToScale(bed.level);
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {     // empty slots have length 0
    if (stripDesk[s]) continue;
    fillStrip(s, liveRgb(s));
    stripScale[s] = ownScale(s, sc);
  }
}

// ---------- desk effects (every function draws ONE desk strip) ----------

// true on one render per FRAME_MS: paces the random sparkles, whatever the render rate
float fxTickAcc = 0;
bool  fxTick    = false;

// dt = frames that really passed since the last render (1.0 = FRAME_MS)
void advancePhases(float dt) {
  for (uint8_t k = 0; k <= NUM_STRIPS; k++) {
    uint8_t speed = (k == NUM_STRIPS) ? desk.speed : stripSpeed[k];

    fxPhase[k] += (0.2f + speed * 0.08f) * dt;
    if (fxPhase[k] >= 65536.0f) fxPhase[k] -= 65536.0f;

    // one breath takes 10 s at speed 0 and 1.5 s at speed 100
    float periodMs = 10000.0f * powf(0.15f, speed / 100.0f);
    fxBreath[k] += dt * FRAME_MS * TWO_PI / periodMs;
    if (fxBreath[k] >= TWO_PI) fxBreath[k] -= TWO_PI;
  }
}

// Smooth breathing: the curve is worked out in full precision and handed to the
// final brightness pass as one factor, so the LEDs never step through a coarse table.
void fxBreathing(const Fx& f) {
  float w     = (expf(sinf(f.breath)) - 0.36788f) * 0.42546f;   // 0..1, lingers softly at the bottom
  float depth = 0.15f + f.intensity * 0.0063f;                  // how far it dims (0.15 .. 0.78)
  float v     = 1.0f - depth * (1.0f - w);
  stripGain[f.slot] = v * v;                                    // eye -> LED brightness
  fillStrip(f.slot, f.color);
}

void fxColorFade(const Fx& f) {
  uint8_t spread = f.intensity / 25;
  for (uint8_t i = 0; i < f.len; i++)
    px(f.slot, i) = paletteColor16(PAL(PAL_FADE), fxPos(f, i * spread + f.d * 10));
}

void fxColorWave(const Fx& f) {
  uint8_t spread = 2 + f.intensity / 8;
  for (uint8_t i = 0; i < f.len; i++)
    px(f.slot, i) = paletteColor16(PAL(PAL_WAVE), fxPos(f, i * spread + f.d * 128));
}

void fxRainbow(const Fx& f) {
  uint8_t spread = 1 + f.intensity / 10;
  for (uint8_t i = 0; i < f.len; i++)
    px(f.slot, i) = hsv16(fxPos(f, i * spread + f.d * 64), 255, 255);
}

void fxFire(const Fx& f, float dt) {
  uint8_t s = f.slot;
  fireAcc[s] += (0.25f + f.speed * 0.01f) * dt;
  if (fireAcc[s] > 4.0f) fireAcc[s] = 4.0f;
  uint8_t cooling  = map(f.intensity, 0, 100, 90, 45);
  uint8_t sparking = map(f.intensity, 0, 100, 60, 190);

  while (fireAcc[s] >= 1.0f) {
    fireAcc[s] -= 1.0f;
    if (f.len < 3) continue;

    uint16_t coolMax = (cooling * 10) / f.len + 2;
    if (coolMax > 255) coolMax = 255;

    for (uint8_t i = 0; i < f.len; i++)
      heat[s][i] = qsub8(heat[s][i], rand8(0, (uint8_t)coolMax));

    for (int k = f.len - 1; k >= 2; k--)
      heat[s][k] = (heat[s][k - 1] + heat[s][k - 2] + heat[s][k - 2]) / 3;

    if (rand8() < sparking) {
      uint8_t y = rand8(0, f.len < 7 ? f.len : 7);
      heat[s][y] = qadd8(heat[s][y], rand8(160, 255));
    }
  }

  for (uint8_t i = 0; i < f.len; i++) px(s, i) = heatColor(heat[s][i]);
}

void fxNoise(const Fx& f, const Stop* pal, uint8_t n, uint8_t curtainDepth) {
  uint16_t zoom = 15 + f.intensity * 6 / 10;
  uint16_t z    = f.t * 2 + (f.frac >> 7);

  for (uint8_t i = 0; i < f.len; i++) {
    uint8_t v = stretchNoise(noise8(i * zoom + f.d * 4000, z));
    Rgb c = paletteColor(pal, n, v);

    if (curtainDepth) {
      uint8_t m = stretchNoise(noise8(i * (zoom / 2) + 20000 + f.d * 4000, (uint16_t)(z + 12345)));
      c = scaleVideo(c, 255 - scale8(255 - m, curtainDepth));
    }
    px(f.slot, i) = c;
  }
}

void fxSunset(const Fx& f) {
  for (uint8_t i = 0; i < f.len; i++)
    px(f.slot, i) = paletteColor16(PAL(PAL_SUNSET),
      (uint16_t)(((((uint32_t)f.t << 8) | f.frac) >> 1) + ((uint32_t)(i * 2 + f.d * 20) << 8)));
}

void fxGalaxy(const Fx& f) {
  fxNoise(f, PAL(PAL_GALAXY), 0);

  uint8_t s = f.slot;
  if (fxTick) {
    for (uint8_t i = 0; i < f.len; i++) stars[s][i] = qsub8(stars[s][i], 6);

    if (f.len && rand8() < 2 + f.intensity * 3 / 10) stars[s][rand8(0, f.len)] = 255;
  }

  for (uint8_t i = 0; i < f.len; i++) {
    uint8_t st = stars[s][i];
    if (!st) continue;
    Rgb& p = px(s, i);
    p.r = qadd8(p.r, scale8(st, 200));
    p.g = qadd8(p.g, scale8(st, 180));
    p.b = qadd8(p.b, st);
  }
}

void fxCyberpunk(const Fx& f) {
  uint8_t spread = 3 + f.intensity / 20;
  uint16_t base  = fxPos(f, 0);
  if (f.d & 1) base = (uint16_t)(0 - base);                  // every second desk strip runs the other way

  for (uint8_t i = 0; i < f.len; i++)
    px(f.slot, i) = paletteColor16(PAL(PAL_CYBER), (uint16_t)(base + ((uint16_t)(uint8_t)(i * spread) << 8)));

  if (fxTick && f.len >= 4 && rand8() < f.intensity / 12) {  // occasional glitch flash (intended)
    uint8_t p = rand8(0, f.len - 3);
    for (uint8_t j = 0; j < 3; j++) px(f.slot, p + j) = rgb(255, 255, 255);
  }
}

void drawFx(DeskEffect e, const Fx& f, float dt) {
  switch (e) {
    case DESK_BREATHING:  fxBreathing(f);                                                   break;
    case DESK_COLOR_FADE: fxColorFade(f);                                                   break;
    case DESK_COLOR_WAVE: fxColorWave(f);                                                   break;
    case DESK_RAINBOW:    fxRainbow(f);                                                     break;
    case DESK_FIRE:       fxFire(f, dt);                                                    break;
    case DESK_OCEAN:      fxNoise(f, PAL(PAL_OCEAN), 0);                                    break;
    case DESK_AURORA:     fxNoise(f, PAL(PAL_AURORA), map(f.intensity, 0, 100, 60, 220));   break;
    case DESK_SUNSET:     fxSunset(f);                                                      break;
    case DESK_GALAXY:     fxGalaxy(f);                                                      break;
    case DESK_CYBERPUNK:  fxCyberpunk(f);                                                   break;
    case DESK_CHILL:      fxNoise(f, PAL(PAL_CHILL), 0);                                    break;
    default:              fillStrip(f.slot, f.color);                                       break;
  }
}

// A changed effect does not jump in: the strip blends from the picture it showed
// (xfadeFrom) to the new effect. A second change during the blend starts from the mix.
void blendFromOld(uint8_t s, float dt) {
  xfade[s] -= dt * FRAME_MS / (float)XFADE_MS;
  if (xfade[s] <= 0.0f) {
    xfade[s] = 0.0f;
    return;
  }
  float p = xfade[s] * xfade[s] * (3.0f - 2.0f * xfade[s]);
  uint8_t f = (uint8_t)(p * 255.0f);
  for (uint8_t i = 0; i < stripLen[s]; i++) fb[s][i] = lerpRgb(fb[s][i], xfadeFrom[s][i], f);
  stripGain[s] += (xfadeGain[s] - stripGain[s]) * p;
}

void renderDesk() {
  uint32_t now = millis();
  float dt = (float)(now - lastDeskRender) / (float)FRAME_MS;
  lastDeskRender = now;
  if (dt > 5.0f) dt = 5.0f;                        // after a long pause: carry on, do not jump

  float target = desk.power ? desk.brightness : 0;
  desk.level += (target - desk.level) * (1.0f - powf(0.88f, dt));
  if (fabsf(target - desk.level) < 0.05f) desk.level = target;

  if (desk.level <= 0.0f) {
    fillDesk(rgb(0, 0, 0));
    for (uint8_t d = 0; d < deskCount; d++) stripScale[deskIdx[d]] = 0;
    return;
  }

  advancePhases(dt);

  fxTickAcc += dt;
  fxTick = fxTickAcc >= 1.0f;
  if (fxTick) fxTickAcc -= floorf(fxTickAcc);

  for (uint8_t d = 0; d < deskCount; d++) {
    uint8_t s    = deskIdx[d];
    bool ownFx   = (stripFx[s] != FX_FOLLOW);
    uint8_t k    = ownFx ? s : NUM_STRIPS;         // own clock, or the clock of the whole desk

    Fx f;
    f.d         = d;
    f.slot      = s;
    f.len       = stripLen[s];
    f.speed     = ownFx ? stripSpeed[s]     : desk.speed;
    f.intensity = ownFx ? stripIntensity[s] : desk.intensity;
    f.color     = liveRgb(s);
    f.t         = (uint16_t)fxPhase[k];
    f.t8        = (uint8_t)f.t;
    f.frac      = (uint8_t)((fxPhase[k] - floorf(fxPhase[k])) * 256.0f);
    f.breath    = fxBreath[k];

    DeskEffect e = ownFx ? (DeskEffect)stripFx[s] : desk.effect;
    // a strip that only has its own colour shows that colour instead of the desk
    // effect (it still breathes with the breathing effect)
    if (!ownFx && stripOwn[s] && e != DESK_BREATHING) e = DESK_STATIC;

    if ((uint8_t)e != shownFx[s]) {                // effect changed: keep what the strip shows now
      memcpy(xfadeFrom[s], fb[s], sizeof(fb[s]));
      xfadeGain[s] = stripGain[s];
      xfade[s]     = 1.0f;
      shownFx[s]   = (uint8_t)e;
    }

    stripGain[s] = 1.0f;
    drawFx(e, f, dt);
    if (xfade[s] > 0.0f) blendFromOld(s, dt);
  }

  float lv = desk.level / 100.0f;
  lv *= lv;                                        // perceptual brightness
  for (uint8_t d = 0; d < deskCount; d++) {
    uint8_t  s  = deskIdx[d];
    uint32_t sc = (uint32_t)(stripGain[s] * lv * 65536.0f);
    stripScale[s] = ownScale(s, sc > 65536u ? 65536u : sc);   // applied in the output stage
  }
}

// ---------- whole-picture transition ----------

// From now on the LEDs blend from what they show at this moment to the new picture.
// Starting one in the middle of another carries on from the mix, never from the old start.
void startTransition(uint32_t ms) {
  memcpy(transFrom, lastSent, sizeof(transFrom));
  transStart = millis();
  transDur   = ms;
  transOn    = ms > 0;
}

void updateTransition() {
  transMix = 0;
  if (!transOn) return;
  uint32_t el = millis() - transStart;
  if (el >= transDur) {
    transOn = false;
    return;
  }
  float p = (float)el / (float)transDur;
  transMix = 1.0f - p * p * (3.0f - 2.0f * p);
}

// ---------- mood light (draws the DESK strips, and the bed strips while moodBed is on) ----------

Rgb moodSaturate(Rgb c) {
  if (mood.saturation >= 100) return c;
  int grey = (c.r * 77 + c.g * 150 + c.b * 29) >> 8;
  int s = mood.saturation;
  return rgb(grey + (c.r - grey) * s / 100, grey + (c.g - grey) * s / 100, grey + (c.b - grey) * s / 100);
}

// colour at pos 0..1 of the mood's colours. wrap = the last colour runs back into the first
Rgb moodAt(float pos, bool wrap) {
  uint8_t n = mood.count;
  if (n <= 1) return moodSaturate(rgb(mood.rgb[0][0], mood.rgb[0][1], mood.rgb[0][2]));

  float x = pos * (wrap ? n : n - 1);
  int   k = (int)x;
  float f = x - k;
  if (!wrap && k >= n - 1) {
    k = n - 2;
    f = 1.0f;
  }
  k %= n;
  const uint8_t* a = mood.rgb[k];
  const uint8_t* b = mood.rgb[(k + 1) % n];
  return moodSaturate(rgb(
    (uint8_t)(a[0] + (b[0] - a[0]) * f + 0.5f),
    (uint8_t)(a[1] + (b[1] - a[1]) * f + 0.5f),
    (uint8_t)(a[2] + (b[2] - a[2]) * f + 0.5f)));
}

inline float fracf(float v) { return v - floorf(v); }

void renderMood() {
  uint32_t now = millis();
  float dt = (float)(now - lastMoodRender) / 1000.0f;       // seconds
  lastMoodRender = now;
  if (dt > 0.1f) dt = 0.1f;

  // one colour step takes 20 s at speed 0, 4 s at 50 and 0.8 s at 100
  float period = 20.0f * powf(0.04f, mood.speed / 100.0f);
  moodPhase += dt / period;
  if (moodPhase >= 60.0f) moodPhase -= 60.0f;
  moodNoise += dt * (20.0f + mood.speed * 4.0f);
  if (moodNoise >= 65536.0f) moodNoise -= 65536.0f;

  uint8_t n    = mood.count ? mood.count : 1;
  float   t    = moodPhase;
  float   gain = 1.0f;
  Rgb     flat = moodAt(fracf(t / n), true);                // colour of "everything moves through the colours"

  if (mood.effect == MOOD_BREATHING) {
    float w = (expf(sinf(t * TWO_PI)) - 0.36788f) * 0.42546f;
    float v = 1.0f - 0.7f * (1.0f - w);
    gain = v * v;
  } else if (mood.effect == MOOD_PULSE) {
    float x   = fracf(t * 2.0f);
    float env = x < 0.1f ? x / 0.1f : expf(-4.0f * (x - 0.1f));
    env = env * env * (3.0f - 2.0f * env);
    gain = 0.08f + 0.92f * env;
  }

  uint32_t sc = (uint32_t)(pctToScale(mood.brightness) * gain);

  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    if (!stripDesk[s] && !moodBed) continue;                // the bed keeps its own light
    uint8_t len = stripLen[s];
    stripScale[s] = ownScale(s, sc);
    if (!len) continue;

    switch (mood.effect) {
      case MOOD_GRADIENT:
        for (uint8_t i = 0; i < len; i++) px(s, i) = moodAt(len > 1 ? (float)i / (len - 1) : 0.0f, false);
        break;

      case MOOD_CYCLE:
        for (uint8_t i = 0; i < len; i++) px(s, i) = moodAt(fracf((float)i / len + t / n), true);
        break;

      case MOOD_RAINBOW:
        for (uint8_t i = 0; i < len; i++)
          px(s, i) = moodSaturate(hsv16((uint16_t)(fracf((float)i / len + t / 3.0f) * 65535.0f), 255, 255));
        break;

      case MOOD_OCEAN: {
        uint16_t z = (uint16_t)moodNoise;
        for (uint8_t i = 0; i < len; i++)
          px(s, i) = moodAt(stretchNoise(noise8(i * 40 + s * 4000, z)) / 255.0f, false);
        break;
      }

      case MOOD_FIRE: {
        Fx f;
        f.d = 0; f.slot = s; f.len = len; f.speed = mood.speed; f.intensity = 70;
        f.color = flat; f.t = 0; f.t8 = 0; f.frac = 0; f.breath = 0;
        fxFire(f, dt * 1000.0f / FRAME_MS);                 // runs the flame; its heat is coloured below
        for (uint8_t i = 0; i < len; i++) {
          uint8_t h = heat[s][i];
          px(s, i) = scaleVideo(moodAt(h / 255.0f, false), h >= 96 ? 255 : h * 255 / 96);
        }
        break;
      }

      case MOOD_SOLID:
        fillStrip(s, moodAt(0.0f, false));
        break;

      default:                                              // fade, breathing, pulse
        fillStrip(s, flat);
        break;
    }
  }
}

void moodStop() {
  if (!mood.active) return;
  mood.active = 0;
  startTransition(MOOD_OFF_MS);
  markDirty();
  stateDirty = true;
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
  stripScale[s] = 65536;           // the test draws its own levels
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

// ---------- OTA progress on the first DESK strip (blue bar) ----------

void renderOta() {
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    fillStrip(s, rgb(0, 0, 0));
    stripScale[s] = 65536;         // the bar draws its own levels
  }

  // first desk strip that has LEDs, otherwise the first strip that has any
  int8_t bar = -1;
  for (uint8_t d = 0; d < deskCount && bar < 0; d++)
    if (stripLen[deskIdx[d]]) bar = deskIdx[d];
  for (uint8_t s = 0; s < NUM_STRIPS && bar < 0; s++)
    if (stripLen[s]) bar = s;
  if (bar < 0 || !otaSize) return;

  uint8_t  len = stripLen[bar];
  uint16_t lit = (uint16_t)((uint64_t)otaReceived * len / otaSize);
  for (uint16_t i = 0; i < lit && i < len; i++) fb[bar][i] = rgb(0, 30, 90);
  if (lit < len) fb[bar][lit] = ((millis() / 250) & 1) ? rgb(0, 90, 255) : rgb(0, 0, 0);
}

// ---------- output to strips (power limiter + only send what changed) ----------

uint8_t powerScale() {
  uint32_t sum = 0;
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    uint32_t part = 0;
    for (uint8_t i = 0; i < stripLen[s]; i++)
      part += fb[s][i].r + fb[s][i].g + fb[s][i].b;
    sum += (uint32_t)(((uint64_t)part * stripScale[s]) >> 16);
  }

  uint32_t idle = totalLeds();
  uint32_t mA   = sum * 20 / 255 + idle;          // ~20 mA/channel at full, ~1 mA idle/LED
  if (mA <= PSU_MILLIAMPS || PSU_MILLIAMPS <= idle) return 255;
  return (uint8_t)((uint32_t)(PSU_MILLIAMPS - idle) * 255 / (mA - idle));
}

// colour x brightness x power limit, in 1/8 of an LED step (0..2040);
// a lit channel never drops to 0 (keeps the hue)
inline uint16_t fineLevel(uint8_t v, uint32_t sc, uint8_t lim) {
  if (!v || !sc) return 0;
  uint32_t o = ((uint32_t)v * sc + 4096u) >> 13;
  if (lim < 255) o = (o * (lim + 1)) >> 8;
  return o ? (uint16_t)o : 1;
}

inline uint8_t roundLevel(uint16_t fine) {
  if (!fine) return 0;
  uint8_t o = (fine + 4) >> 3;
  return o ? o : 1;
}

// An LED only knows whole steps. The part that is left over is carried to the next
// frame, so over a few frames the eye sees the level in between: a fade has 8x more steps.
inline uint8_t ditherLevel(uint16_t fine, uint8_t& err) {
  if (!ditherOn) return roundLevel(fine);
  if (!fine) return 0;
  uint16_t acc = fine + err;
  err = acc & 7;
  return acc >> 3;
}

// during a whole-picture transition: between the level the LED showed and the new one.
// Mixed on a square-root scale, which the eye reads as an even fade.
inline uint16_t mixLevel(uint16_t fine, uint8_t from) {
  float a = sqrtf((float)fine);
  float b = sqrtf((float)from * 8.0f);
  float v = a + (b - a) * transMix;
  return (uint16_t)(v * v + 0.5f);
}

// Works out what one strip must show and writes it to the strip object.
// Returns true when the picture changed (live stream); push = the LED data changed.
bool stageStrip(uint8_t s, uint8_t lim, bool& push) {
  bool changed = false;
  uint32_t sc = stripScale[s];

  for (uint8_t i = 0; i < stripLen[s]; i++) {
    Rgb c = fb[s][i];
    uint16_t fr = fineLevel(c.r, sc, lim);
    uint16_t fg = fineLevel(c.g, sc, lim);
    uint16_t fl = fineLevel(c.b, sc, lim);
    if (transMix > 0.0f) {
      const Rgb& from = transFrom[s][i];
      fr = mixLevel(fr, from.r);
      fg = mixLevel(fg, from.g);
      fl = mixLevel(fl, from.b);
    }

    Rgb  r = rgb(roundLevel(fr), roundLevel(fg), roundLevel(fl));
    Rgb& o = lastSent[s][i];
    if (r.r != o.r || r.g != o.g || r.b != o.b) {
      o = r;
      changed = true;
    }

    uint8_t* e = ditherErr[s][i];
    uint32_t led = ((uint32_t)ditherLevel(fr, e[0]) << 16) | ((uint32_t)ditherLevel(fg, e[1]) << 8) | ditherLevel(fl, e[2]);
    if (strips[s]->getPixelColor(i) != led) {
      strips[s]->setPixelColor(i, led);
      push = true;
    }
  }
  return changed;
}

void showFrame() {
  uint32_t now = millis();
  uint8_t  lim = powerScale();
  updateTransition();

  // dithering needs a fast refresh; with very many LEDs it would flicker, so it rests
  uint32_t refreshUs = 0;
  for (uint8_t s = 0; s < NUM_STRIPS; s++)
    if (strips[s]) refreshUs += 400 + (uint32_t)stripLen[s] * 30;
  ditherOn = SMOOTH_DITHER && refreshUs <= DITHER_MAX_US;

  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    if (!strips[s]) continue;
    bool push = needPush[s];
    if (stageStrip(s, lim, push) || needPush[s]) frameChanged = true;

    if (push || now - lastPush[s] >= REFRESH_MS) {
      strips[s]->show();
      lastPush[s] = now;
      needPush[s] = false;
    }
  }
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

// A strip was added or removed: save, tell the app, restart. The strips are only
// ever created at boot, so the new setup comes up exactly like after a power cycle.
void restartWithNewStrips(const char* cmd) {
  saveSettings();
  sendAck(cmd);
  sendConfig(replySerial);
  SerialBT.flush();
  delay(300);
  ESP.restart();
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
    EEPROM.write(STRIPFX_ADDR, 0);
    EEPROM.write(MOOD_ADDR, 0);
    EEPROM.write(STRIPBRI_ADDR, 0);
    EEPROM.commit();
    sendAck(cmd);
    delay(200);
    ESP.restart();
    return;
  }

  // ---------- mood light ----------
  // MOOD_COLORS hands over the colours, MOOD_PLAY starts the mood with them
  // (two short lines, because one command line holds 63 characters).
  if (starts(up, "MOOD_COLORS ")) {
    const char* p = argAfter(up, "MOOD_COLORS ");
    uint8_t count = 0;
    uint8_t got[MOOD_MAX_COLORS][3];
    while (*p) {
      char* end;
      unsigned long v = strtoul(p, &end, 16);
      if (end - p != 6 || count >= MOOD_MAX_COLORS || (*end && *end != ' ')) { sendError("BAD_ARGS", cmd); return; }
      got[count][0] = (v >> 16) & 0xFF;
      got[count][1] = (v >> 8) & 0xFF;
      got[count][2] = v & 0xFF;
      count++;
      p = end;
      while (*p == ' ') p++;
    }
    if (!count) { sendError("BAD_ARGS", cmd); return; }
    memcpy(moodPending, got, sizeof(moodPending));
    moodPendingCount = count;
    sendAck(cmd);
    return;
  }

  if (starts(up, "MOOD_PLAY ")) {
    char name[12];
    int  e = -1;
    if (sscanf(argAfter(up, "MOOD_PLAY "), "%d %11s %d %d %d %d", &a, name, &b, &c, &d, &e) != 6 || a < 1 || a > 65535) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    int fx = -1;
    for (uint8_t i = 0; i < MOOD_EFFECT_COUNT; i++)
      if (strcasecmp(name, MOOD_NAMES[i]) == 0) fx = i;
    if (fx < 0)            { sendError("UNKNOWN_EFFECT", cmd); return; }
    if (!moodPendingCount) { sendError("NO_COLORS", cmd);      return; }

    startTransition(constrain(c, 0, 60000));       // from what the LEDs show right now
    mood.active       = 1;
    mood.id           = a;
    mood.effect       = fx;
    mood.brightness   = clampPct(b);
    mood.transitionMs = constrain(c, 0, 60000);
    mood.speed        = clampPct(d);
    mood.saturation   = clampPct(e);
    mood.count        = moodPendingCount;
    memcpy(mood.rgb, moodPending, sizeof(mood.rgb));
    changed(cmd);
    return;
  }

  if (is(up, "MOOD_OFF")) {
    moodStop();
    stateDirty = true;
    sendAck(cmd);
    return;
  }

  // MOOD_BED 1: the bed strips play the mood too. MOOD_BED 0: the bed stays the bed light.
  if (starts(up, "MOOD_BED ")) {
    if (sscanf(argAfter(up, "MOOD_BED "), "%d", &a) != 1) { sendError("BAD_ARGS", cmd); return; }
    if (moodBed != (a != 0)) {
      moodBed = (a != 0);
      if (mood.active) startTransition(MOOD_OFF_MS);
    }
    changed(cmd);
    return;
  }

  // a desk control takes the desk back from the mood (the bed controls never end it)
  bool deskStripColor = false;
  if (starts(up, "STRIP_COLOR ") && sscanf(argAfter(up, "STRIP_COLOR "), "%d", &a) == 1 && a >= 1 && a <= NUM_STRIPS) {
    deskStripColor = stripDesk[a - 1];
  }
  if (mood.active && (starts(up, "DESK_") || starts(up, "PRESET ") || starts(up, "CPRESET_APPLY ") ||
      starts(up, "STRIP_FX ") || deskStripColor || is(up, "ALL_OFF"))) {
    moodStop();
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
  if (starts(up, "STRIP_ADD ")) {
    char zone[8];
    if (sscanf(argAfter(up, "STRIP_ADD "), "%d %d %7s", &a, &b, zone) != 3 ||
        b < 0 || b > MAX_PER_STRIP || (strcmp(zone, "BED") != 0 && strcmp(zone, "DESK") != 0)) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    if (!pinAllowed(a))     { sendError("BAD_PIN", cmd);    return; }
    if (slotOfPin(a) >= 0)  { sendError("PIN_IN_USE", cmd); return; }

    int8_t slot = -1;
    for (uint8_t s = 0; s < NUM_STRIPS && slot < 0; s++)
      if (!stripPin[s]) slot = s;
    if (slot < 0)           { sendError("NO_FREE_SLOT", cmd); return; }

    stripPin[slot]  = (uint8_t)a;
    stripLen[slot]  = (uint8_t)b;
    stripDesk[slot] = (strcmp(zone, "DESK") == 0);
    stripRev[slot]  = false;
    stripOwn[slot]  = false;
    stripFx[slot]   = FX_FOLLOW;
    restartWithNewStrips(cmd);
    return;
  }

  if (starts(up, "STRIP_DEL ")) {
    if (sscanf(argAfter(up, "STRIP_DEL "), "%d", &a) != 1 || a < 1 || a > NUM_STRIPS) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    if (!stripPin[a - 1]) { sendError("NO_STRIP", cmd); return; }

    if (strips[a - 1]) {                       // leave the removed strip dark
      strips[a - 1]->updateLength(MAX_PER_STRIP);
      strips[a - 1]->show();
    }
    stripPin[a - 1] = 0;
    sanitiseStrips();
    restartWithNewStrips(cmd);
    return;
  }

  // STRIP_PIN <n> <pin>: the strip was rewired. If another strip has that pin, the two swap pins.
  if (starts(up, "STRIP_PIN ")) {
    if (sscanf(argAfter(up, "STRIP_PIN "), "%d %d", &a, &b) != 2 || a < 1 || a > NUM_STRIPS) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    if (!stripPin[a - 1]) { sendError("NO_STRIP", cmd); return; }
    if (!pinAllowed(b))   { sendError("BAD_PIN", cmd);  return; }
    if (stripPin[a - 1] == b) { sendAck(cmd); return; }

    for (uint8_t s = 0; s < NUM_STRIPS; s++) {  // both pins go dark before they change hands
      if (strips[s] && (s == a - 1 || stripPin[s] == b)) {
        strips[s]->updateLength(MAX_PER_STRIP);
        strips[s]->show();
      }
    }
    int8_t other = slotOfPin(b);
    if (other >= 0) stripPin[other] = stripPin[a - 1];
    stripPin[a - 1] = (uint8_t)b;
    restartWithNewStrips(cmd);
    return;
  }

  if (starts(up, "STRIP_ZONE ")) {
    char zone[8];
    if (sscanf(argAfter(up, "STRIP_ZONE "), "%d %7s", &a, zone) != 2 || a < 1 || a > NUM_STRIPS ||
        (strcmp(zone, "BED") != 0 && strcmp(zone, "DESK") != 0)) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    if (!stripPin[a - 1]) { sendError("NO_STRIP", cmd); return; }

    stripDesk[a - 1] = (strcmp(zone, "DESK") == 0);
    rebuildZones();
    needPush[a - 1] = true;
    configChanged(cmd);
    return;
  }

  // STRIP_COLOR <n> <r> <g> <b>   or   STRIP_COLOR <n> OFF  (follow the BED / DESK colour again)
  if (starts(up, "STRIP_COLOR ")) {
    const char* args = argAfter(up, "STRIP_COLOR ");
    char word[8];
    int got = sscanf(args, "%d %d %d %d", &a, &b, &c, &d);
    bool off = (got == 1 && sscanf(args, "%d %7s", &a, word) == 2 && strcmp(word, "OFF") == 0);
    if ((got != 4 && !off) || a < 1 || a > NUM_STRIPS) { sendError("BAD_ARGS", cmd); return; }
    if (!stripPin[a - 1]) { sendError("NO_STRIP", cmd); return; }

    stripOwn[a - 1] = !off;
    if (!off) stripColor[a - 1] = rgb(clampByte(b), clampByte(c), clampByte(d));
    configChanged(cmd);
    return;
  }

  // STRIP_FX <n> <effect> [<speed> <intensity>]   or   STRIP_FX <n> OFF  (run the desk effect again)
  if (starts(up, "STRIP_FX ")) {
    char name[16];
    int got = sscanf(argAfter(up, "STRIP_FX "), "%d %15s %d %d", &a, name, &b, &c);
    if ((got != 2 && got != 4) || a < 1 || a > NUM_STRIPS) { sendError("BAD_ARGS", cmd); return; }
    if (!stripPin[a - 1])  { sendError("NO_STRIP", cmd); return; }
    if (!stripDesk[a - 1]) { sendError("NOT_DESK", cmd); return; }

    if (strcmp(name, "OFF") == 0) {
      stripFx[a - 1] = FX_FOLLOW;
    } else {
      int8_t e = -1;
      for (uint8_t i = 0; i < DESK_EFFECT_COUNT && e < 0; i++)
        if (strcasecmp(name, EFFECT_NAMES[i]) == 0) e = i;
      if (e < 0) { sendError("UNKNOWN_EFFECT", cmd); return; }

      stripFx[a - 1] = (uint8_t)e;
      if (got == 4) {
        stripSpeed[a - 1]     = clampPct(b);
        stripIntensity[a - 1] = clampPct(c);
      }
    }
    configChanged(cmd);
    return;
  }

  if (starts(up, "STRIP_LEN ")) {
    if (sscanf(argAfter(up, "STRIP_LEN "), "%d %d", &a, &b) != 2 || a < 1 || a > NUM_STRIPS) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    if (!stripPin[a - 1]) { sendError("NO_STRIP", cmd); return; }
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

  if (starts(up, "STRIP_BRIGHT ")) {
    if (sscanf(argAfter(up, "STRIP_BRIGHT "), "%d %d", &a, &b) != 2 || a < 1 || a > NUM_STRIPS) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    if (!stripPin[a - 1]) { sendError("NO_STRIP", cmd); return; }
    stripBri[a - 1] = clampPct(b);                 // the strip glides there (updateStripBri)
    configChanged(cmd);
    return;
  }

  if (starts(up, "STRIP_REVERSE ")) {
    if (sscanf(argAfter(up, "STRIP_REVERSE "), "%d %d", &a, &b) != 2 || a < 1 || a > NUM_STRIPS) {
      sendError("BAD_ARGS", cmd);
      return;
    }
    if (!stripPin[a - 1]) { sendError("NO_STRIP", cmd); return; }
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
    if (!stripPin[a - 1]) { sendError("NO_STRIP", cmd); return; }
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
    if (bed.power) bedGlideTo(bed.brightness);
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
  // 1. Which pins have strips is saved, so read the settings first,
  //    then blank EVERY possible pixel (MAX length) of every strip
  EEPROM.begin(EEPROM_SIZE);
  loadSettings();
  loadStripFx();
  loadMood();
  loadStripBri();
  createStrips();
  rebuildZones();

  // 2. USB Serial: never waits for a PC
  Serial.begin(115200);

  buildSinTable();
  loadCustomPresets();

  // 3. Restore lights. Power-up / brownout: full soft fade. Watchdog recovery: quick.
  esp_reset_reason_t rr = esp_reset_reason();
  bool coldStart = (rr == ESP_RST_POWERON || rr == ESP_RST_BROWNOUT || rr == ESP_RST_UNKNOWN);

  if (bed.power) {
    bed.level = 0;
    bedFadeTo(bed.brightness, coldStart ? bed.fadeMs : 300);
  }
  if (mood.active) startTransition(coldStart ? 2000 : 300);    // the saved mood comes up from black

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
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    if (!stripPin[s]) continue;
    Serial.printf(" Strip %d: D%d, %d LEDs, %s\n", s + 1, stripPin[s], stripLen[s], stripDesk[s] ? "DESK" : "BED");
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
  if (now - lastFrame >= RENDER_MS) {
    lastFrame = now;
    if (otaActive) {
      renderOta();
    } else if (mood.active) {
      updateStripBri();
      updateLiveColors();
      renderBed();                   // the bed is its own light, unless it follows the mood
      renderMood();
      renderTest();
    } else {
      updateStripBri();
      updateLiveColors();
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