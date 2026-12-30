# ReVideos 1.5

This update keeps the existing editor/player baseline and adds or adjusts:
- A visible `Save / Export` entry point for exporting selected storyboard slides.
- Original-codec stream-copy export remains the available export mode; it does not re-encode.
- Explicit two-tap range selection: arm `Range Select`, tap the first slide, then tap the last slide.
- Normal storyboard slides are selected or unselected with a single quick tap; long-press is not required.
- Three thumbnail workers continue processing three balanced storyboard partitions concurrently.
- A wider/taller yellow scrollbar thumb better matches the supplied reference.
- The two compact control columns remain beside the player, including `Video Info`.

Important export limitations:
- Stream-copy export is limited to selected pieces from one source video and to formats supported by Android's MP4 muxer.
- Since the codec is not changed, cut starts may snap back to the preceding keyframe. Frame-accurate arbitrary cuts require re-encoding and are not provided by this path.
- The re-encode export mode is not implemented.

Build configuration: Java 17, Kotlin JVM target 17, and GitHub Actions for all branches with manual dispatch.

Build and on-device verification are still required; this environment does not have the Android SDK/Gradle distribution or network access to run the Android build.
