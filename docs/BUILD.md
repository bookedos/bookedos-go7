# Building BookedOS

BookedOS is assembled from a LineageOS 24 base image, our apps, our display engine and our resource overlays. The
build runs on macOS or Linux.

## Requirements

- JDK 21 (Android Studio's bundled JDK works) and the Android SDK build tools.
- Python 3.10 or newer.
- Docker, for the display engine (a static build in an Alpine container).
- About 40 GB free.

## Apps

Each app is a Gradle project under `apps/`:

```sh
cd apps/reader
./gradlew assembleRelease test
```

Shared UI code is in `libs/booked-ui`.

## Display engine

```sh
cd tools/epdbridge/cleanbuild
docker build -t bookedos-epd-builder -f ../builder.Dockerfile ..
docker run --rm -v "$PWD":/w -w /w bookedos-epd-builder gcc -O3 -Wall -static-pie -I/usr/include/libdrm -o epdbridge epdbridge.c -lpthread
sh test/run.sh
```

## Overlays

`tools/a17-overlay-build.sh <overlay>` builds one resource overlay from `overlays/`.

## The system image

`scripts/gsi/patch-aosp17.py` takes the LineageOS base image and the built parts, and writes the BookedOS system
image with a checklist of every step. Inputs it does not ship (the base image, the device's own firmware files) are
named by hash in the script and read from your machine; the build stops if one is missing or differs.

### Reader V2 on LineageOS

To replace the single BookedReader APK in the image, pass both
`--reader-v2 APK` and `--reader-v2-sha256 DIGEST`. The APK needs the existing
Reader signing identity. Without these flags the image uses the original APK.
See [Reader V2](../apps/reader-v2/README.md) for the independent test package,
upgrade checks and release inputs.

## Releases

`tools/release/bookedos_release.py` builds signed update bundles and update lists. See its `--help`.
