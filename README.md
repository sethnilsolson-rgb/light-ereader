# E-Reader for Light Phone III

A calm, distraction-free EPUB, TXT, and Markdown book reader built for the Light Phone III (`com.setholson.ereader`, v1.9.2) using the official Light SDK.

## What It Can Do
- **Read Your Own Books Offline** — Import and read `.epub`, `.txt`, and `.md` books with full chapter navigation (`Contents`), reading progress percentages, adjustable text sizes, bookmarks, and underlined inline notes.
- **30+ Free Public-Domain Classics Built In** — Browse and download curated classics (Marcus Aurelius, Jane Austen, Fyodor Dostoevsky, Mary Shelley, Victor Hugo, and more) directly inside the tool.
- **Press-and-Hold Offline Dictionary** — Press and hold any word on the page to look up its definition or jot down a reading note without losing your place.
- **Paged & Scroll Modes + Optional Brightness Wheel Controls** — Enable **Brightness Wheel Controls** in Settings to silently turn pages with the wheel in **Page mode** (single-click = next page, double-click = previous page) or glide smoothly by turning the wheel in **Scroll mode**.
- **Full-Screen Mode + 1-Tap Quick HUD** — Read edge-to-edge without clutter; tap once anywhere to peek at chapter progress, battery, page/scroll toggle, font size, wheel controls, and bookmarks without exiting full screen.
- **Easy Transfer via USB Dashboard or Wi-Fi** — Plug into your computer and drop books into the Light Dashboard (`tool-manager-provider`), upload books from any browser on the same Wi-Fi network, and export/restore your bookmarks and reading notes.

## Privacy & Permissions
- `android.permission.INTERNET` — Used only for optional local Wi-Fi book uploads and downloading free public-domain classics. Reading, notes, and dictionary lookup work 100% offline.

## Building & Testing
```bash
./gradlew -DlightSdk.toolOnly=true :tool:lightSdkValidateDependencies :tool:testDebugUnitTest :tool:lintRelease :tool:assembleRelease
```

## Support
If this tool is helpful to you, you can support ongoing development on [Ko-fi](https://ko-fi.com/seth205189).
