# ReVideos

Independent Android video editor project.

## Storyboard update
- Five-column storyboard grid with zero item margins and zero grid padding.
- Frame tiles fit edge-to-edge with no intentional gaps between rows or columns.
- Video preview thumbnails are extracted asynchronously.
- Exactly three worker threads are used for concurrent storyboard frame extraction.
- Thumbnail caching is memory-bounded; decoded frames are scaled down before caching.
- Existing import, playback, selection, and delete behavior is retained.

## Build
Open this folder in Android Studio with JDK 17, or run:
`gradle assembleDebug`

GitHub Actions builds all branches and supports manual runs.

Note: video editing/export buttons that were placeholders remain unimplemented.
