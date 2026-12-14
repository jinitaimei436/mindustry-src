package mindustry.ai.tactical;

import java.util.*;

/**
 * Layer 2: Pure-Java zero-GC coarse-grid weighted A* pathfinder with global 1-per-frame throttling.
 *
 * Plans squad-level macro waypoint routes across {@link TacticalFieldGrid}'s 4x4 downsampled grid,
 * balancing distance, domain-specific threat, casualty memory, and hostile wall breach cost.
 *
 * Strictly compatible with Android minSdk = 21 (no API 24+ collection or math helpers).
 */
public class TacticalPathSolver{
    public static final int DEFAULT_MAX_EXPANDED_NODES = 1200;
    private static final float SQRT2 = 1.4142135f;
    private static final float DIAG_EXTRA = SQRT2 - 1f;

    private static final int[] DIR_X = {1, -1, 0, 0, 1, 1, -1, -1};
    private static final int[] DIR_Y = {0, 0, 1, -1, 1, -1, 1, -1};
    private static final float[] DIR_COST = {1f, 1f, 1f, 1f, SQRT2, SQRT2, SQRT2, SQRT2};

    /** Reusable path output container owned by a squad or caller (zero per-search allocation). */
    public static class TacticalPathResult{
        public float[] worldX = new float[32];
        public float[] worldY = new float[32];
        public boolean[] requiresBreach = new boolean[32];
        public int length = 0;
        public boolean reachedGoal = false;
        public boolean hasBreachOnPath = false;
        public int expandedNodes = 0;
        public float totalCost = 0f;

        public void reset(){
            length = 0;
            reachedGoal = false;
            hasBreachOnPath = false;
            expandedNodes = 0;
            totalCost = 0f;
        }

        public void ensureCapacity(int cap){
            if(worldX.length >= cap) return;
            int next = Math.max(cap, worldX.length * 2);
            worldX = Arrays.copyOf(worldX, next);
            worldY = Arrays.copyOf(worldY, next);
            requiresBreach = Arrays.copyOf(requiresBreach, next);
        }

        void append(float wx, float wy, boolean breach){
            ensureCapacity(length + 1);
            worldX[length] = wx;
            worldY[length] = wy;
            requiresBreach[length] = breach;
            length++;
        }

        /** Zero-GC deep copy used when promoting a candidate path over a committed route (M4). */
        public void copyFrom(TacticalPathResult other){
            if(other == null || other == this) return;
            ensureCapacity(other.length);
            if(other.length > 0){
                System.arraycopy(other.worldX, 0, worldX, 0, other.length);
                System.arraycopy(other.worldY, 0, worldY, 0, other.length);
                System.arraycopy(other.requiresBreach, 0, requiresBreach, 0, other.length);
            }
            this.length = other.length;
            this.reachedGoal = other.reachedGoal;
            this.hasBreachOnPath = other.hasBreachOnPath;
            this.expandedNodes = other.expandedNodes;
            this.totalCost = other.totalCost;
        }
    }

    /** Optional completion listener invoked when a queued request finishes. */
    public interface PathCallback{
        void onPathComputed(int squadId, TacticalPathResult result);
    }

    private static final class PathRequest{
        int squadId;
        TacticalDomain domain;
        float startX;
        float startY;
        float goalX;
        float goalY;
        float threatWeight;
        float casualtyWeight;
        float breachWeight;
        float baitWeight;
        int maxExpandedNodes;
        TacticalPathResult targetResult;
        PathCallback callback;
    }

    // Reusable A* primitive buffers (lazily resized with grid.getCellCount())
    private float[] gScore = new float[0];
    private float[] fScore = new float[0];
    private int[] parent = new int[0];
    private int[] visitStamp = new int[0];
    private int[] closedStamp = new int[0];
    private int[] heapNodes = new int[0];
    private int[] heapPos = new int[0];
    private int[] rawPathCells = new int[64];
    private int heapSize = 0;
    private int searchStamp = 1;

