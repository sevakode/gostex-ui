# Checking the Android release package

From the repository root, run these checks on the exact APK intended for release.

```sh
python3 native-launcher/checks/test_public_release.py
python3 native-launcher/checks/check_public_release.py --apk "$APK"
python3 native-launcher/checks/check_release_info.py --apk "$APK"
```

The last check uses the Kotlin compiler cached by the Android build. It runs
the TV document reader on the supplied APK and checks that the original text of
each notice is reachable, including AndroidX module credits and the optional
TorrServer files. On the TV, open **Settings → System → About GOSTEX**. Open
**Your data** for the local privacy overview. Use Up and Down to scroll a
document and OK or Back to return to its row. These pages work offline.

The release workflow repeats the package check after downloading the build artifact.
It compares the APK's static `assets/` files with this checkout. Changes to those
files must travel with the matching source revision. Generated baseline profiles
and the optional TorrServer notices are handled separately. With the engine
enabled, also run the workflow's `package_torrserver.py verify-apk` step with the
matching source archive. The presence of two text files alone cannot verify it.

- The game catalog ships without file references, game covers or screenshots.
  [Description credits](../app/src/main/assets/DESCRIPTION-LICENSE.txt) distinguish
  original material, excerpts, translations and adaptations. Run
  `python3 native-launcher/checks/check_game_metadata.py` for a coverage report.
  A pinned Wikipedia revision must match the reviewed record for the same
  game and language in `tools/curated-descriptions.json`.
- The Libretro index contains filenames for online lookup. The build checks each
  index against the byte count and digest in its manifest. Historical image
  credits in `media-sources.json` support old libraries.
- [Dependency notices](dependency-notices.json) record the source and SHA-256 of
  each bundled text in `assets/licenses/`. When changing dependencies, check the
  resolved release classpath, refresh the affected texts and review their hashes.
- [Artwork decisions](artwork-rights.json) record the exact bytes of six generated
  fan illustrations requested by the owner. See the [current inventory and earlier
  builds](ARTWORK-REVIEW.md) and [generation records](../design/world-art-prompts.md).
  Each new image needs a matching catalog entry and a review record.

```json
{
  "path": "assets/art/example.png",
  "sha256": "<lowercase SHA-256 of the exact image bytes>",
  "inclusionBasis": "Accurate owner decision and known origin",
  "evidence": "Where provenance and that decision are recorded"
}
```

Review new resources, third-party terms, permissions and [data flows](../docs/privacy.md)
separately. A passing check identifies the reviewed bytes. It cannot establish
rights-holder permission, audit every APK resource or detect all private data.
