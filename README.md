# UniCam

An Android camera app meant to replace the vendor apps that come with inexpensive USB cameras: thermal cameras,
borescopes, microscopes and the like. The goal is one app that handles all of them, with full manual control, recording
with any microphone, and measurement where the camera allows it.

Needs Android 16 (API 36) or later. Built for and used only on a Pixel 10 Pro Fold so far. Clips are saved to `DCIM/UniCam`.

| Camera | Status |
| --- | --- |
| The phone's own cameras | Works: manual controls, any microphone including Bluetooth |
| Raythink IX1 Go thermal (3474:1200) | Works: live overlay, temperature points. Recording and photos with it are untested |
| Standard USB video cameras (UVC), which includes many borescopes | Planned |
| Borescopes and others with their own protocols | Planned |

## Load it on the phone

1. On the phone: Settings > System > Developer options > Wireless debugging. Note the port.
2. `./load.sh connect <port>` builds, installs and opens the app. Later runs only need `./load.sh`.

`./load.sh pair <port>` pairs this Mac the first time, and `./load.sh log` follows the app's log.
The phone's hostname is `pixel-10-pro-fold`; set `PHONE=` to override it.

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

Picture and sound are both stamped with the monotonic clock. A Bluetooth mic still arrives late by an amount Android
does not report, which the per-mic sync setting corrects.

## Adding a camera

1. Write a `UsbCameraDriver` in `usb/` and add it to `UsbCameras.drivers`.
2. Add its USB ids to `res/xml/usb_devices.xml`, so that Android offers the app when it is plugged in. A test checks that
   the two lists match.

A camera that measures temperature implements `ThermalCamera`: sensor size, focal length in pixels, what a reading means
in °C, and its shutter if the app has to work it. Overlay, alignment, measuring and recording then adapt to it. Ordinary
video cameras need a second kind of `UsbCamera`, which does not exist yet.

## Thermal camera

This is about the IX1 Go, the only one supported so far.

The module sits in the USB-C port, about 13 cm from the rear camera, so how far the two pictures are apart depends on
distance. The app deals with that in two steps:

1. **Alignment** finds where the module sits and points. It runs by itself when a lens has none: look around slowly, and
   edges seen by both cameras are matched over several views. It is saved only if two halves of the views agree. Dragging
   the overlay by hand, or tapping hot objects, also works. Alignment is stored per USB camera and phone lens.
2. **Distance** comes from the phone's laser rangefinder, an 8×8 grid that shifts each part of the picture by its own
   distance. If the laser sees too little, one distance is used, from matching the two pictures or from the focus.

The laser is read through undocumented Pixel camera keys (`com.google.pixel.experimental2023.rangingDistance`), so it may
stop working with an update. It covers roughly the middle 40° and never reported more than 3 m in testing.

The module's field of view measured about 41°×32°, not the published 56°×42°. Temperatures have not been checked against
a reference.

- Video stabilization and HDR are off while the pictures are combined, since stabilization shifts one against the other.
- The module does not calibrate itself. The app runs its shutter 1, 10, 30, 60, 120 and 180 s after starting, then every
  2 minutes.
- Photos go to `DCIM/UniCam`, their temperatures to `Documents/UniCam` as CSV. Video keeps the picture and labels only.
- The phone's port is taken, so use wireless debugging to load the app.

The USB protocol was worked out by [ix1usb](https://github.com/js-lm/ix1usb); see `THIRD_PARTY_NOTICES`.

## Tests

`./gradlew testDebugUnitTest`. Two accuracy checks are skipped unless given data: `UNICAM_PAIRS` names a file of
visible/infrared pairs (320×180 bytes each, e.g. from [RoadScene](https://github.com/hanna-xu/RoadScene)), and
`UNICAM_REAL` a folder of views that debug builds save in the app's `files/align`.
