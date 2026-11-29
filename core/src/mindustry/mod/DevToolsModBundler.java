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
    private static final String BUNDLED_VERSION = "v4-dev2";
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
