# OpenSAAB OG 9-3 USB preview

Private Android ARM64 test. This standalone app installs alongside OpenSAAB.
It lists USB descriptors locally, without opening a USB connection. It cannot
read firmware, send K-Line or CAN commands, read a VIN or diagnose a vehicle.
It includes the same video recorder, player and Share video control as the
Android source for the next full build. No native workers or network permission.

1. Leave the car disconnected. Optionally connect just the Chipsoft to your phone by USB.
2. Choose Start recording and Start video. Wait for the timer and tap Check USB.
   A matching USB ID is a candidate only. No device is also a useful result.
3. Stop video. Open Saved videos, play the clip and check for personal details.
   Select Share video and Choose app. Use a private recipient. Cancel to keep it local.
4. Optionally use Report issue to share the separately reviewed text summary.
   After a crash, reopen the app first. The report can include the last uncaught
   Java exception class and stage. A crash can prevent the clip from being saved.

The last three silent clips (up to five minutes each) stay in this app's private
storage. Removing this preview removes its local data. Other apps retain copies
you shared with them. No log, report or video is uploaded automatically.

Build with JDK 21, Android SDK 36 / build tools 36.0.0 and Python 3. Set OG_KEYSTORE
and OG_PASSWORD to your own signing key path and password. Run
python3 scripts/android/build-ogusb.py /new/output/path from clean source.
