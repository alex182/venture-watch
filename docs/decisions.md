# Decisions

Short records of choices that someone might otherwise question later.

## D1. HTTP vs HTTPS to Home Assistant (T5)

**Decision:** The app requires `https://` by default. Plain `http://` works only after the user turns on **Allow unencrypted connection (HTTP)** in Settings. While HTTP is in use, a visible warning card explains the risk. The network security config allows cleartext at the platform level in **all** builds; the app enforces the rule itself.

**Why:** Many Home Assistant installs are reachable only by `http://<lan-ip>:8123`. If release builds blocked cleartext in the network security config, those users couldn't use the app at all, and that config can't be changed at runtime. A debug-only config, as the ticket first suggested, would also hide this behavior from testing. Enforcing the rule in the app gives the safe default (HTTPS) with an explicit, informed opt-out. Tests cover it: `SettingsViewModelTest`.

**Dev instance:** `http://homeassistant:8123` needs the setting turned on. T16's debug configuration receiver turns it on.

## D2. Token storage: Android Keystore AES-GCM, not security-crypto (T5)

**Decision:** The HA token is encrypted with AES-256-GCM, using a non-exportable key in the Android Keystore (`AndroidKeystoreKey`). The ciphertext is stored in a separate DataStore file (`secrets`). Each value is bound to its name as additional authenticated data (AAD), so ciphertexts can't be swapped between names. If decryption fails (for example because the key was lost after a device restore), the token is treated as absent and the user re-enters it. `android:allowBackup="false"` keeps the ciphertext out of backups anyway.

**Why:** `androidx.security:security-crypto` 1.1.0 marks `EncryptedSharedPreferences` and `MasterKey` as `@Deprecated` (verified on 2026-12-08 by inspecting the AAR's bytecode). Tink would work but is a large dependency for one string. The encryption code takes its key as a parameter, so JVM unit tests use a software AES key, and an instrumented test covers the real Keystore.

## D3. Navigation at large font sizes (T4)

**Decision:** Above font scale 1.3, the five-item bottom bar becomes a single full-width **Menu: <current screen>** button. It opens a dialog with large buttons for each screen, and the current one is marked by color, a check mark and the text "(current)".

**Why:** At 200% text, five labels can't fit across a phone, and they would be cut off or shrunk. Low-vision users are exactly the people who use large text.

## D4. Never put the token on an adb command line (T5, applies to T16)

**Finding:** While testing T5, typing the token with `adb shell input text <token>` put the token into the device log. `adbd` logs every shell command it runs (`adbd service requested 'shell,v2,raw:input text …'`). The app itself logs nothing containing the token: we checked logcat and the app's DataStore files, which hold only ciphertext.

**Rule:** Scripts must never pass the token as an adb argument, so no `am broadcast --es token …` either. T16's debug configuration should `adb push` the token to a file and have the debug-only receiver read it and then delete it.

**Done in T7:** `scripts/app-configure.sh [url] [token-file]` pushes the token file into the app's external files dir and sends `DEBUG_CONFIGURE` with only the URL. `DebugConfigureReceiver` (in `app/src/debug`, so it doesn't exist in release builds) saves the settings and deletes the file. The receiver requires `android.permission.DUMP`, which the adb shell holds and ordinary apps can't get. After using it, the token's prefix doesn't appear in logcat. Run `adb logcat -c` if you ever typed the token by hand.

## D5. Watch CPU at 80 MHz

**Decision:** The watch firmware runs the ESP32 at 80 MHz (`board_build.f_cpu = 80000000L` in `watch-fw/platformio.ini`), not the board's default 240 MHz. If picture decoding or redraws turn out too slow, 160 MHz is the fallback.

**Why:** This build never light-sleeps (see D6), so the CPU clock sets the floor current even when the watch is idle. Espressif's datasheet figures for modem-sleep with the radio off are 30–68 mA at 240 MHz, 27–44 mA at 160 MHz and 20–31 mA at 80 MHz. Espressif's FAQ says the CPU should run at least 80 MHz while the radio is on, so 80 MHz is the floor. The SPI screen (40 MHz), I2C, UART and LEDC run from the 80 MHz APB clock, which doesn't change. Measurements are in [power.md](power.md).

## D6. No light sleep on Arduino-ESP32 2.0.17

**Decision:** The watch doesn't use automatic light sleep (`esp_pm_configure`). Battery is saved with a lower CPU clock (D5), slower BLE link settings and advertising, and sleeping peripherals instead.

**Why:**
- The prebuilt Arduino 2.0.17 core has `CONFIG_PM_ENABLE` off and a 1,000 Hz FreeRTOS tick without tickless idle, so a longer `delay()` in `loop()` saves nothing either.
- ESP-IDF 4.4.7's BLE controller allows light sleep only with an external 32 kHz crystal; otherwise it holds a no-light-sleep lock. The ESP32's crystal pins are GPIO 32 and 33, and this board uses GPIO 32 as the touch SCL.
- ESP-IDF 5.x can light-sleep with the main crystal kept on, but Espressif says that draws more current.
- Any of this means leaving the prebuilt Arduino core, which is a separate project.

BLE modem sleep is already on (`CONFIG_BTDM_CTRL_MODEM_SLEEP=y`), so the radio sleeps between connection events.
