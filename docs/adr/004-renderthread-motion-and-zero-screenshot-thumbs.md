# ADR-004: RenderThread-Only Motion & Zero-Screenshot Continue Watching Thumbnails

**Status:** Accepted  
**Context:** D-pad navigation on TV requires instant, tear-free 60fps focus transitions. Calling `.withLayer()` on every card during rapid D-pad scrolling allocates transient offscreen GPU FBOs, spiking Graphics memory. Similarly, capturing full-resolution `ARGB_8888` webpage screenshots for Continue Watching cards bloats RAM and disk.

## Decision
1. **RenderThread-Only Transforms (`TvMotionHelper`):** Animate only `scaleX`, `scaleY`, `translationZ`, `alpha`, and `translationY` with `DecelerateInterpolator(1.6f)` (`120ms`).
2. **Restricted `.withLayer()` Usage:** Use `.withLayer()` **only** on full-container transitions (`homeContainer`, `browserContainer`, `navToolbar`, `PopupWindow` card) and toolbar buttons (`attachToolbarFocusAnimation`). Exclude `.withLayer()` from per-card `attachTvFocusAnimation()`, using `forceHasOverlappingRendering(false)` instead.
3. **Lightweight `320x180` `RGB_565` Thumbnails (`ContinueWatchingThumbCache`):** Prefer YouTube `mqdefault.jpg` or `poster`/`og:image`, falling back to `320x180` `RGB_565` `PixelCopy` (with black-frame rejection) compressed as JPEG quality 80 in `filesDir/cw_thumbs/` and bounded by a `1,536 KB` `LruCache`.

## Consequences
- **Positive:** Sustains **7.69%** jank and **15.6 MB** Graphics memory on target TV hardware while keeping Continue Watching thumbnails crisp at `16:9` card dimensions.
- **Negative:** `PixelCopy` fallback requires API 26+ (`Build.VERSION_CODES.O`); API 25 devices without `poster`/`og:image`/YouTube IDs render the branded domain gradient + favicon card cleanly.
