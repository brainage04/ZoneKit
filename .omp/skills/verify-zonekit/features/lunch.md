# Choose a lunch duration

The duration controls update the proposed lunch before a server connection.

## Sub-features

- `shorten` reduces the proposed break.
- `restore` returns to the maximum.

## How to get to it (user POV)

Below **Refresh**, choose **-15m**, then **+15m**.

## Driving it with ADB

Preconditions: Start at `1h 30m`.

- **Adjust.** Run Launch. Match `Tap -15m` to `shorter.png` showing `1h 15m`. Match `Tap +15m` to `restored.png` showing `1h 30m`.

## Gotchas

Start and resume require a saved token. These taps do not start a real break.
