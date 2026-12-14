package mindustry.graphics;

import mindustry.graphics.RenderOptimizationPolicy.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java JUnit 5 unit tests for RenderOptimizationPolicy:
 * - Mode 0 (Off / Vanilla): zero optimization side effects.
 * - Mode 1 (Standard / Visual-Preserving): lossless FBO skip, light viewport clipping,
 *   dirty chunk budgeting, stationary invalidation throttling, ultra-far conveyor item culling,
 *   and tight micro-spark deduplication without dropping major effects or normal-zoom details.
 * - Mode 2 (Aggressive / Low-End): tighter LOD thresholds, high-density protection,
 *   multi-draw simplification trigger, conveyor freeze/cull, power laser/crack/small-light trimming,
 *   and stricter micro-spark deduplication while protecting important lights and major explosions.
 */
public class RenderOptimizationPolicyTests{

    @Test
    void modeOffMatchesVanillaEverywhere(){
        int off = RenderOptimizationPolicy.MODE_OFF;

        assertEquals(off, RenderOptimizationPolicy.clampMode(-5));
        assertEquals(off, RenderOptimizationPolicy.clampMode(0));
        assertFalse(RenderOptimizationPolicy.isEnabled(off));
        assertFalse(RenderOptimizationPolicy.shouldSkipIdleEffectFbo(off));
        assertFalse(RenderOptimizationPolicy.shouldClipLightsToViewport(off));
        assertEquals(0, RenderOptimizationPolicy.getMaxDirtyChunksPerFrame(off));
        assertEquals(0, RenderOptimizationPolicy.getStaticInvalidationThrottleFrames(off));
        assertEquals(RenderOptimizationPolicy.VANILLA_LOD_THRESHOLD_1, RenderOptimizationPolicy.getLodThreshold1(off), 0.0001f);
        assertEquals(RenderOptimizationPolicy.VANILLA_LOD_THRESHOLD_2, RenderOptimizationPolicy.getLodThreshold2(off), 0.0001f);

        assertTrue(RenderOptimizationPolicy.shouldDrawConveyorItems(off, 0.1f, true));
        assertTrue(RenderOptimizationPolicy.shouldAnimateConveyorBelt(off, 0.1f, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawPowerLasers(off, false, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawPowerLaserCaps(off, 0.2f, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawBridgeSpan(off, false, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawBridgeEndCaps(off, 0.2f, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawBridgeArrows(off, 0.2f, true, true));
        assertFalse(RenderOptimizationPolicy.shouldDrawBridgeArrows(off, 2.5f, false, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawProjectorOverlay(off, true, true));
        assertFalse(RenderOptimizationPolicy.shouldDrawProjectorOverlay(off, false, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawProjectorLines(off, 0.2f, true, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawBlockStatus(off, true, true));
        assertFalse(RenderOptimizationPolicy.shouldSimplifyMultiDraw(off, false, true));
        assertFalse(RenderOptimizationPolicy.shouldSimplifyIdleTurret(off, 0.2f, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawIdleTurretShadow(off, 0.2f, true));
        assertFalse(RenderOptimizationPolicy.shouldUseSimpleTiledLiquid(off, 0.2f, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawBlockCracks(off, false, true));
        assertTrue(RenderOptimizationPolicy.shouldAcceptCircleLight(off, 10f, 0.1f, 9999, false, true));

        EffectDedupTable table = new EffectDedupTable();
        for(int i = 0; i < 10; i++){
            assertTrue(table.shouldAllowEffect(off, 7, 100f, 100f, 12f, 24f, false, false, 9999, 10f, false, true));
        }
    }

    @Test
    void modeStandardPreservesVanillaVisualsWhileApplyingLosslessWins(){
        int std = RenderOptimizationPolicy.MODE_STANDARD;

        assertTrue(RenderOptimizationPolicy.isEnabled(std));
        assertTrue(RenderOptimizationPolicy.shouldSkipIdleEffectFbo(std));
        assertTrue(RenderOptimizationPolicy.shouldClipLightsToViewport(std));
        assertEquals(RenderOptimizationPolicy.STANDARD_MAX_DIRTY_CHUNKS_PER_FRAME, RenderOptimizationPolicy.getMaxDirtyChunksPerFrame(std));
        assertEquals(RenderOptimizationPolicy.STANDARD_STATIC_INVALIDATION_THROTTLE_FRAMES, RenderOptimizationPolicy.getStaticInvalidationThrottleFrames(std));

        // Standard mode NEVER tightens vanilla Lod thresholds or hides normal-zoom details
        assertEquals(RenderOptimizationPolicy.VANILLA_LOD_THRESHOLD_1, RenderOptimizationPolicy.getLodThreshold1(std), 0.0001f);
        assertEquals(RenderOptimizationPolicy.VANILLA_LOD_THRESHOLD_2, RenderOptimizationPolicy.getLodThreshold2(std), 0.0001f);
        assertTrue(RenderOptimizationPolicy.shouldAnimateConveyorBelt(std, 0.2f, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawPowerLasers(std, false, true));
        assertFalse(RenderOptimizationPolicy.shouldSimplifyMultiDraw(std, false, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawBlockCracks(std, false, true));

        // Conveyor items stay visible at close/mid/normal-far zoom, only culled when sub-pixel (< 0.42f)
        assertTrue(RenderOptimizationPolicy.shouldDrawConveyorItems(std, 1.5f, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawConveyorItems(std, 0.5f, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawConveyorItems(std, 0.42f, false));
        assertFalse(RenderOptimizationPolicy.shouldDrawConveyorItems(std, 0.41f, false));
    }

    @Test
    void modeAggressiveProtectsLowEndDevicesAndRespondsToHighDensity(){
        int agg = RenderOptimizationPolicy.MODE_AGGRESSIVE;

        assertEquals(agg, RenderOptimizationPolicy.clampMode(99));
        assertTrue(RenderOptimizationPolicy.getLodThreshold1(agg) > RenderOptimizationPolicy.VANILLA_LOD_THRESHOLD_1);
        assertTrue(RenderOptimizationPolicy.getLodThreshold2(agg) > RenderOptimizationPolicy.VANILLA_LOD_THRESHOLD_2);
        assertEquals(RenderOptimizationPolicy.AGGRESSIVE_MAX_DIRTY_CHUNKS_PER_FRAME, RenderOptimizationPolicy.getMaxDirtyChunksPerFrame(agg));
        assertEquals(RenderOptimizationPolicy.AGGRESSIVE_STATIC_INVALIDATION_THROTTLE_FRAMES, RenderOptimizationPolicy.getStaticInvalidationThrottleFrames(agg));

        assertFalse(RenderOptimizationPolicy.isHighDensity(agg, 799));
        assertTrue(RenderOptimizationPolicy.isHighDensity(agg, 800));
        assertFalse(RenderOptimizationPolicy.isHighDensity(RenderOptimizationPolicy.MODE_STANDARD, 2000));

        // Close zoom & normal density keeps full detail
        assertTrue(RenderOptimizationPolicy.shouldDrawConveyorItems(agg, 1.5f, false));
        assertTrue(RenderOptimizationPolicy.shouldAnimateConveyorBelt(agg, 1.5f, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawPowerLasers(agg, true, false));
        assertFalse(RenderOptimizationPolicy.shouldSimplifyMultiDraw(agg, true, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawBlockCracks(agg, true, false));

        // Mid-far zoom triggers aggressive cuts; pan-sensitive highDensity never snaps lights/glows/multi-draw
        assertFalse(RenderOptimizationPolicy.shouldDrawConveyorItems(agg, 0.90f, false));
        assertFalse(RenderOptimizationPolicy.shouldDrawConveyorItems(agg, 2.0f, true));
        assertFalse(RenderOptimizationPolicy.shouldAnimateConveyorBelt(agg, 0.90f, false));
        assertFalse(RenderOptimizationPolicy.shouldDrawPowerLasers(agg, false, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawPowerLasers(agg, true, true));
        assertTrue(RenderOptimizationPolicy.shouldSimplifyMultiDraw(agg, false, false));
        assertFalse(RenderOptimizationPolicy.shouldSimplifyMultiDraw(agg, true, true));
        assertFalse(RenderOptimizationPolicy.shouldDrawBlockCracks(agg, false, false));
    }

    @Test
    void lightViewportClippingAndProgressiveFadeAvoidFlickerAndPopping(){
        // Viewport [100, 300] x [100, 200]
        assertTrue(RenderOptimizationPolicy.isCircleInViewport(150f, 150f, 10f, 100f, 100f, 300f, 200f));
        assertTrue(RenderOptimizationPolicy.isCircleInViewport(85f, 150f, 20f, 100f, 100f, 300f, 200f));
        assertFalse(RenderOptimizationPolicy.isCircleInViewport(70f, 150f, 20f, 100f, 100f, 300f, 200f));

        assertTrue(RenderOptimizationPolicy.isSegmentInViewport(50f, 150f, 110f, 150f, 4f, 100f, 100f, 300f, 200f));
        assertFalse(RenderOptimizationPolicy.isSegmentInViewport(10f, 10f, 80f, 80f, 5f, 100f, 100f, 300f, 200f));

        int off = RenderOptimizationPolicy.MODE_OFF;
        int std = RenderOptimizationPolicy.MODE_STANDARD;
        int agg = RenderOptimizationPolicy.MODE_AGGRESSIVE;

        // MODE_OFF never fades lights
        assertEquals(1f, RenderOptimizationPolicy.getCircleLightOpacityScale(off, 25f, 0.4f, 5000, 0.2f, true), 1e-5f);

        // No low first-come-first-served cap (56 or 220 must NOT drop static lights and cause quadrant blackouts)
        assertEquals(1f, RenderOptimizationPolicy.getCircleLightOpacityScale(std, 40f, 0.5f, 500, 1.5f, true), 1e-5f);
        assertEquals(1f, RenderOptimizationPolicy.getCircleLightOpacityScale(agg, 60f, 0.5f, 500, 1.8f, true), 1e-5f);

        // Dynamic unit/bullet lights and large important lights (>= 90 radius) never fade even at extreme overview zoom
        assertEquals(1f, RenderOptimizationPolicy.getCircleLightOpacityScale(std, 20f, 0.4f, 500, 0.2f, false), 1e-5f);
        assertEquals(1f, RenderOptimizationPolicy.getCircleLightOpacityScale(agg, 20f, 0.4f, 500, 0.2f, false), 1e-5f);
        assertEquals(1f, RenderOptimizationPolicy.getCircleLightOpacityScale(agg, 120f, 0.7f, 500, 0.2f, true), 1e-5f);

        // Standard mode: small static light (r=40) stays 1.0 when screenRadius >= 44, smoothly fades in (16..44), 0.0 <= 16
        float stdNear = RenderOptimizationPolicy.getCircleLightOpacityScale(std, 40f, 0.5f, 10, 1.2f, true);   // screenR = 48
        float stdMid = RenderOptimizationPolicy.getCircleLightOpacityScale(std, 40f, 0.5f, 10, 0.75f, true);   // screenR = 30
        float stdFar = RenderOptimizationPolicy.getCircleLightOpacityScale(std, 40f, 0.5f, 10, 0.35f, true);   // screenR = 14
        assertEquals(1f, stdNear, 1e-5f);
        assertTrue(stdMid > 0.1f && stdMid < 0.9f);
        assertEquals(0f, stdFar, 1e-5f);

        // Aggressive mode: small static light (r=60) smoothly fades across screenRadius 88 -> 38 (zoom 1.47 -> 0.63)
        float aggNear = RenderOptimizationPolicy.getCircleLightOpacityScale(agg, 60f, 0.5f, 10, 1.6f, true);   // screenR = 96
        float aggMid = RenderOptimizationPolicy.getCircleLightOpacityScale(agg, 60f, 0.5f, 10, 1.05f, true);   // screenR = 63
        float aggFar = RenderOptimizationPolicy.getCircleLightOpacityScale(agg, 60f, 0.5f, 10, 0.55f, true);   // screenR = 33
        assertEquals(1f, aggNear, 1e-5f);
        assertTrue(aggMid > 0.1f && aggMid < 0.9f);
        assertEquals(0f, aggFar, 1e-5f);

        // Emergency runaway ceilings still protect against pathological light spam
        assertEquals(0f, RenderOptimizationPolicy.getCircleLightOpacityScale(std, 40f, 0.5f, RenderOptimizationPolicy.STANDARD_MAX_BLOCK_CIRCLE_LIGHTS, 2.0f, true), 1e-5f);
        assertEquals(1f, RenderOptimizationPolicy.getCircleLightOpacityScale(std, 40f, 0.5f, RenderOptimizationPolicy.STANDARD_MAX_BLOCK_CIRCLE_LIGHTS, 2.0f, false), 1e-5f);
        assertEquals(0f, RenderOptimizationPolicy.getCircleLightOpacityScale(agg, 60f, 0.5f, RenderOptimizationPolicy.AGGRESSIVE_MAX_BLOCK_CIRCLE_LIGHTS, 2.0f, true), 1e-5f);
        assertEquals(1f, RenderOptimizationPolicy.getCircleLightOpacityScale(agg, 40f, 0.5f, RenderOptimizationPolicy.AGGRESSIVE_MAX_BLOCK_CIRCLE_LIGHTS, 2.0f, false), 1e-5f);
    }

    @Test
    void effectDedupDeduplicatesLocalSparksWithoutDroppingMajorOrParentedEffects(){
        EffectDedupTable table = new EffectDedupTable();
        int std = RenderOptimizationPolicy.MODE_STANDARD;
        int agg = RenderOptimizationPolicy.MODE_AGGRESSIVE;

        // First small spark in cell passes; duplicate in same 2x2 tile cell within 2 ticks is suppressed
        assertTrue(table.shouldAllowEffect(std, 42, 100f, 100f, 18f, 32f, false, false, 50, 100f, true, false));
        assertFalse(table.shouldAllowEffect(std, 42, 105f, 104f, 18f, 32f, false, false, 51, 101f, true, false));

        // Different effect ID at same spot still passes
        assertTrue(table.shouldAllowEffect(std, 43, 105f, 104f, 18f, 32f, false, false, 51, 101f, true, false));

        // Same effect ID after 2-tick window passes again
        assertTrue(table.shouldAllowEffect(std, 42, 105f, 104f, 18f, 32f, false, false, 51, 102.5f, true, false));

        // Time reset / map reload (nowTicks < previous) must NEVER falsely suppress
        assertTrue(table.shouldAllowEffect(std, 42, 105f, 104f, 18f, 32f, false, false, 10, 1.0f, true, false));

        // Soft cap drops tiny sparks in Standard (>=450) and Aggressive (>=140)
        assertFalse(table.shouldAllowEffect(std, 99, 500f, 500f, 18f, 32f, false, false, 450, 200f, true, false));
        assertFalse(table.shouldAllowEffect(agg, 99, 500f, 500f, 30f, 70f, false, false, 140, 200f, true, false));

        // Major explosions (lifetime > 40 or clip > 96), parent-attached effects, and critical layers ALWAYS pass even above cap
        assertTrue(table.shouldAllowEffect(agg, 99, 500f, 500f, 60f, 32f, false, false, 500, 200f, false, true));
        assertTrue(table.shouldAllowEffect(agg, 99, 500f, 500f, 18f, 140f, false, false, 500, 200f, false, true));
        assertTrue(table.shouldAllowEffect(agg, 99, 500f, 500f, 18f, 32f, true, false, 500, 200f, false, true));
        assertTrue(table.shouldAllowEffect(agg, 99, 500f, 500f, 18f, 32f, false, true, 500, 200f, false, true));

        // Aggressive mode drops tiny decorative sparks when zoomed out (!lod2)
        assertFalse(table.shouldAllowEffect(agg, 77, 800f, 800f, 20f, 40f, false, false, 10, 300f, false, false));
        assertTrue(table.shouldAllowEffect(agg, 77, 800f, 800f, 20f, 40f, false, false, 10, 300f, true, false));
    }

    @Test
    void phase4TieredBatchReductionRespectsZoomAndMode(){
        int std = RenderOptimizationPolicy.MODE_STANDARD;
        int agg = RenderOptimizationPolicy.MODE_AGGRESSIVE;

        // Standard mode zoomed IN (>= 2.05f): preserves 100% vanilla bridge, power laser, and projector details.
        assertTrue(RenderOptimizationPolicy.shouldDrawBridgeSpan(std, true, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawBridgeEndCaps(std, 1.8f, false));
        assertEquals(1f, RenderOptimizationPolicy.getBridgeArrowAlpha(std, 2.05f, 1f), 1e-5f);
        assertTrue(RenderOptimizationPolicy.shouldDrawPowerLaserCaps(std, 1.8f, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawProjectorOverlay(std, true, true));
        assertEquals(1f, RenderOptimizationPolicy.getProjectorLineAlpha(std, 1.85f, 1f), 1e-5f);
        assertTrue(RenderOptimizationPolicy.shouldDrawBlockStatus(std, true, true));

        // Mid-zoom progressive fade: projector fluorescent squares & bridge arrows smoothly interpolate in (0, 1)
        float midArrowStd = RenderOptimizationPolicy.getBridgeArrowAlpha(std, 1.80f, 1f);
        float midProjStd = RenderOptimizationPolicy.getProjectorLineAlpha(std, 1.60f, 1f);
        assertTrue(midArrowStd > 0.1f && midArrowStd < 0.9f);
        assertTrue(midProjStd > 0.1f && midProjStd < 0.9f);

        // Standard mode zoomed OUT (~1.1f mega-base view): arrows, end-caps, and pulsing projector squares have smoothly faded to 0,
        // while bridge lines, power lines, projector top glow, and status dots remain visible.
        assertTrue(RenderOptimizationPolicy.shouldDrawBridgeSpan(std, false, true));
        assertFalse(RenderOptimizationPolicy.shouldDrawBridgeEndCaps(std, 1.1f, false));
        assertEquals(0f, RenderOptimizationPolicy.getBridgeArrowAlpha(std, 1.1f, 1f), 1e-5f);
        assertFalse(RenderOptimizationPolicy.shouldDrawBridgeArrows(std, 1.1f, true, false));
        assertFalse(RenderOptimizationPolicy.shouldDrawPowerLaserCaps(std, 1.1f, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawProjectorOverlay(std, true, false));
        assertEquals(0f, RenderOptimizationPolicy.getProjectorLineAlpha(std, 1.1f, 1f), 1e-5f);
        assertFalse(RenderOptimizationPolicy.shouldDrawProjectorLines(std, 1.1f, true, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawBlockStatus(std, true, false));

        // Aggressive mode triggers simplification earlier and fades glow regions smoothly with lodAlpha2.
        assertTrue(RenderOptimizationPolicy.AGGRESSIVE_BRIDGE_ARROW_MIN_SCALE > RenderOptimizationPolicy.STANDARD_BRIDGE_ARROW_MIN_SCALE);
        assertTrue(RenderOptimizationPolicy.AGGRESSIVE_BRIDGE_DETAIL_MIN_SCALE > RenderOptimizationPolicy.STANDARD_BRIDGE_DETAIL_MIN_SCALE);
        assertTrue(RenderOptimizationPolicy.AGGRESSIVE_POWER_LASER_CAPS_MIN_SCALE > RenderOptimizationPolicy.STANDARD_POWER_LASER_CAPS_MIN_SCALE);
        assertTrue(RenderOptimizationPolicy.AGGRESSIVE_PROJECTOR_LINES_MIN_SCALE > RenderOptimizationPolicy.STANDARD_PROJECTOR_LINES_MIN_SCALE);
        assertEquals(1f, RenderOptimizationPolicy.getGlowRegionAlpha(std, 0.3f), 1e-5f);
        assertEquals(0.3f, RenderOptimizationPolicy.getGlowRegionAlpha(agg, 0.3f), 1e-5f);

        // Close zoom in Aggressive mode keeps full detail (and panning into highDensity no longer snaps glows/wires).
        assertTrue(RenderOptimizationPolicy.shouldDrawBridgeSpan(agg, true, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawBridgeEndCaps(agg, 2.5f, false));
        assertEquals(1f, RenderOptimizationPolicy.getBridgeArrowAlpha(agg, 2.65f, 1f), 1e-5f);
        assertTrue(RenderOptimizationPolicy.shouldDrawPowerLaserCaps(agg, 2.5f, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawProjectorOverlay(agg, true, false));
        assertEquals(1f, RenderOptimizationPolicy.getProjectorLineAlpha(agg, 2.40f, 1f), 1e-5f);
        assertTrue(RenderOptimizationPolicy.shouldDrawBlockStatus(agg, true, false));

        // Far zoom (!lod2) in Aggressive mode cleanly drops heavy overlays after they have faded out.
        assertFalse(RenderOptimizationPolicy.shouldDrawBridgeSpan(agg, false, false));
        assertFalse(RenderOptimizationPolicy.shouldDrawBridgeEndCaps(agg, 2.0f, false));
        assertEquals(0f, RenderOptimizationPolicy.getBridgeArrowAlpha(agg, 1.9f, 1f), 1e-5f);
        assertFalse(RenderOptimizationPolicy.shouldDrawPowerLaserCaps(agg, 2.0f, false));
        assertFalse(RenderOptimizationPolicy.shouldDrawProjectorOverlay(agg, false, false));
        assertEquals(0f, RenderOptimizationPolicy.getProjectorLineAlpha(agg, 1.7f, 1f), 1e-5f);
        assertFalse(RenderOptimizationPolicy.shouldDrawBlockStatus(agg, false, false));
    }

    @Test
    void normalizeZoomScaleHandlesHighDpiAndEdgeCases(){
        // 1x desktop screen preserves raw zoom scale unchanged.
        assertEquals(0.8f, RenderOptimizationPolicy.normalizeZoomScale(0.8f, 1.0f), 1e-5f);
        assertEquals(4.0f, RenderOptimizationPolicy.normalizeZoomScale(4.0f, 1.0f), 1e-5f);

        // Sub-1x desktop UI scale never inflates logical scale past raw physical pixel scale.
        assertEquals(0.5f, RenderOptimizationPolicy.normalizeZoomScale(0.5f, 0.5f), 1e-5f);

        // High-DPI mobile screen (e.g. Scl.scl(1f) = 2.5~3.0): zoomed-out whole-base view
        // (~1.05 raw px/world) normalizes below vanilla Lod.threshold2 (0.8) and conveyor cutoff (0.42).
        float mobileFar = RenderOptimizationPolicy.normalizeZoomScale(1.05f, 3.0f);
        assertEquals(0.35f, mobileFar, 1e-5f);
        assertTrue(mobileFar < RenderOptimizationPolicy.VANILLA_LOD_THRESHOLD_2);
        assertFalse(RenderOptimizationPolicy.shouldDrawConveyorItems(RenderOptimizationPolicy.MODE_STANDARD, mobileFar, false));

        // High-DPI mobile zoomed-in gameplay (targetscale = Scl.scl(4) -> 12.0 raw) stays at 4.0 logical.
        float mobileNear = RenderOptimizationPolicy.normalizeZoomScale(12.0f, 3.0f);
        assertEquals(4.0f, mobileNear, 1e-5f);
        assertTrue(RenderOptimizationPolicy.shouldDrawBridgeArrows(RenderOptimizationPolicy.MODE_STANDARD, mobileNear, true, false));

        // Guard invalid inputs cleanly without API 24+ Float.isFinite.
        assertEquals(0f, RenderOptimizationPolicy.normalizeZoomScale(0f, 2f), 1e-5f);
        assertEquals(0f, RenderOptimizationPolicy.normalizeZoomScale(-1f, 2f), 1e-5f);
        assertEquals(0f, RenderOptimizationPolicy.normalizeZoomScale(Float.NaN, 2f), 1e-5f);
        assertEquals(0f, RenderOptimizationPolicy.normalizeZoomScale(Float.POSITIVE_INFINITY, 2f), 1e-5f);
        assertEquals(2.0f, RenderOptimizationPolicy.normalizeZoomScale(2.0f, Float.NaN), 1e-5f);
    }

    @Test
    void stage2TurretLiquidAndBridgeThresholdsFollowBalancedStrategy(){
        int off = RenderOptimizationPolicy.MODE_OFF;
        int std = RenderOptimizationPolicy.MODE_STANDARD;
        int agg = RenderOptimizationPolicy.MODE_AGGRESSIVE;

        // MODE_OFF never simplifies idle turrets, turret shadows, or tiled liquids
        assertFalse(RenderOptimizationPolicy.shouldSimplifyIdleTurret(off, 0.5f, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawIdleTurretShadow(off, 0.5f, true));
        assertFalse(RenderOptimizationPolicy.shouldUseSimpleTiledLiquid(off, 0.5f, true));

        // Standard mode at normal mega-base zoom (~1.6f): simplifies idle multi-part turrets,
        // merges 4x4 tiled liquids, hides bridge end-caps, while still keeping turret shadows.
        assertTrue(RenderOptimizationPolicy.shouldSimplifyIdleTurret(std, 1.6f, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawIdleTurretShadow(std, 1.6f, false));
        assertTrue(RenderOptimizationPolicy.shouldUseSimpleTiledLiquid(std, 1.6f, false));
        assertFalse(RenderOptimizationPolicy.shouldDrawBridgeEndCaps(std, 1.6f, false));

        // Standard mode zoomed far out (< 1.15f): also trims tiny idle turret shadows.
        assertFalse(RenderOptimizationPolicy.shouldDrawIdleTurretShadow(std, 1.0f, false));

        // Standard mode zoomed in close (>= 2.2f): restores full multi-part turrets, tiled liquids, and bridge end-caps.
        assertFalse(RenderOptimizationPolicy.shouldSimplifyIdleTurret(std, 2.0f, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawIdleTurretShadow(std, 2.0f, false));
        assertFalse(RenderOptimizationPolicy.shouldUseSimpleTiledLiquid(std, 2.2f, false));
        assertTrue(RenderOptimizationPolicy.shouldDrawBridgeEndCaps(std, 1.8f, false));

        // Aggressive mode uses higher thresholds and activates immediately under highDensity.
        assertTrue(RenderOptimizationPolicy.AGGRESSIVE_TURRET_FULL_PARTS_MIN_SCALE > RenderOptimizationPolicy.STANDARD_TURRET_FULL_PARTS_MIN_SCALE);
        assertTrue(RenderOptimizationPolicy.AGGRESSIVE_TILED_LIQUID_MIN_SCALE > RenderOptimizationPolicy.STANDARD_TILED_LIQUID_MIN_SCALE);
        assertFalse(RenderOptimizationPolicy.shouldSimplifyIdleTurret(agg, 2.8f, false));
        assertTrue(RenderOptimizationPolicy.shouldSimplifyIdleTurret(agg, 2.8f, true));
        assertTrue(RenderOptimizationPolicy.shouldDrawIdleTurretShadow(agg, 2.2f, false));
        assertFalse(RenderOptimizationPolicy.shouldDrawIdleTurretShadow(agg, 2.2f, true));
        assertFalse(RenderOptimizationPolicy.shouldUseSimpleTiledLiquid(agg, 3.0f, false));
        assertTrue(RenderOptimizationPolicy.shouldUseSimpleTiledLiquid(agg, 3.0f, true));
    }
}
