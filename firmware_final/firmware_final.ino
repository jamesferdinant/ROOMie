// ============================================================
// SMART ROOM LIGHTS — ESP32 FIRMWARE v5.0.0
// Two phones can be connected at the same time; both see every change.
// Wi-Fi: the phone hands over the home Wi-Fi once (WIFI_SET, over Bluetooth). From then on
// the light joins it at every boot; phones and the PC reach it there (TCP 4211, same commands
// as Bluetooth), and the PC / phone stream screen colours and music to it (UDP 4210).
// Wi-Fi and Bluetooth do not fit in the memory together: Bluetooth only comes on when the
// home Wi-Fi is not set up, or cannot be reached (WIFI_FALLBACK_MS). WIFI_RETRY tries again.
// Board:     DOIT ESP32 DEVKIT V1
// Partition: "Minimal SPIFFS (1.9MB APP with OTA)"   <- needed for OTA
// Transport: Bluetooth Classic SPP, Wi-Fi TCP (+ USB Serial for debugging)
// Up to 8 strips. Each strip has its own data pin, LED count (0-150)
// and zone (BED or DESK), all set from the phone:
//   STRIP_ADD <pin> <leds> <BED|DESK>      STRIP_DEL <strip>
//   STRIP_PIN <strip> <pin>                STRIP_ZONE <strip> <BED|DESK>
// BED and DESK are plain lights: on/off, one colour, a brightness.
// Everything animated is a MOOD, sent by the app (MOOD_COLORS + MOOD_PLAY):
// it plays on the DESK strips, and on the BED strips too while MOOD_BED is 1.
// First boot: BED on D25 + D26, DESK on D27 + D32.
// Settings saved by v3.1 - v3.5 are carried over.
//
// Type HELP in Serial Monitor (115200, "Newline") or a Bluetooth
// terminal to see every command.
// ============================================================

#include <Arduino.h>
#include <esp32-hal-bt.h>
#include <esp_bt.h>
#include <esp_bt_main.h>
#include <esp_bt_device.h>
#include <esp_gap_bt_api.h>
#include <esp_spp_api.h>
#include <Adafruit_NeoPixel.h>
#include <EEPROM.h>
#include <Update.h>
#include <esp_timer.h>
#include <esp_ota_ops.h>
#include <stddef.h>
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>
#include <freertos/message_buffer.h>
#include <freertos/stream_buffer.h>
#include <freertos/semphr.h>
#include <WiFi.h>
#include <ESPmDNS.h>
#include <Preferences.h>
#include <lwip/sockets.h>
#include <lwip/netdb.h>

// Own LED output (see stripShow) on the ESP32 core 2.x; newer cores use the library's
#if ESP_IDF_VERSION_MAJOR < 5
#include <driver/rmt.h>
#define OWN_LED_DRIVER  1
#else
#define OWN_LED_DRIVER  0
#endif

#if !defined(CONFIG_BT_ENABLED) || !defined(CONFIG_BLUEDROID_ENABLED)
#error Bluetooth is not enabled for this board. Select "DOIT ESP32 DEVKIT V1".
#endif

#if !defined(CONFIG_BT_SPP_ENABLED)
#error Serial Bluetooth (SPP) is not available for this board.
#endif

// ============================================================
// CONFIG
// ============================================================

#define FW_VERSION      "5.2.0"   // 5.2.0: Bluetooth by hand (power on 3x, BOOT held 3 s, BT_MODE) + 25 s Bluetooth at power-up
                                  // 4.0.1: Bluetooth never holds up the effects, LED data safe from flashes,
                                  //        DESK_ON brings back the mood that DESK_OFF switched off
                                  // 4.1.0: two phones at the same time (own Bluetooth code instead of BluetoothSerial);
                                  //        MOODSET tells the other phone what the playing mood looks like
                                  // 5.0.0: Wi-Fi with Bluetooth as the backup; live screen and music sync over UDP
#define PROTO_VERSION   11        // 7 = mood light (MOOD_COLORS / MOOD_PLAY / MOOD_OFF, MOOD in STATE)
                                  // 8 = own brightness per strip (STRIP_BRIGHT, BRI in CONFIG)
                                  // 9 = the mood is for the desk; MOOD_BED lets the bed follow (MOODBED in STATE)
                                  // 10 = desk effects, built-in and custom presets removed; "running" mood effect
                                  // 11 = Wi-Fi (WIFI_SET / WIFI_FORGET / GET_WIFI, WIFI message), live sync (LIVE in STATE, LIVE_STOP),
                                  //      SYNC_SET / SYNC message (screen sync settings, relayed to the PC app)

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
#define SMOOTH_DITHER   1         // 1 = show in-between brightness levels by dithering over frames, 0 = off
#define DITHER_MAX_US   12000     // dithering rests when one full refresh of all strips takes longer
#define REFRESH_MS      1000      // re-send unchanged strips once per second
#define CMD_LEN         208       // WIFI_SET carries the Wi-Fi name and password as hex

// LED data: the whole RMT memory for the one channel that sends every strip in turn.
// The data is refilled every 256 bits instead of every 32, so an interrupt that comes
// late (Bluetooth) no longer corrupts a frame into a white flash.
#define LED_RMT_BLOCKS  8
#define LED_LATCH_US    300       // pause a strip needs between two frames

// Bluetooth output: lines wait here for the sender task, so a phone that reads slowly
// (screen off, far away) never stops the effects
#define BT_TX_BUFFER    4096

// Phones connected at the same time. The Bluetooth radio of this ESP32 core holds 2 links.
#define BT_MAX_CLIENTS  2
#define BT_RX_BUFFER    2048      // bytes waiting per phone until loop() reads them
#define BT_WRITE_MAX    330       // bytes per Bluetooth write
#define BT_CONG_WAIT_MS 300       // how long a line waits for a phone that is not taking data
#define BT_ALL          0x7F      // a line for every link (phone or PC)
#define BT_FRAME        0x80      // marks a live FRAME: dropped for a phone that is not taking data

// Wi-Fi links: phones or the PC on the home network, slots after the Bluetooth ones
#define NET_CLIENTS     4         // two phones, the PC app and one spare
#define MAX_LINKS       (BT_MAX_CLIENTS + NET_CLIENTS)
#define NET_TCP_PORT    4211      // the same text commands as Bluetooth
#define NET_UDP_PORT    4210      // live packets + "who is there" (RMDISC)
#define NET_TX_BUFFER   4096      // bytes waiting per Wi-Fi link
#define NET_HOSTNAME    "roomie"  // roomie.local
#define WIFI_ENABLED    1         // 1 = Wi-Fi first, Bluetooth when the Wi-Fi is not there; 0 = Bluetooth only (saved Wi-Fi kept, never started)
#define WIFI_RETRY_MS   90000     // on Bluetooth with a saved Wi-Fi and nobody connected: try the Wi-Fi again this often
#define WIFI_FALLBACK_MS 45000  // no Wi-Fi for this long after boot: Bluetooth instead
#define WIFI_LOST_MS    60000     // Wi-Fi gone for this long later on: Bluetooth instead
// Bluetooth by hand: for a phone that cannot reach the light over the Wi-Fi (a VPN on the phone, ...)
#define BOOT_BT_MS      25000     // power-up with a saved Wi-Fi: Bluetooth first for this long; a phone that sends BT_MODE keeps it
#define PCYCLE_COUNT    3         // powered up this many times in a row, each time for less than PCYCLE_MS: Bluetooth mode
#define PCYCLE_MS       6000
#define BOOT_BTN_PIN    0         // the board's BOOT button
#define BOOT_BTN_MS     3000      // held this long: Bluetooth mode, or back to the Wi-Fi
#define SIGNAL_MS       1500      // the strips flash 3x: blue = Bluetooth mode, green = back to Wi-Fi

// Live sync: screen colours (PC) or music levels (PC / phone), streamed over UDP
#define LIVE_TIMEOUT_MS 6000      // no packet for this long: back to the light from before (a weak Wi-Fi stalls for seconds)
#define LIVE_IN_MS      250       // blend into the live picture
#define LIVE_OUT_MS     800       // blend back out of it
#define LIVE_MAX_BANDS  16

// EEPROM layout
#define EEPROM_SIZE     512
#define EEPROM_MAGIC    0xA5      // main settings at address 0
#define SETTINGS_END    64        // 64..319 held presets and strip effects up to v3.5; not used any more
#define MOOD_ADDR       320       // mood light block
#define MOOD_MAGIC      0x4D
#define MOOD_MAX_COLORS 6
#define MOOD_OFF_MS     800       // blend back to bed + desk when the mood ends
#define STRIPBRI_ADDR   360       // own brightness per strip (after the mood light)
#define STRIPBRI_MAGIC  0xB7
#define SAVE_DELAY_MS   2000

// Live stream
#define STREAM_DEFAULT_FPS 12
#define FRAME_MAX_LEDS  600       // live preview (FRAME) only while the strips have at most this many LEDs
#define FRAME_BYTES     (FRAME_MAX_LEDS * 3)
#define FRAME_TEXT_LEN  (24 + ((FRAME_BYTES + 2) / 3) * 4)

// Strip test
#define TEST_MS         3000

// OTA
#define OTA_BLOCK       4096
#define OTA_TIMEOUT_MS  10000
#define OTA_TRIAL_MS    180000    // a new firmware no phone can reach within 3 minutes is undone

// ============================================================
// ALL TYPES — must stay ABOVE every function
// (the Arduino IDE inserts auto-generated prototypes before the first function)
// ============================================================

struct Rgb { uint8_t r, g, b; };
typedef uint8_t Pal3[3];              // one colour of a palette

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
  uint8_t  unused[3];              // desk effect, speed, intensity up to v3.5: kept so saved settings still load
  uint8_t  stripPin[NUM_STRIPS];   // 0 = empty slot
  uint8_t  stripLen[NUM_STRIPS];
  uint8_t  stripDeskMask;          // bit set = DESK, clear = BED
  uint8_t  stripRevMask;
  uint8_t  stripOwnMask;           // bit set = strip has its own colour
  uint8_t  stripRgb[NUM_STRIPS][3];
  uint8_t  checksum;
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
  MOOD_RUNNING,         // running lights: bands of light chase along the strip, one colour after the other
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

struct LineReader {
  char    buf[CMD_LEN];
  uint8_t len      = 0;
  bool    overflow = false;
};

// One connected phone (Bluetooth) or phone / PC (Wi-Fi, slots from BT_MAX_CLIENTS on).
// The Bluetooth task or the network task fills in the first part, loop() owns the second.
struct Link {
  volatile uint32_t    handle = 0;      // 0 = free slot (Wi-Fi: socket + 1)
  volatile uint32_t    gen    = 0;      // counts the connections this slot has had
  volatile bool        cong   = false;  // the phone is not taking data right now
  StreamBufferHandle_t rx     = nullptr;
  SemaphoreHandle_t    txDone = nullptr;
  bool                 slow   = false;  // sender task: gave up waiting for it last time
  bool                 broken = false;  // sender task: a line was cut off, start the next on a new line
  StreamBufferHandle_t tx     = nullptr; // Wi-Fi only: lines on their way out (the network task sends them)

  bool       known   = false;           // loop() has greeted this connection
  uint32_t   seenGen = 0;
  bool       stream  = false;           // wants live FRAMEs
  LineReader reader;
};

// Wi-Fi as the phones see it (WIFI message)
enum WifiState : uint8_t { WS_OFF = 0, WS_CONNECTING, WS_CONNECTED, WS_NOT_FOUND, WS_BAD_PASSWORD, WS_BLUETOOTH };   // BLUETOOTH = switched by hand

// Live sync. A packet (UDP, little endian):
//   0 'R'  1 'M'  2 version (1)  3 type  4 flags (bit 0: START = take over from another sender)  5 seq
//   type 1 SCREEN: 6 brightness 0-100  7 smoothing (x2 ms)  8 blocks, then per block:
//                  strip slot 0-7, count n, n x RGB; the n colours are spread along the strip
//   type 2 MUSIC:  6 brightness 0-100  7 effect  8 zones (bit 0 desk, bit 1 bed)
//                  9 level  10 bass  11 mid  12 treble  13 beat (0 = none, else its strength)
//                  14 bands n (0-16), n x band, then colours m (0 = the mood's), m x RGB
enum LiveMode : uint8_t { LIVE_OFF = 0, LIVE_SCREEN, LIVE_MUSIC };
enum MusicEffect : uint8_t { MUSIC_PULSE = 0, MUSIC_SPECTRUM, MUSIC_ENERGY, MUSIC_FLASH, MUSIC_EFFECT_COUNT };

#define LIVE_PACKET_MAX 1460
struct LivePacket {                       // one packet, handed from the network task to loop()
  uint32_t ip;
  uint16_t port;
  uint16_t len;
  uint8_t  data[LIVE_PACKET_MAX];
};

struct HelpEntry {
  const char* cmd;       // "#NAME" = section header
  const char* args;
  const char* desc;
  const char* example;
};

