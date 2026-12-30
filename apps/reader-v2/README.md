# Reader V2

[Browse the screenshots](screenshots/README.md) · [Build BookedOS](../../docs/BUILD.md)

V2 is a standalone Gradle project for the existing Home reader slot. The production
APK keeps `com.bookedos.reader` and `com.bookedos.reader.ui.LibraryActivity`.
When the image builder selects V2, Home goes straight to the new library.
There is no in-app switch to the old shelf.

## Using the library

- **Recent** puts newly added and newly opened books first. Tap a tile or row to
  read. Its separate **About** button shows book information, synopsis, reviews
  and related books. The first import into an empty library skips **New**.
  Later additions show **New** until opened or for seven days. Progress and
  **Read** ribbons apply to both groups.
- Switch between **Covers** and **Table**. Choose columns, sort by a header or
  use the sort menu. Tap the page counter to jump.
- Search metadata with **Fields** or type a query such as `author:"Iris Bell"`.
  The library does not index page text. There is no in-book search control.
- **Categories** uses subjects when available. Set a folder default for missing
  subjects, override an individual book or return it to automatic assignment.
  Books without a category stay in the library. Choose **Add category** in About
  to assign one. Use **×** to clear the filter. **Select** supports batch changes
  and undo.
- **Settings → Library** controls cover tones, ribbons, online details and the
  default reader. KOReader gets a temporary read-only grant for a compatible
  local book. Each reader keeps its own position. Libby loans retain their
  own reading and progress handling.
- **Settings → Screen** controls periodic cleaning while reading. Ordinary library
  navigation does not ask for a whole-screen clean. The OS also makes independent
  decisions about when to refresh the e-ink panel.

### Reading history and ratings

A book stays **Read** when you reopen it. During a reread the current
percentage appears in Table and About. Book details shows the two saved
positions separately when available. To correct a mistake, use **Mark as
unread** in More actions or the reading menu. This keeps both positions.

In About, tap one of the five stars in **My rating** to set a private
score. **Clear** removes it. Choose **My rating** in the sort menu or
select it in Table → Columns. Unrated books sort last in either direction.
**Catalog rating** remains a separate field. Neither operation changes Recent.

Removing a rated or completed book retains its Read mark and rating locally
for exact-file reimport. To discard that history, open **Settings → Library
→ Removed book history → Clear**. Clearing app data erases this history too.

### Connect KOReader progress

1. In KOReader open a book from this library. Go to **Settings → Document →
   Book metadata location** and choose **koreader/docsettings**. The default
   book folder can be private to KOReader on Android.
2. Turn a page and return Home so KOReader saves the document's metadata.
3. In Reader choose **Settings → Library → KOReader progress → Connect**.
   Select the same **docsettings** folder and grant read access. Use
   **Disconnect** here to stop future checks.

Reader reads the saved percentage and completion flag when it returns to the
foreground. Updates depend on KOReader writing its metadata. A matching
save can take a moment. If a file is missing, ambiguous, malformed or larger
than 2 MiB, Reader keeps the last known value. For previously opened books,
reopen them in KOReader after changing metadata location if needed. No
reading history leaves the device. This integration does not synchronize
page locations, highlights or notes.

### Online details

Turn on **Settings → Library → Online book details** to fill gaps in new imports
and existing books. New installations start with this option off. Android waits
for a network connection and processes books in small batches, newest first.
You can leave Reader while it works. Turning the option off stops future lookups.

Reader checks [Apple Books](https://books.apple.com/) and
[Open Library](https://openlibrary.org/) over HTTPS using ISBN first, then
title and author if needed. Books without either identifier stay local. The
background job skips Libby loans. No book files, notes or reading history are sent.

When available, matching records supply categories, a synopsis, cover, missing
author, publication date and catalog rating. Reviews are cached for About.
Your categories, personal ratings and embedded details take precedence. A catalog
cover can stand in for a text-only first page. The original file stays intact.
Catalog descriptions retain basic formatting offline. If a match is missing,
check the title and author under **Rename**.

## Build and test

Use the SDK and JDK from the build guide. From this directory run

```sh
./gradlew clean :app:assembleDebug :app:assembleRelease test
```

To try V2 independently, build a separate package with its own empty library.
Set ANDROID_SERIAL to the intended test target before running adb.

```sh
./gradlew -PidSuffix=.v2test -Pdebuggable=true :app:assembleDebug
adb -s "${ANDROID_SERIAL:?select a test device}" install -r app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" shell am start -n com.bookedos.reader.v2test/com.bookedos.reader.ui.LibraryActivity
```

The separate app is called Reader V2 Test. It leaves the stock package and Home
shortcut alone. To test **migration**, use a disposable emulator. Install the
original Reader debug APK, import a book, advance a few pages and bookmark it.
Build V2 without the suffix using the same debug key and use `adb install -r`
on that emulator. Verify the book, bookmark, reading position and settings.
A mismatched signing key cannot upgrade an installed Reader. Keep the original
installation and its data intact if Android rejects the upgrade.

## Source layout

V2 owns the library, its metadata and the Reader entry points that change.
Gradle copies unchanged Kotlin sources from the sibling Reader project into
the build directory, excluding paths implemented here. It shares resources,
assets, the version catalog and Gradle wrapper. Updating a file present in
both projects requires checking the V2 copy separately. The V2 tests include
selected shared engine and database tests. The old project remains buildable
and supplies shared code to other apps.

## System image

For a release, a maintainer signs `app/build/outputs/apk/release/app-release-unsigned.apk`
with the existing Reader signing identity. Pass both options to the normal
LineageOS image build, using the SHA-256 of the final signed file.

```text
--reader-v2 /path/to/signed/BookedReader.apk --reader-v2-sha256 <64 hex digits>
```

The builder checks the digest, signing certificate against the pinned original
APK, package, version, debug flag and launcher activity. It writes one APK at
`/system/product/app/BookedReader/BookedReader.apk`. Omitting both options
preserves the previous image recipe. The original pinned input is still required
for verification. Run the guard tests from the repository root with
`python3 -m unittest discover -s scripts/gsi -p 'test_reader_v2.py'`.
