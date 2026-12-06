package mindustry.mod;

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
final class DevToolsModBundler{
    private static final String MOD_NAME = "serpulo-devtools-mod";
    private static final String MOD_FILE_NAME = "serpulo-devtools-mod.zip";
    private static final String BUNDLED_VERSION = "v4.1-dev1";
    private static final String PREF_INSTALLED_VERSION = "devmod-v39-bundled-ver";
    private static final String MOD_ENABLED_KEY = "mod-" + MOD_NAME + "-enabled";

    private static final String[] ZIP_B64_CHUNKS = {
        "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",
        "bWFpbi5qc1BLBQYAAAAAAgACAHMAAACEMAAAAAA="
    };

    private DevToolsModBundler(){
    }

    /**
     * Ensures the bundled developer mod zip exists in {@code modDirectory} on first
     * install (or bundled version upgrade) and defaults to disabled ("未启用").
     */
    static void ensureInstalledDisabled(Fi modDirectory){
        if(modDirectory == null || Vars.headless) return;
        try{
            String installedVer = Core.settings.getString(PREF_INSTALLED_VERSION, "");
            if(BUNDLED_VERSION.equals(installedVer)) return;

            modDirectory.mkdirs();
            Fi dest = modDirectory.child(MOD_FILE_NAME);

            StringBuilder sb = new StringBuilder(ZIP_B64_CHUNKS.length * 96);
            for(int i = 0; i < ZIP_B64_CHUNKS.length; i++){
                sb.append(ZIP_B64_CHUNKS[i]);
            }
            byte[] zipBytes = Base64Coder.decode(sb.toString());
            dest.writeBytes(zipBytes);

            // Default to disabled ("未启用") unless the developer already configured it
            if(!Core.settings.has(MOD_ENABLED_KEY)){
                Core.settings.put(MOD_ENABLED_KEY, false);
            }
            Core.settings.put(PREF_INSTALLED_VERSION, BUNDLED_VERSION);
        }catch(Throwable t){
            Log.err("[DevToolsModBundler] Failed to pre-install bundled developer mod.", t);
        }
    }
}
