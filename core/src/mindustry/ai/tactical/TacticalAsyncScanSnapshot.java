package mindustry.ai.tactical;

/**
 * Pure-Java zero-GC flat Structure-of-Arrays (SoA) snapshot feeding background Render-Overlap
 * rasterization into {@link TacticalFieldGrid}'s back buffers.
 *
 * <p>Populated on the main thread from pre-filtered building lists and living hostile units,
 * then consumed exclusively on a Render-Overlap worker thread without touching any Arc or
 * Mindustry engine objects.
 *
 * <p>Strictly compatible with Android minSdk = 21.
 */
public final class TacticalAsyncScanSnapshot{

    public static final byte FLAG_AOE_GROUND = 1 << 0;
    public static final byte FLAG_AOE_AIR = 1 << 1;

    private static final int INITIAL_THREAT_CAP = 64;
    private static final int INITIAL_VALUE_CAP = 64;
    private static final int INITIAL_DEFENSE_CAP = 32;
    private static final int INITIAL_MOBILE_CAP = 64;

    private static final int SHRINK_THRESHOLD = 2048;

    public boolean recomputeBait = true;

    // Hostile turret threat discs
    public int threatCount = 0;
    public float[] threatX = new float[INITIAL_THREAT_CAP];
    public float[] threatY = new float[INITIAL_THREAT_CAP];
    public float[] threatRange = new float[INITIAL_THREAT_CAP];
    public float[] threatGroundDps = new float[INITIAL_THREAT_CAP];
    public float[] threatAirDps = new float[INITIAL_THREAT_CAP];
    public byte[] threatFlags = new byte[INITIAL_THREAT_CAP];

    // Hostile building + unit strategic target value stamps
    public int valueCount = 0;
    public float[] valueX = new float[INITIAL_VALUE_CAP];
    public float[] valueY = new float[INITIAL_VALUE_CAP];
    public float[] valueAmount = new float[INITIAL_VALUE_CAP];

    // AI's own active turret friendly defense coverage discs
    public int defenseCount = 0;
    public float[] defenseX = new float[INITIAL_DEFENSE_CAP];
    public float[] defenseY = new float[INITIAL_DEFENSE_CAP];
    public float[] defenseRange = new float[INITIAL_DEFENSE_CAP];
    public float[] defenseDps = new float[INITIAL_DEFENSE_CAP];

    // Living hostile combat unit mobile threat discs
    public int mobileCount = 0;
    public float[] mobileX = new float[INITIAL_MOBILE_CAP];
    public float[] mobileY = new float[INITIAL_MOBILE_CAP];
    public float[] mobileRange = new float[INITIAL_MOBILE_CAP];
    public float[] mobileGroundDps = new float[INITIAL_MOBILE_CAP];
    public float[] mobileAirDps = new float[INITIAL_MOBILE_CAP];

    public void beginCapture(boolean recomputeBait){
        this.recomputeBait = recomputeBait;
        this.threatCount = 0;
        this.valueCount = 0;
        this.defenseCount = 0;
        this.mobileCount = 0;
    }

    public void addThreat(
        float x,
        float y,
        float range,
        float groundDps,
        float airDps,
        boolean groundAoe,
        boolean airAoe
    ){
        if(!isFinite(x) || !isFinite(y) || !isFinite(range) || !isFinite(groundDps) || !isFinite(airDps)) return;
        float safeGround = groundDps > 0.001f ? groundDps : 0f;
        float safeAir = airDps > 0.001f ? airDps : 0f;
        if(safeGround <= 0.001f && safeAir <= 0.001f) return;
        float safeRange = range > 0f ? range : 0f;

        int idx = threatCount;
        if(idx >= threatX.length){
            int cap = threatX.length * 2;
            threatX = copyFloat(threatX, idx, cap);
            threatY = copyFloat(threatY, idx, cap);
            threatRange = copyFloat(threatRange, idx, cap);
            threatGroundDps = copyFloat(threatGroundDps, idx, cap);
            threatAirDps = copyFloat(threatAirDps, idx, cap);
            threatFlags = copyByte(threatFlags, idx, cap);
        }
        threatX[idx] = x;
        threatY[idx] = y;
        threatRange[idx] = safeRange;
        threatGroundDps[idx] = safeGround;
        threatAirDps[idx] = safeAir;
        byte flags = 0;
        if(groundAoe) flags |= FLAG_AOE_GROUND;
        if(airAoe) flags |= FLAG_AOE_AIR;
        threatFlags[idx] = flags;
        threatCount = idx + 1;
    }

    public void addTargetValue(float x, float y, float value){
        if(!isFinite(x) || !isFinite(y) || !isFinite(value) || value <= 0f) return;
        int idx = valueCount;
        if(idx >= valueX.length){
            int cap = valueX.length * 2;
            valueX = copyFloat(valueX, idx, cap);
            valueY = copyFloat(valueY, idx, cap);
            valueAmount = copyFloat(valueAmount, idx, cap);
        }
        valueX[idx] = x;
        valueY[idx] = y;
        valueAmount[idx] = value;
        valueCount = idx + 1;
    }

    public void addFriendlyDefense(float x, float y, float range, float dps){
        if(!isFinite(x) || !isFinite(y) || !isFinite(range) || !isFinite(dps) || dps <= 0.001f) return;
        float safeRange = range > 0f ? range : 0f;
        int idx = defenseCount;
        if(idx >= defenseX.length){
            int cap = defenseX.length * 2;
            defenseX = copyFloat(defenseX, idx, cap);
            defenseY = copyFloat(defenseY, idx, cap);
            defenseRange = copyFloat(defenseRange, idx, cap);
            defenseDps = copyFloat(defenseDps, idx, cap);
        }
        defenseX[idx] = x;
        defenseY[idx] = y;
        defenseRange[idx] = safeRange;
        defenseDps[idx] = dps;
        defenseCount = idx + 1;
    }

