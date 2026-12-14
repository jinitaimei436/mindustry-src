package mindustry.world.blocks.liquid;

import mindustry.gen.*;
import mindustry.world.blocks.distribution.*;
import mindustry.world.meta.*;

public class LiquidBridge extends ItemBridge{

    public LiquidBridge(String name){
        super(name);
        hasItems = false;
        hasLiquids = true;
        outputsLiquid = true;
        canOverdrive = false;
        group = BlockGroup.liquids;
        envEnabled = Env.any;
    }

    public class LiquidBridgeBuild extends ItemBridgeBuild{

        @Override
        public void updateTransport(Building other){
            if(warmup >= 0.25f && liquids.currentAmount() > 0f){
                float movedAmt = moveLiquid(other, liquids.current());
                if(movedAmt > 0.05f){
                    moved = true;
                }
                if(movedAmt <= 0.0001f){
                    transportBlockedThisTick = true;
                }
            }
        }

        @Override
        protected boolean isBridgeEmptyForBackoff(int afterItems, float afterLiquid){
            return liquids == null || !liquids.any() || afterLiquid <= 0.0001f;
        }

        @Override
        protected boolean canEnterBridgeBackoff(int beforeItems, int afterItems, float beforeLiquid, float afterLiquid){
            if(!isBridgeSteadyForBackoff()) return false;
            if(liquids == null || !liquids.any() || afterLiquid <= 0.0001f) return true;
            if(!hadValidLink){
                return beforeLiquid - afterLiquid <= 0.0001f;
            }
            if(warmup < 0.25f){
                return warmup == efficiency;
            }
            return transportBlockedThisTick && beforeLiquid - afterLiquid <= 0.0001f;
        }

        @Override
        public void doDump(){
            if(liquids.currentAmount() > 0f){
                dumpLiquid(liquids.current(), 1f);
            }
        }
    }
}
