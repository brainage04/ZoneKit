# Inspect the initial zone

The status card distinguishes missing location information from confirmed absence.

## Sub-features

- `zone` shows the local zone.
- `presence` reports the server view separately.

## How to get to it (user POV)

Open **FocusBlock** and read **Status**.

## Driving it with ADB

Preconditions: Use the wiped emulator without location permissions.

- **Launch.** Run Launch and check `initial.xml` for `Local zone: unknown`. Confirm `Server office: unknown` in `initial.png`.

## Gotchas

No location fix or geofence transition occurs. Do not interpret unknown as outside.
