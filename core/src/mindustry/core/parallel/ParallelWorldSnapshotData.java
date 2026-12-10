package mindustry.core.parallel;

/**
 * Pure-Java Structure-of-Arrays (SoA) flat primitive world snapshot captured once
 * at the end of {@code Logic.update()} and shared across Render-Overlap background
 * consumers (coarse presence grid, tactical AI scanner, turret/mend pre-solver).
 *
 * <p>Pre-allocated and dynamically grown in place for zero steady-state GC.
 * Strictly Android minSdk 21 compatible and zero Arc/Mindustry dependencies.
 */
public final class ParallelWorldSnapshotData{

    // ---- Unit bit flags ----
    public static final byte FLAG_UNIT_GROUNDED = 1 << 0;
    public static final byte FLAG_UNIT_TARGETABLE_GROUND = 1 << 1;
    public static final byte FLAG_UNIT_TARGETABLE_AIR = 1 << 2;
    public static final byte FLAG_UNIT_TIMED_KILL = 1 << 3;
    public static final byte FLAG_UNIT_BOSS = 1 << 4;
    public static final byte FLAG_UNIT_DAMAGED = 1 << 5;

    // ---- Building bit flags ----
    public static final byte FLAG_BUILD_DAMAGED = 1 << 0;
    public static final byte FLAG_BUILD_HEAL_SUPPRESSED = 1 << 1;
    public static final byte FLAG_BUILD_TURRET = 1 << 2;
    public static final byte FLAG_BUILD_UNDER_CONSTRUCT = 1 << 3;
    public static final byte FLAG_BUILD_TARGETABLE = 1 << 4;
    public static final byte FLAG_BUILD_UNDER_BULLETS = 1 << 5;
    public static final byte FLAG_BUILD_REPAIR_TURRET = 1 << 6;

    private static final int INITIAL_UNIT_CAPACITY = 256;
    private static final int INITIAL_BUILDING_CAPACITY = 512;
    private static final int SHRINK_UNIT_THRESHOLD = 4096;
    private static final int SHRINK_BUILDING_THRESHOLD = 16384;

    public int worldTilesW = 0;
    public int worldTilesH = 0;
    public long updateId = -1L;
    public int derelictTeamId = 0;
    public boolean coreCapture = false;

    public boolean hasUnits = false;
    public boolean hasBuildings = false;

    // ---- Units SoA ----
    public int unitCount = 0;
    public int[] unitIds = new int[INITIAL_UNIT_CAPACITY];
    public short[] unitTeams = new short[INITIAL_UNIT_CAPACITY];
    public float[] unitX = new float[INITIAL_UNIT_CAPACITY];
    public float[] unitY = new float[INITIAL_UNIT_CAPACITY];
    public float[] unitHitSize = new float[INITIAL_UNIT_CAPACITY];
    public float[] unitHealth = new float[INITIAL_UNIT_CAPACITY];
    public float[] unitMaxHealth = new float[INITIAL_UNIT_CAPACITY];
    public float[] unitTargetPriority = new float[INITIAL_UNIT_CAPACITY];
    public float[] unitArmor = new float[INITIAL_UNIT_CAPACITY];
    public float[] unitShield = new float[INITIAL_UNIT_CAPACITY];
    public byte[] unitFlags = new byte[INITIAL_UNIT_CAPACITY];

    // ---- Buildings SoA ----
    public int buildingCount = 0;
    public int[] buildingIds = new int[INITIAL_BUILDING_CAPACITY];
    public short[] buildingTeams = new short[INITIAL_BUILDING_CAPACITY];
    public short[] buildingTileX = new short[INITIAL_BUILDING_CAPACITY];
    public short[] buildingTileY = new short[INITIAL_BUILDING_CAPACITY];
    public float[] buildingX = new float[INITIAL_BUILDING_CAPACITY];
    public float[] buildingY = new float[INITIAL_BUILDING_CAPACITY];
    public float[] buildingHitSize = new float[INITIAL_BUILDING_CAPACITY];
    public float[] buildingHealth = new float[INITIAL_BUILDING_CAPACITY];
    public float[] buildingMaxHealth = new float[INITIAL_BUILDING_CAPACITY];
    public float[] buildingPriority = new float[INITIAL_BUILDING_CAPACITY];
    public byte[] buildingFlags = new byte[INITIAL_BUILDING_CAPACITY];

