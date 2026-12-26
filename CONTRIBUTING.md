# Working on UniCam

## Building

You need the Android SDK and Java 21. Turn on **Developer options > Wireless debugging** on the phone, then:

1. Pair once with `PHONE=<phone's IP address> ./load.sh pair <pairing port>`.
2. Run `PHONE=<phone's IP address> ./load.sh connect <port>` to build, install and open a debug version. It sits beside
   the released app.

## Releasing

Raise `versionCode` and `versionName` in `app/build.gradle.kts`, describe the changes in
`fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`, and push a tag like `v1.1`.

## Adding a camera

1. Write a `UsbCameraDriver` in `usb/` and add it to `UsbCameras.drivers`.
2. Add its USB ids to `res/xml/usb_devices.xml`, so that Android offers the app when it is plugged in. A test checks that
   the two lists match.

A camera that measures temperature implements `ThermalCamera`: sensor size, focal length in pixels, what a reading means
in °C, and its shutter if the app has to work it. Overlay, alignment, measuring and recording then adapt to it. Ordinary
video cameras need a second kind of `UsbCamera`, which does not exist yet.

## How it fits together

| File | Job |
| --- | --- |
| `AudioEngine` | Lists mics, opens the Bluetooth link, captures 48 kHz stereo, checks which mic Android really used |
| `CameraEngine` | Camera2 device, session and recording state |
| `Tuning` | Turns settings into ISP controls on the capture request |
| `Lens` | What each camera and physical lens supports |
| `ClipRecorder` | Video and AAC encoders, MP4 file |
| `usb/UsbCamera` | What a camera driver has to provide, and the list of drivers |
| `usb/UsbCameraLink` | Finds a supported camera, asks for permission, runs and restarts the connection |
| `usb/Ix1` | Driver for the Raythink IX1 Go: commands, frames, shutter |
| `thermal/Thermal` | Turns a thermal camera's frames into the picture, measuring points, and where the overlay goes |
| `thermal/ThermalHud` | Temperature labels and the colour scale |
| `thermal/Distance` | How far the scene is, from the laser, the focus and the two pictures |
| `thermal/ThermalMath` | Two-camera geometry and alignment solver, emissivity, hot-spot finding, palettes |
| `thermal/AutoAlign` | Aligns the two cameras from ordinary scenes, and measures distance from the shift between them |
| `thermal/Overlay` | Laser distance grid, and mapping between the camera and thermal pictures |
| `Motion` | Tells when the phone is held still |
| `Compositor` | OpenGL: camera + thermal + labels to screen, encoder and photos |
| `Timeline` | Pauses, and keeping audio continuous through jitter, dropouts and mic changes |

## Tests

`./gradlew testDebugUnitTest`. Two accuracy checks are skipped unless given data: `UNICAM_PAIRS` names a file of
visible/infrared pairs (320×180 bytes each, e.g. from [RoadScene](https://github.com/hanna-xu/RoadScene)), and
`UNICAM_REAL` a folder of views that debug builds save in the app's `files/align`.