    // Reusable scratch output for snap-to-passable helper
    private final int[] snapOut = new int[2];

    // Throttled FIFO squad path queue (deduplicated by squadId)
    private PathRequest[] queue = new PathRequest[64];
    private int queueCount = 0;

    // Render-Overlap async single-slot staging (zero GC; worker writes ONLY to asyncStagingResult)
    private final PathRequest activeAsyncReq = new PathRequest();
    private final TacticalPathResult asyncStagingResult = new TacticalPathResult();
    private TacticalFieldGrid activeAsyncGrid = null;
    private boolean asyncInFlight = false;
    private boolean asyncCanceled = false;
    private volatile boolean asyncCompleted = false;

    public TacticalPathSolver(){
        for(int i = 0; i < queue.length; i++){
            queue[i] = new PathRequest();
        }
    }

    /**
     * Enqueues (or updates in-place if {@code squadId} is already queued) a squad path request.
     * Call {@link #processOneRequest(TacticalFieldGrid)} once per frame to enforce global throttling.
     */
    public void submitRequest(
        int squadId,
        TacticalDomain domain,
        float startX,
        float startY,
        float goalX,
        float goalY,
        float threatWeight,
        float casualtyWeight,
        float breachWeight,
        TacticalPathResult targetResult,
        PathCallback callback
    ){
        submitRequest(
            squadId, domain, startX, startY, goalX, goalY,
            threatWeight, casualtyWeight, breachWeight, 0f,
            DEFAULT_MAX_EXPANDED_NODES, targetResult, callback
        );
    }

    public void submitRequest(
        int squadId,
        TacticalDomain domain,
        float startX,
        float startY,
        float goalX,
        float goalY,
        float threatWeight,
        float casualtyWeight,
        float breachWeight,
        int maxExpandedNodes,
        TacticalPathResult targetResult,
        PathCallback callback
    ){
        submitRequest(
            squadId, domain, startX, startY, goalX, goalY,
            threatWeight, casualtyWeight, breachWeight, 0f,
            maxExpandedNodes, targetResult, callback
        );
    }

    public void submitRequest(
        int squadId,
        TacticalDomain domain,
        float startX,
        float startY,
        float goalX,
        float goalY,
        float threatWeight,
        float casualtyWeight,
        float breachWeight,
        float baitWeight,
        int maxExpandedNodes,
        TacticalPathResult targetResult,
        PathCallback callback
    ){
        if(domain == null || targetResult == null) return;

        // If an older async solve for this same squadId is currently in-flight, supersede it
        // so the stale callback cannot overwrite this newer request or clear pathQueued prematurely.
        if(asyncInFlight && activeAsyncReq.squadId == squadId){
            asyncCanceled = true;
        }

        // Deduplicate by squadId: update existing pending slot in place
        for(int i = 0; i < queueCount; i++){
            if(queue[i].squadId == squadId){
                fillRequest(queue[i], squadId, domain, startX, startY, goalX, goalY,
                    threatWeight, casualtyWeight, breachWeight, baitWeight, maxExpandedNodes, targetResult, callback);
                return;
            }
        }

        if(queueCount >= queue.length){
            int oldLen = queue.length;
            PathRequest[] grown = new PathRequest[oldLen * 2];
            System.arraycopy(queue, 0, grown, 0, oldLen);
            for(int i = oldLen; i < grown.length; i++){
                grown[i] = new PathRequest();
            }
            queue = grown;
        }

        fillRequest(queue[queueCount], squadId, domain, startX, startY, goalX, goalY,
            threatWeight, casualtyWeight, breachWeight, baitWeight, maxExpandedNodes, targetResult, callback);
        queueCount++;
    }