    public void beginFrame(int worldW, int worldH, long frameUpdateId){
        beginFrame(worldW, worldH, frameUpdateId, 0, false);
    }

    public void beginFrame(int worldW, int worldH, long frameUpdateId, int derelictId, boolean allowCoreCapture){
        this.worldTilesW = worldW;
        this.worldTilesH = worldH;
        this.updateId = frameUpdateId;
        this.derelictTeamId = derelictId;
        this.coreCapture = allowCoreCapture;
        this.unitCount = 0;
        this.buildingCount = 0;
        this.hasUnits = false;
        this.hasBuildings = false;
    }

    public void ensureUnitCapacity(int required){
        if(unitIds.length >= required) return;
        int newCap = Math.max(required, unitIds.length * 2);
        unitIds = copyInt(unitIds, unitCount, newCap);
        unitTeams = copyShort(unitTeams, unitCount, newCap);
        unitX = copyFloat(unitX, unitCount, newCap);
        unitY = copyFloat(unitY, unitCount, newCap);
        unitHitSize = copyFloat(unitHitSize, unitCount, newCap);
        unitHealth = copyFloat(unitHealth, unitCount, newCap);
        unitMaxHealth = copyFloat(unitMaxHealth, unitCount, newCap);
        unitTargetPriority = copyFloat(unitTargetPriority, unitCount, newCap);
        unitArmor = copyFloat(unitArmor, unitCount, newCap);
        unitShield = copyFloat(unitShield, unitCount, newCap);
        unitFlags = copyByte(unitFlags, unitCount, newCap);
    }

    public int addUnit(
        int id,
        int teamId,
        float x,
        float y,
        float hitSize,
        float health,
        float maxHealth,
        byte flags
    ){
        return addUnit(id, teamId, x, y, hitSize, health, maxHealth, 0f, 0f, 0f, flags);
    }

    public int addUnit(
        int id,
        int teamId,
        float x,
        float y,
        float hitSize,
        float health,
        float maxHealth,
        float targetPriority,
        float armor,
        float shield,
        byte flags
    ){
        int idx = unitCount;
        if(idx >= unitIds.length){
            ensureUnitCapacity(idx + 1);
        }
        unitIds[idx] = id;
        unitTeams[idx] = (short)teamId;
        unitX[idx] = x;
        unitY[idx] = y;
        unitHitSize[idx] = hitSize;
        unitHealth[idx] = health;
        unitMaxHealth[idx] = maxHealth;
        unitTargetPriority[idx] = targetPriority;
        unitArmor[idx] = armor;
        unitShield[idx] = shield;
        unitFlags[idx] = flags;
        unitCount = idx + 1;
        return idx;
    }

    public void ensureBuildingCapacity(int required){
        if(buildingIds.length >= required) return;
        int newCap = Math.max(required, buildingIds.length * 2);
        buildingIds = copyInt(buildingIds, buildingCount, newCap);
        buildingTeams = copyShort(buildingTeams, buildingCount, newCap);
        buildingTileX = copyShort(buildingTileX, buildingCount, newCap);
        buildingTileY = copyShort(buildingTileY, buildingCount, newCap);
        buildingX = copyFloat(buildingX, buildingCount, newCap);
        buildingY = copyFloat(buildingY, buildingCount, newCap);
        buildingHitSize = copyFloat(buildingHitSize, buildingCount, newCap);
        buildingHealth = copyFloat(buildingHealth, buildingCount, newCap);
        buildingMaxHealth = copyFloat(buildingMaxHealth, buildingCount, newCap);
        buildingPriority = copyFloat(buildingPriority, buildingCount, newCap);
        buildingFlags = copyByte(buildingFlags, buildingCount, newCap);
    }

