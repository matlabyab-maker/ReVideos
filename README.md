# ReVideos 1.4

This version continues the fixed reference layout and adds:
- Three equal storyboard work ranges processed concurrently by the three thumbnail workers.
- A compact yellow vertical scrollbar thumb on supported Android versions.
- Two compact control columns to the left of the player, including a working Video Info dialog.
- Existing storyboard selection and original-codec export paths are retained.

Build: Java 17 and Kotlin JVM target 17. GitHub Actions builds all branches and supports manual dispatch.

Note: verify on-device with representative videos. Stream-copy cut boundaries remain constrained by source keyframes; the re-encode export path is not implemented.