    private static void fillRequest(
        PathRequest req,
        int squadId,
        TacticalDomain domain,
        float startX,
        float startY,
        float goalX,
        float goalY,
        float threatWeight,
        float casualtyWeight,
        float breachWeight,
        float baitWeight,
        int maxExpandedNodes,
        TacticalPathResult targetResult,
        PathCallback callback
    ){
        req.squadId = squadId;
        req.domain = domain;
        req.startX = startX;
        req.startY = startY;
        req.goalX = goalX;
        req.goalY = goalY;
        req.threatWeight = Math.max(0f, threatWeight);
        req.casualtyWeight = Math.max(0f, casualtyWeight);
        req.breachWeight = Math.max(0f, breachWeight);
        req.baitWeight = Math.max(0f, baitWeight);
        req.maxExpandedNodes = maxExpandedNodes > 0 ? maxExpandedNodes : DEFAULT_MAX_EXPANDED_NODES;
        req.targetResult = targetResult;
        req.callback = callback;
    }

    /**
     * Pops and solves at most ONE queued squad path request on the current frame.
     *
     * @return {@code true} if a request was processed, {@code false} if the queue was empty.
     */
    public boolean processOneRequest(TacticalFieldGrid grid){
        if(queueCount <= 0 || grid == null || grid.getCellCount() <= 0) return false;

        PathRequest head = queue[0];
        // Shift remaining slots left and recycle the head instance at the tail (zero GC)
        for(int i = 1; i < queueCount; i++){
            queue[i - 1] = queue[i];
        }
        queueCount--;
        queue[queueCount] = head;

        TacticalPathResult res = head.targetResult;
        PathCallback cb = head.callback;
        int sid = head.squadId;

        findPath(
            grid,
            head.domain,
            head.startX,
            head.startY,
            head.goalX,
            head.goalY,
            head.threatWeight,
            head.casualtyWeight,
            head.breachWeight,
            head.baitWeight,
            head.maxExpandedNodes,
            res
        );

        // Clear references so completed targets/callbacks can be GC'd if a squad disbands
        head.targetResult = null;
        head.callback = null;

        if(cb != null){
            cb.onPathComputed(sid, res);
        }
        return true;
    }

    /**
     * Main-thread Render-Overlap stage step: pops the head queued request into an isolated
     * async slot without touching the squad's live {@link TacticalPathResult}.
     *
     * @return {@code true} if a request was staged for background execution.
     */
    public boolean prepareAsyncRequest(TacticalFieldGrid grid){
        if(asyncInFlight || queueCount <= 0 || grid == null || grid.getCellCount() <= 0) return false;

        PathRequest head = queue[0];
        for(int i = 1; i < queueCount; i++){
            queue[i - 1] = queue[i];
        }
        queueCount--;
        queue[queueCount] = head;

        fillRequest(
            activeAsyncReq,
            head.squadId,
            head.domain,
            head.startX,
            head.startY,
            head.goalX,
            head.goalY,
            head.threatWeight,
            head.casualtyWeight,
            head.breachWeight,
            head.baitWeight,
            head.maxExpandedNodes,
            head.targetResult,
            head.callback
        );
        head.targetResult = null;
        head.callback = null;

        activeAsyncGrid = grid;
        asyncCanceled = false;
        asyncCompleted = false;
        asyncInFlight = true;
        return true;
    }

    /**
     * Worker-thread Render-Overlap solve step: reads {@code activeAsyncGrid}'s front snapshot
     * and writes ONLY to {@code asyncStagingResult} and private A* scratch arrays.
     */
    public void runAsyncRequest(){
        if(!asyncInFlight || activeAsyncGrid == null) return;
        findPath(
            activeAsyncGrid,
            activeAsyncReq.domain,
            activeAsyncReq.startX,
            activeAsyncReq.startY,
            activeAsyncReq.goalX,
            activeAsyncReq.goalY,
            activeAsyncReq.threatWeight,
            activeAsyncReq.casualtyWeight,
            activeAsyncReq.breachWeight,
            activeAsyncReq.baitWeight,
            activeAsyncReq.maxExpandedNodes,
            asyncStagingResult
        );
        asyncCompleted = true;
    }

