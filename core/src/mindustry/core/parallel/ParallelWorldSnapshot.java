package mindustry.core.parallel;

import mindustry.core.PerfDetailProfiler;
import mindustry.game.Team;
import mindustry.game.Teams.TeamData;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.TimedKillc;
import mindustry.gen.Unit;
import mindustry.world.blocks.ConstructBlock;
import mindustry.world.blocks.defense.turrets.BaseTurret;
import mindustry.world.blocks.units.RepairTurret;

import java.util.Arrays;

import static mindustry.Vars.state;
import static mindustry.Vars.world;

/**
 * Runtime Mindustry snapshot capturer backing the Render-Overlap golden window at the end
 * of {@code Logic.update()}.
 *
 * <p>Captures only the sections requested by active consumers on a given frame (units and/or
 * buildings), and clears any retained object references inside a mandatory
 * {@link ParallelFrameScheduler#registerDrainHook(Runnable)} drain hook so map switches
 * never leak stale {@link Unit} or {@link Building} references.
 */
public final class ParallelWorldSnapshot{

    private static final ParallelWorldSnapshot INSTANCE = new ParallelWorldSnapshot();
    private static boolean drainHookRegistered = false;

    public final ParallelWorldSnapshotData data = new ParallelWorldSnapshotData();

    // Optional parallel object reference tables (populated only when captureRefs == true).
    public Unit[] unitRefs = new Unit[256];
    public Building[] buildingRefs = new Building[512];
    private int highWaterUnitRefs = 0;
    private int highWaterBuildingRefs = 0;

    private ParallelWorldSnapshot(){
    }

    public static ParallelWorldSnapshot get(){
        return INSTANCE;
    }

    public static void init(){
        if(drainHookRegistered) return;
        drainHookRegistered = true;
        ParallelFrameScheduler.registerDrainHook(new Runnable(){
            @Override
            public void run(){
                INSTANCE.clearAll();
            }
        });
    }

    /**
     * Captures a compact SoA snapshot on the main thread right after {@code Logic.update()}
     * finishes and before the Render-Overlap wave is dispatched.
     */
    public ParallelWorldSnapshotData capture(
        boolean captureUnits,
        boolean captureBuildings,
        boolean captureUnitRefs,
        boolean captureBuildingRefs
    ){
        if(world == null || state == null || world.isInvalidMap()){
            data.reset();
            return data;
        }

        int w = world.width();
        int h = world.height();
        if(w <= 0 || h <= 0){
            data.reset();
            return data;
        }

        boolean coreCapture = state.rules != null && state.rules.coreCapture;
        data.beginFrame(w, h, state.updateId, Team.derelict.id, coreCapture);
        PerfDetailProfiler.recordSnapshotCapture();

        if(captureUnits){
            captureUnitsInternal(captureUnitRefs);
        }else if(highWaterUnitRefs > 0){
            Arrays.fill(unitRefs, 0, highWaterUnitRefs, null);
            highWaterUnitRefs = 0;
        }

        if(captureBuildings){
            captureBuildingsInternal(captureBuildingRefs);
        }else if(highWaterBuildingRefs > 0){
            Arrays.fill(buildingRefs, 0, highWaterBuildingRefs, null);
            highWaterBuildingRefs = 0;
        }

        return data;
    }

    private void captureUnitsInternal(boolean captureRefs){
        if(Groups.unit == null){
            if(highWaterUnitRefs > 0){
                Arrays.fill(unitRefs, 0, highWaterUnitRefs, null);
                highWaterUnitRefs = 0;
            }
            data.hasUnits = true;
            return;
        }

        int estimated = Groups.unit.size();
        if(estimated > 0){
            data.ensureUnitCapacity(estimated);
            if(captureRefs && unitRefs.length < estimated){
                unitRefs = new Unit[Math.max(estimated, unitRefs.length * 2)];
            }
        }

        for(int i = 0; i < estimated; i++){
            Unit u = Groups.unit.index(i);
            if(u == null || u.dead() || u.team == null) continue;

            byte flags = 0;
            boolean grounded = u.isGrounded();
            if(grounded){
                flags |= ParallelWorldSnapshotData.FLAG_UNIT_GROUNDED;
            }
            if(u.type != null && u.targetable(Team.derelict)){
                if(grounded){
                    flags |= ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_GROUND;
                }else{
                    flags |= ParallelWorldSnapshotData.FLAG_UNIT_TARGETABLE_AIR;
                }
            }
            if(u instanceof TimedKillc){
                flags |= ParallelWorldSnapshotData.FLAG_UNIT_TIMED_KILL;
            }
            if(u.isBoss()){
                flags |= ParallelWorldSnapshotData.FLAG_UNIT_BOSS;
            }
            if(u.damaged()){
                flags |= ParallelWorldSnapshotData.FLAG_UNIT_DAMAGED;
            }

            float prio = u.type != null ? u.type.targetPriority : 0f;
            int idx = data.addUnit(
                u.id,
                u.team.id,
                u.x,
                u.y,
                u.hitSize,
                u.health,
                u.maxHealth,
                prio,
                u.armor,
                u.shield,
                flags
            );
            if(captureRefs){
                if(idx >= unitRefs.length){
                    unitRefs = Arrays.copyOf(unitRefs, Math.max(idx + 1, unitRefs.length * 2));
                }
                unitRefs[idx] = u;
            }
        }

        if(captureRefs){
            int used = data.unitCount;
            if(highWaterUnitRefs > used){
                Arrays.fill(unitRefs, used, highWaterUnitRefs, null);
            }
            highWaterUnitRefs = used;
        }else if(highWaterUnitRefs > 0){
            Arrays.fill(unitRefs, 0, highWaterUnitRefs, null);
            highWaterUnitRefs = 0;
        }

        data.hasUnits = true;
    }

