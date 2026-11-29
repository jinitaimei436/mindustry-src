#!/usr/bin/env python3
"""
[DEV_ONLY - DELETE BEFORE RELEASE]
1. Re-packs `_DEV_ONLY_DELETE_BEFORE_RELEASE/serpulo-devtools-mod-src/` into
   `_DEV_ONLY_DELETE_BEFORE_RELEASE/serpulo-devtools-mod.zip`.
2. Regenerates `core/src/mindustry/mod/DevToolsModBundler.java` so the APK / JAR
   automatically extracts the mod into `modDirectory` as DISABLED ("未启用") on first launch.

Run after editing `serpulo-devtools-mod-src/scripts/main.js` or `mod.json`:
    python3 _DEV_ONLY_DELETE_BEFORE_RELEASE/rebuild_zip.py
"""
import base64
import json
import os
import zipfile

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.dirname(BASE_DIR)
SRC_DIR = os.path.join(BASE_DIR, "serpulo-devtools-mod-src")
OUT_ZIP = os.path.join(BASE_DIR, "serpulo-devtools-mod.zip")
OUT_JAVA = os.path.join(REPO_ROOT, "core", "src", "mindustry", "mod", "DevToolsModBundler.java")

def pack_zip():
    with zipfile.ZipFile(OUT_ZIP, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for root, _, files in os.walk(SRC_DIR):
            for fname in sorted(files):
                full_path = os.path.join(root, fname)
                rel_path = os.path.relpath(full_path, SRC_DIR).replace("\\", "/")
                info = zipfile.ZipInfo(rel_path)
                info.compress_type = zipfile.ZIP_DEFLATED
                with open(full_path, "rb") as fh:
                    zf.writestr(info, fh.read())

def generate_java():
    with open(os.path.join(SRC_DIR, "mod.json"), "r", encoding="utf-8") as mf:
        meta = json.load(mf)
    mod_name = meta.get("name", "serpulo-devtools-mod")
    mod_ver = meta.get("version", "v4-dev3")

    with open(OUT_ZIP, "rb") as zf:
        b64 = base64.b64encode(zf.read()).decode("ascii")

    chunk_size = 96
    chunks = [b64[i:i + chunk_size] for i in range(0, len(b64), chunk_size)]
    chunk_lines = ",\n".join('        "' + c + '"' for c in chunks)

    java_src = f"""package mindustry.mod;

import arc.*;
import arc.files.*;
import arc.util.*;
import arc.util.serialization.*;
import mindustry.*;

/**
 * [DEV_ONLY - DELETE BEFORE RELEASE]
 * Pre-installs the bundled Serpulo Developer & QA Testing Mod into the game's
 * mods directory on first launch in DISABLED ("未启用") state so it immediately
 * appears in the Mods preview screen after installing the APK, waiting for the
 * developer to toggle it on.
 *
 * Regenerated automatically by `_DEV_ONLY_DELETE_BEFORE_RELEASE/rebuild_zip.py`.
 * Before releasing the final game:
 *   1. Delete `_DEV_ONLY_DELETE_BEFORE_RELEASE/`
 *   2. Delete this file (`core/src/mindustry/mod/DevToolsModBundler.java`)
 *   3. Remove the single `[DEV_ONLY]` call in `Mods.java` (`Mods.load()`).
 */
final class DevToolsModBundler{{
    private static final String MOD_NAME = "{mod_name}";
    private static final String MOD_FILE_NAME = "{mod_name}.zip";
    private static final String BUNDLED_VERSION = "{mod_ver}";
    private static final String PREF_INSTALLED_VERSION = "devmod-v39-bundled-ver";
    private static final String MOD_ENABLED_KEY = "mod-" + MOD_NAME + "-enabled";

    private static final String[] ZIP_B64_CHUNKS = {{
{chunk_lines}
    }};

    private DevToolsModBundler(){{
    }}

    /**
     * Ensures the bundled developer mod zip exists in {{@code modDirectory}} on first
     * install (or bundled version upgrade) and defaults to disabled ("未启用").
     */
    static void ensureInstalledDisabled(Fi modDirectory){{
        if(modDirectory == null || Vars.headless) return;
        try{{
            String installedVer = Core.settings.getString(PREF_INSTALLED_VERSION, "");
            if(BUNDLED_VERSION.equals(installedVer)) return;

            modDirectory.mkdirs();
            Fi dest = modDirectory.child(MOD_FILE_NAME);

            StringBuilder sb = new StringBuilder(ZIP_B64_CHUNKS.length * 96);
            for(int i = 0; i < ZIP_B64_CHUNKS.length; i++){{
                sb.append(ZIP_B64_CHUNKS[i]);
            }}
            byte[] zipBytes = Base64Coder.decode(sb.toString());
            dest.writeBytes(zipBytes);

            // Default to disabled ("未启用") unless the developer already configured it
            if(!Core.settings.has(MOD_ENABLED_KEY)){{
                Core.settings.put(MOD_ENABLED_KEY, false);
            }}
            Core.settings.put(PREF_INSTALLED_VERSION, BUNDLED_VERSION);
        }}catch(Throwable t){{
            Log.err("[DevToolsModBundler] Failed to pre-install bundled developer mod.", t);
        }}
    }}
}}
"""
    with open(OUT_JAVA, "w", encoding="utf-8", newline="\n") as jf:
        jf.write(java_src)

def main():
    pack_zip()
    generate_java()
    print("Packed:", OUT_ZIP)
    print("Generated:", OUT_JAVA)

if __name__ == "__main__":
    main()
