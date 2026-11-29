# Architecture

> **Note for agents:** Keep this document up to date at the end of every round of changes.

## Overview

Multi-page live wallpaper Android application built with Kotlin, Jetpack Compose (Material 3), and a native NDK Vulkan (`libpaperpages_vk.so`) + OpenGL ES 2.0 fallback wallpaper service (`MultiPageWallpaperService`). Users manage per-page artwork, framing (`CropFillMode`, pan, zoom, parallax), blur/glass backdrops, darkening triggers, page transitions, launcher calibration, and diagnostic overlays.

## Directory & Module Structure

```text
.
├── AGENTS.md                       # Engineering guidelines and file-length rules
├── ARCHITECTURE.md                 # System architecture and module map (this file)
├── app/src/main/cpp/               # Native NDK Vulkan renderer (libpaperpages_vk.so, CMake + glslc SPIR-V)
│   ├── CMakeLists.txt              # Compiles GLSL 450 shaders to C SPIR-V headers, links libvulkan with 16 KB ELF alignment
│   ├── vk_engine.h / vk_context.cpp / vk_swapchain.cpp / vk_renderer_jni.cpp
│   └── shaders/                    # wallpaper.vert|frag, motion_blur.vert|frag
└── app/src/main/java/com/example/
    ├── MainActivity.kt             # Edge-to-edge host activity, 4-tab scaffold, editor/picker modal routing
    ├── data/
    │   ├── model/                  # WallpaperModels (PageItem, OriginalMedia, CalibrationConfig, DarkenConfig)
    │   ├── migration/              # PresetDataMigration
    │   └── repository/             # WallpaperRepository (JSON/file persistence, rendered page generation),
    │                               # BundledSampleSeeder (fresh-launch extraction of bundled sample drawables)
    ├── ui/
    │   ├── WallpaperViewModel.kt   # StateFlow orchestration for pages, presets, darken, calibration, effects
    │   ├── screens/                # StudioScreen, CropScreen (MediaEditorScreen), EffectsScreen,
    │   │                           # MediaLibraryScreen, MediaPickerScreen, CalibrationScreen,
    │   │                           # BackupScreen, FlagsScreen, SettingsScreen, AppIconLibraryScreen
    │   ├── components/             # SettingDashboardCard
    │   └── theme/                  # Material 3 color scheme, typography, theme
    ├── service/                    # MultiPageWallpaperService, WallpaperColorHelper
    ├── render/                     # WallpaperRenderBackend, WallpaperRenderCoordinator,
    │                               # FramePacing, VulkanWallpaperRenderer, VulkanNativeBridge,
    │                               # WallpaperSceneComposer, GpuWallpaperRenderer,
    │                               # EntryLifecycleGuard, EntryTransitionController,
    │                               # EdgeOverScrollController, DarkenTransitionController,
    │                               # HorizontalMotionBlur, OffsetEasing, SwipeDirectionLock
    ├── transition/                 # PageTransitions
    ├── darken/                     # ExtraDimDetector
    ├── power/                      # BatterySaverMonitor
    ├── diagnostics/                # WallpaperDiagnosticsRecorder (frame + entry lifecycle trace), WallpaperSignalTracker (timestamped visibility/surface/entry events), WallpaperSignalOverlayWindow
    └── util/                       # ImageProcessingUtils, ParallaxBounds
```

## Core Components

- **Host & Navigation (`MainActivity.kt`, `WallpaperViewModel.kt`)**: Hosts `MainAppScaffold` with four tabs (`Studio`, `Behavior`, `Media`, `Settings`) and overlays `MediaEditorScreen`, `MediaPickerScreen`, and `AdvancedFlagsScreen` above the scaffold.
- **Build Metadata (`SettingsScreen.kt`)**: Displays the CI-generated Android `BuildConfig.VERSION_NAME` and `BuildConfig.VERSION_CODE`, keeping the in-app version label synchronized with the installed APK. CI uses the workflow-wide GitHub Actions run number for both Android `versionCode` and the third component of `versionName` (`APP_VERSION_BASE.<run_number>`), so numbering progresses globally across branches and run types.
- **Page Framing Editor (`ui/screens/CropScreen.kt`)**: Provides `MediaEditorScreen` with a unified split-resizable preview supporting both Single Page (rounded 9:19.5 viewport) and Full Image (source image with cyan static frame and amber parallax reach overlay) modes, plus controls for fill mode (`CROP`, `BLUR`, `GLASS`), optical/material blur styles, muted tinted-glass color, and repeating glass textures with independent size, strength, masked blur and tint controls, zoom (`1.0x..3.0x`), parallax travel, symmetric parallax reach toggle, position presets, and darkening preview.
- **Persistence, Sample Seeding & Image Pipeline (`data/repository/WallpaperRepository.kt`, `data/repository/BundledSampleSeeder.kt`, `util/ImageProcessingUtils.kt`, `util/ParallaxBounds.kt`)**: Stores original media, page configurations, presets, and editor defaults; on first initialization, seeds bundled sample images, computes shared parallax reach bounds, renders higher-detail pre-blurred backgrounds with material reflections, crisp repeat-pattern overlays, and independently masked blur/tint treatments, and produces cropped/darkened bitmaps for wallpaper service consumption.
- **Live Wallpaper Engine & Tiered GPU Pipeline (`service/MultiPageWallpaperService.kt`, `render/`)**: Orchestrates multi-page offsets, page transitions, overscroll scaling, motion blur, darken transitions, entry transitions, and adaptive `WallpaperColors` hints. Entry diagnostics record trigger decisions, deferrals, interruptions, completion/reset reasons, and surface lifecycle callbacks; each captured frame includes the entry progress, black-fade alpha, scale, blur mix, and surface readiness passed to the renderer. `WallpaperRenderCoordinator` drives `VulkanWallpaperRenderer` (`libpaperpages_vk.so` + `WallpaperSceneComposer`) as the primary GPU backend and falls back automatically to retained-context `GpuWallpaperRenderer` (OpenGL ES 2.0) or CPU `Canvas` if Vulkan initialization fails.

