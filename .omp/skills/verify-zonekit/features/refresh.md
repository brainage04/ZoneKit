# Refresh offline status

The offline check records the screen after a tap. It cannot prove that Refresh processed the tap.

## Sub-features

- `day` shows the office day.
- `queue` shows pending events.

## How to get to it (user POV)

Choose **Refresh** in the status card.

## Driving it with ADB

Preconditions: Leave the server and token fields empty.

- **Refresh.** Run Launch. After `Tap Refresh`, require `Office day: unknown` and `Pending events: 0` in `refreshed.xml`. Compare with `initial.png`.

## Gotchas

Report server refresh as `verified-unreachable` without a saved token and isolated server. The same text appears before the tap. To verify refresh, change the isolated server's office day and require the new value after tapping **Refresh**.
