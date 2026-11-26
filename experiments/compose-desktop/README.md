# RapidRAW Compose Desktop preview

This experiment checks the Linux viewport boundary for a Compose interface. A Compose slider controls exposure on a synthetic test pattern. The pattern is rendered with WGSL directly into a Vulkan presentation surface.

## Run

Use Linux x86-64 with an X11 session, a Vulkan-capable driver, the X11 client development library, JDK 21, Gradle 9.9 and Rust/Cargo 1.98 or newer. From this directory, run:

```sh
gradle run
```

Gradle builds the Rust library and launches the preview. Move the exposure slider, resize the window and close it normally.

`RAPIDRAW_COMPOSE_TRACE=1 gradle run` logs the pixel dimensions and exposure for each presented frame. The startup log includes the selected Vulkan adapter and surface format.

## Surface and lifecycle

The JVM owns the top-level window and the AWT canvas. Compose draws its controls in an adjacent panel. JNA supplies the canvas's X11 window ID to Rust. A dedicated render thread owns the wgpu surface, device, queue and presentation. A conflated channel supplies the latest viewport size and exposure. Closing the window drops the Rust surface before AWT disposes of the canvas.

Rust writes linear-light RGB to an sRGB swapchain attachment. Kotlin sends dimensions and one exposure value. The preview presents without mapping GPU pixel buffers or creating JVM bitmaps.

The test shader is synthetic. Reusing the RapidRAW processor, monitor-profile handling, Wayland, and Compose overlays across the native viewport require separate verification.