    private void captureBuildingsInternal(boolean captureRefs){
        if(state.teams == null){
            data.hasBuildings = true;
            return;
        }

        var teams = state.teams.present.size > 0 ? state.teams.present : state.teams.getActive();
        int estimated = 0;
        for(int t = 0; t < teams.size; t++){
            TeamData td = teams.get(t);
            if(td != null && td.buildings != null){
                estimated += td.buildings.size;
            }
        }

        if(estimated > 0){
            data.ensureBuildingCapacity(estimated);
            if(captureRefs && buildingRefs.length < estimated){
                buildingRefs = new Building[Math.max(estimated, buildingRefs.length * 2)];
            }
        }

        for(int t = 0; t < teams.size; t++){
            TeamData td = teams.get(t);
            if(td == null || td.team == null || td.buildings == null) continue;
            int teamId = td.team.id;
            var builds = td.buildings;
            for(int i = 0, n = builds.size; i < n; i++){
                Building b = builds.get(i);
                if(b == null || b.dead()) continue;

                byte flags = 0;
                if(b.damaged()){
                    flags |= ParallelWorldSnapshotData.FLAG_BUILD_DAMAGED;
                }
                if(b.block != null && b.isHealSuppressed()){
                    flags |= ParallelWorldSnapshotData.FLAG_BUILD_HEAL_SUPPRESSED;
                }
                if(b.block instanceof BaseTurret){
                    flags |= ParallelWorldSnapshotData.FLAG_BUILD_TURRET;
                }
                if(b instanceof ConstructBlock.ConstructBuild){
                    flags |= ParallelWorldSnapshotData.FLAG_BUILD_UNDER_CONSTRUCT;
                }
                if(b.block != null && b.block.targetable){
                    flags |= ParallelWorldSnapshotData.FLAG_BUILD_TARGETABLE;
                }
                if(b.block != null && b.block.underBullets){
                    flags |= ParallelWorldSnapshotData.FLAG_BUILD_UNDER_BULLETS;
                }
                if(b instanceof RepairTurret.RepairPointBuild){
                    flags |= ParallelWorldSnapshotData.FLAG_BUILD_REPAIR_TURRET;
                }

                float prio = b.block != null ? b.block.priority : 0f;
                int idx = data.addBuilding(
                    b.id,
                    teamId,
                    b.tileX(),
                    b.tileY(),
                    b.x,
                    b.y,
                    b.hitSize(),
                    b.health,
                    b.maxHealth,
                    prio,
                    flags
                );
                if(captureRefs){
                    if(idx >= buildingRefs.length){
                        buildingRefs = Arrays.copyOf(buildingRefs, Math.max(idx + 1, buildingRefs.length * 2));
                    }
                    buildingRefs[idx] = b;
                }
            }
        }

        if(captureRefs){
            int used = data.buildingCount;
            if(highWaterBuildingRefs > used){
                Arrays.fill(buildingRefs, used, highWaterBuildingRefs, null);
            }
            highWaterBuildingRefs = used;
        }else if(highWaterBuildingRefs > 0){
            Arrays.fill(buildingRefs, 0, highWaterBuildingRefs, null);
            highWaterBuildingRefs = 0;
        }

        data.hasBuildings = true;
    }

    /** Called on main thread after all parallel workers have drained. */
    public void clearAll(){
        data.reset();
        if(highWaterUnitRefs > 0){
            Arrays.fill(unitRefs, 0, highWaterUnitRefs, null);
            highWaterUnitRefs = 0;
        }
        if(highWaterBuildingRefs > 0){
            Arrays.fill(buildingRefs, 0, highWaterBuildingRefs, null);
            highWaterBuildingRefs = 0;
        }
        if(unitRefs.length > 4096){
            unitRefs = new Unit[256];
        }
        if(buildingRefs.length > 16384){
            buildingRefs = new Building[512];
        }
    }
}
