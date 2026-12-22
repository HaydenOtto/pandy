# Privacy

Pandy has no servers and collects nothing.

- **Your printer**: Pandy talks to it directly on your network. Its access code is stored on your phone only,
  encrypted with the Android Keystore.
- **Home Assistant** (if you add it): its address is stored on your phone, its token encrypted like the access code.
  Pandy only talks to the address you give.
- **Pandy Slicer** (if you set it up): runs on your own machine. Pandy sends it the model to slice and, so it can put the
  result on the printer, the printer's address, serial number and access code.
- **MakerWorld, Printables and Thingiverse** (the Models tab): web pages from those sites, each with its own privacy
  policy. A sign-in stays in the page's cookies on your phone; Pandy only reads the files you choose to print or download.
- **GitHub** (Android, for the slicer add-on): Pandy downloads the add-on from GitHub when you ask for it. Once it is
  installed, Studio asks GitHub for the latest version, usually once each time Pandy runs. GitHub sees your IP address,
  as with any download.
- No analytics, no ads, no crash reporting.
