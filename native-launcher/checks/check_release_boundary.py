"""Check TV compatibility declarations and the agent boundary in a built release.

Run after :app:assembleRelease or :app:compileReleaseKotlin and
:app:processReleaseManifest. This is not a general APK privacy audit.
"""
from pathlib import Path
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / "app/build/intermediates"
manifest = BUILD / "merged_manifests/release/processReleaseManifest/AndroidManifest.xml"
classes = BUILD / "built_in_kotlinc/release/compileReleaseKotlin/classes"
if not manifest.is_file() or not classes.is_dir():
    raise SystemExit("Build the release manifest and Kotlin classes before checking the boundary")

android = "{http://schemas.android.com/apk/res/android}"
root = ET.parse(manifest)
# ACCESS_WIFI_STATE would otherwise imply Wi-Fi hardware even on Ethernet TVs.
for name in ("android.hardware.wifi", "android.hardware.touchscreen", "android.software.leanback"):
    features = [f for f in root.findall("uses-feature") if f.get(android + "name") == name]
    if not features or any(f.get(android + "required") != "false" for f in features):
        raise SystemExit(f"TV release must mark {name} optional")
if not any(c.get(android + "name") == "android.intent.category.LEANBACK_LAUNCHER"
           for c in root.findall("./application/activity/intent-filter/category")):
    raise SystemExit("TV launcher entry is missing from the merged manifest")
print("Release has a TV entry and supports installations without Wi-Fi or a touchscreen")
if not any(a.get(android + "name") == "android.content.action.DOCUMENTS_PROVIDER"
           for a in root.findall("./queries/intent/action")):
    raise SystemExit("Missing document provider visibility for persisted files after updates")
if any(p.get(android + "name") in {"android.permission.QUERY_ALL_PACKAGES",
                                   "android.permission.MANAGE_EXTERNAL_STORAGE"}
       for p in root.findall("uses-permission")):
    raise SystemExit("Document imports must use scoped visibility and user-selected URI grants")
print("Release declares document providers without global package or storage access")

# The Pi setup guide can open even if the release cannot discover or call Termux.
if not any(p.get(android + "name") == "com.termux" for p in root.findall("./queries/package")):
    raise SystemExit("Pi setup requires visibility of the Termux package")
if not any(p.get(android + "name") == "com.termux.permission.RUN_COMMAND" and
           p.get(android + "maxSdkVersion") is None for p in root.findall("uses-permission")):
    raise SystemExit("Pi setup requires the Termux command permission on all supported SDKs")
callbacks = [r for r in root.findall("./application/receiver")
             if r.get(android + "name") == "tv.orbit.shield.GostexPiAccessReceiver"]
if len(callbacks) != 1 or callbacks[0].get(android + "exported") != "false":
    raise SystemExit("Pi setup requires one non-exported result receiver")
print("Release declares Termux visibility, command permission and a private Pi callback")

providers = root.findall("./application/provider")
local = [p for p in providers if p.get(android + "authorities") == "tv.orbit.shield.local-downloads"]
if len(local) != 1 or local[0].get(android + "permission") != "android.permission.MANAGE_DOCUMENTS" or any(
        local[0].get(android + key) for key in ("readPermission", "writePermission")) or \
        local[0].get(android + "grantUriPermissions") != "true" or local[0].find("path-permission") is not None:
    raise SystemExit("Local download documents must be protected by the system documents permission")
print("Local downloads use the protected Android documents provider contract")
if any("AgentStateProvider" in provider.get(android + "name", "") for provider in providers):
    raise SystemExit("Experimental agent provider is present in the release manifest")
if any(classes.rglob("AgentStateProvider*.class")):
    raise SystemExit("Experimental agent provider was compiled into release classes")
print("Release manifest and Kotlin classes exclude the experimental agent provider")
