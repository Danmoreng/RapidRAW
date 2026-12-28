# RapidRAW Compose

A desktop RAW editor for Windows x64 and Linux x86-64 (X11). Browse a folder, compare a burst side by side, then edit the frame you want to keep.

This independent fork of [RapidRAW](https://github.com/CyberTimon/RapidRAW) combines Compose Desktop on Kotlin/JVM with RapidRAW’s Rust and wgpu image processing. The photo viewport uses Vulkan. The editor runs without a browser or WebView.

**Build from source** · [Windows x64](../experiments/compose-desktop/README.md#portable-windows-x64-build) · [Linux X11](../experiments/compose-desktop/README.md#run) · [Editor guide](../experiments/compose-desktop/README.md#editor)

## Try it with a photo series

1. **Pick a frame.** Open a folder with **Ctrl+O** and switch to the gallery with **Ctrl+G**. Select two to six photos and choose **Compare photos**. Zoom and pan together. Use **Original frame** for matching positions across shots or **Cropped** to compare saved compositions. Click your favourite and choose **Edit photo**.
2. **Develop the RAW.** On a Canon CR3, [Match Camera](../experiments/compose-desktop/README.md#match-camera) uses the embedded JPEG as a reference for the developed image. Adjust the result with curves, masks and local corrections.
3. **Fix a blink.** If the camera stayed on a tripod, use [Copy from photo](../experiments/compose-desktop/README.md#copy-an-area-from-another-photo) to paint in the better expression from another exposure. Choose two CR3 files or two rendered images with matching original dimensions. The source preview follows the target’s crop and adjustments. You control alignment and feathering.
4. **Find the group again.** Import the folder into a local catalogue and enable [People](../experiments/compose-desktop/README.md#people). Name faces to search for photos of several people together. Recognition runs locally. You can review suggestions and correct them.

## Before you start

This is a development build. Start with copies of a few CR3, JPEG or PNG files and a Vulkan-capable graphics driver. Some optional features require separate model downloads.

You can work directly in folders or import into a local SQLite catalogue. In folder mode, Compose writes edits beside the originals in `.rrcompose.json` files. It can import a subset of RapidRAW edits. Keep a backup before trying a new version on an existing catalogue. **Move to trash** moves the selected original files on disk.

## How this fork is maintained

Work on Compose targets [`rapidraw-compose`](https://github.com/Danmoreng/RapidRAW/tree/rapidraw-compose). The [`main` branch](https://github.com/Danmoreng/RapidRAW/tree/main) tracks the original project. We merge upstream changes into Compose and adapt features that need their own desktop controls.

[Compose source](../experiments/compose-desktop/) · [Linux input latency measurements](../experiments/compose-desktop/BENCHMARKS.md) · [Embedding model measurements](../experiments/compose-desktop/EMBEDDING-PRECISION.md)

Thanks to CyberTimon and the RapidRAW contributors for the image processing engine and the original editor.

[GNU AGPL v3](../LICENSE) · [Third-party notices](../experiments/compose-desktop/THIRD_PARTY_NOTICES.md)