// the blocks must not overlap
static_assert(sizeof(SavedData) <= SETTINGS_END, "SavedData grew past its block");
static_assert(MOOD_ADDR + sizeof(MoodStore) <= STRIPBRI_ADDR, "mood light overlaps the strip brightness");
static_assert(STRIPBRI_ADDR + sizeof(StripBriStore) <= EEPROM_SIZE, "strip brightness does not fit the EEPROM");

// ============================================================
// OBJECTS
// One NeoPixel object per used slot, created once at boot (createStrips).
// Adding or removing a strip saves the new setup and restarts the ESP32.
// ============================================================

Link cl[MAX_LINKS];

Adafruit_NeoPixel* strips[NUM_STRIPS] = { nullptr };

MessageBufferHandle_t btTx = nullptr;          // lines on their way to the phone (btSendTask)
uint8_t  btTxOut[FRAME_TEXT_LEN + 1];          // the line the sender task is writing (first byte: who it is for)
uint8_t  txMask      = BT_ALL;                 // phones the next line goes to (bit per slot)
int8_t   cmdClient   = -1;                     // phone whose command is being carried out, -1 = none (USB)
int8_t   otaClient   = -1;                     // phone that is sending the firmware update
int8_t   drainClient = -1;                     // phone whose leftover update data is thrown away

int16_t  ledPin      = -1;                     // pin the LED channel is routed to right now
bool     ledDriverOn = false;
uint32_t lastShowUs[NUM_STRIPS];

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

uint8_t deskIdx[NUM_STRIPS];                   // slots of the DESK strips, in order (rebuildZones)
uint8_t deskCount = 0;

Rgb      fb[NUM_STRIPS][MAX_PER_STRIP];        // render buffer, PHYSICAL order (0 = data input)
Rgb      lastSent[NUM_STRIPS][MAX_PER_STRIP];  // what the LEDs currently show
bool     needPush[NUM_STRIPS];
uint32_t lastPush[NUM_STRIPS];

BedState  bed;
DeskState desk;

SavedData         lastSaved;

bool      haveSaved       = false;
bool      settingsDirty   = false;
uint32_t  settingsDirtyAt = 0;
uint32_t  saveCount       = 0;

bool      stateDirty      = true;
uint32_t  lastStateSent   = 0;
uint32_t  lastFrame       = 0;

bool      anyLink     = false;         // at least one phone is connected
uint8_t   linkCount         = 0;             // how many
uint32_t  droppedCmds     = 0;
bool      replySerial     = false;

LineReader usbRx;

// live stream (which phones get it: Link.stream)
uint16_t streamIntervalMs = 1000 / STREAM_DEFAULT_FPS;
uint32_t lastStreamSent   = 0;
uint16_t frameSeq         = 0;
bool     frameChanged     = true;
uint8_t  frameRaw[FRAME_BYTES];
char     frameText[FRAME_TEXT_LEN + 1];        // first byte: who it is for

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
uint32_t btDrainLast    = 0;

uint32_t lastDeskRender = 0;

// Wi-Fi (the home network is saved in the "roomie" Preferences, not in the EEPROM block)
Preferences netPrefs;
char        wifiSsid[33]  = "";
char        wifiPass[64]  = "";
bool        wifiStarted   = false;                    // the Wi-Fi radio is on
WifiState   wifiState     = WS_OFF;
bool        wifiAnnounce  = false;                    // tell every link the Wi-Fi state at the next look
volatile uint8_t wifiReason = 0;                      // why the last connection ended (Wi-Fi event)
uint32_t    wifiDownSince = 0;                        // not connected since (0 = connected)
bool        wifiEverUp    = false;
bool        btUp          = false;                    // Bluetooth runs (no Wi-Fi, or Wi-Fi gave up)
WifiState   wifiFailed    = WS_OFF;                   // why Wi-Fi gave up (reported while on Bluetooth)
uint8_t     liveGain      = 100;                      // LIVE_BRI: the phone's share of the sender's brightness
char        syncCfg[128]  = "mode=smart area=full lock=60 speed=50";   // screen sync settings (SYNC_SET), for the PC app
uint32_t    lastWifiPoll  = 0;
uint32_t    lastWifiTry   = 0;                        // when Wi-Fi was last given up on / tried again
bool        mdnsStarted   = false;
uint32_t    bootBtUntil   = 0;                        // power-up Bluetooth window: Wi-Fi from then on (0 = no window)
bool        pcycleArmed   = false;                    // power-up counter is up: cleared after PCYCLE_MS
uint32_t    btnDownSince  = 0;                        // BOOT button held since (0 = not held)
bool        btnFired      = false;
uint32_t    signalStart   = 0;                        // strip flash (0 = none)
Rgb         signalColor;
volatile bool netUp       = false;                    // loop() -> network task: the home network is there
MessageBufferHandle_t liveRx = nullptr;               // live packets, network task -> loop()
LivePacket  liveIn;                                   // the one loop() reads
LivePacket  netPkt;                                   // the one the network task fills

// live sync: what draws the strips while a PC or phone streams
LiveMode  liveMode       = LIVE_OFF;
uint32_t  liveLast       = 0;                         // last packet taken
uint32_t  liveIp         = 0;                         // the sender that has the light
uint16_t  livePort       = 0;
uint32_t  blockIp        = 0;                         // stopped from a phone: ignored until it sends START
uint8_t   liveStrips     = 0;                         // strips the live picture draws (bit per slot)
uint8_t   liveBri        = 100;
uint8_t   liveSmooth     = 30;                        // x 2 ms
uint32_t  lastLiveRender = 0;
Rgb       liveTarget[NUM_STRIPS][MAX_PER_STRIP];      // screen colours as they came, LOGICAL order
Rgb       liveCur[NUM_STRIPS][MAX_PER_STRIP];         // on their way there

uint8_t   musicFx        = MUSIC_PULSE;
float     musicIn[4]     = { 0 };                     // level, bass, mid, treble as they came, 0-1
float     musicOut[4]    = { 0 };                     // what is shown: jumps up, falls slowly
float     bandIn[LIVE_MAX_BANDS];
float     bandOut[LIVE_MAX_BANDS];
uint8_t   bandCount      = 0;
float     beatEnv        = 0;                         // 1 on a beat, dies away
float     beatStep       = 0;                         // palette position: one colour further per beat
float     beatStepShown  = 0;
float     energyPeak     = 0;
uint8_t   musicPal[MOOD_MAX_COLORS][3];
uint8_t   musicPalCount  = 0;                         // 0 = the mood's colours

const char* const WIFI_NAMES[] = { "OFF", "CONNECTING", "CONNECTED", "NOT_FOUND", "BAD_PASSWORD", "BLUETOOTH" };
const char* const LIVE_NAMES[] = { "off", "screen", "music" };

// fire mood: how hot every LED is, and the time owed to the simulation of each strip
uint8_t  heat[NUM_STRIPS][MAX_PER_STRIP];
float    fireAcc[NUM_STRIPS] = { 0 };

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
bool      moodResume = false;                          // the desk was switched off during the mood: DESK_ON plays it again
MoodStore lastMoodSaved;
bool      haveMoodSaved    = false;
// colours of MOOD_COLORS, waiting for MOOD_PLAY: one set per phone, the last one for USB
uint8_t   moodPending[MAX_LINKS + 1][MOOD_MAX_COLORS][3];
uint8_t   moodPendingCount[MAX_LINKS + 1] = { 0 };
float     moodPhase        = 0;                        // in colours; wraps at 60 (divisible by 1..6)
float     moodNoise        = 0;
uint32_t  lastMoodRender   = 0;

const char* const MOOD_NAMES[MOOD_EFFECT_COUNT] = {
  "solid", "fade", "gradient", "breathing", "pulse", "fire", "ocean", "rainbow", "cycle", "running"
};