    public void addMobileThreat(float x, float y, float range, float groundDps, float airDps){
        if(!isFinite(x) || !isFinite(y) || !isFinite(range) || !isFinite(groundDps) || !isFinite(airDps)) return;
        float safeGround = groundDps > 0.001f ? groundDps : 0f;
        float safeAir = airDps > 0.001f ? airDps : 0f;
        if(safeGround <= 0.001f && safeAir <= 0.001f) return;
        float safeRange = range > 0f ? range : 0f;
        int idx = mobileCount;
        if(idx >= mobileX.length){
            int cap = mobileX.length * 2;
            mobileX = copyFloat(mobileX, idx, cap);
            mobileY = copyFloat(mobileY, idx, cap);
            mobileRange = copyFloat(mobileRange, idx, cap);
            mobileGroundDps = copyFloat(mobileGroundDps, idx, cap);
            mobileAirDps = copyFloat(mobileAirDps, idx, cap);
        }
        mobileX[idx] = x;
        mobileY[idx] = y;
        mobileRange[idx] = safeRange;
        mobileGroundDps[idx] = safeGround;
        mobileAirDps[idx] = safeAir;
        mobileCount = idx + 1;
    }

    /**
     * Worker-thread pure-Java rasterization of all captured threat, defense, mobile threat,
     * target value, and bait suspicion layers into {@code grid}'s back buffers.
     *
     * <p>Touches ONLY {@code grid}'s back buffers (plus read-only {@code buildChurnHeat} /
     * {@code frontBaitSuspicion}), never swapping front/back buffers. Caller must commit on the
     * main thread via {@link TacticalFieldGrid#commitPreparedBackBuffer()} strictly after
     * {@code awaitOverlapWave()}.
     */
    public boolean rasterizeIntoBackBuffer(TacticalFieldGrid grid){
        if(grid == null || grid.getCellCount() <= 0) return false;

        for(int i = 0; i < threatCount; i++){
            byte f = threatFlags[i];
            grid.stampBackThreatCircle(
                threatX[i],
                threatY[i],
                threatRange[i],
                threatGroundDps[i],
                threatAirDps[i],
                (f & FLAG_AOE_GROUND) != 0,
                (f & FLAG_AOE_AIR) != 0
            );
        }

        for(int i = 0; i < valueCount; i++){
            grid.addBackTargetValue(valueX[i], valueY[i], valueAmount[i]);
        }

        for(int i = 0; i < defenseCount; i++){
            grid.stampBackFriendlyDefenseCircle(
                defenseX[i],
                defenseY[i],
                defenseRange[i],
                defenseDps[i]
            );
        }

        for(int i = 0; i < mobileCount; i++){
            grid.stampBackMobileThreatCircle(
                mobileX[i],
                mobileY[i],
                mobileRange[i],
                mobileGroundDps[i],
                mobileAirDps[i]
            );
        }

        grid.prepareBackBaitSuspicion(recomputeBait);
        return true;
    }

    /** Clears counts and shrinks oversized buffers on map unload/reset. */
    public void reset(){
        recomputeBait = true;
        threatCount = 0;
        valueCount = 0;
        defenseCount = 0;
        mobileCount = 0;

        if(threatX.length > SHRINK_THRESHOLD){
            threatX = new float[INITIAL_THREAT_CAP];
            threatY = new float[INITIAL_THREAT_CAP];
            threatRange = new float[INITIAL_THREAT_CAP];
            threatGroundDps = new float[INITIAL_THREAT_CAP];
            threatAirDps = new float[INITIAL_THREAT_CAP];
            threatFlags = new byte[INITIAL_THREAT_CAP];
        }
        if(valueX.length > SHRINK_THRESHOLD){
            valueX = new float[INITIAL_VALUE_CAP];
            valueY = new float[INITIAL_VALUE_CAP];
            valueAmount = new float[INITIAL_VALUE_CAP];
        }
        if(defenseX.length > SHRINK_THRESHOLD){
            defenseX = new float[INITIAL_DEFENSE_CAP];
            defenseY = new float[INITIAL_DEFENSE_CAP];
            defenseRange = new float[INITIAL_DEFENSE_CAP];
            defenseDps = new float[INITIAL_DEFENSE_CAP];
        }
        if(mobileX.length > SHRINK_THRESHOLD){
            mobileX = new float[INITIAL_MOBILE_CAP];
            mobileY = new float[INITIAL_MOBILE_CAP];
            mobileRange = new float[INITIAL_MOBILE_CAP];
            mobileGroundDps = new float[INITIAL_MOBILE_CAP];
            mobileAirDps = new float[INITIAL_MOBILE_CAP];
        }
    }

    private static boolean isFinite(float v){
        return !Float.isNaN(v) && !Float.isInfinite(v);
    }

    private static float[] copyFloat(float[] src, int len, int cap){
        float[] out = new float[cap];
        if(len > 0) System.arraycopy(src, 0, out, 0, len);
        return out;
    }

    private static byte[] copyByte(byte[] src, int len, int cap){
        byte[] out = new byte[cap];
        if(len > 0) System.arraycopy(src, 0, out, 0, len);
        return out;
    }
}
