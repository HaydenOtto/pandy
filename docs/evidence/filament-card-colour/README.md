# Filament card: the chosen spool's colour

Prepare to Print › Match my filament, demo printer (AMS 1: white, black, green PETG, slot 4 empty), rendered by
`ScreenTest` under Robolectric. A light grey PLA model first matches the white spool; then AMS 1 · slot 2 (black) is
picked.

- [Before: the dot keeps the model's colour after the pick](before.png)
- [After: the dot shows the black spool, the band the model's grey](after.png)
- [After: an ABS model with no matching spool shows an empty ring](no-matching-spool.png)

On the OnePlus test phone (Android 9, testbed build), against a test printer with an AMS (red PETG, empty slot 2, black
PLA, light green PLA) and an orange external PLA, with a two-filament test cube (grey PLA, blue ABS). Nothing was printed.

- [No spool picked yet: empty rings, the bands carry the model's colours](device-before-pick.png)
- [AMS 1 · slot 4 picked for the PLA: a light green dot, A4](device-after-pick.png)
- [The external spool picked for the ABS: an orange dot, Ext](device-external-spool.png)