## Data & Control Flow

1. On first initialization, `BundledSampleSeeder` materializes three bundled sample images into `originals/` and `WallpaperRepository` assigns them as the default pages (tall on Page 1, wide on Home Page 2, square on Page 3); users can also import images into `MediaLibraryScreen` and assign them to any page via `MediaPickerScreen` or `StudioScreen`.
2. Editing a page opens `MediaEditorScreen`, which maintains draft `panX` (`-1..1`), `panY` (`-1..1`), `zoom` (`1..3`), `cropFillMode`, blur/tint, `parallaxAmount`, `symmetricParallax`, and `previewMode` state.
3. Saving emits an updated `PageItem` to `WallpaperViewModel.updatePageSettings`, which persists via `WallpaperRepository` and triggers `MultiPageWallpaperService` reload.

## Key Design Decisions

- **Unified Preview Gesture Isolation & Compact Split Divider (`CropScreen.kt`)**: Both Single Page and Full Image preview panes use `detectTransformGestures` keyed on `(media.id, page.pageIndex)` with `rememberUpdatedState` for dynamic parameters (`displayBitmap`, `cropFillMode`, viewport dimensions) so multi-touch pinch-to-zoom never cancels mid-gesture when `zoom` updates. Mode switching (`crop_preview_mode_badge`, right) and the Full Image bounds legend (`crop_parallax_legend_pill`, left, shown in Full Image mode only) sit inside an edge-to-edge `36.dp` rectangular divider bar (`surfaceVariant` at 45% alpha with `1.dp` `outlineVariant` top and bottom borders) flanking a shortened centered horizontal divider line and drag pill, keeping the preview canvas unobstructed and maintaining horizontal clearance from screen edges and pills. Vertical split-resizing is isolated exclusively to a `48.dp`-tall center touch zone (`crop_split_drag_handle`) over the drag pill to prevent accidental resizing.
- **1:1 Direct Frame Tracking & Layered Overlays in Full-Image Preview (`calculateFullImagePreviewPan`)**: In Full Image mode, drag deltas are inverse-projected from fitted canvas pixels into source coordinates and normalized by the active pan slack (`maxPanX`/`maxPanY` in `CROP` mode, `maxOverflowX`/`maxOverflowY` scaled by `imageFitScale` in `BLUR`/`GLASS` mode) so the cyan static crop frame and amber parallax reach bounds follow the user's finger 1:1. The preview `Canvas` paints the `1.dp` gray container outline after the bitmap and underneath the unclipped `2.dp` amber reach and cyan static strokes (with cyan on top) so edge-aligned reach lines remain visibly anchored over the border.
- **Shared Half-Slack Parallax Reach (`util/ParallaxBounds.kt`)**: Both the editor preview and `WallpaperRepository` compute target per-side parallax travel from half of the total horizontal slack (`totalHorizontalSlack * 0.5f * parallaxAmount`), so panning the static frame leaves both left and right reach unchanged until a side meets an image border. By default each side clamps independently (`min(targetPerSide, availableSide)`); enabling `symmetricParallax` on a page locks both sides to `min(targetPerSide, availableLeft, availableRight)`.
- **Persistent GPU Resources & Non-Blocking Entry Lifecycle (`render/VulkanWallpaperRenderer.kt`, `render/GpuWallpaperRenderer.kt`, `render/EntryLifecycleGuard.kt`)**: Both GPU backends isolate swapchain/EGL surface destruction (`unbindSurface` / `detachWindowSurface`) from device/context and uploaded texture lifetimes so transient `onSurfaceDestroyed` events never wipe compiled shaders/pipelines or cached page textures. `EntryLifecycleGuard` coordinates surface-ready deferral, screen-on recency checks, and late `ACTION_USER_PRESENT` suppression after unlocked home interactions, while `MultiPageWallpaperService` steps `EntryTransitionController` immediately across VSync intervals without a frame-0 black hold.
- **Entry Lifecycle Diagnostics (`diagnostics/WallpaperSignalTracker.kt`, `WallpaperSignalOverlayWindow.kt`, `WallpaperDiagnosticsRecorder.kt`)**: The floating overlay shows current surface readiness and dimensions, entry state/progress, black-fade alpha, zoom scale, blur mix, guard pending flags, and timestamped visibility/surface/entry events. Exported frame traces store the same entry render parameters alongside frame submission and native presentation timings.
- **Completion-Paced Animation & Render Backpressure (`render/FramePacing.kt`, `service/MultiPageWallpaperService.kt`)**: The service allows only one frame request in flight per engine, using frame IDs so late callbacks from a cancelled or superseded surface cannot release a newer frame. Redraw requests arriving during rendering are coalesced into one deferred redraw, while Choreographer animation advancement pauses until the in-flight frame completes. Offset easing uses a fixed 25 ms exponential time constant based on elapsed monotonic time, keeping the response consistent across display refresh rates.
