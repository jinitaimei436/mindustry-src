package mindustry.ai.tactical;

import arc.util.*;
import mindustry.entities.units.*;
import mindustry.gen.*;

/**
 * Layer 4 shell (M1): Whitelist-attached tactical unit controller wrapper.
 *
 * Strictly preserves save-file compatibility and multiplayer synchronization:
 * - {@link #keepState()} returns {@code false} so saves serialize cleanly with zero schema changes.
 * - {@link #isLogicControllable()} returns {@code true} so map LogicAI processors can still take over.
 * - During M1 (before M2 commander & M3 micro engage {@link #tacticalControlActive}), delegates
 *   seamlessly to the original native {@link AIController}.
 */
public class TacticalUnitAI extends AIController{
    /** Original whitelisted vanilla controller (used as safe delegate / fallback). */
    public final @Nullable AIController delegate;
    /** Immutable unit capability profile parsed at attachment time. */
    public final TacticalUnitProfile profile;

    /** Assigned squad ID managed by M2 EnemyTheaterCommander (-1 = unassigned). */
    public int squadId = -1;
    /** Set by M2/M3 once squad coordination and micro control take over movement/targeting. */
    protected boolean tacticalControlActive = false;

    public TacticalUnitAI(@Nullable AIController delegate, TacticalUnitProfile profile){
        this.delegate = delegate;
        this.profile = profile;
    }

    @Override
    public void unit(Unit unit){
        super.unit(unit);
        if(delegate != null){
            delegate.unit(unit);
        }
    }

    @Override
    public boolean keepState(){
        return false;
    }

    @Override
    public boolean isLogicControllable(){
        return true;
    }

    @Override
    public void hit(Bullet bullet){
        if(delegate != null && !tacticalControlActive){
            delegate.hit(bullet);
        }
    }

    @Override
    public void removed(Unit unit){
        if(delegate != null){
            delegate.removed(unit);
        }
        TacticalAIControllerHub.get().onUnitRemoved(this, unit);
    }

    @Override
    public void afterRead(Unit unit){
        if(delegate != null){
            delegate.afterRead(unit);
        }
    }

    @Override
    public void updateUnit(){
        if(unit == null || unit.dead) return;

        // M1 safe delegation: run wrapped native controller until M2/M3 activate tactical micro
        if(!tacticalControlActive){
            if(delegate != null){
                if(delegate.unit() != unit){
                    delegate.unit(unit);
                }
                delegate.updateUnit();
            }
            return;
        }

        // M3 tactical micro lifecycle hook (to be expanded in M3)
        updateVisuals();
        updateTargeting();
        updateMovement();
    }
}
