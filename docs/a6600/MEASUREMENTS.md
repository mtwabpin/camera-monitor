# a6600 live picture over USB, measured 28 Dec 2026
- Camera settings: Ctrl w/ Smartphone off, USB Connection = PC Remote, mode dial Movie (exposure program 0x8050, Movie P), shutter 1/30.
- USB id in this mode 054c:0d10 (switched off and charging: 054c:0994 "USB Charger"). USB 2.0, 480 Mbit.
- Start: OpenSession, 0x9201(1), 0x9201(2), 0x9202(0xc8), 0x9201(3); first picture 0.03 s later.
- Picture: GetObject 0xffffc002. Bytes 0-3 offset of the JPEG, 4-7 its size (see header.bin below). 1024x576, about 28 KB when trimmed to the JPEG's end, 4:2:2.
- Rate: 15.0 different pictures/s, very even (median 67 ms, longest 73 ms), one answer takes 4.2 ms; asking too early gives 0x200f.
  gphoto2 2.5.32 reaches the same 15. So the camera sets the pace, not USB.
- No LiveViewImageQuality property (d26a) on this camera.
- Not measured yet: photo mode, while recording, on the phone.
- Build: gcc lv.c with libusb-1.0; run `./lv SECONDS`. It only reads.
- While recording to the card (Movie P): still 15.0/s, longest gap 81 ms; property d21d (Movie Recording State) = 1; recording isn't disturbed.
- Photo mode M: 1024x680 (3:2), **30.0/s**, median 33 ms, longest 51 ms. Aperture, shutter and ISO are writable there (in Movie P aperture and shutter are read-only).
- Open: does the movie File Format (4K or HD) decide the 15/s?
- The 15/s in movie mode were measured with File Format XAVC S HD, Record Setting 30p 50M (user), so 4K isn't the cause. Next guess: live picture = half the recording rate (30p -> 15, 60p -> 30).
- Movie mode, XAVC S HD 60p 50M: 1024x576, **20.0/s** (four runs, pauses 0.2 to 5 ms, same result; laptop was busy with two emulators). So the "half" guess is wrong; the rate depends on the record setting.

| Mode | Size | Pictures/s |
|---|---|---|
| Photo M | 1024x680 | 30 |
| Movie HD 60p 50M | 1024x576 | 20 |
| Movie HD 120p 60M | 1024x576 | 20 |
| Movie HD 30p (50M and 16M) | 1024x576 | 15 (50M also while recording to the card) |

Not measured: 24p, 4K, recording to the card at 60p, other photo modes, the phone.

## Files here
- `extinfo.bin`: data of 0x9202(0xc8), 136 bytes.
- `props.bin`: data of 0x9209 (all properties), 1604 bytes, mode dial on Auto.
- `header.bin`: the 1012 bytes before the JPEG in one live picture (Auto mode). It names a size of 152,064 bytes = 297 x 512. That is
  probably a block of fixed size with the JPEG at its start and filling behind it, not the size of the JPEG: in Movie mode the trimmed JPEGs had 18 to
  31 KB, while the transfer time fits about 150 KB. Not proven, and what the filling holds is unknown; the app writes it into its log.
- `properties-movie-mode.txt`: the same properties, decoded by gphoto2, in Movie mode.
- `../../tools/lv.c`: the reader used for the numbers (libusb, Linux). It shows the whole start sequence.

## Photos: what is known and what is guessed
Known from the owner's camera: it hung with a progress bar after a photo ("Writing To Memory Card, Unable to update") while the app of drop 1 was
connected, which didn't fetch photos. d222 (Still Img. Save Dest.) offers 1 (PC Only) and 17 (PC+Camera) and nothing else.

Reported by the owner on 28 Dec 2026: with version 0.1.1, which fetches photos, the problem is solved. So the way described below (wait for d215, then
0x1008 and 0x1009 on 0xffffc001) works on the a6600 at least for a simple photo. That is concluded from the report; there is no log yet, so the
values of d215, the times and the rates are unknown, and so are the file format and the setting of d222 that were used.

From comments in libgphoto2 and AlphaWire about Sony cameras in general; **the details aren't checked on the a6600**:
- d215 counts the waiting files, and its highest bit says that they can be fetched with 0x1008 and 0x1009 on handle 0xffffc001. Doing that earlier
  can crash the camera or make the number go below zero. So the app only believes 0x8001 to 0x83e8.
- Reading the photo frees the camera's memory; there is no delete. d215 is only reliable when all properties are read (0x9209).
- Pulling the cable empties that memory, switching the camera off doesn't.

Pure guesses, still open after the owner's report:
- Whether d215 counts files or photos with RAW+JPEG. The app works with both.
- Whether d215 can show the old number for a moment after a photo was fetched. The app waits a quarter of a second and looks
  again when the number didn't change.
- What the live picture answers during a long exposure or while the camera saves. The app is patient for 3 s, or for 40 s once d215 says that a photo
  is coming.
- Whether the camera hangs with a photo that is taken after CloseSession while the cable stays in, and whether a new session gets that photo.
- What the camera answers while it is busy. The app tries four times within about ten seconds, tells the owner how to free the camera, and then tries
  every 30 s, ten times at most.
- Whether file names are always there and different.
- Whether a burst can fill the camera's memory faster than the phone empties it; the camera should then slow down by itself.
- How much reading all properties three times a second slows the live picture. The log says how long each reading takes.
