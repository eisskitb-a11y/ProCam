# ProCam

Rear camera, 60 fps, fully manual video recorder (Camera2). Requires Android 10+.

## Build the APK
**Option A – GitHub (no Android Studio needed):** create a repo, upload this folder, open the
Actions tab -> "Build APK" -> download the `ProCam-debug-apk` artifact, unzip, install `app-debug.apk`.

**Option B – Android Studio:** File > Open this folder, then Build > Build APK(s).

## Controls (all manual, all live while recording)
ISO, shutter (max 1/60 s so 60 fps holds), focus distance, white balance (Kelvin), torch.
Resolution is chosen before recording (lowest offered: 240 px on the short side) and only
sizes that support 60 fps on your phone are listed.
Videos are saved to Movies/ProCam.
