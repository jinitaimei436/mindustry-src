package mindustry.graphics;

import arc.*;
import arc.util.*;
import mindustry.entities.*;
import mindustry.gen.*;

/**
 * Client-side runtime coordinator for the 3-mode rendering optimization system.
 * Bridges {@link RenderOptimizationPolicy} with Arc/Mindustry rendering globals.
 */
public final class RenderOptimizer{

    public static final String SETTING_MODE = "renderoptmode";

    private static final RenderOptimizationPolicy.EffectDedupTable effectDedup = new RenderOptimizationPolicy.EffectDedupTable();

    private static int cachedMode = RenderOptimizationPolicy.MODE_STANDARD;
    private static boolean modeInitialized = false;

    private static float currentZoomScale = 1f;
    private static int visibleDynamicBlockCount = 0;

    // Frame-accurate FBO usage flags (paired begin/end to prevent any unbalanced FrameBuffer state).
    private static boolean shieldDrawnThisFrame = false;
    private static boolean buildBeamDrawnThisFrame = false;
    private static boolean shieldFboActive = false;
    private static boolean buildBeamFboActive = false;

    // Per-frame viewport cache & light counter.
    private static float viewMinX, viewMinY, viewMaxX, viewMaxY;
    private static boolean viewportValid = false;
    private static int acceptedCircleLightsThisFrame = 0;
    private static boolean inBlockLightPass = false;

    // Lightweight per-frame active effect estimation (zero Groups iteration, zero GC).
    private static int renderedEffectsLastFrame = 0;
    private static int renderedEffectsThisFrame = 0;
    private static int spawnedEffectsThisFrame = 0;

    // Per-frame saved draw primitive telemetry (read by PerformanceFragment).
    private static int savedDrawsThisFrame = 0;
    private static int savedDrawsLastFrame = 0;

    private RenderOptimizer(){
    }

    public static int getMode(){
        if(Lod.disable) return RenderOptimizationPolicy.MODE_OFF;
        if(!modeInitialized){
            reloadModeFromSettings();
        }
        return cachedMode;
    }

    public static boolean isEnabled(){
        return RenderOptimizationPolicy.isEnabled(getMode());
    }

    public static void reloadModeFromSettings(){
        modeInitialized = true;
        if(Core.settings != null){
            cachedMode = RenderOptimizationPolicy.clampMode(
                Core.settings.getInt(SETTING_MODE, RenderOptimizationPolicy.MODE_STANDARD)
            );
        }else{
            cachedMode = RenderOptimizationPolicy.MODE_STANDARD;
        }
    }

    public static void setMode(int mode){
        int clamped = RenderOptimizationPolicy.clampMode(mode);
        if(modeInitialized && cachedMode == clamped){
            return;
        }
        cachedMode = clamped;
        modeInitialized = true;
        if(Core.settings != null){
            Core.settings.put(SETTING_MODE, clamped);
        }
        effectDedup.reset();
    }

    public static String modeLabel(int mode){
        int m = RenderOptimizationPolicy.clampMode(mode);
        if(m == RenderOptimizationPolicy.MODE_OFF) return "关闭（原版）";
        if(m == RenderOptimizationPolicy.MODE_AGGRESSIVE) return "激进（低端机）";
        return "普通（保真）";
    }

    public static void resetWorldState(){
        effectDedup.reset();
        visibleDynamicBlockCount = 0;
        renderedEffectsLastFrame = 0;
        renderedEffectsThisFrame = 0;
        spawnedEffectsThisFrame = 0;
        acceptedCircleLightsThisFrame = 0;
        inBlockLightPass = false;
        shieldDrawnThisFrame = false;
        buildBeamDrawnThisFrame = false;
        shieldFboActive = false;
        buildBeamFboActive = false;
        savedDrawsThisFrame = 0;
        savedDrawsLastFrame = 0;
    }

    /** Called once per rendered frame right after camera.update(). */
    public static void beginFrame(){
        if(!modeInitialized){
            reloadModeFromSettings();
        }

        shieldDrawnThisFrame = false;
        buildBeamDrawnThisFrame = false;
        shieldFboActive = false;
        buildBeamFboActive = false;

        acceptedCircleLightsThisFrame = 0;
        inBlockLightPass = false;

        renderedEffectsLastFrame = renderedEffectsThisFrame;
        renderedEffectsThisFrame = 0;
        spawnedEffectsThisFrame = 0;

        if(getMode() == RenderOptimizationPolicy.MODE_OFF){
            savedDrawsLastFrame = 0;
            savedDrawsThisFrame = 0;
        }else{
            savedDrawsLastFrame = savedDrawsThisFrame;
            savedDrawsThisFrame = 0;
        }

        if(Core.camera != null){
            float halfW = Core.camera.width * 0.5f;
            float halfH = Core.camera.height * 0.5f;
            viewMinX = Core.camera.position.x - halfW;
            viewMaxX = Core.camera.position.x + halfW;
            viewMinY = Core.camera.position.y - halfH;
            viewMaxY = Core.camera.position.y + halfH;
            viewportValid = true;
        }else{
            viewportValid = false;
        }
    }

