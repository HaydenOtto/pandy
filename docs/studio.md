# Studio: slicing on the phone

Pandy's **Studio** tab is a small plate editor: open STL and 3MF files, arrange them on the plate, pick a printer,
filament and process preset, slice, look at the layers and send the print to the selected printer. Slicing runs on the
phone itself, using the selected Bambu Studio or OrcaSlicer engine, so it needs no computer, container or cloud. Android only for
now; the tab is hidden on iOS.

```
Pandy (MIT)                                         Slicer plugin (AGPL, separate app)
  Studio tab: plate, presets, preview    ──job──▶     Bambu Studio or OrcaSlicer engine
  print: FTPS + MQTT to the printer      ◀─3MF───     io.github.gccammelli.pandy.slicer
```

## The slicer plugin

The plugin contains command-line slicers built for Android. Both Bambu Studio and OrcaSlicer are AGPL-3.0;
adding Orca does not change that license. The plugin is distributed as a separate app without a launcher icon,
which Pandy installs on request.

1. Open **Studio**. Without the plugin the tab shows **Get the slicer**.
2. Tap it. Pandy downloads the plugin from the latest
   [Pandy Slicer plugin release](https://github.com/gccammelli/pandy-slicer-plugin/releases), checks it and hands it to Android's
   installer. Android asks once whether Pandy may install apps, then asks to confirm the install.
3. Back in Pandy the tab becomes the editor.

Before anything is installed Pandy checks that the file is the size and has the SHA-256 the release publishes, that it
is the slicer package and that it is signed with the same key as this Pandy. A file that fails any check is deleted
and not offered for installing.

Pandy only ever talks to a plugin signed with its own key, and the plugin only answers apps signed with that key
(an Android `signature` permission). A Pandy built from source therefore needs a plugin built from source with the
same key; the plugin from the releases works with Pandy from the releases.

**Updates.** When Studio opens, Pandy reads the latest release once (nothing runs in the background, and offline it
just skips the check). If that release is newer than the installed plugin, Studio's first screen shows **Update the
slicer**; a slice the installed plugin is too old for (High Flow nozzles need a plugin newer than 0.1.4) offers the
same button. The update goes through exactly the checks above, and Android asks to confirm it.

To remove it, uninstall **Pandy Slicer** in Android's app settings. Pandy keeps working; Studio shows **Get the
slicer** again.

## Using it

* **One project at a time**: Studio's first screen asks what you are printing. **Open a file** starts a project from an
  STL model or a 3MF project; **Recently opened** lists the last five files you opened (copies kept on the phone, up to
  20 MB each) and opens one again with a tap; the samples (Benchy, Pandy the panda, a gear and a cube) are there when you have nothing to print yet. With a project
  open, the screen shows it ("3 models on 2 plates"): **Continue** goes back to its plates, **Add a model** (or **Add**
  on the plate, or a sample) adds to it, and **Open another** or a recent file replaces it, after saying so: projects
  can't be saved yet, and the open one stays until the new file has opened. **Open with › Pandy Studio** (or Share) on
  an STL or 3MF file in any other app asks whether to **Replace the project** or **Add to the project** when one is
  open. Files up to 100 MB (400 MB unpacked). The **Printer** row also shows the connected printer's state.
* **Slicing engine**: choose an installed engine on Studio's home screen. Switching keeps model geometry and
  placement, reloads profiles, and resets print settings, filaments, assignments and the preview. **Reload profiles**
  refreshes the current engine after a plugin update and performs the same reset. The choice is remembered; if that engine is no longer
  installed, Studio opens on the plugin's default engine.
* **Presets**: the selected engine's printer, filament and process presets, read from the plugin. A new plate starts on the
  printer selected in Pandy.
* **Layer heights** (tap an object, then its **Uniform** button): each object can have its own layer heights, as
  with Bambu Studio's and OrcaSlicer's variable layer height tool:
  * **Adaptive**: thin layers where the surface is close to flat, thick ones on upright walls. **Quality** goes from
    the fastest the printer allows to the finest; **Smoothing** evens out sudden changes over up to ten layers, and
    **Keep the finest layers** stops it from thickening them.
  * **Height ranges**: layers of a set height between two heights (for example 0.1 mm for a detailed band). A range
    wins over adaptive heights, and its layers are never thicker than asked, unless the printer's limits can't split
    it (a range a few tenths of a millimetre from another boundary): then the sheet says which layers are thicker.
  * The chart shows the result, bed to top, with the printer's limits. Every layer stays within what the printer's
    nozzles allow, the first layer is the process's, a layer ends exactly on the object's top, and a layer boundary
    lands on flat steps and range ends where the limits allow it.
  * **Use these on every object of the plate** copies the settings; **Reset to uniform layers** goes back to the
    process's layer height.
  * Objects print each with their own layers. With a **prime tower** (objects or supports in different filaments) the
    slicers need the same layers on every object, so the plate prints one shared stack, as fine at each height as the
    finest object needs; each object ends within half a layer of its top, as uniform layers do. This works by layer
    and by object.
  * Pandy checks before slicing: a range outside the printer's limits, a first layer outside them, organic tree
    supports (the slicers don't allow variable layers with them), and on OrcaSlicer a filament's Z shrinkage
    compensation stop the slice with what to change. After slicing it checks that every planned layer is in the file.
  * Layer heights are read from 3MF files made by Bambu Studio and OrcaSlicer (their height profile and height
    ranges) and written with every slice, with Pandy's own settings alongside.
* **Slice**, then **Preview** shows the layers, time and filament. A plate for the connected printer is sliced for the
  nozzles it reports: with a High Flow (or TPU or E3D High Flow) nozzle, Studio shows "HF" next to the printer and the
  slicer uses that nozzle's settings, as Bambu Studio does after syncing the printer. The printer refuses a file sliced
  for other nozzles, so the print sheet does too, and asks to slice again. This needs a slicer plugin newer
  than 0.1.4; an older one says so instead of slicing for Standard nozzles. In Home Assistant mode an E3D High Flow nozzle
  looks like a standard one (the integration names them alike), so for it connect Pandy to the printer directly
  over LAN without a Home Assistant connection (Pandy falls back to Home Assistant when the direct connection fails),
  which leaves out the Home Assistant features. The H2C's
  nozzle rack isn't handled yet: Studio slices it for Standard nozzles and the print sheet doesn't check them.
* **Print** opens Pandy's print sheet: the printer, which loaded spool each filament uses, and the usual options.
  Nothing is sent until you confirm there. The printer must be online, idle and reachable on the LAN
  ([LAN Only and Developer Mode](setup.md)), as for every other print Pandy starts.

## Printing one object after another

**Print settings › Others › Print sequence › By object** prints each object to its full height before starting the
next, instead of all of them layer by layer (the default). The toolhead then moves low beside objects that are already
finished, so Studio checks the plate first, as Bambu Studio does, and refuses to slice a plate that would collide:

* Objects must stand apart by the toolhead's reach for that printer, less 0.2 mm as in Bambu Studio (68 mm on an X1,
  P1 or P1S, 72 mm on a P2S, 73 mm on an A1 or A1 mini, 96 mm on an H2D), more with a skirt round each object or a
  brim. Objects all lower than the nozzle (about 4 mm) only need the nozzle's own room.
* Objects print in the plate's order. Every object but the last must be lower than the toolhead (90 mm on an X1), and
  lower than the gantry rod (34 mm on an X1) when an object printed after it is level with it front to back. Bambu
  Studio and OrcaSlicer judge "level" differently (on an X1 within 33 and 34 mm, on an A1 within 56.5 and 36.5 mm);
  Studio uses the wider, whichever engine slices.
* **Arrange** spaces the objects out by the toolhead's reach and puts them in order of height, the tallest last.
* The X1's first-layer scan is turned off for these plates: it would run between objects, moving the head where
  nothing checks it. A sliced project that still scans between objects is refused.

Every sliced file is then checked again, without trusting the slicer; the preview names any problem and **Print**
stays off: Pandy follows each move in the G-code and refuses the file if the nozzle, the toolhead, the gantry rod or a
command the printer carries out on its own (a tool change, homing, a scan) would reach anything already printed. The
same check runs for model prints from MakerWorld, Thingiverse and Printables sliced on the phone. Files that Pandy
Slicer slices on a server go from the server to the printer and do not have this check yet; the engine's own by-object
check still applies there. Bambu Studio's own check leaves brims out; Pandy's does not, so a plate Bambu Studio
accepts with brims nearly touching the toolhead's reach can be refused here.

## MakerWorld, Thingiverse and Printables

Models from the **Models** tab use the phone plugin by default on supported Android phones when it is installed.
**Me › Settings › Slicer for model prints › Slicer plugin on this phone** is on by default; turn it off to use
[Pandy Slicer](https://github.com/gccammelli/pandy-slicer) on a server. If the plugin is not installed and a server is
set up, Pandy uses the server. Pandy Slicer is the option for iOS, phones the plugin does not support, or slicing on a
server. If the plugin is not installed and no server is set up, the print sheet offers **Get the slicer**. Model prints
on the phone always use the plugin's Bambu Studio engine (the Bambu server adapter). Choosing Orca in Studio only
affects Studio's plate editor.

Advanced slicer settings work with both slicers; the **Pandy Slicer 1.5.0 or later** requirement applies only to the
server option. See [model printing](slicer.md) for details.

## Comparison with desktop slicers

Each engine is built from its pinned upstream source and compared with its matching official desktop release.
The Bambu matrix covers 440 model and setting combinations and distinguishes exact matches, observed run-to-run
variation, support-only changes, acceptable toolpath differences and expected refusals. See the
[equivalence report](https://github.com/gccammelli/pandy-slicer-plugin/blob/main/docs/equivalence/README.md).
Orca has its own build and test evidence; Bambu's results do not establish Orca equivalence. The engine and profile
hashes are available under **Slicing engine › About this engine**.

Slicing is slower than on a computer: seconds for a small part, minutes for a full plate on an older phone.

## Limits

* One plate, whole objects: no painting, modifiers or cutting. The only per-object settings are layer heights.
* The editor takes plain STL and 3MF files, not projects. On Android, the print sheet has **Open in Pandy Studio** for
  plain files, but not projects. A 3MF project (several plates, its own print settings) opened with Pandy goes to the
  print sheet the Models tab uses instead, which slices the original project with the slicer selected for model prints
  ([details](slicer.md)).
* Phones with a 64-bit ARM processor, Android 8 or newer.
