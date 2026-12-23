# Development snapshot: glass home and local immersive fallback

**development / unbuilt / unverified — source only; no APK or release.**

This branch is a deliberately limited snapshot based on `ba013d1479f3c2e85f33d8a9c614a9544bd31ace`. It is not the complete pending audit/remediation batch. The application version and build configuration remain at the public baseline; no new version is released.

## Changes

- Glass-sidebar home: retain the existing 16 feature definitions/actions and organize them into seven modules. Use a fixed navigation rail, independently scrollable content, static multicolor Canvas gradients and translucent panels; no live blur or animation. Preserve explicit theme preferences; only absent/invalid style values default to the sidebar. Restore the selected module after recreation.
- Keep the selected homepage's existing ADB-dialog readback/refresh and cautious network-status wording changes. These do not establish network reachability.
- Assistant Activity immersive fallback: a qualifying single-finger swipe starting at the bottom edge requests system bars for approximately two seconds. Preserve the monotonic deadline across focus changes, cancel the recognized child touch, and clean up pending state on pause. Remove the recurring unconditional rehide loop. Keep the selected base class's existing night-mode observer and dialog handling that respects the app immersive preference.
- Update the display-page explanation only. The remainder of that page and its controller stay at the public baseline, avoiding dependencies on unpublished controller APIs.

## Limits and validation

The fallback only applies when touch events reach an assistant Activity. It does not guarantee coverage for dialogs, overlays, other apps or gestures intercepted by the ROM. No global policy, system configuration or other app window is changed by this source update. The final cause of the actual-vehicle symptom remains unknown; approximately two seconds is an application request, not a measured ROM guarantee.

Publication checks only: Java syntax parsing, XML parsing, project-import and resource-name availability, unchanged 16 feature definitions/actions, seven-module count, whitespace checking, and selected-file secret/binary screening. These are not compilation, Android lint, regression execution, device testing or a functional-correctness proof. No Gradle, Java compiler, APK generation, signing, installation or vehicle test was run for this snapshot. Previous successful results do not validate this source revision.

## Deliberately excluded

Other pending application remediation, its new helper classes, build/lint/version changes, manifest/theme changes, CI workflow edits, host regression harnesses, generated fixtures/classes, local reports/logs, signing material and device/user data are not part of this commit. In particular, the full dirty display Activity and controller are not copied together or partially mixed: only the display Activity's explanatory comment is selected.

The seven selected source/resource paths are `MainActivity.java`, `ThemeManager.java`, `HomeGlassDrawable.java`, `ImmersiveBaseActivity.java`, `DisplayActivity.java` under the UI package, plus `activity_main_glass.xml` and `activity_display.xml`. This note is the eighth changed file. The required new drawable/layout are included; the selected code does not depend on the unpublished task, shell, safety-policy or wallpaper helper classes.

The existing GitHub workflow is unchanged: push builds match `feature/**`, and release tags match `v*`; the `dev/source-glass-immersive-20261223` branch matches neither. No pull request, main-branch merge, tag, release or APK upload is included. Packaging and runtime acceptance are deferred until separately authorized.