    public static void updateZoomScale(float scale){
        currentZoomScale = scale;
    }

    public static void setVisibleDynamicBlockCount(int count){
        visibleDynamicBlockCount = Math.max(0, count);
    }

    public static boolean isHighDensity(){
        return RenderOptimizationPolicy.isHighDensity(getMode(), visibleDynamicBlockCount);
    }

    public static float getLodThreshold1(){
        return RenderOptimizationPolicy.getLodThreshold1(getMode());
    }

    public static float getLodThreshold2(){
        return RenderOptimizationPolicy.getLodThreshold2(getMode());
    }

    // ---- Idle FBO skip (shields & buildBeam) ----

    public static void markShieldDrawn(){
        shieldDrawnThisFrame = true;
    }

    public static void markBuildBeamDrawn(){
        buildBeamDrawnThisFrame = true;
    }

    public static boolean beginShieldFbo(){
        boolean active = !RenderOptimizationPolicy.shouldSkipIdleEffectFbo(getMode()) || shieldDrawnThisFrame;
        shieldFboActive = active;
        return active;
    }

    public static boolean endShieldFbo(){
        boolean active = shieldFboActive;
        shieldFboActive = false;
        return active;
    }

    public static boolean beginBuildBeamFbo(){
        boolean active = !RenderOptimizationPolicy.shouldSkipIdleEffectFbo(getMode()) || buildBeamDrawnThisFrame;
        buildBeamFboActive = active;
        return active;
    }

    public static boolean endBuildBeamFbo(){
        boolean active = buildBeamFboActive;
        buildBeamFboActive = false;
        return active;
    }

    // ---- LightRenderer viewport clipping & budgeting ----

    public static void beginLightPass(){
        acceptedCircleLightsThisFrame = 0;
        inBlockLightPass = false;
    }

    public static void setBlockLightPass(boolean active){
        inBlockLightPass = active;
    }

    public static float getCircleLightOpacityScale(float x, float y, float radius, float opacity){
        int mode = getMode();
        if(mode == RenderOptimizationPolicy.MODE_OFF) return 1f;

        if(viewportValid && RenderOptimizationPolicy.shouldClipLightsToViewport(mode)){
            if(!RenderOptimizationPolicy.isCircleInViewport(x, y, radius, viewMinX, viewMinY, viewMaxX, viewMaxY)){
                return 0f;
            }
        }

        float scale = RenderOptimizationPolicy.getCircleLightOpacityScale(
            mode,
            radius,
            opacity,
            acceptedCircleLightsThisFrame,
            currentZoomScale,
            inBlockLightPass
        );
        if(scale >= (1f / 255f)){
            acceptedCircleLightsThisFrame++;
            return scale;
        }
        return 0f;
    }

    public static boolean shouldAcceptCircleLight(float x, float y, float radius, float opacity){
        return getCircleLightOpacityScale(x, y, radius, opacity) >= (1f / 255f);
    }

    public static boolean isRegionLightInViewport(float x, float y, float halfExtent){
        int mode = getMode();
        if(!viewportValid || !RenderOptimizationPolicy.shouldClipLightsToViewport(mode)){
            return true;
        }
        return RenderOptimizationPolicy.isCircleInViewport(x, y, halfExtent, viewMinX, viewMinY, viewMaxX, viewMaxY);
    }

    public static boolean isLineLightInViewport(float x1, float y1, float x2, float y2, float stroke){
        int mode = getMode();
        if(!viewportValid || !RenderOptimizationPolicy.shouldClipLightsToViewport(mode)){
            return true;
        }
        return RenderOptimizationPolicy.isSegmentInViewport(x1, y1, x2, y2, stroke, viewMinX, viewMinY, viewMaxX, viewMaxY);
    }

    // ---- BlockRenderer chunk budget & view invalidation ----

    public static int getMaxDirtyChunksPerFrame(){
        return RenderOptimizationPolicy.getMaxDirtyChunksPerFrame(getMode());
    }

    public static int getStaticInvalidationThrottleFrames(){
        return RenderOptimizationPolicy.getStaticInvalidationThrottleFrames(getMode());
    }

    public static boolean shouldDrawBlockCracks(){
        return RenderOptimizationPolicy.shouldDrawBlockCracks(getMode(), Lod.l2, isHighDensity());
    }

    public static boolean shouldDrawBlockStatus(){
        return RenderOptimizationPolicy.shouldDrawBlockStatus(getMode(), Lod.l2, isHighDensity());
    }