    public int addBuilding(
        int id,
        int teamId,
        int tileX,
        int tileY,
        float x,
        float y,
        float health,
        float maxHealth,
        byte flags
    ){
        return addBuilding(id, teamId, tileX, tileY, x, y, 8f, health, maxHealth, 0f, flags);
    }

    public int addBuilding(
        int id,
        int teamId,
        int tileX,
        int tileY,
        float x,
        float y,
        float hitSize,
        float health,
        float maxHealth,
        float priority,
        byte flags
    ){
        int idx = buildingCount;
        if(idx >= buildingIds.length){
            ensureBuildingCapacity(idx + 1);
        }
        buildingIds[idx] = id;
        buildingTeams[idx] = (short)teamId;
        buildingTileX[idx] = (short)tileX;
        buildingTileY[idx] = (short)tileY;
        buildingX[idx] = x;
        buildingY[idx] = y;
        buildingHitSize[idx] = hitSize;
        buildingHealth[idx] = health;
        buildingMaxHealth[idx] = maxHealth;
        buildingPriority[idx] = priority;
        buildingFlags[idx] = flags;
        buildingCount = idx + 1;
        return idx;
    }

    /** Clears frame counts and releases oversized buffers after map unload/reset. */
    public void reset(){
        worldTilesW = 0;
        worldTilesH = 0;
        updateId = -1L;
        derelictTeamId = 0;
        coreCapture = false;
        unitCount = 0;
        buildingCount = 0;
        hasUnits = false;
        hasBuildings = false;

        if(unitIds.length > SHRINK_UNIT_THRESHOLD){
            unitIds = new int[INITIAL_UNIT_CAPACITY];
            unitTeams = new short[INITIAL_UNIT_CAPACITY];
            unitX = new float[INITIAL_UNIT_CAPACITY];
            unitY = new float[INITIAL_UNIT_CAPACITY];
            unitHitSize = new float[INITIAL_UNIT_CAPACITY];
            unitHealth = new float[INITIAL_UNIT_CAPACITY];
            unitMaxHealth = new float[INITIAL_UNIT_CAPACITY];
            unitTargetPriority = new float[INITIAL_UNIT_CAPACITY];
            unitArmor = new float[INITIAL_UNIT_CAPACITY];
            unitShield = new float[INITIAL_UNIT_CAPACITY];
            unitFlags = new byte[INITIAL_UNIT_CAPACITY];
        }
        if(buildingIds.length > SHRINK_BUILDING_THRESHOLD){
            buildingIds = new int[INITIAL_BUILDING_CAPACITY];
            buildingTeams = new short[INITIAL_BUILDING_CAPACITY];
            buildingTileX = new short[INITIAL_BUILDING_CAPACITY];
            buildingTileY = new short[INITIAL_BUILDING_CAPACITY];
            buildingX = new float[INITIAL_BUILDING_CAPACITY];
            buildingY = new float[INITIAL_BUILDING_CAPACITY];
            buildingHitSize = new float[INITIAL_BUILDING_CAPACITY];
            buildingHealth = new float[INITIAL_BUILDING_CAPACITY];
            buildingMaxHealth = new float[INITIAL_BUILDING_CAPACITY];
            buildingPriority = new float[INITIAL_BUILDING_CAPACITY];
            buildingFlags = new byte[INITIAL_BUILDING_CAPACITY];
        }
    }

    private static int[] copyInt(int[] src, int len, int newCap){
        int[] out = new int[newCap];
        if(len > 0) System.arraycopy(src, 0, out, 0, len);
        return out;
    }

    private static short[] copyShort(short[] src, int len, int newCap){
        short[] out = new short[newCap];
        if(len > 0) System.arraycopy(src, 0, out, 0, len);
        return out;
    }

    private static float[] copyFloat(float[] src, int len, int newCap){
        float[] out = new float[newCap];
        if(len > 0) System.arraycopy(src, 0, out, 0, len);
        return out;
    }

    private static byte[] copyByte(byte[] src, int len, int newCap){
        byte[] out = new byte[newCap];
        if(len > 0) System.arraycopy(src, 0, out, 0, len);
        return out;
    }
}