    /**
     * Main-thread commit step called strictly after {@code awaitOverlapWave()}.
     * Copies {@code asyncStagingResult} into the squad's target buffer and invokes its callback.
     * If the background worker threw before completing (and request was not canceled), runs
     * synchronous fallback on {@code fallbackGrid} so the squad is never left stuck with {@code pathQueued=true}.
     */
    public boolean commitAsyncResult(TacticalFieldGrid fallbackGrid){
        if(!asyncInFlight) return false;

        boolean completed = asyncCompleted;
        boolean canceled = asyncCanceled;
        int sid = activeAsyncReq.squadId;
        TacticalPathResult target = activeAsyncReq.targetResult;
        PathCallback cb = activeAsyncReq.callback;
        TacticalDomain dom = activeAsyncReq.domain;
        float sx = activeAsyncReq.startX;
        float sy = activeAsyncReq.startY;
        float gx = activeAsyncReq.goalX;
        float gy = activeAsyncReq.goalY;
        float tw = activeAsyncReq.threatWeight;
        float cw = activeAsyncReq.casualtyWeight;
        float bw = activeAsyncReq.breachWeight;
        float baitW = activeAsyncReq.baitWeight;
        int maxNodes = activeAsyncReq.maxExpandedNodes;

        activeAsyncReq.targetResult = null;
        activeAsyncReq.callback = null;
        activeAsyncGrid = null;
        asyncInFlight = false;
        asyncCanceled = false;
        asyncCompleted = false;

        if(canceled || target == null){
            return false;
        }

        if(completed){
            target.copyFrom(asyncStagingResult);
        }else if(fallbackGrid != null && fallbackGrid.getCellCount() > 0){
            findPath(fallbackGrid, dom, sx, sy, gx, gy, tw, cw, bw, baitW, maxNodes, target);
        }else{
            target.reset();
        }

        if(cb != null){
            cb.onPathComputed(sid, target);
        }
        return true;
    }

    /**
     * Called on main thread during non-destructive drains (e.g. pause / autosave / mode switch)
     * after overlap workers have stopped. Re-inserts any uncanceled in-flight request at the
     * head of the FIFO queue so no squad ever loses its pending callback.
     */
    public void abortAsyncAndRequeue(){
        if(!asyncInFlight) return;
        boolean keep = !asyncCanceled && activeAsyncReq.targetResult != null && activeAsyncReq.domain != null;

        int sid = activeAsyncReq.squadId;
        TacticalDomain dom = activeAsyncReq.domain;
        float sx = activeAsyncReq.startX;
        float sy = activeAsyncReq.startY;
        float gx = activeAsyncReq.goalX;
        float gy = activeAsyncReq.goalY;
        float tw = activeAsyncReq.threatWeight;
        float cw = activeAsyncReq.casualtyWeight;
        float bw = activeAsyncReq.breachWeight;
        float baitW = activeAsyncReq.baitWeight;
        int maxNodes = activeAsyncReq.maxExpandedNodes;
        TacticalPathResult target = activeAsyncReq.targetResult;
        PathCallback cb = activeAsyncReq.callback;

        activeAsyncReq.targetResult = null;
        activeAsyncReq.callback = null;
        activeAsyncGrid = null;
        asyncInFlight = false;
        asyncCanceled = false;
        asyncCompleted = false;

        if(!keep) return;

        // If a newer request for the same squadId was already enqueued, let the newer one win.
        for(int i = 0; i < queueCount; i++){
            if(queue[i].squadId == sid){
                return;
            }
        }

        if(queueCount >= queue.length){
            int oldLen = queue.length;
            PathRequest[] grown = new PathRequest[oldLen * 2];
            System.arraycopy(queue, 0, grown, 0, oldLen);
            for(int i = oldLen; i < grown.length; i++){
                grown[i] = new PathRequest();
            }
            queue = grown;
        }

        // Recycle tail slot and shift right so requeued request stays at FIFO head (index 0).
        PathRequest slot = queue[queueCount];
        for(int i = queueCount; i > 0; i--){
            queue[i] = queue[i - 1];
        }
        queue[0] = slot;
        fillRequest(slot, sid, dom, sx, sy, gx, gy, tw, cw, bw, baitW, maxNodes, target, cb);
        queueCount++;
    }

