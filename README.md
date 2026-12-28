# UniCam

One Android camera app for cheap USB cameras, so you don't need the app that came in the box.

Plug in a thermal camera and its picture is laid over your phone's own video, with live temperatures. Without one,
UniCam is a photo and video camera with manual controls that works with any microphone, including Bluetooth.

## Supported cameras

| Camera | Status |
| --- | --- |
| Raythink IX1 Go (thermal) | Works |
| Standard USB cameras (UVC), including many borescopes and microscopes | Planned |
| Borescopes with their own protocols | Planned |

## What it does

- **Thermal overlay** that lines itself up with the phone's camera and adjusts for distance
- **Temperatures** at the hottest and coldest spots and anywhere you tap, in °C or °F
- **Photos and video** with the overlay and temperatures in the picture. Photos can also save every pixel's temperature as CSV
- **Any microphone**, with live levels and a clipping warning
- **Manual control** of exposure, focus, color and zoom
- **Laser depth map** on the screen, from the phone's own rangefinder (Pixel phones that report it)

## Install

Download the APK from the [latest release](https://github.com/fughilli/unicam/releases/latest) and open it on your phone.
[Obtainium](https://github.com/ImranR98/Obtainium) can keep it up to date.

You need Android 16 or later. UniCam has only been tried on a Pixel 10 Pro Fold.

## Using a thermal camera

1. Plug it in and allow USB access.
2. Look around slowly, pausing on things 1 to 3 m away, until the app says it has lined up. It remembers this.
3. Tap to measure a spot, and tap it again to remove it. Drag to move it. Long-press to focus.

Photos and video are saved in `DCIM/UniCam`, temperature files in `Documents/UniCam`.

## Good to know

- Temperatures have not been checked against a reference. Don't rely on them for anything that matters.
- Shiny surfaces read wrong unless you set their emissivity.
- The click every couple of minutes is the IX1 Go recalibrating.
- Distance comes from the Pixel's laser rangefinder. If it isn't available, UniCam estimates distance from the camera's
  focus and by comparing the two pictures.

## Thanks

The IX1 Go's USB protocol was worked out by [ix1usb](https://github.com/js-lm/ix1usb).

UniCam was written with the help of AI (Claude). It is free to use and change under the [MIT license](LICENSE).

Want to add a camera? See [CONTRIBUTING.md](CONTRIBUTING.md).
