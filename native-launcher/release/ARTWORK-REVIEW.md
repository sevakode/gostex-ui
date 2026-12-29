# Android artwork inventory

The [current catalog](../app/src/main/assets/art/catalog.json) has six packaged
PNG illustrations. The other entries use generated scenes. The catalog and
[review manifest](artwork-rights.json) link to these files.

| World or reference | File in `assets/art/` |
| --- | --- |
| Hyrule | `aurora-hyrule.png` |
| Tatooine | `amber-droids.png` |
| Gotham | `gotham.png` |
| Castlevania | `castlevania.png` |
| Berserk | `berserk.png` |
| The Lands Between | `elden-ring.png` |

The [generation records](../design/world-art-prompts.md) document the origin of
the images. Catalog links identify the works they reference. The owner requested
these illustrations. The project makes no claim of authorization by the owners
of the referenced works. See the [release checks](README.md) for the distinction
between reviewing provenance and establishing permission.

There are no game covers or screenshots in the current APK. The Libretro lookup
index and historical credits contain metadata. Images selected by the user stay
in the user's library.

## Historical snapshots

The 0.33.5 local candidate excludes all bundled game covers and screenshots
at the owner's request. It retains three generated screensaver illustrations,
also at the owner's request. Their references to fictional worlds belong to
their respective rights holders; generation provenance does not establish a
license for those references. The owner explicitly requested inclusion; the exact-byte manifest records that decision and the known provenance, without asserting rights-holder permission.

The previous 0.33.4-preview3 APK contained 140 image files under `assets/media/`
and `assets/art/`. The following is historical provenance, **not** confirmed
permission to redistribute the images:

| Images | Current evidence | Public release status |
| --- | --- | --- |
| 132 | `media-sources.json` attributes box scans and screenshots to libretro thumbnail repositories. | Rights to redistribute have not been established. |
| 2 | `cover-extensions.json` records AI widescreen adaptations of identified source covers, including original and generated image hashes. | Derivative-image and underlying artwork rights require review. |
| 3 | `psp-demo.png`, `n64-demo.png` and `dreamcast-demo.png` are used by demo metadata but have no image-source record identified in the repository. | Origin and rights require investigation. |
| 3 | The bundled world illustrations under `art/` have generation provenance and prompts in `design/world-art-prompts.md`. Their catalog links identify fictional-world references, not image authors or publication permission. | Generated-image and referenced-world rights require review. |

The local `.reports/release96/artwork-inventory.json` records the SHA-256 and
available provenance for each image in the 0.33.4-preview3 candidate. All 140
matched the source files at that time; all 134 records with a recorded image hash
also matched. This inventory describes that specific APK and is not a grant of
rights or a substitute for checking the final release APK.

The [upstream thumbnail README](https://github.com/libretro-thumbnails/libretro-thumbnails/blob/master/README.md)
identifies box art, screenshots and game artwork as coming from several sources
and from the respective developers and publishers. The existence of an upstream
image and a source URL does not itself establish permission to include that
image in this APK. The repository has a separate
[software license list](https://github.com/libretro/docs/blob/master/docs/development/licenses.md);
do not treat a license for RetroArch software or UI assets as a license for
individual game covers.

Some older libraries still need the historical signed build for recovery.
Removing images from a newer APK cannot change the contents of the earlier
release or Git history. Test migration before retiring any recovery build.
