// Simple NeoPixel strip test: data on D25.
// Red, green, blue wipe, then a rainbow, forever. Low brightness, safe on USB power.
#include <Adafruit_NeoPixel.h>

#define PIN        25
#define NUM_LEDS   60      // more than the strip has is fine
#define BRIGHTNESS 90      // 0-255

Adafruit_NeoPixel strip(NUM_LEDS, PIN, NEO_GRB + NEO_KHZ800);

void wipe(uint32_t c) {
  for (int i = 0; i < NUM_LEDS; i++) {
    strip.setPixelColor(i, c);
    strip.show();
    delay(20);
  }
}

void setup() {
  Serial.begin(115200);
  strip.begin();
  strip.setBrightness(BRIGHTNESS);
  strip.clear();
  strip.show();
  Serial.println("Strip test on D25");
}

void loop() {
  wipe(strip.Color(255, 0, 0));
  wipe(strip.Color(0, 255, 0));
  wipe(strip.Color(0, 0, 255));
  for (long h = 0; h < 5 * 65536; h += 256) {
    for (int i = 0; i < NUM_LEDS; i++)
      strip.setPixelColor(i, strip.gamma32(strip.ColorHSV(h + i * 65536L / NUM_LEDS)));
    strip.show();
    delay(10);
  }
}
