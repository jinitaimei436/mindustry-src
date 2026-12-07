package mindustry.ai.tactical;

/**
 * Movement domains and compact per-cell tactical flags for the 4x4 coarse grid.
 * Matches Mindustry's 5 physical traversal models (Ground, Hover, Legs, Naval, Air).
 */
public enum TacticalDomain{
    GROUND(0, 1 << 0, false),
    HOVER(1, 1 << 1, false),
    LEGS(2, 1 << 2, false),
    NAVAL(3, 1 << 3, false),
    AIR(4, 1 << 4, true);

    /** Passability flag bitmasks stored in {@link TacticalFieldGrid}'s cell flags byte array. */
    public static final int PASS_GROUND = 1 << 0;
    public static final int PASS_HOVER = 1 << 1;
    public static final int PASS_LEGS = 1 << 2;
    public static final int PASS_NAVAL = 1 << 3;
    public static final int PASS_AIR = 1 << 4;
    /** Set when the coarse cell contains hostile player walls/buildings that may require breaching. */
    public static final int FLAG_HOSTILE_WALL = 1 << 5;

    /** AOE hazard bitmask values stored in {@link TacticalFieldGrid}'s AOE hazard byte array. */
    public static final byte AOE_NONE = 0;
    public static final byte AOE_GROUND = 1 << 0;
    public static final byte AOE_AIR = 1 << 1;

    public static final TacticalDomain[] ALL = values();

    public final int index;
    public final int passMask;
    public final boolean usesAirThreat;

    TacticalDomain(int index, int passMask, boolean usesAirThreat){
        this.index = index;
        this.passMask = passMask;
        this.usesAirThreat = usesAirThreat;
    }
}
