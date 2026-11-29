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
    private static final String BUNDLED_VERSION = "v4-dev3";
    private static final String PREF_INSTALLED_VERSION = "devmod-v39-bundled-ver";
    private static final String MOD_ENABLED_KEY = "mod-" + MOD_NAME + "-enabled";

    private static final String[] ZIP_B64_CHUNKS = {
        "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"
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
