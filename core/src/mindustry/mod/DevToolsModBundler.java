package mindustry.mod;

import arc.*;
import arc.files.*;
import arc.util.*;
import arc.util.serialization.*;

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
    private static final String BUNDLED_VERSION = "1.0-dev";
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
        if(modDirectory == null) return;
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
