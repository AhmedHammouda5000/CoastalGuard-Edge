# CoastalGuard-Edge (team TIKI TAKA, GREENATHON 1.0)

Android app that runs our beach-litter segmentation models on the phone and measures them.
Based on [Little-Star888/yolo-tflite-android](https://github.com/Little-Star888/yolo-tflite-android) (Apache-2.0).

## What we added

- Our trained models are built in: `app/src/main/assets/segmentation/tflite/greenathon-*`. They appear in the app's model drop-down lists.
- A benchmark in the "image directory" mode (`app/src/main/java/com/little_star/benchmark/BenchmarkRecorder.kt`).

## Install

1. Open this folder in Android Studio and let it sync (the first sync downloads the build tools).
2. Plug in the phone (USB debugging on) and press Run.

## Measure a model

1. Copy a folder of about 100 test photos to the phone.
2. Unplug the phone (energy is only valid on battery). Close other apps.
3. In the app: Segmentation, pick the model, precision and accelerator in the drop-down lists.
4. Open the image directory mode and choose the photo folder.
5. When it finishes, a "Benchmark" card shows: time per image (mean, median, p95), FPS, peak memory, temperature, power and energy per image.
6. The same numbers are saved to `Download/CoastalGuard/coastalguard_<model>_<accelerator>_<time>.csv` on the phone.

Repeat for each model, precision (float32, int8) and accelerator (CPU, GPU). Send the CSV files back.

## How the numbers are taken

- Time per image: wall-clock around the app's detect call (pre-processing, model, post-processing). File decoding and drawing are excluded. The first 5 images are not counted.
- Memory: peak PSS of the app process, sampled every 10 images.
- Temperature: battery temperature reported by Android.
- Energy: battery current x voltage from the phone's own gauge, averaged over the run, minus the idle power measured for 2 s before the run. It is a software estimate, not an external power meter.
