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
| `Ix1` | USB driver for the thermal camera (3474:1200): commands, frames, shutter calibration |
| `Thermal` | Thermal connection, measuring points, labels, where the overlay goes |
| `ThermalMath` | Two-camera geometry and alignment solver, emissivity, hot-spot finding, palettes |
| `AutoAlign` | Aligns the two cameras from ordinary scenes, and measures distance from the shift between them |
| `Overlay` | Laser distance grid, and mapping between the camera and thermal pictures |
| `Motion` | Tells when the phone is held still |
| `Compositor` | OpenGL: camera + thermal + labels to screen, encoder and photos |
| `Timeline` | Pauses, and keeping audio continuous through jitter, dropouts and mic changes |

Picture and sound are both stamped with the monotonic clock. A Bluetooth mic still arrives late by an amount Android
does not report, which the per-mic sync setting corrects.

## Thermal camera

The module sits in the USB-C port, about 13 cm from the rear camera, so how far the two pictures are apart depends on
distance. The app deals with that in two steps:

1. **Alignment** finds where the module sits and points. It runs by itself when a lens has none: look around slowly, and
   edges seen by both cameras are matched over several views. It is saved only if two halves of the views agree. Dragging
   the overlay by hand, or tapping hot objects, also works. Alignment is stored per phone lens.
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