    public boolean hasPendingRequest(){
        return queueCount > 0;
    }

    public boolean isAsyncInFlight(){
        return asyncInFlight;
    }

    /** Removes a queued request for the given squadId, or marks an in-flight async request canceled. */
    public void cancelRequest(int squadId){
        if(asyncInFlight && activeAsyncReq.squadId == squadId){
            asyncCanceled = true;
        }
        for(int i = 0; i < queueCount; i++){
            if(queue[i].squadId == squadId){
                PathRequest removed = queue[i];
                removed.targetResult = null;
                removed.callback = null;
                for(int j = i + 1; j < queueCount; j++){
                    queue[j - 1] = queue[j];
                }
                queueCount--;
                queue[queueCount] = removed;
                return;
            }
        }
    }

    public int getPendingCount(){
        return queueCount;
    }

    public void clearQueue(){
        for(int i = 0; i < queueCount; i++){
            queue[i].targetResult = null;
            queue[i].callback = null;
        }
        queueCount = 0;
        activeAsyncReq.targetResult = null;
        activeAsyncReq.callback = null;
        activeAsyncGrid = null;
        asyncInFlight = false;
        asyncCanceled = false;
        asyncCompleted = false;
    }

    /** Synchronous weighted A* search with default node budget. */
    public boolean findPath(
        TacticalFieldGrid grid,
        TacticalDomain domain,
        float startX,
        float startY,
        float goalX,
        float goalY,
        float threatWeight,
        float casualtyWeight,
        float breachWeight,
        TacticalPathResult outResult
    ){
        return findPath(
            grid, domain, startX, startY, goalX, goalY,
            threatWeight, casualtyWeight, breachWeight, 0f,
            DEFAULT_MAX_EXPANDED_NODES, outResult
        );
    }

    public boolean findPath(
        TacticalFieldGrid grid,
        TacticalDomain domain,
        float startX,
        float startY,
        float goalX,
        float goalY,
        float threatWeight,
        float casualtyWeight,
        float breachWeight,
        int maxExpandedNodes,
        TacticalPathResult outResult
    ){
        return findPath(
            grid, domain, startX, startY, goalX, goalY,
            threatWeight, casualtyWeight, breachWeight, 0f,
            maxExpandedNodes, outResult
        );
    }

