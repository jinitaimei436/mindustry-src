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
    private static final String BUNDLED_VERSION = "v4-dev";
    private static final String PREF_INSTALLED_VERSION = "devmod-v39-bundled-ver";
    private static final String MOD_ENABLED_KEY = "mod-" + MOD_NAME + "-enabled";

    private static final String[] ZIP_B64_CHUNKS = {
        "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",
        "YWluLmpzUEsFBgAAAAACAAIAcwAAAMMpAAAAAA=="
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