const char B64[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

// Help table (HELP / HELP <command>)
const HelpEntry HELP_TABLE[] = {
  {"#SYSTEM",         "",               "",                                    ""},
  {"HELP",            "[command]",      "List commands / details for one",     "HELP BED_COLOR"},
  {"PING",            "",               "Connection check, replies PONG",      "PING"},
  {"GET_STATE",       "",               "Current bed + desk state",            "GET_STATE"},
  {"GET_CONFIG",      "",               "Strip lengths + reverse flags",       "GET_CONFIG"},
  {"GET_INFO",        "",               "Firmware + protocol version",         "GET_INFO"},
  {"STATUS",          "",               "Uptime, memory, reset reason",        "STATUS"},
  {"ALL_OFF",         "",               "Bed fades out, desk off",             "ALL_OFF"},
  {"FACTORY_RESET",   "",               "Erase ALL settings, reboot",          "FACTORY_RESET"},

  {"#BED",            "",               "",                                    ""},
  {"BED_ON",          "",               "Fade bed in",                         "BED_ON"},
  {"BED_OFF",         "",               "Fade bed out",                        "BED_OFF"},
  {"BED_COLOR",       "<r> <g> <b>",    "Bed colour, 0-255 each",              "BED_COLOR 255 120 50"},
  {"BED_BRIGHTNESS",  "<0-100>",        "Bed brightness %",                    "BED_BRIGHTNESS 40"},
  {"BED_FADE",        "<ms>",           "Fade time 0-60000 ms",                "BED_FADE 3000"},

  {"#DESK",           "",               "",                                    ""},
  {"DESK_ON",         "",               "Desk on",                             "DESK_ON"},
  {"DESK_OFF",        "",               "Desk off",                            "DESK_OFF"},
  {"DESK_COLOR",      "<r> <g> <b>",    "Desk colour, 0-255 each",             "DESK_COLOR 0 120 255"},
  {"DESK_BRIGHTNESS", "<0-100>",        "Desk brightness %",                   "DESK_BRIGHTNESS 60"},

  {"#STRIPS (slots 1-8, GET_CONFIG shows them)", "", "", ""},
  {"STRIP_ADD",       "<pin> <0-150> <BED|DESK>", "Add a strip, then restart", "STRIP_ADD 33 60 DESK"},
  {"STRIP_DEL",       "<1-8>",          "Remove a strip, then restart",        "STRIP_DEL 5"},
  {"STRIP_PIN",       "<1-8> <pin>",     "Change a strip's pin, then restart", "STRIP_PIN 2 33"},
  {"STRIP_ZONE",      "<1-8> <BED|DESK>","Move a strip to BED or DESK",        "STRIP_ZONE 2 DESK"},
  {"STRIP_COLOR",     "<1-8> <r> <g> <b> | <1-8> OFF", "Own colour for one strip / follow its zone again", "STRIP_COLOR 3 255 0 80"},
  {"STRIP_LEN",       "<1-8> <0-150>",  "LED count of one strip",              "STRIP_LEN 3 60"},
  {"STRIP_BRIGHT",    "<1-8> <0-100>",  "Own brightness of one strip, % of its zone", "STRIP_BRIGHT 2 50"},
  {"STRIP_REVERSE",   "<1-8> <0|1>",    "Flip effect direction",               "STRIP_REVERSE 4 1"},
  {"TEST_STRIP",      "<1-8>",          "Red = LED 0, white chase to end, 3s", "TEST_STRIP 3"},

  {"#MOOD LIGHT (desk strips; a DESK command ends it)", "", "", ""},
  {"MOOD_BED",        "<0|1>",          "1 = the bed strips play the mood too", "MOOD_BED 1"},
  {"MOOD_COLORS",     "<RRGGBB> [.. up to 6]", "Colours for the next MOOD_PLAY", "MOOD_COLORS FF6B35 FF3D81 6C2BD9"},
  {"MOOD_PLAY",       "<id> <effect> <bri> <ms> <spd> <sat>",
                                        "Blend to the mood in <ms> (solid fade gradient breathing pulse fire ocean rainbow cycle running)",
                                                                               "MOOD_PLAY 1 gradient 65 4000 50 100"},
  {"MOOD_OFF",        "",               "Back to the plain desk light",        "MOOD_OFF"},

  {"#WI-FI + LIVE SYNC", "",             "",                                    ""},
  {"WIFI_SET",        "<name hex> [password hex]", "Join the home Wi-Fi (saved)", "WIFI_SET 4D794E6574 70617373776F7264"},
  {"WIFI_FORGET",     "",               "Forget the Wi-Fi, Bluetooth only",    "WIFI_FORGET"},
  {"WIFI_RETRY",      "",               "On Bluetooth: try the Wi-Fi again",   "WIFI_RETRY"},
  {"BT_MODE",         "",               "Wi-Fi off, Bluetooth until WIFI_RETRY","BT_MODE"},
  {"GET_WIFI",        "",               "Wi-Fi state, address, signal",        "GET_WIFI"},
  {"LIVE_STOP",       "",               "End screen / music sync",             "LIVE_STOP"},
  {"LIVE_BRI",        "<0-100>",        "Brightness of screen / music sync, %", "LIVE_BRI 70"},
  {"SYNC_SET",        "<key=value ...>","Screen sync settings for the PC app", "SYNC_SET mode=smart area=center"},
  {"GET_SYNC",        "",               "The screen sync settings",            "GET_SYNC"},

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

uint32_t pctToScale(float pct) {         // perceptual brightness 0-100% -> 0-65536
  if (pct <= 0.0f)   return 0;
  if (pct >= 100.0f) return 65536;
  float x = pct / 100.0f;
  return (uint32_t)(x * x * 65535.0f) + 1;
}

Rgb hsv16(uint16_t hue, uint8_t sat, uint8_t val) {   // hue in 1/256 steps
  uint32_t c = Adafruit_NeoPixel::ColorHSV(hue, sat, val);
  return rgb((c >> 16) & 0xFF, (c >> 8) & 0xFF, c & 0xFF);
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

// logical index i (effect direction) -> physical pixel
inline Rgb& px(uint8_t s, uint8_t i) {
  if (stripRev[s]) i = stripLen[s] - 1 - i;
  return fb[s][i];
}

void fillStrip(uint8_t s, Rgb c) {
  for (uint8_t i = 0; i < stripLen[s]; i++) fb[s][i] = c;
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
    }
    if (stripLen[s] > MAX_PER_STRIP) stripLen[s] = MAX_PER_STRIP;
  }
}

void rebuildZones() {
  deskCount = 0;
  for (uint8_t s = 0; s < NUM_STRIPS; s++)
    if (stripPin[s] && stripDesk[s]) deskIdx[deskCount++] = s;
  memset(heat, 0, sizeof(heat));
}

uint16_t totalLeds() {
  uint16_t t = 0;
  for (uint8_t k = 0; k < NUM_STRIPS; k++) t += stripLen[k];
  return t;
}

// ---------- LED data out ----------

#if OWN_LED_DRIVER
// bytes -> WS2812 bits, 25 ns per tick (same timing as the NeoPixel library)
void IRAM_ATTR ledTranslate(const void* src, rmt_item32_t* dest, size_t srcSize,
                            size_t wanted, size_t* translated, size_t* itemNum) {
  if (!src || !dest) {
    *translated = 0;
    *itemNum    = 0;
    return;
  }
  const rmt_item32_t bit0 = {{{ 16, 1, 34, 0 }}};
  const rmt_item32_t bit1 = {{{ 32, 1, 18, 0 }}};
  const uint8_t* p = (const uint8_t*)src;
  size_t size = 0, num = 0;
  while (size < srcSize && num < wanted) {
    for (uint8_t i = 0; i < 8; i++) {
      dest->val = (*p & (0x80 >> i)) ? bit1.val : bit0.val;
      dest++;
      num++;
    }
    size++;
    p++;
  }
  *translated = size;
  *itemNum    = num;
}

// One channel, installed once, with all the RMT memory.
void ledDriverBegin(uint8_t pin) {
  rmt_config_t cfg = {};
  cfg.rmt_mode      = RMT_MODE_TX;
  cfg.channel       = RMT_CHANNEL_0;
  cfg.gpio_num      = (gpio_num_t)pin;
  cfg.clk_div       = 2;
  cfg.mem_block_num = LED_RMT_BLOCKS;
  cfg.tx_config.carrier_freq_hz      = 38000;
  cfg.tx_config.carrier_level        = RMT_CARRIER_LEVEL_HIGH;
  cfg.tx_config.carrier_duty_percent = 33;
  cfg.tx_config.carrier_en           = false;
  cfg.tx_config.loop_en              = false;
  cfg.tx_config.idle_level           = RMT_IDLE_LEVEL_LOW;
  cfg.tx_config.idle_output_en       = true;

  if (rmt_config(&cfg) != ESP_OK) return;
  if (rmt_driver_install(RMT_CHANNEL_0, 0, 0) != ESP_OK) return;
  if (rmt_translator_init(RMT_CHANNEL_0, ledTranslate) != ESP_OK) {
    rmt_driver_uninstall(RMT_CHANNEL_0);
    return;
  }
  ledPin      = pin;
  ledDriverOn = true;
}
#endif

// Sends the pixels of one strip. Use this, never strips[s]->show().
void stripShow(uint8_t s) {
  Adafruit_NeoPixel* p = strips[s];
  if (!p) return;

#if OWN_LED_DRIVER
  static bool tried = false;
  int16_t pin = p->getPin();
  if (!tried) {
    tried = true;
    ledDriverBegin((uint8_t)pin);
  }
  if (ledDriverOn) {
    if (pin != ledPin) {
      pinMatrixOutDetach((uint8_t)ledPin, false, false);     // the last strip's pin: a plain output again, low
      rmt_set_gpio(RMT_CHANNEL_0, RMT_MODE_TX, (gpio_num_t)pin, false);
      ledPin = pin;
    }
    uint32_t gap = micros() - lastShowUs[s];
    if (gap < LED_LATCH_US) delayMicroseconds(LED_LATCH_US - gap);
    rmt_write_sample(RMT_CHANNEL_0, p->getPixels(), (size_t)p->numPixels() * 3, true);
    lastShowUs[s] = micros();
    return;
  }
#endif
  p->show();                                   // the library's own output
}

// Boot only. Each strip is created at MAX length so every pixel can be blanked,
// then shrunk to its saved length.
void createStrips() {
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    needPush[s] = true;
    lastPush[s] = 0;
    stripScale[s] = 0;
    stripBriLive[s] = stripBri[s];
    // every LED starts at another point of the dither cycle, so they never flicker together
    for (uint8_t i = 0; i < MAX_PER_STRIP; i++)
      for (uint8_t c = 0; c < 3; c++) ditherErr[s][i][c] = (i * 3 + c * 5 + s) & 7;
    if (!stripPin[s]) continue;
    strips[s] = new Adafruit_NeoPixel(MAX_PER_STRIP, stripPin[s], PIXEL_TYPE);
    strips[s]->begin();
    strips[s]->clear();
    stripShow(s);
    strips[s]->updateLength(stripLen[s] ? stripLen[s] : 1);
  }
}

