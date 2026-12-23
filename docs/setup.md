# Setting up Pandy

## Direct mode (the default)

Pandy connects to the printer itself, on your local network.

### On the printer

| Printer | Where |
|---|---|
| H3C (Android) | Enable **LAN Only Mode**, **Developer Mode** and **LAN Only Liveview** for the camera. Note the **Access Code**. |
| X1, X1E, H2C, H2D, H2D Pro, H2S, P2S, X2D | Settings › Network: **LAN Only Mode** on, **Developer Mode** on, note the **Access Code** |
| P1P, P1S, A1, A1 mini, A2L | Settings › WLAN: **LAN Only Mode** on, **Developer Mode** on, note the **Access Code** |

On the H3C, open **Filament** to see the nine AMS 3H slots in their physical positions.
Tap a spool for details. The PrintTools list shows each tool's input, nozzle and temperature.
An **Ext** label in the PrintTools list means that the tool is routed to an external input even if the rack holds a spool.
Storage and dryer readings come from separate sensors. When the printer reports a dryer timer, it appears under the dryer.
Use Bambu Studio for tool changes, filament loading, drying and starting prints. Pandy does not send legacy four-slot commands to this rack.

Developer Mode lets apps other than Bambu's control the printer (Bambu added this switch in 2025 firmware). Printers on
older firmware have no such switch: LAN Only Mode and the access code are all they need. The access
code changes when you switch LAN mode off and on again; enter the new one in Pandy (Me › Settings › Disconnect, then
connect again).

### In Pandy

The first screen lists the printers on your Wi-Fi. Pick yours, type the access code, tap **Connect**.

Not listed? Some routers block the multicast the printers announce themselves with (or the phone is on a guest
network). Type the printer's **IP address** (Settings › Network or WLAN on the printer) and **serial number**
(Settings › Device) instead. A fixed IP address for the printer (a DHCP reservation in your router) saves typing it again
when it changes.

### What direct mode can't do

- Work away from home: the printer is only reachable on your network. Use Home Assistant for that (below).
- Show prints the printer has deleted from its storage. Home Assistant's file cache keeps them.

## Home Assistant (optional)

Pandy uses Home Assistant's **Bambu Lab** integration ([ha-bambulab](https://github.com/greghesp/ha-bambulab), install
it from HACS), which you add your printer to there.

**Add it to direct mode**: Me › Settings › Home Assistant. Pandy keeps controlling the printer directly and takes print
history, files and timelapses from Home Assistant.

**Or use it as the connection**: on Pandy's first screen, *Use Home Assistant instead*. Everything goes through Home
Assistant, so Pandy works wherever your Home Assistant is reachable (for example through Nabu Casa or your own
remote access).

You need:

- Home Assistant's address, as you'd open it in a browser (`http://homeassistant.local:8123`, or your remote address).
- A **long-lived access token**: in Home Assistant, your profile › Security › Long-lived access tokens › Create token.
  Use a dedicated non-administrator Home Assistant user for the app's token; it can do whatever that user can. The Pandy Slicer add-on is the exception and needs an administrator user.

### File cache

Pandy's History and Files come from the integration's **file cache**: Settings › Devices & services › Bambu Lab ›
Configure: keep the print cache on, and set how many timelapses to keep.

## Troubleshooting

| You see | Try |
|---|---|
| *The printer refused the access code* | The code changes when LAN mode is toggled: read it again on the printer. |
| *Couldn't reach the printer* | Is the phone on the same network (not a guest Wi-Fi)? Is the IP address current? |
| Connects, but controls do nothing | Turn on **Developer Mode** on the printer. |
| *This printer's certificate is for …* | The IP address now belongs to a different printer: check it. |
| No camera picture | X1/H2: Settings › General › **LAN Mode Liveview** on the printer. |
