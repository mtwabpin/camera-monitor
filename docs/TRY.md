# Trying drop 1 with the a6600
Drop 1 shows the camera's live picture on the phone and records it. It changes nothing on the camera. **So far it has only run with a simulated
camera in an emulator. USB on a real phone is what this try is for.**

## Before
1. Install `camera-monitor-drop-1.apk`. Android warns about an app from an unknown source; that is expected for a file like this.
2. First look without a cable: open the app and tap **Try without a camera**. A test picture with a running clock must appear.
   Settings has "End the simulation".
3. Camera: MENU, Network, Ctrl w/ Smartphone: **Off**. MENU, Setup, USB Connection: **PC Remote**. Charge the camera's battery.
4. Cable: USB-C on the phone's side, Micro-USB on the camera's side, and it must carry data (many charging cables don't). With a USB-A cable
   you need an OTG adapter on the phone's side. If the phone has a setting named OTG, switch it on.

## The try
1. Switch the camera on, plug it in. Android offers Camera Monitor and asks for access: **OK**. It may ask twice.
2. The picture should appear within a second or two. The numbers at the top left should be about: photo mode 1024×680 and 30/s, movie mode
   1024×576 and 15/s or 20/s. More isn't possible, the camera sets the pace.
3. Turn the phone. Turn the mode dial. Tap the picture to hide the buttons.
4. Record: the red button; allow the microphone. Clap once in front of the camera, record at least 20 seconds, stop, and play the file from the
   gallery (Movies/Camera Monitor). Clap heard before it is seen? Settings, Shift the sound, Later.
5. Record again and pull the cable while recording. The file must still be there and play. Plug in again: the picture must come back.
6. Go to the home screen and back. A recording ends when you leave the app; this is intended in drop 1.
7. Let the camera go to sleep, then wake it.

## Tell us
What you saw at each step, how large the delay feels, and the log: **Settings, Share the log** (works without the cable; send it to yourself).
It holds device names, answers of the camera and rates, but no pictures and no serial numbers.

If it doesn't work: the app's own message says what to do. The log helps most right after the failure.
