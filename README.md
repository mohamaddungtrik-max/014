# Prot

## 0.15 Mic monitor latency tuning
- Mic feeder startup prebuffer reduced from 30 ms to 20 ms.
- Monitor writer backlog target reduced from 80 ms to 30 ms (high-water at 60 ms).
- Requested monitor AudioTrack buffer reduced from 80 ms to 40 ms, while respecting Android's reported minimum buffer.
- Internal and broadcast-return feeder startup thresholds are unchanged.

These are latency reductions, not a guarantee of a fixed end-to-end latency: Android/vendor minimum buffers and headset routing remain authoritative.