void setStripLen(uint8_t s, uint8_t len) {
  if (!strips[s]) return;
  if (len > MAX_PER_STRIP) len = MAX_PER_STRIP;
  if (len == stripLen[s]) return;

  strips[s]->clear();
  stripShow(s);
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

void saveSettings() {
  SavedData s;
  buildSaved(s);
  settingsDirty = false;

  bool wrote = false;
  if (!haveSaved || memcmp(&s, &lastSaved, sizeof(s)) != 0) {
    EEPROM.put(0, s);
    lastSaved = s;
    haveSaved = true;
    wrote     = true;
  }
  MoodStore m = mood;
  m.magic    = MOOD_MAGIC;
  m.active   = (mood.active ? 1 : 0) | (moodBed ? 2 : 0) | (moodResume ? 4 : 0);   // bit 1 = the bed follows the mood, bit 2 = DESK_ON plays it again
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
  moodResume      = (m.active & 4) != 0;
  mood.brightness = clampPct(m.brightness);
  mood.speed      = clampPct(m.speed);
  mood.saturation = clampPct(m.saturation);
  lastMoodSaved   = m;
  haveMoodSaved   = true;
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

// ---------- Bluetooth: up to BT_MAX_CLIENTS phones at once ----------
// The events below run in the Bluetooth task. They only note what happened;
// loop() and the sender task do the work.

int8_t btSlotOf(uint32_t handle) {
  if (!handle) return -1;
  for (uint8_t i = 0; i < BT_MAX_CLIENTS; i++)
    if (cl[i].handle == handle) return i;
  return -1;
}

void btSppEvent(esp_spp_cb_event_t event, esp_spp_cb_param_t* p) {
  int8_t s;
  switch (event) {
    case ESP_SPP_INIT_EVT:
      esp_bt_gap_set_scan_mode(ESP_BT_CONNECTABLE, ESP_BT_GENERAL_DISCOVERABLE);
      esp_spp_start_srv(ESP_SPP_SEC_NONE, ESP_SPP_ROLE_SLAVE, 0, "ESP32SPP");
      break;

    case ESP_SPP_SRV_OPEN_EVT:                       // a phone connected
      if (p->srv_open.status != ESP_SPP_SUCCESS) break;
      s = -1;
      for (uint8_t i = 0; i < BT_MAX_CLIENTS && s < 0; i++)
        if (!cl[i].handle) s = i;
      if (s < 0) {                                   // every slot is taken
        esp_spp_disconnect(p->srv_open.handle);
        break;
      }
      cl[s].cong = false;
      cl[s].gen++;
      cl[s].handle = p->srv_open.handle;
      break;

    case ESP_SPP_CLOSE_EVT:                          // a phone left
      s = btSlotOf(p->close.handle);
      if (s < 0) break;
      cl[s].handle = 0;
      cl[s].cong   = false;
      xStreamBufferSend(cl[s].rx, "\n", 1, 0);       // ends a line it left half sent
      xSemaphoreGive(cl[s].txDone);                  // the sender task must not wait for it
      break;

    case ESP_SPP_CONG_EVT:
      s = btSlotOf(p->cong.handle);
      if (s >= 0) cl[s].cong = p->cong.cong;
      break;

    case ESP_SPP_WRITE_EVT:                          // a write is done, the next may follow
      s = btSlotOf(p->write.handle);
      if (s < 0) break;
      if (p->write.status == ESP_SPP_SUCCESS && p->write.cong) cl[s].cong = true;
      xSemaphoreGive(cl[s].txDone);
      break;

    case ESP_SPP_DATA_IND_EVT:                       // bytes from a phone
      s = btSlotOf(p->data_ind.handle);
      if (s >= 0) xStreamBufferSend(cl[s].rx, p->data_ind.data, p->data_ind.len, 0);
      break;

    default:
      break;
  }
}

// pairing: the same answers BluetoothSerial gave, so phones that are paired stay paired
void btGapEvent(esp_bt_gap_cb_event_t event, esp_bt_gap_cb_param_t* p) {
  if (event == ESP_BT_GAP_PIN_REQ_EVT) {
    esp_bt_pin_code_t pin;
    if (p->pin_req.min_16_digit) {
      memset(pin, '0', ESP_BT_PIN_CODE_LEN);
      esp_bt_gap_pin_reply(p->pin_req.bda, true, 16, pin);
    } else {
      memcpy(pin, "1234", 4);
      esp_bt_gap_pin_reply(p->pin_req.bda, true, 4, pin);
    }
  } else if (event == ESP_BT_GAP_CFM_REQ_EVT) {
    esp_bt_gap_ssp_confirm_reply(p->cfm_req.bda, true);
  }
}

// ---------- output to app / serial (every message ends with '\n') ----------

volatile bool btSending = false;

// Writes one line to one phone, in pieces. A phone that is slow to read (screen off,
// far away) makes only this task wait, never the effects, and not for long: its live
// frames are skipped, and after one wait in vain its lines are dropped until it reads again.
void btWriteTo(uint8_t i, const uint8_t* data, size_t n, bool frame) {
  Link& c = cl[i];
  uint32_t  h = c.handle;
  if (!h || !c.txDone) return;
  if (!c.cong) c.slow = false;
  if (c.cong && (frame || c.slow)) return;

  bool started = false;
  while (n) {
    uint32_t t0   = millis();
    uint32_t wait = started ? 1500 : BT_CONG_WAIT_MS;        // a line that was begun gets more patience
    while (c.cong && c.handle == h && millis() - t0 < wait) vTaskDelay(pdMS_TO_TICKS(5));
    if (c.handle != h) return;
    if (c.cong) {
      c.slow = true;
      if (started) c.broken = true;
      return;
    }

    if (c.broken) {                                          // the line before this one was cut off
      static uint8_t nl = '\n';
      xSemaphoreTake(c.txDone, 0);
      if (esp_spp_write(h, 1, &nl) != ESP_OK) return;
      if (xSemaphoreTake(c.txDone, pdMS_TO_TICKS(2000)) != pdTRUE || c.handle != h) return;
      c.broken = false;
      continue;
    }

    size_t part = n > BT_WRITE_MAX ? BT_WRITE_MAX : n;
    xSemaphoreTake(c.txDone, 0);
    if (esp_spp_write(h, part, (uint8_t*)data) != ESP_OK ||
        xSemaphoreTake(c.txDone, pdMS_TO_TICKS(2000)) != pdTRUE || c.handle != h) {
      if (started) c.broken = true;
      return;
    }
    started = true;
    data += part;
    n    -= part;
  }
}

// The only place that writes to the phones. First byte of every line: who it is for.
void btSendTask(void*) {
  for (;;) {
    size_t n = xMessageBufferReceive(btTx, btTxOut, sizeof(btTxOut), portMAX_DELAY);
    if (n < 2) continue;
    btSending = true;
    for (uint8_t i = 0; i < MAX_LINKS; i++)
      if (btTxOut[0] & (1 << i)) {
        bool frame = (btTxOut[0] & BT_FRAME) != 0;
        if (i < BT_MAX_CLIENTS) btWriteTo(i, btTxOut + 1, n - 1, frame);
        else                    netQueueTo(i, btTxOut + 1, n - 1, frame);
      }
    btSending = false;
  }
}

// Hands a line (first byte: who it is for) to the sender task.
// Never waits: false = no room, the line is dropped.
bool btQueue(const uint8_t* data, size_t n) {
  if (!btTx || n < 2) return false;
  return xMessageBufferSend(btTx, data, n, 0) == n;
}

// before a restart: let the lines that are waiting go out
void btFlush() {
  uint32_t t0 = millis();
  while (btTx && (!xMessageBufferIsEmpty(btTx) || btSending) && millis() - t0 < 1500) delay(5);
  delay(50);
}

// The sender task: every line to a phone or the PC goes through it, Bluetooth or Wi-Fi.
bool linkBegin() {
  btTx = xMessageBufferCreate(BT_TX_BUFFER);
  if (!btTx) return false;
  // core 0: next to Bluetooth / Wi-Fi, away from the LEDs
  return xTaskCreatePinnedToCore(btSendTask, "btSend", 4096, nullptr, 1, nullptr, 0) == pdPASS;
}

// Starts Bluetooth. The light is then visible as DEVICE_NAME.
bool btBegin() {
  for (uint8_t i = 0; i < BT_MAX_CLIENTS; i++) {
    if (!cl[i].rx)     cl[i].rx     = xStreamBufferCreate(BT_RX_BUFFER, 1);   // kept when Bluetooth comes back
    if (!cl[i].txDone) cl[i].txDone = xSemaphoreCreateBinary();
    if (!cl[i].rx || !cl[i].txDone) return false;
  }

  // Classic Bluetooth only: the memory BLE would hold is given back (Wi-Fi needs it)
  if (!btStarted()) {
    esp_bt_controller_mem_release(ESP_BT_MODE_BLE);   // the radio's BLE part only; Bluedroid keeps its memory
    esp_bt_controller_config_t bcfg = BT_CONTROLLER_INIT_CONFIG_DEFAULT();
    bcfg.mode = ESP_BT_MODE_CLASSIC_BT;
    if (esp_bt_controller_init(&bcfg) != ESP_OK) return false;
    if (esp_bt_controller_enable(ESP_BT_MODE_CLASSIC_BT) != ESP_OK) return false;
  }
  esp_bluedroid_status_t st = esp_bluedroid_get_status();
  if (st == ESP_BLUEDROID_STATUS_UNINITIALIZED && esp_bluedroid_init() != ESP_OK) return false;
  if (st != ESP_BLUEDROID_STATUS_ENABLED && esp_bluedroid_enable() != ESP_OK) return false;

  if (esp_bt_gap_register_callback(btGapEvent) != ESP_OK) return false;
  if (esp_spp_register_callback(btSppEvent) != ESP_OK) return false;
#if ESP_IDF_VERSION_MAJOR >= 5
  esp_spp_cfg_t cfg = {};
  cfg.mode = ESP_SPP_MODE_CB;
  if (esp_spp_enhanced_init(&cfg) != ESP_OK) return false;
#else
  if (esp_spp_init(ESP_SPP_MODE_CB) != ESP_OK) return false;
#endif
  esp_bt_dev_set_device_name(DEVICE_NAME);

  esp_bt_cod_t cod;                                  // same device class BluetoothSerial announced
  cod.major   = 0b00001;
  cod.minor   = 0b000100;
  cod.service = 0b00000010110;
  esp_bt_gap_set_cod(cod, ESP_BT_INIT_COD);
  btUp = true;
  return true;
}

// Stops Bluetooth and gives its memory back, so the Wi-Fi radio can start without a restart.
void btEnd() {
  for (uint8_t i = 0; i < BT_MAX_CLIENTS; i++)
    if (cl[i].handle) esp_spp_disconnect(cl[i].handle);
  delay(250);
  esp_spp_deinit();
  delay(250);
  esp_bluedroid_disable();
  esp_bluedroid_deinit();
  esp_bt_controller_disable();
  esp_bt_controller_deinit();
  for (uint8_t i = 0; i < BT_MAX_CLIENTS; i++) {     // trackClients() sees them leave
    cl[i].handle = 0;
    cl[i].cong   = false;
    cl[i].gen++;
  }
  btUp = false;
}

// ---------- Wi-Fi links: phones / the PC on the home network ----------
// One task (core 0) owns every socket: it reads commands into the link's rx buffer (like the
// Bluetooth task does), sends what the sender task left in the link's tx buffer, answers
// RMDISC and hands live packets to loop(). Nothing here touches the lights.

int      udpSock = -1;
int      tcpSock = -1;
uint8_t  netPend[NET_CLIENTS][1024];                 // part of a line the socket has not taken yet
uint16_t netPendLen[NET_CLIENTS];
uint16_t netPendOff[NET_CLIENTS];

void netCloseLink(uint8_t i) {
  Link& c = cl[i];
  uint32_t h = c.handle;
  if (!h) return;
  c.handle = 0;
  close((int)h - 1);
  netPendLen[i - BT_MAX_CLIENTS] = 0;
  xStreamBufferSend(c.rx, "\n", 1, 0);               // ends a line it left half sent
}

void netCloseAll() {
  for (uint8_t i = BT_MAX_CLIENTS; i < MAX_LINKS; i++) netCloseLink(i);
  if (udpSock >= 0) close(udpSock);
  if (tcpSock >= 0) close(tcpSock);
  udpSock = tcpSock = -1;
}

void netNonBlocking(int fd) {
  fcntl(fd, F_SETFL, fcntl(fd, F_GETFL, 0) | O_NONBLOCK);
}

bool netOpen() {
  sockaddr_in a = {};
  a.sin_family      = AF_INET;
  a.sin_addr.s_addr = htonl(INADDR_ANY);
  int one = 1;

  udpSock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
  if (udpSock < 0) return false;
  setsockopt(udpSock, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
  a.sin_port = htons(NET_UDP_PORT);
  if (bind(udpSock, (sockaddr*)&a, sizeof(a)) < 0) return false;
  netNonBlocking(udpSock);

  tcpSock = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
  if (tcpSock < 0) return false;
  setsockopt(tcpSock, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
  a.sin_port = htons(NET_TCP_PORT);
  if (bind(tcpSock, (sockaddr*)&a, sizeof(a)) < 0 || listen(tcpSock, 2) < 0) return false;
  netNonBlocking(tcpSock);
  return true;
}

void netAccept() {
  sockaddr_in from;
  socklen_t   fl = sizeof(from);
  int fd = accept(tcpSock, (sockaddr*)&from, &fl);
  if (fd < 0) return;

  int8_t s = -1;
  for (uint8_t i = BT_MAX_CLIENTS; i < MAX_LINKS && s < 0; i++)
    if (!cl[i].handle) s = i;
  if (s < 0) {                                       // every Wi-Fi slot is taken
    close(fd);
    return;
  }

  int one = 1, idle = 10, intvl = 5, cnt = 3;        // a phone that walked away is noticed in ~25 s
  netNonBlocking(fd);
  setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
  setsockopt(fd, SOL_SOCKET, SO_KEEPALIVE, &one, sizeof(one));
  setsockopt(fd, IPPROTO_TCP, TCP_KEEPIDLE, &idle, sizeof(idle));
  setsockopt(fd, IPPROTO_TCP, TCP_KEEPINTVL, &intvl, sizeof(intvl));
  setsockopt(fd, IPPROTO_TCP, TCP_KEEPCNT, &cnt, sizeof(cnt));

  xStreamBufferReset(cl[s].tx);
  netPendLen[s - BT_MAX_CLIENTS] = 0;
  cl[s].cong   = false;
  cl[s].gen++;
  cl[s].handle = (uint32_t)fd + 1;
}

// takes only what fits: a full buffer (an update coming in) slows the sender down
void netRead(uint8_t i) {
  Link& c = cl[i];
  size_t room = xStreamBufferSpacesAvailable(c.rx);
  if (!room) return;
  uint8_t buf[512];
  int r = recv((int)c.handle - 1, buf, room < sizeof(buf) ? room : sizeof(buf), 0);
  if (r > 0) xStreamBufferSend(c.rx, buf, r, 0);
  else if (r == 0 || (errno != EAGAIN && errno != EWOULDBLOCK)) netCloseLink(i);
}

void netWrite(uint8_t i) {
  Link&   c = cl[i];
  uint8_t k = i - BT_MAX_CLIENTS;
  if (!netPendLen[k]) {
    netPendLen[k] = xStreamBufferReceive(c.tx, netPend[k], sizeof(netPend[k]), 0);
    netPendOff[k] = 0;
    if (!netPendLen[k]) return;
  }
  int r = send((int)c.handle - 1, netPend[k] + netPendOff[k], netPendLen[k] - netPendOff[k], MSG_DONTWAIT);
  if (r > 0) {
    netPendOff[k] += r;
    if (netPendOff[k] >= netPendLen[k]) netPendLen[k] = 0;
  } else if (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK) {
    netCloseLink(i);
  }
}

void netReadUdp() {
  for (uint8_t k = 0; k < 8; k++) {                  // a few at a time, the sockets take turns
    sockaddr_in from;
    socklen_t   fl = sizeof(from);
    int n = recvfrom(udpSock, netPkt.data, sizeof(netPkt.data), 0, (sockaddr*)&from, &fl);
    if (n <= 0) return;

    if (n == 6 && memcmp(netPkt.data, "RMDISC", 6) == 0) {      // who is there?
      char buf[80];
      int  m = snprintf(buf, sizeof(buf), "RMHERE|%s|%s|%d|%d", NET_HOSTNAME, FW_VERSION, PROTO_VERSION, NET_TCP_PORT);
      sendto(udpSock, buf, m, 0, (sockaddr*)&from, fl);
      continue;
    }
    if (n < 6 || netPkt.data[0] != 'R' || netPkt.data[1] != 'M') continue;
    netPkt.ip   = from.sin_addr.s_addr;
    netPkt.port = ntohs(from.sin_port);
    netPkt.len  = n;
    xMessageBufferSend(liveRx, &netPkt, offsetof(LivePacket, data) + n, 0);   // full: dropped, a newer one follows
  }
}

void netTask(void*) {
  for (;;) {
    if (!netUp) {
      if (udpSock >= 0 || tcpSock >= 0) netCloseAll();
      vTaskDelay(pdMS_TO_TICKS(100));
      continue;
    }
    if (udpSock < 0 && !netOpen()) {
      netCloseAll();
      vTaskDelay(pdMS_TO_TICKS(1000));
      continue;
    }

    fd_set rd, wr;
    FD_ZERO(&rd);
    FD_ZERO(&wr);
    FD_SET(udpSock, &rd);
    FD_SET(tcpSock, &rd);
    int  top  = udpSock > tcpSock ? udpSock : tcpSock;
    bool more = false;                               // lines waiting that are not in a socket yet
    for (uint8_t i = BT_MAX_CLIENTS; i < MAX_LINKS; i++) {
      uint32_t h = cl[i].handle;
      if (!h) continue;
      int fd = (int)h - 1;
      if (xStreamBufferSpacesAvailable(cl[i].rx)) FD_SET(fd, &rd);
      if (netPendLen[i - BT_MAX_CLIENTS]) FD_SET(fd, &wr);
      else if (!xStreamBufferIsEmpty(cl[i].tx)) more = true;
      if (fd > top) top = fd;
    }
    timeval tv = { 0, more ? 0 : 5000 };
    int n = select(top + 1, &rd, &wr, nullptr, &tv);
    if (n < 0) {
      vTaskDelay(pdMS_TO_TICKS(10));
      continue;
    }
    if (n > 0) {
      if (FD_ISSET(udpSock, &rd)) netReadUdp();
      if (FD_ISSET(tcpSock, &rd)) netAccept();
      for (uint8_t i = BT_MAX_CLIENTS; i < MAX_LINKS; i++) {
        uint32_t h = cl[i].handle;
        if (h && FD_ISSET((int)h - 1, &rd)) netRead(i);
      }
    }
    for (uint8_t i = BT_MAX_CLIENTS; i < MAX_LINKS; i++)
      if (cl[i].handle) netWrite(i);
    if (more && n == 0) vTaskDelay(1);               // let the sender task fill in more
  }
}

// Sender task: a line for a Wi-Fi link goes into its tx buffer whole, or not at all.
void netQueueTo(uint8_t i, const uint8_t* data, size_t n, bool frame) {
  Link& c = cl[i];
  if (!c.handle || !c.tx) return;
  if (frame && !xStreamBufferIsEmpty(c.tx)) return;  // the last frame is still on its way: skip this one
  if (xStreamBufferSpacesAvailable(c.tx) < n) return;
  xStreamBufferSend(c.tx, data, n, 0);
}

bool netBegin() {
  static bool netStarted = false;                    // the buffers and the task live on when Wi-Fi goes away
  if (netStarted) return true;
  for (uint8_t i = BT_MAX_CLIENTS; i < MAX_LINKS; i++) {
    cl[i].rx = xStreamBufferCreate(1024, 1);         // TCP waits when it is full, unlike Bluetooth
    cl[i].tx = xStreamBufferCreate(NET_TX_BUFFER, 1);
    if (!cl[i].rx || !cl[i].tx) return false;
  }
  liveRx = xMessageBufferCreate(2048);
  if (!liveRx) return false;
  netStarted = xTaskCreatePinnedToCore(netTask, "net", 4096, nullptr, 2, nullptr, 0) == pdPASS;
  return netStarted;
}

// ---------- Wi-Fi: the home network ----------

int8_t hexVal(char ch) {
  if (ch >= '0' && ch <= '9') return ch - '0';
  if (ch >= 'A' && ch <= 'F') return ch - 'A' + 10;
  if (ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
  return -1;
}

// hex -> text, at most max characters; -1 = not hex, too long or holds a 0
int hexDecode(const char* h, char* out, size_t max) {
  size_t n = strlen(h);
  if (n % 2 || n / 2 > max) return -1;
  for (size_t i = 0; i < n / 2; i++) {
    int8_t hi = hexVal(h[2 * i]), lo = hexVal(h[2 * i + 1]);
    if (hi < 0 || lo < 0 || (hi == 0 && lo == 0)) return -1;
    out[i] = (char)((hi << 4) | lo);
  }
  out[n / 2] = 0;
  return (int)(n / 2);
}

void hexEncode(const char* s, char* out) {
  for (; *s; s++, out += 2) sprintf(out, "%02X", (uint8_t)*s);
  *out = 0;
}

void wifiEvent(arduino_event_id_t e, arduino_event_info_t info) {
  if (e == ARDUINO_EVENT_WIFI_STA_DISCONNECTED) wifiReason = info.wifi_sta_disconnected.reason;
  else if (e == ARDUINO_EVENT_WIFI_STA_GOT_IP)  wifiReason = 0;
}

void wifiLoad() {
  if (!netPrefs.begin("roomie", true)) return;       // never saved yet
  netPrefs.getString("ssid", wifiSsid, sizeof(wifiSsid));
  netPrefs.getString("pass", wifiPass, sizeof(wifiPass));
  netPrefs.end();
}

void wifiSave() {
  if (!netPrefs.begin("roomie", false)) return;
  netPrefs.putString("ssid", wifiSsid);
  netPrefs.putString("pass", wifiPass);
  netPrefs.end();
}

// Joins the saved network. Called at boot only, before anything else takes the memory.
bool wifiStart() {
  if (!WIFI_ENABLED || !wifiSsid[0]) return false;
  WiFi.onEvent(wifiEvent);
  WiFi.persistent(false);                          // the network is kept in our own Preferences
  WiFi.setHostname(NET_HOSTNAME);
  if (!WiFi.mode(WIFI_STA)) {
    Serial.printf("Wi-Fi radio did not start (free %u)\n", (unsigned)ESP.getFreeHeap());
    return false;
  }
  WiFi.setAutoReconnect(true);
  wifiStarted   = true;
  wifiReason    = 0;
  wifiDownSince = millis();
  WiFi.begin(wifiSsid, wifiPass[0] ? wifiPass : nullptr);
  return true;
}

// The home Wi-Fi is not there: radio off (its memory back), Bluetooth on.
void wifiFallback(WifiState why) {
  Serial.printf("No Wi-Fi (%s): Bluetooth instead\n", WIFI_NAMES[why]);
  liveStop(false);
  netUp = false;
  vTaskDelay(pdMS_TO_TICKS(200));                  // the network task closes its sockets
  if (mdnsStarted) { MDNS.end(); mdnsStarted = false; }
  WiFi.disconnect(true);
  WiFi.mode(WIFI_OFF);
  wifiStarted = false;
  wifiFailed  = (why == WS_CONNECTING) ? WS_NOT_FOUND : why;
  lastWifiTry = millis();
  if (!btBegin()) Serial.println("Bluetooth init FAILED");
}

// A new network or "try again", with no restart: Bluetooth (if it is on) is shut down first so the
// radio gets its memory. If the radio will not start, Bluetooth comes back; if that fails too: restart.
void wifiGoLive() {
  if (!WIFI_ENABLED) { wifiAnnounce = true; return; }   // stay on Bluetooth; the app is told the Wi-Fi is off
  if (!wifiSsid[0]) return;
  saveSettings();
  btFlush();
  if (wifiStarted) {                               // already on Wi-Fi: just another network
    wifiReason    = 0;
    wifiEverUp    = false;
    wifiDownSince = millis();
    WiFi.disconnect();
    WiFi.begin(wifiSsid, wifiPass[0] ? wifiPass : nullptr);
    wifiAnnounce = true;
    return;
  }
  if (btUp) btEnd();
  wifiEverUp = false;
  wifiFailed = WS_OFF;
  if (!wifiStart() || !netBegin()) {
    Serial.println("Wi-Fi did not start live: Bluetooth again");
    if (wifiStarted) { WiFi.disconnect(true); WiFi.mode(WIFI_OFF); wifiStarted = false; }
    wifiFailed = WS_NOT_FOUND;
    if (!btBegin()) ESP.restart();
    return;
  }
  wifiAnnounce = true;
}

// ---------- Bluetooth by hand: the phone cannot reach the light over the Wi-Fi (e.g. a VPN on it) ----------

void signalLeds(Rgb c) {
  signalColor = c;
  signalStart = millis() | 1;
}

// Wi-Fi off, Bluetooth on. Stays so (no Wi-Fi retries) until BOOT is held again, WIFI_RETRY, or a restart.
void btModeByHand(const char* why) {
  Serial.printf("Bluetooth mode (%s)\n", why);
  bootBtUntil = 0;
  if (wifiStarted) {
    sendRaw("WIFI|RESTARTING|||0|" NET_HOSTNAME, true);
    btFlush();
    wifiFallback(WS_OFF);
  } else if (!btUp && !btBegin()) {
    Serial.println("Bluetooth init FAILED");
  }
  if (wifiFailed != WS_BLUETOOTH) signalLeds(rgb(0, 0, 70));
  wifiFailed   = WS_BLUETOOTH;
  wifiAnnounce = true;
}

// The power-up Bluetooth window is over and no phone asked to stay: Bluetooth off, the Wi-Fi on.
void bootBtEnd() {
  bootBtUntil = 0;
  Serial.println("Power-up Bluetooth window over: Wi-Fi");
  if (anyLink) { sendRaw("WIFI|RESTARTING|||0|" NET_HOSTNAME, true); btFlush(); }
  btEnd();
  wifiFailed = WS_OFF;
  if (!wifiStart() || !netBegin()) {               // memory too broken up after Bluetooth: a clean start
    Serial.println("Wi-Fi did not start after Bluetooth: restart");
    delay(100);
    ESP.restart();                                 // a software restart has no Bluetooth window
  }
}

uint8_t pcycleLoad() {
  if (!netPrefs.begin("roomie", true)) return 0;
  uint8_t n = netPrefs.getUChar("pcyc", 0);
  netPrefs.end();
  return n;
}

void pcycleSave(uint8_t n) {
  if (!netPrefs.begin("roomie", false)) return;
  netPrefs.putUChar("pcyc", n);
  netPrefs.end();
}

// The power-up counter and the BOOT button (held BOOT_BTN_MS: Bluetooth mode <-> Wi-Fi).
void handPoll(uint32_t now) {
  if (pcycleArmed && now >= PCYCLE_MS) {           // stayed on: not a power-cycle sequence
    pcycleArmed = false;
    pcycleSave(0);
  }
  if (digitalRead(BOOT_BTN_PIN) != LOW) {
    btnDownSince = 0;
    btnFired     = false;
    return;
  }
  if (!btnDownSince) btnDownSince = now | 1;
  if (btnFired || now - btnDownSince < BOOT_BTN_MS) return;
  btnFired = true;
  if (!wifiSsid[0] || !WIFI_ENABLED) return;       // no Wi-Fi saved: Bluetooth is all there is
  if (wifiStarted || bootBtUntil) {
    btModeByHand("BOOT button");
  } else {
    Serial.println("Back to the Wi-Fi (BOOT button)");
    signalLeds(rgb(0, 70, 0));
    sendRaw("WIFI|RESTARTING|||0|" NET_HOSTNAME, true);
    wifiGoLive();
  }
}

// blue / green flashes over everything: the light says which way it went
// and while in Bluetooth mode with no phone connected yet: all strips blink blue until the app is in
void renderSignal() {
  if (signalStart && millis() - signalStart >= SIGNAL_MS) signalStart = 0;
  if (signalStart) {
    if (((millis() - signalStart) / 250) & 1) return;
  } else if (wifiFailed == WS_BLUETOOTH && btUp && !anyLink) {
    signalColor = rgb(0, 0, 70);
    if ((millis() / 500) & 1) return;              // 0.5 s on, 0.5 s off
  } else {
    return;
  }
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    if (!stripPin[s]) continue;
    for (uint8_t i = 0; i < stripLen[s]; i++) fb[s][i] = signalColor;
    stripScale[s] = 65536;
  }
}

// A new network, a forgotten one or "try again": start over, so the radio gets its memory first.
void restartForWifi() {
  saveSettings();
  btFlush();
  delay(300);
  ESP.restart();
}

// WIFI|state|name as hex|ip|rssi|hostname     state: OFF CONNECTING CONNECTED NOT_FOUND BAD_PASSWORD
void sendWifi(uint8_t mask, bool echoSerial) {
  char ssidHex[sizeof(wifiSsid) * 2 + 1];
  hexEncode(wifiSsid, ssidHex);
  char ip[16] = "";
  int  rssi   = 0;
  if (wifiState == WS_CONNECTED) {
    IPAddress a = WiFi.localIP();
    snprintf(ip, sizeof(ip), "%u.%u.%u.%u", a[0], a[1], a[2], a[3]);
    rssi = WiFi.RSSI();
  }
  char buf[140];
  snprintf(buf, sizeof(buf), "WIFI|%s|%s|%s|%d|%s", WIFI_NAMES[wifiState], ssidHex, ip, rssi, NET_HOSTNAME);

  uint8_t keep = txMask;
  txMask = mask;
  sendRaw(buf, echoSerial);
  txMask = keep;
}

// SYNC|mode=smart|area=full|lock=60|speed=50  — the screen sync settings the phone picked.
// The light only keeps and passes them on: the PC app reads them (it is connected over Wi-Fi too).
void sendSync(uint8_t mask, bool echoSerial) {
  char buf[sizeof(syncCfg) + 8] = "SYNC|";
  size_t n = 5;
  for (const char* c = syncCfg; *c && n < sizeof(buf) - 1; c++) buf[n++] = (*c == ' ') ? '|' : *c;
  buf[n] = 0;
  uint8_t keep = txMask;
  txMask = mask;
  sendRaw(buf, echoSerial);
  txMask = keep;
}

void syncLoad() {
  if (!netPrefs.begin("roomie", true)) return;
  if (netPrefs.isKey("sync")) netPrefs.getString("sync", syncCfg, sizeof(syncCfg));
  netPrefs.end();
}

void wifiPoll(uint32_t now) {
  if (now - lastWifiPoll < 250) return;
  lastWifiPoll = now;

  WifiState st = WS_OFF;
  if (wifiStarted) {
    if (WiFi.status() == WL_CONNECTED) {
      st = WS_CONNECTED;
      if (!wifiEverUp) WiFi.setSleep(false);       // no Bluetooth next to it: full speed, no packet delays
      wifiEverUp    = true;
      wifiDownSince = 0;
    } else {
      uint8_t r = wifiReason;
      if (r == WIFI_REASON_NO_AP_FOUND) st = WS_NOT_FOUND;
      else if (r == WIFI_REASON_AUTH_FAIL || r == WIFI_REASON_4WAY_HANDSHAKE_TIMEOUT ||
               r == WIFI_REASON_HANDSHAKE_TIMEOUT || r == WIFI_REASON_AUTH_EXPIRE) st = WS_BAD_PASSWORD;
      else st = WS_CONNECTING;
      if (!wifiDownSince) wifiDownSince = now;
      if (now - wifiDownSince >= (wifiEverUp ? WIFI_LOST_MS : WIFI_FALLBACK_MS)) {
        wifiFallback(st);
        st = wifiFailed;
      }
    }
  } else if (wifiSsid[0]) {
    st = wifiFailed;                               // on Bluetooth because the Wi-Fi was not there
    if (bootBtUntil) {                             // power-up window: the Wi-Fi comes next
      st = WS_CONNECTING;
      if ((int32_t)(now - bootBtUntil) >= 0) bootBtEnd();
    } else if (WIFI_ENABLED && btUp && !anyLink && wifiFailed != WS_BLUETOOTH && now - lastWifiTry > WIFI_RETRY_MS) {
      lastWifiTry = now;                           // nobody is on Bluetooth: look for the Wi-Fi again
      Serial.println("Trying the Wi-Fi again");
      wifiGoLive();
    }
  }

  netUp = (st == WS_CONNECTED);
  if (netUp && !mdnsStarted && MDNS.begin(NET_HOSTNAME)) {
    MDNS.addService("roomie", "tcp", NET_TCP_PORT);
    mdnsStarted = true;
  }
  if (st != wifiState || wifiAnnounce) {
    wifiState    = st;
    wifiAnnounce = false;
    sendWifi(BT_ALL, true);
  }
}

void sendRaw(const char* msg, bool echoSerial) {
  if (echoSerial) Serial.println(msg);
  if (!anyLink) return;

  char buf[365];
  buf[0] = (char)txMask;
  int n = snprintf(buf + 1, sizeof(buf) - 1, "%s\n", msg);
  if (n <= 0) return;
  if (n > (int)sizeof(buf) - 2) n = sizeof(buf) - 2;
  if (!btQueue((const uint8_t*)buf, n + 1)) droppedCmds++;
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
// LIVE: off | screen | music — a PC or phone is streaming to the light (LIVE_STOP ends it)
void sendState(bool echoSerial) {
  char buf[200];
  snprintf(buf, sizeof(buf),
    "STATE|BED=%d,%d,%d,%d,%d,%d,%d|DESK=%d,%d,%d,%d,%d,%d,%d,%d|VERSION=%d|MOOD=%u|MOODBED=%d|LIVE=%s|LIVEBRI=%d",
    bed.power ? 1 : 0, bed.color.r, bed.color.g, bed.color.b,
    bed.brightness, (int)bed.fadeMs, (int)(bed.level + 0.5f),
    desk.power ? 1 : 0, desk.color.r, desk.color.g, desk.color.b,
    desk.brightness, 0, 0, 0,                      // effect, speed, intensity: gone, kept for the app's parser
    PROTO_VERSION, mood.active ? (unsigned)mood.id : 0u, moodBed ? 1 : 0, LIVE_NAMES[liveMode], liveGain);

  sendRaw(buf, echoSerial);
  lastStateSent = millis();
  stateDirty    = false;
}

// MOODSET|id|effect|brightness|speed|saturation|RRGGBB,RRGGBB,...
// What the mood that is playing looks like. A phone only keeps its own copy of a mood, so
// this is how it follows a change made on the other phone. mask: the phones it is for.
void sendMoodSet(uint8_t mask) {
  if (!mood.active || !mask) return;

  char buf[120];
  size_t n = snprintf(buf, sizeof(buf), "MOODSET|%u|%s|%d|%d|%d|", (unsigned)mood.id,
                      MOOD_NAMES[mood.effect < MOOD_EFFECT_COUNT ? mood.effect : 0],
                      mood.brightness, mood.speed, mood.saturation);
  for (uint8_t k = 0; k < mood.count && k < MOOD_MAX_COLORS && n < sizeof(buf); k++)
    n += snprintf(buf + n, sizeof(buf) - n, k ? ",%02X%02X%02X" : "%02X%02X%02X",
                  mood.rgb[k][0], mood.rgb[k][1], mood.rgb[k][2]);

  uint8_t keep = txMask;
  txMask = mask;
  sendRaw(buf, false);
  txMask = keep;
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
  // BRI: the strip's own brightness, % of its zone
  add("|BRI=%d", stripBri[0]);
  for (uint8_t s = 1; s < NUM_STRIPS; s++) add(",%d", stripBri[s]);

  sendRaw(buf, echoSerial);
}

void sendInfo() {
  char buf[128];
  bool otaOk = esp_ota_get_next_update_partition(NULL) != NULL;
  snprintf(buf, sizeof(buf), "INFO|FW=%s|PROTO=%d|OTA=%d|MAXSTRIP=%d|CPRESETS=%d|SLOTS=%d|LINK=%s",
    FW_VERSION, PROTO_VERSION, otaOk ? 1 : 0, MAX_PER_STRIP, 0, NUM_STRIPS, wifiStarted ? "WIFI" : "BT");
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
    (int)linkCount);                                   // phones connected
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

// FRAME|seq|base64(strip1 RGB..., strip2..., strip3..., strip4...)  — Bluetooth only
// A frame only goes out when the one before it has left: a slow phone gets fewer frames,
// never a growing queue of old ones.
void sendFrame() {
  if (!anyLink || !btTx || !xMessageBufferIsEmpty(btTx)) return;

  uint8_t mask = 0;                                  // the phones that are showing a preview
  for (uint8_t i = 0; i < MAX_LINKS; i++)
    if (cl[i].known && cl[i].stream) mask |= (1 << i);
  if (!mask || totalLeds() > FRAME_MAX_LEDS) return;

  size_t n = 0;
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    for (uint8_t i = 0; i < stripLen[s]; i++) {
      frameRaw[n++] = lastSent[s][i].r;
      frameRaw[n++] = lastSent[s][i].g;
      frameRaw[n++] = lastSent[s][i].b;
    }
  }

  frameText[0] = (char)(mask | BT_FRAME);
  int h = snprintf(frameText + 1, sizeof(frameText) - 1, "FRAME|%u|", (unsigned)frameSeq++);
  if (h <= 0) return;
  h += 1;
  size_t L = base64Encode(frameRaw, n, frameText + h);
  frameText[h + L] = '\n';
  btQueue((const uint8_t*)frameText, h + L + 1);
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


// ---------- desk: a plain light in one colour (everything animated is a mood) ----------

void renderDesk() {
  uint32_t now = millis();
  float dt = (float)(now - lastDeskRender) / (float)FRAME_MS;
  lastDeskRender = now;
  if (dt > 5.0f) dt = 5.0f;                        // after a long pause: carry on, do not jump

  float target = desk.power ? desk.brightness : 0;
  desk.level += (target - desk.level) * (1.0f - powf(0.88f, dt));
  if (fabsf(target - desk.level) < 0.05f) desk.level = target;

  uint32_t sc = pctToScale(desk.level);
  for (uint8_t d = 0; d < deskCount; d++) {
    uint8_t s = deskIdx[d];
    fillStrip(s, liveRgb(s));
    stripScale[s] = ownScale(s, sc);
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

// Fire: a bed of embers along the whole strip. Sparks land at random places, their heat
// spreads to the neighbours and dies down again, and a slow uneven draught fans the embers,
// so no two moments look alike. Low heat shows the first colour of the mood, dim; high heat
// the last one, bright.
void moodFire(uint8_t s, uint8_t len, float dt) {
  // the simulation runs 30 steps a second at speed 0 and 90 at speed 100, whatever the frame rate
  fireAcc[s] += dt * (30.0f + mood.speed * 0.6f);
  if (fireAcc[s] > 4.0f) fireAcc[s] = 4.0f;

  while (fireAcc[s] >= 1.0f) {
    fireAcc[s] -= 1.0f;

    for (uint8_t i = 0; i < len; i++) heat[s][i] = qsub8(heat[s][i], rand8(0, 14));   // cools unevenly

    uint8_t before = heat[s][0];                                                       // spreads both ways
    for (uint8_t i = 0; i < len; i++) {
      uint8_t here  = heat[s][i];
      uint8_t after = (i + 1 < len) ? heat[s][i + 1] : here;
      heat[s][i] = (uint8_t)((before + here * 2 + after) >> 2);
      before = here;
    }

    uint8_t tries = 1 + len / 40;                                                      // new sparks
    for (uint8_t k = 0; k < tries; k++) {
      if (rand8() < 45) {
        uint8_t p = rand8(0, len);
        heat[s][p] = qadd8(heat[s][p], rand8(90, 200));
      }
    }
  }

  uint16_t z = (uint16_t)moodNoise;
  for (uint8_t i = 0; i < len; i++) {
    uint16_t h = heat[s][i] + (noise8(i * 28 + s * 5000, z) >> 1);                     // embers + the draught
    if (h > 255) h = 255;
    float x = h / 255.0f;
    px(s, i) = scaleVideo(moodAt(x, false), (uint8_t)(46.0f + 209.0f * x * x));
  }
}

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

      case MOOD_FIRE:
        moodFire(s, len, dt);
        break;

      case MOOD_RUNNING:
        // one band of light every 10 LEDs, each band in the next colour of the mood;
        // four bands pass per colour step (10 LEDs a second at speed 50, 50 at speed 100)
        for (uint8_t i = 0; i < len; i++) {
          float pos  = (float)i / 10.0f - t * 4.0f;
          float band = floorf(pos);
          float w    = sinf((pos - band) * PI);             // 0 in the gaps, 1 in the middle of a band
          int   k    = (((int)band % n) + n) % n;
          px(s, i) = scaleVideo(moodSaturate(rgb(mood.rgb[k][0], mood.rgb[k][1], mood.rgb[k][2])), (uint8_t)(w * w * 255.0f));
        }
        break;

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

// ---------- live sync: screen colours / music from the PC or a phone ----------
// The packets only say WHAT to show; the drawing happens here, every frame, so the light
// stays smooth when packets come late, bunched up or not at all.

// Back to the light from before. block: a phone said stop, so this sender is ignored
// until it starts again (START flag), even if it keeps sending.
void liveStop(bool block) {
  if (liveMode != LIVE_OFF && block) Serial.println("Live sync: stopped by a command");
  if (block && liveIp) blockIp = liveIp;
  if (liveMode == LIVE_OFF) return;
  liveMode   = LIVE_OFF;
  liveStrips = 0;
  startTransition(LIVE_OUT_MS);
  stateDirty = true;
}

// SCREEN: per strip a row of colours, spread along it (LOGICAL order: STRIP_REVERSE applies)
bool liveScreen(const uint8_t* d, size_t n) {
  uint8_t mask   = 0;
  uint8_t blocks = d[8];
  size_t  o      = 9;
  for (uint8_t b = 0; b < blocks; b++) {
    if (o + 2 > n) return false;
    uint8_t s = d[o], k = d[o + 1];
    o += 2;
    if (o + (size_t)k * 3 > n) return false;
    const uint8_t* c = d + o;
    o += (size_t)k * 3;
    if (s >= NUM_STRIPS || !stripLen[s] || !k) continue;

    uint8_t len = stripLen[s];
    for (uint8_t i = 0; i < len; i++) {
      float x = ((i + 0.5f) * k / len) - 0.5f;       // colour j sits in the middle of its share
      if (x < 0) x = 0;
      if (x > k - 1) x = k - 1;
      int   j = (int)x;
      float f = x - j;
      const uint8_t* p = c + j * 3;
      const uint8_t* q = (j + 1 < k) ? p + 3 : p;
      liveTarget[s][i] = rgb((uint8_t)(p[0] + (q[0] - p[0]) * f + 0.5f),
                             (uint8_t)(p[1] + (q[1] - p[1]) * f + 0.5f),
                             (uint8_t)(p[2] + (q[2] - p[2]) * f + 0.5f));
    }
    mask |= 1 << s;
  }
  if (!mask) return false;
  liveStrips = mask;
  liveBri    = clampPct(d[6]);
  liveSmooth = d[7];
  return true;
}

// MUSIC: levels and the beat; the effect is drawn in renderMusic
bool liveMusic(const uint8_t* d, size_t n) {
  if (n < 15) return false;
  uint8_t nb = d[14] > LIVE_MAX_BANDS ? LIVE_MAX_BANDS : d[14];
  size_t  o  = 15;
  if (o + nb > n) return false;

  uint8_t zones = d[8];
  uint8_t mask  = 0;
  for (uint8_t s = 0; s < NUM_STRIPS; s++)
    if (stripLen[s] && (stripDesk[s] ? (zones & 1) : (zones & 2))) mask |= 1 << s;
  if (!mask) return false;

  liveStrips = mask;
  liveBri    = clampPct(d[6]);
  musicFx    = d[7] < MUSIC_EFFECT_COUNT ? d[7] : MUSIC_PULSE;
  for (uint8_t k = 0; k < 4; k++) musicIn[k] = d[9 + k] / 255.0f;
  if (d[13]) {                                       // a beat: one colour further, flash
    float hit = d[13] / 255.0f;
    if (hit > beatEnv) beatEnv = hit;
    beatStep += 1.0f;
    if (beatStep >= 60.0f) {                         // 60: divisible by every colour count
      beatStep      -= 60.0f;
      beatStepShown -= 60.0f;
    }
  }
  if (nb != bandCount) memset(bandOut, 0, sizeof(bandOut));
  bandCount = nb;
  for (uint8_t k = 0; k < nb; k++) bandIn[k] = d[o + k] / 255.0f;
  o += nb;

  uint8_t m = (o < n) ? d[o++] : 0;                  // own colours, or the mood's
  if (m > MOOD_MAX_COLORS) m = MOOD_MAX_COLORS;
  if (o + (size_t)m * 3 > n) m = 0;
  for (uint8_t k = 0; k < m; k++) {
    musicPal[k][0] = d[o + k * 3];
    musicPal[k][1] = d[o + k * 3 + 1];
    musicPal[k][2] = d[o + k * 3 + 2];
  }
  musicPalCount = m;
  return true;
}

// one packet from the network task
void liveHandle(const LivePacket& p) {
  const uint8_t* d = p.data;
  size_t n = p.len;
  if (n < 9 || d[2] != 1) return;
  uint8_t type  = d[3];
  bool    start = d[4] & 1;
  if (type != LIVE_SCREEN && type != LIVE_MUSIC) return;

  bool same = liveMode != LIVE_OFF && p.ip == liveIp && p.port == livePort;
  if (!same && !start) {
    if (liveMode != LIVE_OFF) return;                // another sender has the light
    if (p.ip == blockIp) return;                     // stopped from a phone
  }

  bool ok = (type == LIVE_SCREEN) ? liveScreen(d, n) : liveMusic(d, n);
  if (!ok) return;
  if (start && p.ip == blockIp) blockIp = 0;

  if (!same || liveMode != (LiveMode)type) {
    if (type == LIVE_SCREEN) {                       // starts on the first picture, the transition blends
      for (uint8_t s = 0; s < NUM_STRIPS; s++)
        for (uint8_t i = 0; i < stripLen[s]; i++) {
          liveCur[s][i] = liveTarget[s][i];
        }
    }
    liveMode = (LiveMode)type;
    liveIp   = p.ip;
    livePort = p.port;
    startTransition(LIVE_IN_MS);
    stateDirty = true;
  }
  liveLast = millis();
}

// every packet that came since the last look; a sender that went quiet hands the light back
void livePoll(uint32_t now) {
  if (liveRx) {
    while (xMessageBufferReceive(liveRx, &liveIn, sizeof(liveIn), 0) > 0)
      if (!otaActive) liveHandle(liveIn);
  }
  // liveLast can be a moment newer than now (set while the packets above were read): signed
  int32_t quiet = (int32_t)(now - liveLast);
  if (liveMode != LIVE_OFF && quiet > LIVE_TIMEOUT_MS) {
    Serial.printf("Live sync: no packet for %ld ms, back to the light from before\n", (long)quiet);
    liveStop(false);
  }
}

// the music colours: the sender's own, else the mood's, else a default
uint8_t musicColors(const Pal3*& pal) {
  static const uint8_t DEF[3][3] = { { 255, 0, 80 }, { 140, 0, 255 }, { 0, 190, 255 } };
  if (musicPalCount) { pal = musicPal; return musicPalCount; }
  if (mood.count)    { pal = mood.rgb; return mood.count; }
  pal = DEF;
  return 3;
}

// colour at x (wraps at 1) of a palette
Rgb palAt(const Pal3* pal, uint8_t n, float x) {
  x = fracf(x) * n;
  int   k = (int)x;
  float f = x - k;
  k %= n;
  const uint8_t* a = pal[k];
  const uint8_t* b = pal[(k + 1) % n];
  return rgb((uint8_t)(a[0] + (b[0] - a[0]) * f + 0.5f),
             (uint8_t)(a[1] + (b[1] - a[1]) * f + 0.5f),
             (uint8_t)(a[2] + (b[2] - a[2]) * f + 0.5f));
}

// value of the spectrum at x (0 = bass .. 1 = treble); without bands: bass, mid, treble
float bandAt(float x) {
  float three[3] = { musicOut[1], musicOut[2], musicOut[3] };
  const float* b = bandCount >= 2 ? bandOut : three;
  uint8_t n = bandCount >= 2 ? bandCount : 3;
  float p = x * (n - 1);
  int   k = (int)p;
  if (k >= n - 1) return b[n - 1];
  return b[k] + (b[k + 1] - b[k]) * (p - k);
}

void renderMusic(float dtMs, uint32_t sc) {
  // levels jump up at once and fall back over ~150 ms, so the light follows the music, not the packets
  float fall = expf(-dtMs / 150.0f);
  for (uint8_t k = 0; k < 4; k++)
    musicOut[k] = musicIn[k] > musicOut[k] ? musicIn[k] : musicIn[k] + (musicOut[k] - musicIn[k]) * fall;
  for (uint8_t k = 0; k < bandCount; k++)
    bandOut[k] = bandIn[k] > bandOut[k] ? bandIn[k] : bandIn[k] + (bandOut[k] - bandIn[k]) * fall;
  beatEnv       *= expf(-dtMs / 180.0f);
  beatStepShown += (beatStep - beatStepShown) * (1.0f - expf(-dtMs / 220.0f));
  energyPeak     = fmaxf(musicOut[0], energyPeak * expf(-dtMs / 600.0f));

  const Pal3* pal;
  uint8_t np  = musicColors(pal);
  float   pos = beatStepShown / np;                  // where in the palette the beats have got to
  float   bass = musicOut[1];

  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    if (!(liveStrips & (1 << s))) continue;
    uint8_t len = stripLen[s];
    stripScale[s] = ownScale(s, sc);
    if (!len) continue;
    float mid = (len - 1) / 2.0f;

    switch (musicFx) {
      case MUSIC_SPECTRUM:                           // bass in the middle, treble at the ends
        for (uint8_t i = 0; i < len; i++) {
          float x = mid > 0 ? fabsf(i - mid) / mid : 0.0f;
          float v = bandAt(x);
          px(s, i) = scaleVideo(palAt(pal, np, pos + x * 0.5f), (uint8_t)((0.04f + 0.96f * v * v) * 255.0f));
        }
        break;

      case MUSIC_ENERGY: {                           // a bar from the middle out, as long as it is loud
        float reach = musicOut[0] * (mid + 1.0f);
        float peak  = energyPeak * (mid + 1.0f);
        for (uint8_t i = 0; i < len; i++) {
          float x = fabsf(i - mid);
          float v = constrain(reach - x, 0.0f, 1.0f);              // soft end of the bar
          float k = constrain(1.0f - fabsf(x - peak), 0.0f, 1.0f); // the peak dot falls back slowly
          float w = fmaxf(v, k * 0.8f);
          px(s, i) = scaleVideo(palAt(pal, np, pos + (mid > 0 ? x / mid : 0.0f) * 0.7f), (uint8_t)(w * 255.0f));
        }
        break;
      }

      case MUSIC_FLASH: {                            // dark between beats, a flash of the next colour on each
        float e = beatEnv * beatEnv;
        float v = fmaxf(e, 0.06f + 0.3f * bass * bass);
        fillStrip(s, scaleVideo(palAt(pal, np, beatStep / np), (uint8_t)(fminf(v, 1.0f) * 255.0f)));
        break;
      }

      default: {                                     // PULSE: the whole strip breathes with the bass
        float v = 0.15f + 0.85f * fmaxf(bass, beatEnv);
        fillStrip(s, scaleVideo(palAt(pal, np, pos), (uint8_t)(fminf(v, 1.0f) * 255.0f)));
        break;
      }
    }
  }
}

// one step of a glide from v to goal; never gets stuck one short of it
inline uint8_t glide8(uint8_t v, uint8_t goal, float k) {
  int d = (int)goal - v;
  if (!d) return v;
  int step = (int)(d * k + (d > 0 ? 0.5f : -0.5f));
  if (!step) step = d > 0 ? 1 : -1;
  return (uint8_t)(v + step);
}

// draws the strips the live picture has, over what bed / desk / mood drew
void renderLive() {
  uint32_t now = millis();
  float dtMs = (float)(now - lastLiveRender);
  lastLiveRender = now;
  if (dtMs > 100.0f) dtMs = 100.0f;
  uint32_t sc = pctToScale(liveBri * liveGain / 100.0f);

  if (liveMode == LIVE_MUSIC) {
    renderMusic(dtMs, sc);
    return;
  }

  // SCREEN: every LED glides to the colour that came (smoothing x 2 ms, 0 = jump)
  float tau = liveSmooth * 2.0f;
  float k   = tau > 0 ? 1.0f - expf(-dtMs / tau) : 1.0f;
  for (uint8_t s = 0; s < NUM_STRIPS; s++) {
    if (!(liveStrips & (1 << s))) continue;
    stripScale[s] = ownScale(s, sc);
    for (uint8_t i = 0; i < stripLen[s]; i++) {
      const Rgb& t = liveTarget[s][i];
      Rgb&       c = liveCur[s][i];
      c.r = glide8(c.r, t.r, k);
      c.g = glide8(c.g, t.g, k);
      c.b = glide8(c.b, t.b, k);
      px(s, i) = c;
    }
  }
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
      stripShow(s);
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
  drainClient = otaClient;
  otaClient   = -1;
  btDrainLast = millis();
}

void otaBegin(const char* cmd, const char* args) {
  if (cmdClient < 0) { sendError("BT_ONLY", cmd); return; }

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
  otaClient      = cmdClient;
  drainClient    = -1;
  for (uint8_t i = 0; i < MAX_LINKS; i++) cl[i].stream = false;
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

// The update comes from one phone (otaClient); everything here is said to that phone only.
void otaPoll() {
  if (otaClient < 0) { otaFail("DISCONNECTED"); return; }
  txMask = 1 << otaClient;

  uint32_t now  = millis();
  uint32_t room = OTA_BLOCK - otaBufLen;
  uint32_t left = otaSize - otaReceived - otaBufLen;
  if (left < room) room = left;
  if (room) {
    size_t got = xStreamBufferReceive(cl[otaClient].rx, otaBuf + otaBufLen, room, 0);
    if (got) {
      otaBufLen  += got;
      otaLastData = now;
    }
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
  uint32_t now = millis();
  uint8_t  junk[64];
  uint8_t  rounds = 32;
  while (rounds-- && xStreamBufferReceive(cl[drainClient].rx, junk, sizeof(junk), 0) > 0) btDrainLast = now;
  if (now - btDrainLast >= 500) {
    resetReader(cl[drainClient].reader);
    drainClient = -1;
  }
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
  txMask = BT_ALL;                       // every phone learns the new setup
  sendConfig(replySerial);
}

// A strip was added or removed: save, tell the app, restart. The strips are only
// ever created at boot, so the new setup comes up exactly like after a power cycle.
void restartWithNewStrips(const char* cmd) {
  saveSettings();
  sendAck(cmd);
  txMask = BT_ALL;
  sendConfig(replySerial);
  btFlush();
  delay(300);
  ESP.restart();
}

void startStream(int fps) {
  if (fps < 1)  fps = 1;
  if (fps > 20) fps = 20;
  streamIntervalMs = 1000 / fps;
  if (cmdClient >= 0) cl[cmdClient].stream = true;   // frames go to the phone that asked
  frameChanged     = true;
  lastStreamSent   = 0;
}

// The answers (ACK, ERROR, HELP ...) go to the phone that sent the command;
// STATE and CONFIG changes go to every phone.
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
  if (is(up, "PING"))                { sendRaw("PONG", replySerial);        return; }
  if (is(up, "GET_STATE"))           { sendState(replySerial);              return; }
  if (is(up, "GET_CONFIG"))          { sendConfig(replySerial);             return; }
  if (is(up, "GET_INFO"))            { sendInfo();                          return; }
  if (is(up, "STATUS"))              { sendStatus();                        return; }

  // ---------- system ----------
  if (is(up, "FACTORY_RESET")) {
    EEPROM.write(0, 0);
    EEPROM.write(MOOD_ADDR, 0);
    EEPROM.write(STRIPBRI_ADDR, 0);
    EEPROM.commit();
    sendAck(cmd);
    delay(200);
    ESP.restart();
    return;
  }

  // ---------- Wi-Fi ----------
  // WIFI_SET <name> [password], both as hex (any character, any case, no ; trouble).
  // The password is never echoed back.
  if (starts(up, "WIFI_SET ")) {
    char h1[72] = "", h2[136] = "", ssid[33], pass[64];
    int got = sscanf(argAfter(up, "WIFI_SET "), "%71s %135s", h1, h2);
    int ls  = got >= 1 ? hexDecode(h1, ssid, 32) : -1;
    int lp  = got >= 2 ? hexDecode(h2, pass, 63) : 0;
    if (got < 2) pass[0] = 0;
    if (ls < 1 || lp < 0 || (lp > 0 && lp < 8)) { sendError("BAD_ARGS", "WIFI_SET"); return; }
    strcpy(wifiSsid, ssid);
    strcpy(wifiPass, pass);
    wifiSave();
    sendAck("WIFI_SET");
    sendRaw("WIFI|RESTARTING|||0|" NET_HOSTNAME, true);
    wifiGoLive();                          // no reboot: Bluetooth off, Wi-Fi on
    return;
  }
  if (is(up, "WIFI_FORGET")) {             // back to Bluetooth only
    wifiSsid[0] = 0;
    wifiPass[0] = 0;
    wifiSave();
    sendAck(cmd);
    if (wifiStarted) {
      sendRaw("WIFI|RESTARTING|||0|" NET_HOSTNAME, true);
      btFlush();
      wifiFallback(WS_OFF);                // Wi-Fi off, Bluetooth on, no reboot
    }
    wifiAnnounce = true;
    return;
  }
  if (is(up, "BT_MODE")) {                 // the phone cannot use the Wi-Fi (a VPN, ...): Bluetooth, and stay there
    sendAck(cmd);
    if (wifiSsid[0] && WIFI_ENABLED) btModeByHand("the app asked");
    return;
  }
  if (is(up, "WIFI_RETRY")) {              // on Bluetooth because the Wi-Fi was not there: try it again
    sendAck(cmd);
    if (!wifiSsid[0]) return;
    sendRaw("WIFI|RESTARTING|||0|" NET_HOSTNAME, true);
    wifiGoLive();
    return;
  }
  if (is(up, "GET_WIFI"))    { sendWifi(txMask, replySerial); return; }

  // ---------- live sync ----------
  if (is(up, "LIVE_STOP"))   { liveStop(true); sendAck(cmd); return; }
  // SYNC_SET mode=smart area=center lock=60 speed=50 — screen sync settings, passed on to the PC app
  if (starts(up, "SYNC_SET ")) {
    const char* a0 = cmd + 9;
    while (*a0 == ' ') a0++;
    char tmp[sizeof(syncCfg)];
    size_t n = 0;
    for (const char* c = a0; *c && n < sizeof(tmp) - 1; c++) {
      char ch = tolower((unsigned char)*c);
      if (!isalnum((unsigned char)ch) && ch != '=' && ch != ' ' && ch != '.' && ch != '_') { sendError("BAD_ARGS", "SYNC_SET"); return; }
      tmp[n++] = ch;
    }
    tmp[n] = 0;
    if (!n || !strchr(tmp, '=')) { sendError("BAD_ARGS", "SYNC_SET"); return; }
    strcpy(syncCfg, tmp);
    if (netPrefs.begin("roomie", false)) {
      netPrefs.putString("sync", syncCfg);
      netPrefs.end();
    }
    sendAck("SYNC_SET");
    sendSync(BT_ALL, false);                    // every phone and the PC
    return;
  }
  if (is(up, "GET_SYNC")) { sendSync(txMask, replySerial); return; }

  if (starts(up, "LIVE_BRI ")) {           // the phone dims or brightens what the PC / music sends
    if (sscanf(argAfter(up, "LIVE_BRI "), "%d", &a) != 1) { sendError("BAD_ARGS", cmd); return; }
    liveGain   = clampPct(a);
    stateDirty = true;
    sendAck(cmd);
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
    uint8_t from = cmdClient >= 0 ? cmdClient : MAX_LINKS;
    memcpy(moodPending[from], got, sizeof(moodPending[from]));
    moodPendingCount[from] = count;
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
    uint8_t from = cmdClient >= 0 ? cmdClient : MAX_LINKS;
    if (!moodPendingCount[from]) { sendError("NO_COLORS", cmd); return; }

    liveStop(true);                                // a mood picked on the phone ends screen / music sync
    startTransition(constrain(c, 0, 60000));       // from what the LEDs show right now
    mood.active       = 1;
    moodResume        = false;
    mood.id           = a;
    mood.effect       = fx;
    mood.brightness   = clampPct(b);
    mood.transitionMs = constrain(c, 0, 60000);
    mood.speed        = clampPct(d);
    mood.saturation   = clampPct(e);
    mood.count        = moodPendingCount[from];
    memcpy(mood.rgb, moodPending[from], sizeof(mood.rgb));
    changed(cmd);
    // the other phone learns what this mood looks like now, so its controls follow
    sendMoodSet(cmdClient >= 0 ? (uint8_t)(BT_ALL & ~(1 << cmdClient)) : BT_ALL);
    return;
  }

  if (is(up, "MOOD_OFF")) {
    moodStop();
    if (moodResume) {
      moodResume = false;
      markDirty();
    }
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
  if (starts(up, "DESK_") || deskStripColor || is(up, "ALL_OFF")) {
    liveStop(true);                              // and screen / music sync
    bool resume = moodResume;
    if (is(up, "DESK_OFF") || is(up, "ALL_OFF")) {
      // switched off in the middle of a mood: the next DESK_ON brings that mood back
      if (mood.active) resume = true;
      moodStop();
    } else if (is(up, "DESK_ON") && !mood.active && moodResume && mood.count) {
      resume      = false;
      mood.active = 1;
      startTransition(MOOD_OFF_MS);
      sendMoodSet(BT_ALL);
    } else {
      // a colour, a brightness or DESK_ON during a mood: the plain desk light was asked for
      resume = false;
      moodStop();
    }
    if (resume != moodResume) {
      moodResume = resume;
      markDirty();
    }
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
  if (is(up, "STREAM OFF")) { if (cmdClient >= 0) cl[cmdClient].stream = false; sendAck(cmd); return; }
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
      stripShow(a - 1);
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
        stripShow(s);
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
    changed(cmd);
    return;
  }

  if (starts(up, "DESK_BRIGHTNESS ")) {
    if (sscanf(argAfter(up, "DESK_BRIGHTNESS "), "%d", &a) != 1) { sendError("BAD_ARGS", cmd); return; }
    desk.brightness = clampPct(a);
    changed(cmd);
    return;
  }

  sendError("UNKNOWN_COMMAND", cmd);
}

// ---------- a firmware that came over Bluetooth is on trial ----------
// It only becomes the firmware for good once a phone has got a command through to it.
// If none does within OTA_TRIAL_MS (or it crashes before), the ESP32 goes back to the
// firmware it ran before, so a bad update can never lock the phones out.

extern "C" bool verifyRollbackLater() { return true; }   // the core must not accept it at boot; we decide

bool otaTrial = false;

void otaTrialBegin() {
  esp_ota_img_states_t st;
  otaTrial = esp_ota_get_state_partition(esp_ota_get_running_partition(), &st) == ESP_OK &&
             st == ESP_OTA_IMG_PENDING_VERIFY;
}

void otaTrialPassed() {
  if (!otaTrial) return;
  otaTrial = false;
  esp_ota_mark_app_valid_cancel_rollback();
  Serial.println("New firmware accepted");
}

void otaTrialCheck() {
  if (!otaTrial || millis() < OTA_TRIAL_MS) return;
  Serial.println("No phone reached the new firmware: back to the one before");
  delay(100);
  esp_ota_mark_app_invalid_rollback_and_reboot();
  otaTrial = false;                                 // no older firmware to go back to: keep this one
}

// ---------- line reader (USB Serial + one per phone) ----------

void resetReader(LineReader& r) {
  r.len = 0;
  r.overflow = false;
}

// One more character of a command line. client: the phone it came from, -1 = USB.
void feedReader(LineReader& r, int ch, int8_t client) {
  if (ch == '\n' || ch == '\r' || ch == ';') {
    if (r.len && !r.overflow) {
      r.buf[r.len] = 0;
      cmdClient = client;
      txMask    = client >= 0 ? (uint8_t)(1 << client) : BT_ALL;
      processCommand(r.buf, client < 0);
      if (client >= 0) otaTrialPassed();
      cmdClient = -1;
      txMask    = BT_ALL;
    } else if (r.overflow) {
      droppedCmds++;
    }
    resetReader(r);
  } else if (r.len < sizeof(r.buf) - 1) {
    r.buf[r.len++] = (char)ch;
  } else {
    r.overflow = true;
  }
}

void pollSerial(uint16_t budget) {
  while (budget-- && Serial.available() > 0) {
    int ch = Serial.read();
    if (ch < 0) break;
    feedReader(usbRx, ch, -1);
  }
}

void pollClient(uint8_t i, uint16_t budget) {
  uint8_t ch;
  while (budget--) {
    if (otaActive && otaClient == i) return;        // binary data follows OTA_BEGIN — stop text parsing
    if (xStreamBufferReceive(cl[i].rx, &ch, 1, 0) != 1) return;
    feedReader(cl[i].reader, ch, i);
  }
}

// Phones that came or went since the last look. A new one is told the state and the setup.
void trackClients() {
  uint8_t count = 0;
  for (uint8_t i = 0; i < MAX_LINKS; i++) {
    Link& c = cl[i];
    uint32_t  g  = c.gen;
    bool      on = c.handle != 0;

    if (c.known && (!on || g != c.seenGen)) {       // it left (and maybe another took the slot)
      c.known  = false;
      c.stream = false;
      resetReader(c.reader);
      if (otaActive && otaClient == i) otaFail("DISCONNECTED");
      if (drainClient == i) drainClient = -1;
      if (!on) xStreamBufferReset(c.rx);
    }
    if (on && !c.known) {
      c.known     = true;
      c.seenGen   = g;
      anyLink = true;
      resetReader(c.reader);
      txMask = 1 << i;
      sendState(false);
      sendConfig(false);
      sendWifi(1 << i, false);
      sendSync(1 << i, false);
      txMask = BT_ALL;
      sendMoodSet(1 << i);
    }
    if (c.known) count++;
  }
  linkCount     = count;
  anyLink = count > 0;
}

// ============================================================
// SETUP
// ============================================================

void setup() {
  // 1. Which pins have strips is saved, so read the settings first,
  //    then blank EVERY possible pixel (MAX length) of every strip
  EEPROM.begin(EEPROM_SIZE);
  loadSettings();
  loadMood();
  loadStripBri();
  createStrips();
  rebuildZones();

  // 2. USB Serial: never waits for a PC
  Serial.begin(115200);

  // 3. Restore lights. Power-up / brownout: full soft fade. Watchdog recovery: quick.
  esp_reset_reason_t rr = esp_reset_reason();
  bool coldStart = (rr == ESP_RST_POWERON || rr == ESP_RST_BROWNOUT || rr == ESP_RST_UNKNOWN);

  if (bed.power) {
    bed.level = 0;
    bedFadeTo(bed.brightness, coldStart ? bed.fadeMs : 300);
  }
  if (mood.active) startTransition(coldStart ? 2000 : 300);    // the saved mood comes up from black

  // 4. The home Wi-Fi when one was handed over, else Bluetooth (both do not fit in the memory).
  //    No Wi-Fi within WIFI_FALLBACK_MS: Bluetooth after all (wifiPoll).
  if (!linkBegin()) Serial.println("Sender task FAILED");
  wifiLoad();
  syncLoad();
  //    Power-up: switched on PCYCLE_COUNT times quickly -> Bluetooth mode; else Bluetooth for the
  //    first BOOT_BT_MS (a phone that cannot use the Wi-Fi gets in), then the Wi-Fi (wifiPoll).
  pinMode(BOOT_BTN_PIN, INPUT_PULLUP);
  bool powerUp = (rr == ESP_RST_POWERON);
  bool byHand  = false;
  if (powerUp && wifiSsid[0] && WIFI_ENABLED) {
    uint8_t n = pcycleLoad() + 1;
    if (n >= PCYCLE_COUNT) { n = 0; byHand = true; }
    pcycleSave(n);
    pcycleArmed = n > 0;
  }
  bool wifi = false;
  if (byHand) {
    btModeByHand("powered up 3x");
  } else if (powerUp && wifiSsid[0] && WIFI_ENABLED && BOOT_BT_MS) {
    if (btBegin()) {
      bootBtUntil = millis() + BOOT_BT_MS;
      Serial.printf("Bluetooth for %u s, then the Wi-Fi\n", (unsigned)(BOOT_BT_MS / 1000));
    } else {
      wifi = wifiStart();
    }
  } else {
    wifi = wifiStart();
  }
  if (wifi && !netBegin()) Serial.println("Wi-Fi tasks FAILED");
  if (!wifi && !btUp && !btBegin()) Serial.println("Bluetooth init FAILED");
  otaTrialBegin();

  // 7. Loop watchdog: if loop() ever stalls > ~5 s, the ESP32 reboots and restores
  enableLoopWDT();

  Serial.println();
  Serial.println("==============================");
  Serial.println(" Smart Room Lights ESP32 v" FW_VERSION);
  Serial.println(" Bluetooth: " DEVICE_NAME);
  Serial.printf (" Wi-Fi: %s\n", wifiSsid[0] ? wifiSsid : "not set (WIFI_SET)");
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
  trackClients();
  otaTrialCheck();
  wifiPoll(now);
  handPoll(now);
  livePoll(now);

  // 2. Input: every phone in turn. During an update the other phone is answered BUSY.
  for (uint8_t i = 0; i < MAX_LINKS; i++) {
    if (!cl[i].known) continue;
    if (otaActive && otaClient == i) {
      otaPoll();
      txMask = BT_ALL;
    } else if (drainClient == i) {
      drainBt();
    } else {
      pollClient(i, 256);
    }
  }
  pollSerial(64);

  // 3. Render
  if (now - lastFrame >= RENDER_MS) {
    lastFrame = now;
    if (otaActive) {
      renderOta();
    } else {
      updateStripBri();
      updateLiveColors();
      renderBed();                   // the bed is its own light, unless it follows the mood
      if (mood.active) renderMood();
      else             renderDesk();
      if (liveMode != LIVE_OFF) renderLive();     // screen / music sync draws over its strips
      renderTest();
      renderSignal();
    }
    showFrame();
  }

  // 4. Messages to the app
  if (anyLink && !otaActive) {
    // state: live during bed fades, and after every change
    if (bed.fading) {
      if (now - lastStateSent >= 100) sendState(false);
    } else if (stateDirty && now - lastStateSent >= 60) {
      sendState(false);
    }

    // live LED frames: when changed (max fps), and at least once per second
    // (sendFrame picks the phones that asked for them)
    {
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
