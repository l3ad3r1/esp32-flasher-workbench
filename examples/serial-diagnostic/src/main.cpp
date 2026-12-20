#include <Arduino.h>
void setup() {
  Serial.begin(115200);
  delay(1000);
  Serial.printf("ESP diagnostic: %s, flash %u bytes\n", ESP.getChipModel(), (unsigned)ESP.getFlashChipSize());
}
void loop() {
  Serial.println("Diagnostic firmware running");
  delay(5000);
}
