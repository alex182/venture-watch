# Watch power

How the watch's battery drain is measured, and what each power change did.

## Method

The AXP202 power chip has a charge counter that adds up all discharge from the battery, short radio bursts included, so it gives the true average current. A single current reading doesn't: it misses the bursts. Readings over USB don't work either, because with USB plugged in the AXP202 runs the watch from USB and charges the battery.

The firmware splits the counter by state: screen on or off, and phone connected or away. It closes an interval at every lock, unlock, peek, connect and disconnect, and every 60 s. An interval during which USB was plugged in (checked every 5 s) is dropped. The ADC samples at 100 Hz, so one count is about 0.09 mAh. Keep that rate for every measurement.

Serial commands (`scripts/watch-monitor.sh`; opening the port doesn't reset the watch):

- `C` resets the counters.
- `c` prints each state with time in it, for example `EV drain screen off, phone connected: 4.21 mAh in 0.50 h = 8.4 mA`, the CPU clock, and the current link settings while connected.

### Sessions

| Session | Setup | Length | Row to read |
|---|---|---|---|
| S1 | Watch locked, phone connected | 60 min | screen off, phone connected |
| S2 | Screen on, Clock screen, auto-lock "never", brightness set by hand to 60%, phone connected | 30 min | screen on, phone connected |
| S3 | Watch locked, phone Bluetooth off (the watch advertises) | 60 min | screen off, phone away |

For each session:

1. Unplug the watch, open the monitor, type `C`, then close the monitor.
2. Run the session.
3. Plug in, open `scripts/watch-monitor.sh`, and type `c`.

Plugging in to type `C` and `c` is fine: time on USB isn't counted.

## Results

One row per firmware change, in order. Currents are averages in mA.

| Step | Commit | S1 mA | S2 mA | S3 mA | Notes |
|---|---|---|---|---|---|
| 0. Baseline (240 MHz) | | | | | |
| 1. CPU 80 MHz | | | | | |
| 2. Slow link while locked | | | | | Granted settings: |
| 3. Touch chip sleeps while locked | | | | | |
| 4. Slow advertising | | | | | |
| 5. LDO2 off with the screen | | | | | |
