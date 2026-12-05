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
    private static final String BUNDLED_VERSION = "v4-dev4";
    private static final String PREF_INSTALLED_VERSION = "devmod-v39-bundled-ver";
    private static final String MOD_ENABLED_KEY = "mod-" + MOD_NAME + "-enabled";

    private static final String[] ZIP_B64_CHUNKS = {
        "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",
        "YWluLmpzUEsFBgAAAAACAAIAcwAAAIMwAAAAAA=="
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
