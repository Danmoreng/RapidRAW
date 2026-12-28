# RapidRAW Compose input latency on Linux/X11

In this test, median slider drag latency was 14.4–46.1 ms in Compose and 68.7–71.6 ms in RapidRAW 1.7.1. A single click on the exposure track took a median of **325.7 ms in Compose and 67.8 ms in RapidRAW 1.7.1**. The tested Compose slider waited for the double-click interval so that a double-click can reset the value. [Compose slider code](src/main/kotlin/rapidraw/compose/EditSlider.kt) · [RapidRAW 1.7.1 release](https://github.com/CyberTimon/RapidRAW/releases/tag/v1.7.1)

| Input                              | Compose median / p95 | RapidRAW 1.7.1 median / p95 |
| ---------------------------------- | -------------------: | --------------------------: |
| Drag exposure to about +1 EV       |       14.4 / 37.6 ms |              71.6 / 84.8 ms |
| Drag contrast to about +40         |       21.9 / 31.9 ms |              69.5 / 93.1 ms |
| Drag highlights to about +45       |       46.1 / 78.6 ms |              68.7 / 93.6 ms |
| Single click on the exposure track |     325.7 / 333.7 ms |              67.8 / 96.9 ms |
| Enter an exposure of +1 EV         |       16.3 / 24.8 ms |            105.1 / 167.2 ms |
| Enter a contrast of +40            |       21.5 / 29.6 ms |            175.5 / 204.4 ms |
| Enter highlights of +45            |       16.2 / 25.4 ms |            193.9 / 203.6 ms |

Measured on 30 November 2026 using Compose `41f1a494` and the official RapidRAW 1.7.1 AppImage on an NVIDIA GeForce RTX 5080 Laptop GPU, driver `620.73.04`. Both apps opened the same Canon EOS R6 Mark III CR3 at Fit using the Basic tone mapper. Each row uses 20 measured inputs per app after two warmup inputs, alternating between the edited and neutral values. X11 screen samples mark the first visible change after the pointer input or Enter. The fitted photos occupied approximately 569 × 855 pixels in Compose and 441 × 660 in RapidRAW. These timings describe the tested Linux/X11 workflows.
