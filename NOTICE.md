# License notice

TAK Parcels Template
Copyright (C) 2026 Ryan Fridlich

This program is free software: you can redistribute it and/or modify it under the terms of
the GNU General Public License as published by the Free Software Foundation, either
version 3 of the License, or (at your option) any later version. See [LICENSE](LICENSE).

This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.

## Additional permission under GNU GPL version 3 section 7

If you modify this Program, or any covered work, by linking or combining it with the TAK
Software (ATAK-CIV, ATAK-GOV, ATAK-MIL, the ATAK-CIV SDK and their libraries, distributed
under the TAK Software License Agreement), or with a build of this Program produced and
signed by the TAK Product Center (tak.gov), containing parts covered by the terms of that
agreement, the licensors of this Program grant you additional permission to convey the
resulting work. This permission does not change the license of the TAK Software itself.

Plugins generated from this template are covered works and carry this same license and
additional permission.

## Provenance

These files come from, or are adapted from, the ATAK-CIV SDK `samples/plugintemplate` and
remain under the TAK Software License Agreement. This program's license covers the changes
made to them:

- `build.gradle`, `settings.gradle`, `gradle.properties`, `gradle/versions.gradle`,
  `template.local.properties`
- `app/build.gradle` (changed: versionCode derived from `PLUGIN_VERSION` and the ATAK
  target, `-Patak` target switch), `app/proguard-gradle.txt`
- `app/src/main/AndroidManifest.xml`, `app/src/main/assets/plugin.xml`
- `app/src/main/java/com/takparcels/plugin/PluginNativeLoader.java`
- `app/src/main/java/com/takparcels/plugin/ParcelsPlugin.java`: the plugin lifecycle,
  toolbar and pane setup follow the template's `PluginTemplate.java`
- `app/src/main/res/drawable/btn_gray.xml`, `new_dark_button_bg.xml`,
  `new_dark_button_disabled.xml`, `new_dark_button_selected.xml`
- `app/src/main/res/layout/main_layout.xml` (rewritten), `app/src/main/res/values/*.xml`,
  `app/src/main/res/xml/com_android_vending_archive_opt_out.xml`,
  `app/src/gov/res/values/strings.xml`

The Gradle wrapper (`gradlew`, `gradlew.bat`, `gradle/wrapper/`) is Apache License 2.0.

Parcel data is **not** part of this program. Data read from public GIS services, or
imported from files, belongs to its publishers and is subject to their terms.
