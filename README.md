# ReVideos

Android video editor project. Version 1.1 introduces the storyboard segmentation interface.

## Storyboard layout
- Compact top tool strip and central video preview with a right-side control rail.
- Storyboard controls directly below the preview, following the supplied reference layout.
- Five-column storyboard grid with zero inter-cell spacing or margins.
- `Lines Numbers` splits every imported video into an entered number of equal-duration pieces.
- `Time Lines` splits every imported video into pieces of an entered duration in seconds.
- Each storyboard tile shows a representative frame and its start/end time. Long-press tiles to select; tap to preview.
- Thumbnail extraction uses a fixed three-thread executor.
- Export mode selector exposes original-codec stream-copy and re-encode choices. Actual export processing is a subsequent implementation stage; selecting a mode does not yet render a file.

## Build
Run `gradle assembleDebug` with JDK 17 and a compatible Android SDK.


## Storyboard layout update (v1.2)
- The storyboard starts with 120 standard slots. When a split creates more than 120 real segments, additional slots are retained temporarily; after deletion/keep operations the grid returns to at least 120 slots.
- Storyboard column count is selectable from 1 through 15 using the existing storyboard control position. Default: 5.
- The Time Lines control opens the seconds-interval field; the interval field is shown only in that time-splitting dialog.
- The existing screen arrangement is retained; controls are not moved to a new layout.
- Export engine remains unfinished; export mode selection is not a completed rendering implementation.
