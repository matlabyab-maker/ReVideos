# ReVideos 1.29

Current update:
- Auto Tag is stored only in MP4 metadata, not in the output filename. The same value is written to the standard Comment field and an XML metadata property named `com.revideos.autotag`.
- Each export tag is generated once and includes the source/video marker, date, a three-digit code, and optional custom text joined with underscores.
- Storyboard thumbnail generation uses exactly two concurrent workers and prioritizes visible slides; queued work is reprioritized as the user scrolls.
- Long-press range selection works without a preliminary tap. With no selection it selects from the first slide; otherwise it extends from the most recently selected group. Long-pressing a member of the latest group deselects that entire group.
- The yellow storyboard scrollbar handle remains visible and draggable.

Build configuration: Java 17, Kotlin JVM target 17, and GitHub Actions for all branches with manual dispatch.

Build and device verification are still required. This editing environment does not contain Gradle or the Android SDK and cannot download them, so no successful build is claimed.

## Earlier version notes

## Version 1.9 storyboard update
- Adds a dedicated always-visible yellow scrollbar and rounded draggable handle at the right edge of the storyboard.
- The handle tracks the actual scroll range and viewport; dragging it scrolls the storyboard and tapping the track jumps to the corresponding position.
- Storyboard thumbnails fill each equal-sized tile with center-crop, preserving image proportions without blank bands.
- Build and device verification remain required.


## Version 1.10 selection update
- Adds an explicit Group Select mode. Tap the control to enable/disable multi-slide selection; tap slides to add/remove them.
- Long-press Group Select to activate the existing two-tap range-selection behavior.
- Inverse Selected toggles every real slide visible under the current storyboard filter and leaves filtered-out selections unchanged.
- Select All, Inverse Selected and Unselect All exit active group/range modes.


## Version 1.11 player and storyboard update
- Adds a small pink FIRST badge to the first remaining slide of each source video.
- Makes slide number/time overlays compact and translucent, sized to their text.
- Moves compact playback controls below the video frame and removes the large overlay controller.
- Vertical swipe on the left half adjusts screen brightness; vertical swipe on the right half adjusts media volume; tap toggles playback.


## Version 1.12 player controls
- Left-half vertical swipe changes video-only brightness using an overlay; Android screen brightness is not changed.
- Right-half vertical swipe changes the active ExoPlayer volume; Android device/media volume is not changed.
- Swipe up increases and swipe down decreases the relevant player setting. Tap toggles playback.
- The pink FIRST badge and compact per-label overlays are retained.


## Version 1.13 source corrections
- Removed in-app Share and Open With controls while retaining external video intake.
- Made each storyboard Play glyph launch its source video at the segment start; tapping elsewhere on the tile retains selection behavior.
- Auto Tag metadata writing, subtitle muxing and true re-encode are still not implemented.
- Android build and device verification remain required.


## Version 1.15 storyboard sizing correction
- Storyboard tile height is now measured from the exact width assigned to each grid cell, using a consistent 0.68 height/width ratio.
- Supports dynamic column changes from 1 to 15 without relying on stale screen-width calculations.
- `CENTER_CROP` remains in place so thumbnail images fill their cells.
- Source change only; build and device verification are still required.


## Version 1.26 — requested corrections
- The First badge background remains pink; only the blinking "First" text is yellow.
- Long-pressing a selected storyboard slide now deselects only that slide, not the entire selected range or neighbouring selected slides.
- Tapping Auto tag opens its settings dialog. The dialog has separate fields for manually added text and text used in automatic mode, plus an enable checkbox. Both user-provided text values are included in the generated metadata tag when non-empty.


## Version 1.27 — export metadata and selection fixes
- Avoids reading the MP4Parser XmlBox.xml property during Auto Tag writing. The old XML box is replaced with a new, deterministic XML metadata box to avoid the null Reader crash observed during export.
- Long-press handling is attached directly to the thumbnail image as well as the tile, so the gesture reaches the selection handler when the image is the touch target.
- Long-pressing a selected slide continues to deselect only that slide, preserving other selected slides.
- Build and real-device export/selection tests remain required.


## Version 1.28 — first editing controls enabled
- Repeat A–B is functional: set playback points A and B, enable/disable looping, or clear the points. The loop is reset when playback switches to another source video.
- Cover Frame captures the current playback frame and saves it as a JPEG through Android's document picker.
- Undo/Redo now restores storyboard structure for split-by-time/count, midpoint split, delete, keep-selected, and moving selected pieces up/down. The history is limited to 50 steps and is reset when a newly imported storyboard is generated.
- Storyboard thumbnail workers increased from two to five.
- Other editing controls that require actual video rendering (text, effects, color/light, crop/resize/ratio, tracks, merge/join, and photo search) remain pending; they are not marked as implemented.
- Build and device verification are still required.


## Version 1.29 — storyboard tap selection
- Ordinary taps are now handled directly by the full-tile thumbnail ImageView, fixing taps that were consumed before reaching the parent tile.
- Tap toggles selection for that slide and retains the existing segment playback action.
- Long-press range selection and single-slide deselection on a selected tile remain supported.
- Gradle build and on-device touch testing are still required.