    public static boolean isSegmentInViewport(float x1, float y1, float x2, float y2, float pad){
        if(!viewportValid || !isEnabled()){
            return true;
        }
        return RenderOptimizationPolicy.isSegmentInViewport(x1, y1, x2, y2, pad, viewMinX, viewMinY, viewMaxX, viewMaxY);
    }

    // ---- Tiered LOD helpers ----

    public static boolean shouldDrawConveyorItems(){
        return RenderOptimizationPolicy.shouldDrawConveyorItems(getMode(), currentZoomScale, isHighDensity());
    }

    public static boolean shouldAnimateConveyorBelt(){
        return RenderOptimizationPolicy.shouldAnimateConveyorBelt(getMode(), currentZoomScale, isHighDensity());
    }

    public static boolean shouldDrawPowerLasers(){
        return RenderOptimizationPolicy.shouldDrawPowerLasers(getMode(), Lod.l2, isHighDensity());
    }

    public static boolean shouldDrawPowerLaserCaps(){
        return RenderOptimizationPolicy.shouldDrawPowerLaserCaps(getMode(), currentZoomScale, isHighDensity());
    }

    public static boolean shouldDrawBridgeSpan(){
        return RenderOptimizationPolicy.shouldDrawBridgeSpan(getMode(), Lod.l2, isHighDensity());
    }

    public static boolean shouldDrawBridgeEndCaps(){
        return RenderOptimizationPolicy.shouldDrawBridgeEndCaps(getMode(), currentZoomScale, isHighDensity());
    }

    public static float getBridgeArrowAlpha(){
        return RenderOptimizationPolicy.getBridgeArrowAlpha(getMode(), currentZoomScale, Lod.alpha1);
    }

    public static boolean shouldDrawBridgeArrows(){
        return getBridgeArrowAlpha() >= (1f / 255f);
    }

    public static boolean shouldDrawProjectorOverlay(){
        return RenderOptimizationPolicy.shouldDrawProjectorOverlay(getMode(), Lod.l2, isHighDensity());
    }

    public static float getProjectorLineAlpha(){
        return RenderOptimizationPolicy.getProjectorLineAlpha(getMode(), currentZoomScale, Lod.alpha2);
    }

    public static boolean shouldDrawProjectorLines(){
        return getProjectorLineAlpha() >= (1f / 255f);
    }

    public static float getGlowRegionAlpha(){
        return RenderOptimizationPolicy.getGlowRegionAlpha(getMode(), Lod.alpha2);
    }

    public static boolean shouldSimplifyMultiDraw(){
        return RenderOptimizationPolicy.shouldSimplifyMultiDraw(getMode(), Lod.l2, isHighDensity());
    }

    public static boolean shouldSimplifyIdleTurret(){
        return RenderOptimizationPolicy.shouldSimplifyIdleTurret(getMode(), currentZoomScale, isHighDensity());
    }

    public static boolean shouldDrawIdleTurretShadow(){
        return RenderOptimizationPolicy.shouldDrawIdleTurretShadow(getMode(), currentZoomScale, isHighDensity());
    }

    public static boolean shouldUseSimpleTiledLiquid(){
        return RenderOptimizationPolicy.shouldUseSimpleTiledLiquid(getMode(), currentZoomScale, isHighDensity());
    }

    public static void recordSavedDraws(int count){
        if(count > 0){
            savedDrawsThisFrame += count;
        }
    }

    public static int getLastFrameSavedDraws(){
        return savedDrawsLastFrame;
    }

    // ---- Effect deduplication & layer tracking ----

    public static boolean shouldAllowEffect(Effect effect, float x, float y, @Nullable Object data){
        int mode = getMode();
        if(mode == RenderOptimizationPolicy.MODE_OFF || effect == null) return true;

        boolean attachedToParent = effect.followParent && data instanceof Posc;
        boolean criticalLayer = isShieldLayer(effect.layer) || isBuildBeamLayer(effect.layer);
        int estimatedActive = renderedEffectsLastFrame + spawnedEffectsThisFrame;

        boolean allowed = effectDedup.shouldAllowEffect(
            mode,
            effect.id,
            x,
            y,
            effect.lifetime,
            effect.clip,
            attachedToParent,
            criticalLayer,
            estimatedActive,
            Time.globalTime,
            Lod.l2,
            isHighDensity()
        );
        if(allowed){
            spawnedEffectsThisFrame++;
        }
        return allowed;
    }

    public static void onEffectRendered(float layer){
        renderedEffectsThisFrame++;
        if(isShieldLayer(layer)){
            markShieldDrawn();
        }else if(isBuildBeamLayer(layer)){
            markBuildBeamDrawn();
        }
    }

    private static boolean isShieldLayer(float layer){
        return layer >= Layer.shields - 1f && layer <= Layer.shields + 1f;
    }

    private static boolean isBuildBeamLayer(float layer){
        return layer >= Layer.buildBeam - 1f && layer <= Layer.buildBeam + 1f;
    }
}
