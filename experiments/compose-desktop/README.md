# RapidRAW Compose Desktop

The first editor workspace has a folder library, native photo viewport, filmstrip and exposure control. The dark Islands theme and panel layout draw on [DiffusionDesk at cda0ebc](https://github.com/Danmoreng/diffusion-desk/tree/cda0ebcfaf61ca77c48f8aabae84208496524d81).

## Run

Use Linux x86-64 with an X11 session, a Vulkan-capable driver, the X11 client development library, JDK 21, Gradle 9.9 and Rust/Cargo 1.98 or newer. From this directory, run:

```sh
gradle run
```

Gradle builds the Rust library and opens the editor. Use **Open folder…** or **Ctrl+O** to browse a local directory. JPEG and PNG files open directly. A CR3 with a same-name JPEG in the folder shows that JPEG and labels it **JPEG companion**. CR3 development is pending. Exposure changes and the grid affect the preview only.

Drag either divider beside the preview to resize the library or the adjustment panel. A focused divider also responds to the left and right arrow keys.

For diagnostics, `gradle run --args=--test-pattern` opens the synthetic GPU target. Set `RAPIDRAW_COMPOSE_TRACE=1` to log texture uploads and presented frames.

## Surface and lifecycle

The JVM owns the top-level window and the AWT canvas hosted in a Compose Swing panel. JNA supplies its X11 window ID to Rust. A dedicated render thread owns the wgpu surface, device, queue and presentation. Closing the editor drops the Rust surface before AWT disposes of the canvas.

The JVM scans folders and decodes bounded JPEG/PNG previews and thumbnails off the event thread. A selected preview is uploaded once as sRGB pixels. Interaction sends the latest viewport dimensions, exposure and overlay state. The shader applies exposure and draws the grid on the GPU. Monitor profiles and Wayland remain unverified.
