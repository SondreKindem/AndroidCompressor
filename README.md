# Compressor

An Android app that shrinks photos and videos in bulk, and finds duplicates. Everything runs on the phone.

<img src="docs/compare.png" width="300" alt="Comparing two images of a duplicate group, with the areas that differ outlined in red">

## Features

### Images

- Converts JPEG, PNG, WebP, HEIC, AVIF and BMP to **WebP** or **JPEG XL**, lossy or lossless.
- Can repack JPEGs as JPEG XL without loss, so the original file can be restored bit for bit.
- Keeps the date taken, location and camera details, unless you turn that off.
- Skips HDR and motion photos by default, because converting them drops the HDR layer or the video.
- Shows samples with your settings, to compare with the originals before you start.

### Videos

- Encodes to **HEVC** or **AV1**, with the phone's encoder chip or in software with SVT-AV1.
- You choose a quality, not a bitrate. The app encodes short samples, measures them with
  [VMAF](https://github.com/Netflix/vmaf), and picks the smallest encode that reaches your target.
- Tests the settings on one video first, with frames to compare.

### Duplicates

- Finds images that look the same, even after compression, resizing or renaming. Finds videos by content or by name.
- Warns when images in a group differ in small details, and treats those as separate versions.
- Compares any two images of a group with a slider, a toggle or side by side, and outlines the areas that differ.
- Ticks the largest, oldest or newest copies for you. Nothing is deleted until you confirm.

## What happens to your files

By default the originals stay, and compressed copies go to `Pictures/Compressed` or `Movies/Compressed`.

With **Replace originals** on, an original is deleted only after its replacement has been checked and moved into place.
Files that would not shrink enough are skipped. The limit is 10% for images and 20% for videos, and you can change both.

## Requirements

- Android 11 (API 30) or newer.
- A 64-bit device for videos. Images also work on 32-bit ARM.
- The "All files access" permission, to read the folders you choose and write the results.

## Building

You need JDK 17 or newer and the Android SDK with platform 37.1, NDK `27.2.12479018` and CMake `4.1.2`. The first build
downloads the sources of SVT-AV1 and VMAF and compiles them, so it takes longer.

```sh
./gradlew assembleRelease
```

The APK ends up in `app/build/outputs/apk/release/`. It is signed with your debug key, which is fine for installing it
yourself. Set up a real key in `app/build.gradle.kts` before publishing.

### Tests

```sh
./gradlew testDebugUnitTest          # on the computer
./gradlew connectedDebugAndroidTest  # on a connected device or emulator
```

The device tests need "All files access" for the app. They create and delete their own files in shared storage.

## Built with

Kotlin, Jetpack Compose, Room and Media3, with [jxl-coder](https://github.com/awxkee/jxl-coder) for JPEG XL,
[SVT-AV1](https://gitlab.com/AOMediaCodec/SVT-AV1) for AV1 and [VMAF](https://github.com/Netflix/vmaf) for video quality.
