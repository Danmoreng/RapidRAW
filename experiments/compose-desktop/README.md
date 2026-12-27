# RapidRAW Compose

The editor combines a folder library and filmstrip with a native photo viewport. It uses the original RapidRAW dark palette and an Islands layout based on [DiffusionDesk at cda0ebc](https://github.com/Danmoreng/diffusion-desk/tree/cda0ebcfaf61ca77c48f8aabae84208496524d81).

## Run

Use Linux x86-64 with an X11 session, a Vulkan-capable driver, the X11 client development library, GTK 3 for system dialogs, JDK 21, Gradle 9.9 and Rust/Cargo 1.98 or newer. From this directory, run:

```sh
gradle run
```

Gradle builds the Rust library and opens the editor. Use **Open folder…** in the left panel or **Ctrl+O** to browse CR3, JPEG and PNG files. Folder selection, export destination selection, and the discard confirmation use GTK on Linux and Windows system dialogs on Windows. Full-resolution CR3 development uses RapidRAW and Rawler. If RAW development fails, the matching JPEG appears with a fallback label.

## Portable Windows x64 build

Build on Windows x64 with an MSVC Rust toolchain (1.98), Eclipse Temurin JDK 21 and Gradle 9.9 available. Run this from the Compose experiment directory.

```powershell
$runtime = .\prepare-windows-inference.ps1
$env:RAPIDRAW_ONNX_RUNTIME = Join-Path $runtime 'onnxruntime.dll'
$env:RAPIDRAW_ONNX_WEBGPU = Join-Path $runtime 'onnxruntime_providers_webgpu.dll'
gradle --no-daemon packagePortableWindows
```

Extract `build\compose\portable\rapidraw-compose-windows-x64.zip` and open `RapidRAW-Compose.exe` inside it. The archive includes the Java runtime and the Rust DLL. The editor requires a Vulkan-capable Windows graphics driver. Settings are stored under `%LOCALAPPDATA%\RapidRAW Compose` and photo edits are stored alongside the photos. On the first run, open a folder containing a CR3, change exposure, resize the viewport, close and reopen the edit, and export a JPEG or TIFF.

The archive also includes ONNX Runtime and the native WebGPU plugin when prepared as above. Select the EmbeddingGemma 2 model folder in the gallery to enable photo search.

The **Compose Windows Portable** workflow builds the same archive and checks the bundled native libraries on a Windows runner.

## People

Open the gallery with **Ctrl+G**. Under **Sources**, expand the active catalogue, choose **People** and select **Enable People for this catalogue**. Scanning is off by default. It runs locally on catalogued photos, including new imports. For a folder outside the catalogue, choose **Review current folder for import…** and review the plan before selecting **Import into catalogue**. Import can archive existing sidecars.

Open a group or right-click a catalogued photo and choose **People in this photo…**. The scanner gives that photo priority. Choose **Name person**, enter a name and press Enter or **Save name**. This confirms the chosen face, or the cover if none is selected. **← Faces in photo** brings you back to the other faces in the same picture.

Other matches are suggestions. **Confirm** accepts the selection. **Separate** creates an unnamed group and **Move to** assigns a face to a named person.

To combine several entries for the same person, use **Select** on the first group in **People**, then click the other portraits. Choose **Merge & name**, review the selected groups and enter a name. If the name already belongs to another group, **Include** adds it to the selection. Choose **Merge & save**. The selected covers become confirmed examples. Merging removes exclusions between those groups. Other unconfirmed faces stay suggestions. If two people appear in the same photo, the merge stops and keeps the selection.

For many duplicate groups, open **People → Find duplicates…** with the selection cleared. This compares stored face data locally, even with the originals offline. Each pair shows the source group on the left and the destination on the right. Only unnamed groups without corrections or pending reviews are eligible. Single-photo matches start checked. Review the pairs, adjust the checkboxes and choose **Apply matches**. This groups the faces without confirming them. You can use **Separate** to correct an individual match later. A running scan waits while you review duplicates or a manual merge, then resumes when you leave the page.

RapidRAW uses up to 24 different confirmed examples per person and takes your **Not a match**, **Separate** and **Move to** decisions into account. A named group needs a confirmed example to find new matches. Automatic suggestions never become training examples on their own. The recognition models stay unchanged.

Corrections start a background check of the stored face data, even when the originals are offline. **People → Review suggestions** appears when there are new candidates or uncertain assignments. You can confirm, correct or reject them. **Find more matches** in a named group also lists weaker candidates. **Pause** and **Resume** control both scanning and rechecking.

Use **Not a face** on a detection or a selection to hide objects and very similar crops from this catalogue, including later imports. Confirmed faces are protected from automatic hiding. **People → Hidden** shows manual and automatic decisions. **Restore** protects an individual detection and withdraws any rule learned from it. **Remove from index…** permanently forgets the selected detection and its feedback. All three actions leave the photos intact.

**Photos** shows a person's pictures. **Photos with everyone** finds pictures containing all selected people. **← People** returns to the selection, search, filter and scroll position in this session. **Clear selection** clears the checkboxes. Use **Confirmed only** to exclude suggestions. The gallery accepts a person's full name and offers matches for partial names. Add a month, date, rating or other gallery filter to narrow the results. **Review series** can align matching faces and separate different lineups when the assignments are complete. A question mark marks a suggested name.

Recognition uses the uncropped, oriented original and shares results across edits and virtual copies. CR3 analysis prefers a large embedded preview. Small or obstructed faces can be missed, similar people can be confused and a portrait in the background can be detected. Review suggestions before relying on them.

**Delete index…** disables People for that catalogue and removes its local data. Names, decisions, 112 × 112 face crops, compact visual fingerprints and recognition vectors are stored in a separate SQLite file under the profile's `People` directory. Protect that directory like the photos themselves. These data stay out of sidecars, tags, exports and normal catalogue backups. A restored catalogue in another directory has its own index.

This build shares the v2 index with the earlier learning builds. Opening a v1 People index upgrades it in place. Builds predating local learning cannot open the upgraded index. To keep a copy for an older version, close RapidRAW and copy the profile's `People` directory before opening this build.

For an offline Windows package, set `RAPIDRAW_PEOPLE_MODELS` to a folder containing the four files in [the model manifest](native/src/people-model.json) before running `packagePortableWindows`. Builds without these assets offer a separate download in **People**. The app verifies the pinned files before inference. No photo or face data is sent to the model host.

## Editor

Use the arrow above the image or **Ctrl+G** to open the gallery. Double-click a thumbnail or a row, press Enter, or use **Editor** to open the active photo. **Open folder** adds a photo source. Use **Sources** in the gallery or editor library to switch folders and expand subfolders. The **×** beside a source removes it from the workspace. The gallery remembers its **Grid** or **List** view. In the list, click a column header to sort by filename, capture time, ISO, aperture, shutter speed, or focal length. Click it again to reverse the order. **Sort** applies that order to the gallery, library and filmstrip. **Ctrl+F** searches filenames and tags. CR3 thumbnails come from the embedded camera preview when there's no companion JPEG. Select individual photos with Ctrl-click or a range with Shift-click. **Pick**, **Reject**, and **Clear flag** apply to the selection.

Use **Organize** in the gallery or below the photo to set a color label or edit tags. For one photo, edit the list of tags with one per line. For a gallery selection, add or remove tags across the selected photos. The selection count shows how many marked photos are hidden by filters. The gallery lists tags below the file name in List view and shows color labels in both views. **All colors** filters by label, including unlabeled photos. Labels and tags are saved with the recipe. A virtual copy starts with the source's labels and tags and can then be organized independently. Compose reads color labels and manual tags from legacy RapidRAW sidecars when opening a photo without a Compose sidecar.

Select two to six photos in Grid or List and choose **Compare photos**. CR3, JPEG, PNG and virtual copies can be compared together. Zoom is linked across panes. At **100%**, a developed RAW uses one display pixel per source pixel. Drag a zoomed photo to move the other panes with it, within each photo's edges. Click a photo or its name below the preview to focus it. **Pick**, **Reject** and **Edit photo** act on the focused photo. Press Escape to return to the gallery. A **JPEG** badge identifies a companion used when the RAW could not be developed.

The toolbar above the photo shows the filename and source dimensions alongside Compare, Zoom and the grid toggle. Use the fullscreen icon or **F** to toggle fullscreen. Settings is next to Catalogue in the left dock. The filmstrip runs below the image between the side panels. Drag a divider to resize within the panel's size limits. Double-click the divider to collapse the panel. Click the collapsed grip once to restore it. **F7** toggles the library, **F8** the adjustments, and **F6** the filmstrip. When a divider has focus, Enter or Space toggles the panel and the arrow keys resize it. Closing the editor remembers the panel sizes and visibility, open tools, window size and maximized state, and the last folder and selected photo. On the next launch, a folder passed on the command line takes precedence.

Use **RAW profile** above the adjustment sliders to select the RAW rendering. EOS R6 Mark III files offer experimental **Canon Standard** and **Canon Neutral** matches alongside **RapidRAW Basic** and **RapidRAW AgX**. The profile is saved per photo and used for the preview, histogram and export. **Reset edits** resets the adjustments for that profile.

The RGB histogram samples the current edit in sRGB and stays visible above the scrollable tools. **Clipping** marks clipped shadows in blue and clipped highlights in red. Click a tool panel's header to expand or collapse it. Open **Detail** for sharpening and separate luminance and color noise reduction. Raise **Sharpening threshold** to avoid sharpening weak details such as noise. Use **100%** to inspect a full-resolution RAW.

Double-click a slider's track or thumb to reset it to its default. Click the displayed value to type a number. **Enter** or moving focus applies it, and **Esc** cancels the input. Decimal values accept a point or comma. Tone and color tracks show the direction of the adjustment.

Use **Settings → Processing** to select **Prefer GPU** or **CPU only** for BM3D, content search and automatic masks. The preference applies to new computations. GPU failures retry on CPU. The photo viewport and export renderer use Vulkan.

Open **Detail → BM3D noise reduction** and set **Strength** from 1% to 100%. **Apply to preview** processes the full-resolution source in the background. The right dock shows progress and **Cancel**. The editor reuses the filtered source for ordinary adjustments and shows the original source in **Before**. The applied strength is saved with the photo and restored when reopened. **Remove BM3D** removes the effect as an edit.

Undo and Redo reuse completed BM3D versions from memory when available. If another version needs to be prepared, the last filtered view for that photo stays visible until it is ready. The editor also keeps recent developed RAW and BM3D frames in its local `preview-frames-v1` cache, with separate limits of 1 GiB per type on disk. Memory retention is limited to 512 MiB for developed RAW and 768 MiB for BM3D, plus frames actively used by the viewport and worker. The BM3D cache distinguishes strengths and processing preferences. Changed source files and damaged cache files are developed again. The saved photo recipe and original image remain the sources of record.

Use **White balance picker** on a developed RAW and click an area that should look neutral. This updates Temperature and Tint together. In **Curves**, RGB adjusts all three channels, and R, G and B adjust individual channels. Click the graph to add a point, drag to move it, or select an interior point and use **Remove point**. The **Color mixer** adjusts hue, saturation and luminance for each of eight overlapping color ranges. These adjustments are shared by the preview, histogram and export.

In **Color grading**, select Shadows, Midtones, Highlights or Global. Drag the wheel to set hue and saturation, then adjust Luminance for the selected range. Blending controls the overlap of the tonal ranges and Balance shifts their weighting. Color grading is included when transferring the Color adjustment group or saving it in a preset.

Open **Black & white** to switch to monochrome and choose a film response or color filter. The **Black & white mixer** adjusts how each of eight source hues contributes to the result. Use **Toning** for looks such as Sepia, Cyanotype and Split tone, or set the shadow and highlight colors by hand. Switching back to Color restores your color mixer and grading settings.

Open **LUT → Import…** to use a 3D Cube, Discreet 3DL or HALD image. Set **Display sRGB** for display-referred looks or **Scene V-Log** for a LUT designed for V-Log input. Use **Intensity** to blend the result. Photos and Color presets reference the imported LUT in the local library. To move those recipes to another installation, copy the library or import the same LUT there.

Scroll over the photo to zoom at the pointer. Click a photo in **Fit** to zoom to **100%** at the clicked area, and click again to fit. Drag a zoomed photo to pan. The zoom menu offers **Fit**, **25%**, **50%**, **100%** and a custom percentage from 5 to 200.

Open **Compare** above the photo to switch between the edited image and **Before** or the matching **Camera JPEG**. Both references can fill the frame, use a draggable left/right or top/bottom divider, or appear next to the edited photo with linked zoom and pan. **Before** keeps the RAW profile, crop geometry and lens corrections. Press **B** to toggle the last Before mode, or **Escape** to return to the edited view.

The row under the photo gives direct access to star ratings, Pick, Reject and the **Edits** menu for transfers, presets and virtual copies. Click an active flag again to clear it.

In the editor, open **Edits → Apply preset…**. Hover a preset or highlight it with the arrow keys to preview it on the photo. Click or press Enter to apply it as one edit. Escape restores the prior view. **Choose adjustment groups…** opens selective and batch application.

Use **Edits → Camera defaults…** to assign a saved preset to the detected camera model or all cameras. The preset supplies the initial edits for photos without a saved recipe when first opened. Choose **No preset** for a specific camera to open its photos with neutral settings. Enable **Also apply to JPEG and PNG** to include rendered files.

The tool buttons at the top of the right dock open **Crop**, **Healing brush** and **Local masks**. In the healing view, set the brush size, paint on the photo and click **Done** to return to the adjustments.

Open **Crop** to see the full photo. New crops start with **Original** selected. Drag a corner or edge to resize the frame. For a landscape photo, drag the left or right edge toward the opposite edge to switch to portrait. Drag back to switch again. On a portrait photo, use the top or bottom edge. A 3:2 photo can become a 2:3 crop without rotating the photo. Drag inside the frame to move it. Choose **Free**, a fixed preset or a custom ratio for other shapes. Reopening an existing crop restores its frame and aspect setting.

**Auto straighten** proposes a correction of up to 10° from horizontal and vertical lines. It keeps the crop ratio and fits the frame inside the rotated photo. Turn on **Horizon** and drag along an edge to set the angle manually. Both **90°** buttons and the **Straighten** slider edit the same draft. Double-click inside the frame, click **Apply** or press **Enter** to finish the crop in one edit. **Cancel** or **Esc** discards the draft.

In **Crop → Guided**, draw at least two guides along edges that should be vertical or horizontal. Use up to two guides per direction. **Preview correction** fits the current crop inside the corrected image and resets fine rotation so the guides can establish the axes. You can then fine-tune the angle. Use **Apply** to save it. Reopen **Guided** to replace a guide, **Remove last**, or **Clear guides** and preview again. The selected crop aspect is preserved.

Use **Left Arrow** and **Right Arrow**, **Page Up** and **Page Down**, or the buttons at the ends of the filmstrip to select the previous or next photo. Drag the scrollbar or use the mouse wheel anywhere over the filmstrip to browse the thumbnails. The rating filter applies to both lists. Completed edits, ratings, and flags save automatically to sibling `.rrcompose.json` files. A normal close waits for pending saves. **Save** or **Ctrl+S** saves immediately. Use Undo, Redo or History at the top of the right dock to revisit edits. Each photo retains up to 50 changes while the app is open. The editor can read a subset of legacy RapidRAW sidecar fields.

**Edits → Create virtual copy** creates a separate editable version of the selected photo. Both versions use the source image and store their settings in separate sidecars. Copies appear with a VC label. Use **Edits → Remove virtual copy…** to remove a copy's sidecar. Export names based on the original filename include the copy number, for example `_VC01`.

Gallery and filmstrip thumbnails show completed edits, including each virtual copy's own crop and colors. The camera or source thumbnail appears while the edited thumbnail is prepared. Edited thumbnails are cached locally and reused when the folder is opened again.

Use **Edits → Copy edits…** to pick adjustment groups, then **Paste edits…** to apply them to the current photo or the marked photos. **Save preset…** stores the chosen groups for use after restart, and **Apply preset…** lets you narrow the selection further. Presets live in the RapidRAW Compose config directory. Light, color and detail are selected by default. Crop and lens correction are opt-in. Each target has its own undo step and retains its rating. Use **Save all edits** in the same menu to save changes across the open folder.

**Basic** includes Whites, Brightness, and Vibrance. **Detail** includes Clarity, Structure, and Dehaze. The native editor, histogram, and export use the same shader. The presence tools use local image samples and a per-image airlight estimate in the Compose renderer.

Choose **Export…** for the current photo or for the batch selection. Export supports tagged sRGB JPEG and 16-bit TIFF, a longest-edge limit, and JPEG quality. Give the settings a name with **Save preset…** and reopen them from **Presets**. Filename templates can use the original name, its trailing number, the batch sequence, and capture date or time. When capture time is missing, date tokens use the source file's modification time. EXIF is optional, with a separate choice that includes GPS. Export uses the current edits, including unsaved edits, and adds a suffix when the destination already exists. Cancelling leaves finished files in the destination.

Export uses the photo's applied BM3D strength on the full-resolution source before rendering the other edits. **Export noise reduction** can apply BM3D at 15% to photos without editor BM3D. The backend follows **Settings → Processing**. Vulkan runs block matching on the GPU. Both backends use RapidRAW's collaborative filter and detail recovery.

For diagnostics, `gradle run --args=--test-pattern` opens the synthetic GPU target. Set `RAPIDRAW_COMPOSE_TRACE=1` to log texture uploads and presented frames. Set `RAPIDRAW_VULKAN_DIAGNOSTICS=1` to trace the start and completion of GPU uploads, surface acquisition, draw submission, presentation, and histogram calls. The last started operation can help locate a stalled call.

### Copy an area from another photo

For a tripod series, open the photo you want to keep. You can already have cropped, straightened and adjusted it.

1. Choose **Healing brush → Copy from photo**. Click the second exposure in the filmstrip or use **Previous** and **Next**. The first photo remains the target. Use two CR3 files or two rendered photos (JPEG or PNG) of equal original dimensions.
2. Turn on **Show source** to inspect the other expression at the target's crop, rotation and zoom. Use the mouse wheel to zoom and the middle button to pan. The preview uses the target's profile, Match Camera fit, color settings and local masks. The second photo's own edits are ignored and stay intact.
3. Paint over the open eyes or face. You can paint on either view. After the stroke, the editor shows the result. Adjust **Move X (px)**, **Move Y (px)** and **Feather** to blend the edges. The available shift is up to 64 original pixels in each direction, less near an image edge. Alignment is manual.
4. Use **Show strokes** to revisit or remove an area, or **Ctrl+Z** to undo. Choose **Done** to return to regular editing.

The recipe stores the source filename and a rectangular crop of linear, half-precision pixels including a margin for alignment. Treat the sidecar and catalogue as containing photo data. Each stroke can add several megabytes. Keep strokes small because a sidecar can hold up to 32 MiB. No source path or second file is needed to reopen or export the result.

The copied area includes the target's early lens color correction and BM3D or NIND settings at the time of copying. If you change those preprocessing settings, repaint to update that area. Later crop, exposure, white balance, profile and mask edits apply to the composite.

An edit with copied pixels uses Compose recipe version 25. Older builds may be unable to open the affected catalogue folder. To go back, remove the copied strokes from all affected edits and virtual copies in this build and save. Other features can still require a newer recipe version.

### Match Camera

Open a CR3 and choose **RapidRAW Basic** or **RapidRAW AgX** in **Basic**. Enable **Match Camera** below the RAW profile menu to bring the developed sensor image closer to the camera's embedded JPEG. You can switch between Basic and AgX with the option enabled. Each uses its own fitted exposure and color correction. Basic also uses a fitted tone curve. The JPEG serves as a reference only. The result is an approximation and can differ from Canon's processing.

The option starts off for new photos. Choosing Canon Standard or Canon Neutral replaces the match. If no usable embedded preview is available, the editor shows the selected base profile and reports the missing preview. A saved match can still be switched off. When you copy the RAW profile to another CR3, the editor uses that photo's own preview.

Compose reads the `cameraMatch` and `toneMapper` selection from a RapidRAW `.rrdata` file when importing a matched CR3 without a Compose edit. It leaves the original file alone. A Compose sidecar with Match Camera enabled requires at least version 24 and a matched preset uses version 13. Older Compose builds cannot open these versions. One version 24 edit can prevent an older build from opening its entire catalogue folder.

Use a separate catalogue and copies of your photos when testing alongside an older build. Both builds normally use the same catalogue. On Windows, set `LOCALAPPDATA` to an empty test directory for this process. On Linux, use separate `XDG_CONFIG_HOME` and `XDG_CACHE_HOME` directories. Sidecars still live beside their photos. Before returning a shared folder to the older build, turn off Match Camera on all affected photos and virtual copies in the new build and save them again. Save matched presets separately.

### Lensfun profile corrections

For supported sensor RAWs, **Optics → Lens correction → Chromatic aberration** uses the bundled Lensfun data on linear camera RGB immediately after demosaicing. The shared renderer skips that correction once the source has been corrected. The preview develops the selected variant in the background when the switch changes and caches both versions separately. Export uses the same development path.

Enable **Distortion** or **Vignetting** to fine-tune its Lensfun correction. The amount slider is relative to the profile. **0%** uses the full profile, **−50%** uses half, **−100%** disables its effect, and **+100%** doubles it. Distortion also updates the automatic crop. Each checkbox retains its adjustment when switched off and back on.

The headless optics tool captures each stage at full resolution. Run it from the Compose directory with a distinct output path for each capture.

```sh
cargo run --locked --manifest-path native/Cargo.toml --features calibration --example calibration-optics -- INPUT.CR3 OUTPUT.tiff geometry ca
```

Use `developed off` for the oriented RAW developer output, `geometry off` for its unwarped GPU sample and `geometry ca` for the profile-only GPU sample. These captures are linear Rec.2020 float TIFFs for measurement. `export ca` produces the standard tagged sRGB RGB16 TIFF.

## Surface and lifecycle

The JVM owns the top-level window and places the native AWT viewport above a continuously painted Compose matte. A native panel clips a screen-sized Canvas to the current viewport rectangle, keeping the Vulkan surface stable as the panel or window changes size. JNA supplies the X11 window ID or the Win32 HWND to Rust. A dedicated render thread owns the wgpu surface, device, queue and presentation. Normal window close drops the Rust surface before AWT disposes of the canvas. A stalled driver call triggers a viewport message. Closing after such a stall uses a bounded wait before exiting the application.

The JVM scans folders and decodes bounded JPEG/PNG previews and thumbnails off the event thread. Rust develops RAW sensor data on a background CPU worker and uploads a half-float Rec.2020 texture when the image is selected. A requested camera reference stays resident alongside the current RAW texture. The split view draws both sources on the same Vulkan surface. Slider and view changes send parameters to Vulkan. Exports render in float32 before encoding tagged sRGB JPEG or 16-bit TIFF.

The viewport applies a monitor transform from the X11 root `_ICC_PROFILE` or from an ICC file selected through `RAPIDRAW_MONITOR_PROFILE`. Without one, the display path uses sRGB. The export path always uses the embedded sRGB profile. The initial display configuration supports SDR on X11.