    /**
     * Runs coarse-grid 8-directional weighted A* with an explicit expansion budget and optional
     * M4 bait/killbox suspicion penalty weight.
     * If the goal cannot be reached within {@code maxExpandedNodes} (or is cut off by natural terrain),
     * writes the best partial path toward the goal with {@code outResult.reachedGoal = false}.
     *
     * @return {@code true} if the goal cell was reached, {@code false} for partial or failed paths.
     */
    public boolean findPath(
        TacticalFieldGrid grid,
        TacticalDomain domain,
        float startX,
        float startY,
        float goalX,
        float goalY,
        float threatWeight,
        float casualtyWeight,
        float breachWeight,
        float baitWeight,
        int maxExpandedNodes,
        TacticalPathResult outResult
    ){
        outResult.reset();
        if(grid == null || domain == null || grid.getCellCount() <= 0) return false;

        int gw = grid.getGridWidth();
        int gh = grid.getGridHeight();
        int cellCount = grid.getCellCount();
        ensureBuffers(cellCount);

        int rawSx = grid.worldToCellX(startX);
        int rawSy = grid.worldToCellY(startY);
        int rawGx = grid.worldToCellX(goalX);
        int rawGy = grid.worldToCellY(goalY);

        int sx = rawSx;
        int sy = rawSy;
        if(!grid.canPass(domain, sx, sy)){
            if(!findNearestPassable(grid, domain, sx, sy, 2, snapOut)){
                return false;
            }
            sx = snapOut[0];
            sy = snapOut[1];
        }

        int gx = rawGx;
        int gy = rawGy;
        boolean goalSnapped = false;
        if(!grid.canPass(domain, gx, gy)){
            int goalSnapRadius = domain == TacticalDomain.NAVAL ? 8 : 4;
            if(!findNearestPassable(grid, domain, gx, gy, goalSnapRadius, snapOut)){
                return false;
            }
            gx = snapOut[0];
            gy = snapOut[1];
            goalSnapped = true;
        }

        int startIdx = sy * gw + sx;
        int goalIdx = gy * gw + gx;

        if(startIdx == goalIdx){
            float wx = goalSnapped ? grid.cellToWorldX(gx) : goalX;
            float wy = goalSnapped ? grid.cellToWorldY(gy) : goalY;
            boolean breach = !domain.usesAirThreat && grid.hasHostileWall(gx, gy);
            outResult.append(wx, wy, breach);
            outResult.reachedGoal = true;
            outResult.hasBreachOnPath = breach;
            outResult.expandedNodes = 1;
            outResult.totalCost = 0f;
            return true;
        }

        int stamp = nextStamp(cellCount);
        heapSize = 0;

        float startH = octileDistance(sx, sy, gx, gy);
        gScore[startIdx] = 0f;
        fScore[startIdx] = startH;
        parent[startIdx] = -1;
        visitStamp[startIdx] = stamp;
        heapPos[startIdx] = -1;
        heapPush(startIdx);

        int bestPartialNode = startIdx;
        float bestPartialH = startH;
        float bestPartialG = 0f;

        int budget = maxExpandedNodes > 0 ? maxExpandedNodes : DEFAULT_MAX_EXPANDED_NODES;
        int expanded = 0;
        boolean reached = false;
        boolean checkCorners = (domain != TacticalDomain.AIR);
        boolean checkBreach = !domain.usesAirThreat;

        while(heapSize > 0 && expanded < budget){
            int current = heapPop();
            closedStamp[current] = stamp;
            expanded++;

            if(current == goalIdx){
                reached = true;
                break;
            }

            int cx = current % gw;
            int cy = current / gw;
            float curG = gScore[current];

            for(int d = 0; d < 8; d++){
                int dx = DIR_X[d];
                int dy = DIR_Y[d];
                int nx = cx + dx;
                int ny = cy + dy;
                if(nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue;
                if(!grid.canPass(domain, nx, ny)) continue;

                // Prevent diagonal corner cutting through impassable terrain for non-air domains
                if(checkCorners && d >= 4){
                    if(!grid.canPass(domain, cx + dx, cy) || !grid.canPass(domain, cx, cy + dy)){
                        continue;
                    }
                }

                int nextIdx = ny * gw + nx;
                if(closedStamp[nextIdx] == stamp) continue;

                float stepCost = DIR_COST[d];
                if(threatWeight > 0f){
                    stepCost += grid.getThreatForDomain(domain, nx, ny) * threatWeight;
                }
                if(casualtyWeight > 0f){
                    stepCost += grid.getEffectiveCasualty(nx, ny, domain) * casualtyWeight;
                }
                if(checkBreach && breachWeight > 0f && grid.hasHostileWall(nx, ny)){
                    stepCost += grid.getBreachCost(nx, ny) * breachWeight;
                }
                if(baitWeight > 0f){
                    float bait = grid.getBaitSuspicion(nx, ny);
                    if(bait > 0.1f){
                        stepCost += bait * baitWeight * 0.22f;
                    }
                }

                float tentativeG = curG + stepCost;
                boolean visited = (visitStamp[nextIdx] == stamp);
                if(!visited || tentativeG < gScore[nextIdx]){
                    float h = octileDistance(nx, ny, gx, gy);
                    parent[nextIdx] = current;
                    gScore[nextIdx] = tentativeG;
                    fScore[nextIdx] = tentativeG + h;

                    if(!visited){
                        visitStamp[nextIdx] = stamp;
                        heapPos[nextIdx] = -1;
                        heapPush(nextIdx);
                    }else{
                        heapDecreaseKey(nextIdx);
                    }

                    if(h < bestPartialH - 0.001f || (Math.abs(h - bestPartialH) <= 0.001f && tentativeG < bestPartialG)){
                        bestPartialH = h;
                        bestPartialG = tentativeG;
                        bestPartialNode = nextIdx;
                    }
                }
            }
        }

        int endNode = reached ? goalIdx : bestPartialNode;
        outResult.expandedNodes = expanded;
        outResult.reachedGoal = reached;

        if(endNode == startIdx && !reached){
            return false;
        }

        outResult.totalCost = gScore[endNode];
        reconstructWaypoints(grid, domain, startIdx, endNode, reached && !goalSnapped, goalX, goalY, outResult);
        return reached;
    }

    private void reconstructWaypoints(
        TacticalFieldGrid grid,
        TacticalDomain domain,
        int startIdx,
        int endIdx,
        boolean useExactGoal,
        float goalX,
        float goalY,
        TacticalPathResult outResult
    ){
        int gw = grid.getGridWidth();
        int count = 0;
        int cur = endIdx;
        while(cur != -1){
            if(count >= rawPathCells.length){
                rawPathCells = Arrays.copyOf(rawPathCells, rawPathCells.length * 2);
            }
            rawPathCells[count++] = cur;
            if(cur == startIdx) break;
            cur = parent[cur];
        }

        // Reverse in place so index 0 is startIdx and index count-1 is endIdx
        for(int i = 0, j = count - 1; i < j; i++, j--){
            int tmp = rawPathCells[i];
            rawPathCells[i] = rawPathCells[j];
            rawPathCells[j] = tmp;
        }

        boolean checkBreach = !domain.usesAirThreat;
        boolean anyBreach = false;

        // Simplify consecutive collinear steps while preserving direction turns and breach transitions
        int prevDx = Integer.MIN_VALUE;
        int prevDy = Integer.MIN_VALUE;
        boolean prevBreach = false;

        for(int i = 1; i < count; i++){
            int prevCell = rawPathCells[i - 1];
            int cell = rawPathCells[i];
            int px = prevCell % gw;
            int py = prevCell / gw;
            int cx = cell % gw;
            int cy = cell / gw;
            int dx = cx - px;
            int dy = cy - py;
            boolean cellBreach = checkBreach && grid.hasHostileWall(cx, cy);
            if(cellBreach) anyBreach = true;

            boolean isLast = (i == count - 1);
            boolean dirChanged = (i > 1) && (dx != prevDx || dy != prevDy);
            boolean breachTransition = (i > 1) && (cellBreach != prevBreach);

            if(dirChanged || breachTransition){
                // Emit the corner / pre-transition cell (i - 1) if it wasn't already emitted
                float emitX = grid.cellToWorldX(px);
                float emitY = grid.cellToWorldY(py);
                if(outResult.length == 0
                    || outResult.worldX[outResult.length - 1] != emitX
                    || outResult.worldY[outResult.length - 1] != emitY){
                    outResult.append(emitX, emitY, prevBreach);
                }
            }

            if(isLast){
                float fx = useExactGoal ? goalX : grid.cellToWorldX(cx);
                float fy = useExactGoal ? goalY : grid.cellToWorldY(cy);
                outResult.append(fx, fy, cellBreach);
            }

            prevDx = dx;
            prevDy = dy;
            prevBreach = cellBreach;
        }

        outResult.hasBreachOnPath = anyBreach;
    }

    private static boolean findNearestPassable(
        TacticalFieldGrid grid,
        TacticalDomain domain,
        int cx,
        int cy,
        int maxRadius,
        int[] outXY
    ){
        int bestDistSq = Integer.MAX_VALUE;
        int bestX = -1;
        int bestY = -1;
        for(int r = 1; r <= maxRadius; r++){
            for(int dy = -r; dy <= r; dy++){
                for(int dx = -r; dx <= r; dx++){
                    if(Math.abs(dx) != r && Math.abs(dy) != r) continue;
                    int nx = cx + dx;
                    int ny = cy + dy;
                    if(!grid.canPass(domain, nx, ny)) continue;
                    int dSq = dx * dx + dy * dy;
                    if(dSq < bestDistSq){
                        bestDistSq = dSq;
                        bestX = nx;
                        bestY = ny;
                    }
                }
            }
            if(bestX >= 0){
                outXY[0] = bestX;
                outXY[1] = bestY;
                return true;
            }
        }
        return false;
    }

    private static float octileDistance(int x1, int y1, int x2, int y2){
        int dx = Math.abs(x1 - x2);
        int dy = Math.abs(y1 - y2);
        int min = dx < dy ? dx : dy;
        int max = dx > dy ? dx : dy;
        return max + DIAG_EXTRA * min;
    }

    private void ensureBuffers(int cellCount){
        if(gScore.length >= cellCount) return;
        gScore = new float[cellCount];
        fScore = new float[cellCount];
        parent = new int[cellCount];
        visitStamp = new int[cellCount];
        closedStamp = new int[cellCount];
        heapNodes = new int[cellCount];
        heapPos = new int[cellCount];
        searchStamp = 1;
    }

    private int nextStamp(int cellCount){
        searchStamp++;
        if(searchStamp <= 0 || searchStamp == Integer.MAX_VALUE){
            Arrays.fill(visitStamp, 0, cellCount, 0);
            Arrays.fill(closedStamp, 0, cellCount, 0);
            searchStamp = 1;
        }
        return searchStamp;
    }

    // ==================== INDEXED BINARY MIN-HEAP ====================

    private void heapPush(int node){
        int pos = heapSize++;
        heapNodes[pos] = node;
        heapPos[node] = pos;
        siftUp(pos);
    }

    private int heapPop(){
        int top = heapNodes[0];
        heapPos[top] = -1;
        heapSize--;
        if(heapSize > 0){
            int last = heapNodes[heapSize];
            heapNodes[0] = last;
            heapPos[last] = 0;
            siftDown(0);
        }
        return top;
    }

    private void heapDecreaseKey(int node){
        int pos = heapPos[node];
        if(pos >= 0){
            siftUp(pos);
        }else{
            heapPush(node);
        }
    }

    private void siftUp(int pos){
        int node = heapNodes[pos];
        float f = fScore[node];
        while(pos > 0){
            int parentPos = (pos - 1) >>> 1;
            int parentNode = heapNodes[parentPos];
            if(f >= fScore[parentNode]) break;
            heapNodes[pos] = parentNode;
            heapPos[parentNode] = pos;
            pos = parentPos;
        }
        heapNodes[pos] = node;
        heapPos[node] = pos;
    }

    private void siftDown(int pos){
        int node = heapNodes[pos];
        float f = fScore[node];
        int half = heapSize >>> 1;
        while(pos < half){
            int childPos = (pos << 1) + 1;
            int childNode = heapNodes[childPos];
            float childF = fScore[childNode];
            int rightPos = childPos + 1;
            if(rightPos < heapSize){
                int rightNode = heapNodes[rightPos];
                float rightF = fScore[rightNode];
                if(rightF < childF){
                    childPos = rightPos;
                    childNode = rightNode;
                    childF = rightF;
                }
            }
            if(f <= childF) break;
            heapNodes[pos] = childNode;
            heapPos[childNode] = pos;
            pos = childPos;
        }
        heapNodes[pos] = node;
        heapPos[node] = pos;
    }
}
