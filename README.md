# Walk & Ride

A small, free Android app for tracking walking (daily steps) and cycling (GPS rides) as separate activities.

- **Walking:** daily steps from the phone's step counter sensor; distance estimated from height (step length ≈ height × 0.415).
- **Cycling:** Start/Stop ride button; records distance, time and average speed with GPS.
- **History:** day, week, month and year views, with back/forward through past periods.
- **Daily goal:** goal ring on the main screen (default 10,000 steps).
- **Private:** all data stays on the phone. CSV export. No accounts, ads or network access.

## Reliable step counting

Steps are read from the hardware step counter, which keeps counting while the app is closed.
The app stores only the difference since its last reading, so a reboot or a killed app does not
lower a day's total. A foreground service listens continuously, a 15-minute background job catches
up and restarts it, and the app restarts itself after a reboot.

On Xiaomi/Redmi phones, also enable **Autostart** and set battery to **No restrictions**
(Settings tab has shortcuts).

## Roadmap

See [ROADMAP.md](ROADMAP.md) for ideas being considered.

## Builds

GitHub Actions builds a debug-signed APK. Each version tag (`v1.0.0`, `v1.1.0`, …) is published as
its own release; older releases are never changed.

The debug signing key in `app/debug.keystore` is intentionally public so every build installs as an
update over the previous one. Android does not allow installing an older version over a newer one:
export a CSV, uninstall, then install the older APK.
