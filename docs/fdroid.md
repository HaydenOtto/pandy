# F-Droid

[fdroid/io.github.gccammelli.pandy.yml](fdroid/io.github.gccammelli.pandy.yml) is the recipe for F-Droid's
[fdroiddata](https://gitlab.com/fdroid/fdroiddata) repository, where it goes in `metadata/`. Once F-Droid has accepted
it, their copy is the one that counts.

## How it is published

F-Droid builds the release tag itself, compares the result with `pandy-v<version>.apk` from the GitHub release, and
publishes **our** APK when the two match. This matters for more than trust: the slicer plugin only answers an app signed
with Pandy's key, so an APK signed by F-Droid could not slice on the phone. It also lets people move between the
GitHub and F-Droid versions without reinstalling. Never drop `Binaries` or `AllowedAPKSigningKeys` from the recipe.

F-Droid finds new versions from the `v*` tags. If a release does not match, F-Droid skips it and keeps offering the previous one.

## For every release

- Raise `versionCode` and `versionName` in `app/build.gradle.kts` before tagging, and tag that commit `v<versionName>`.
- Add `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` (500 characters at most): F-Droid shows it as
  "What's new". It reads the description and screenshots from the tag too.
- Leave the APKs on the GitHub release as CI built them, under the same names.

## What reviewers will ask about

- **Age**: F-Droid wants apps developed in public for at least 6 months (3 when the rule was added in October 2026).
  Pandy has been public since 17 October 2026, but authors who already maintain an app on F-Droid are exempt, and
  [Meowstache](https://f-droid.org/packages/io.github.gccammelli.meowstache/) is there.
- **Slicer plugin**: a separate AGPL-3.0 app with both engines (Bambu Studio and OrcaSlicer), downloaded from GitHub.
  F-Droid allows this only when the user opts in knowing that F-Droid's checks do not apply. The text is
  `SLICER_CONSENT` and `UPDATE_CHECKS` in `GetSlicer.kt`; keep that meaning when rewording.
- **Model sites**: MakerWorld, Printables and Thingiverse are non-free services, declared as `NonFreeNet`.
- **Bambu Handy**: when the printer only accepts Bambu's own apps, Pandy offers to open Handy, or its Play Store page.
- **Test G-code**: F-Droid's scanner refuses the `.gcode.gz` test files, so the recipe removes them. They are not in
  the app.
- **3DBenchy** sample: in the [public domain](https://www.nti-group.com/home/news/3dbenchy/) since February 2025.

The plugin itself is not on F-Droid. Its engines are built in Ubuntu containers with desktop resources taken from the official
AppImages, while F-Droid would need to build all of it from source on its own Debian build server.

## Check the recipe

With [fdroidserver](https://gitlab.com/fdroid/fdroidserver) installed and the recipe copied to a clone of fdroiddata:

```bash
fdroid lint io.github.gccammelli.pandy
fdroid build io.github.gccammelli.pandy
```

The build ends with "compared built binary to supplied reference binary successfully".
