package mindustry.core.parallel;

import arc.math.geom.Rect;
import arc.math.geom.Vec2;
import arc.struct.IntSet;

import java.util.Arrays;

/**
 * Per-lane pre-allocated temporary scratch objects indexed directly by {@code workerIndex}
 * ({@code 0} = main thread, {@code 1..N} = worker lanes).
 *
 * <p>Replaces shared static {@code Tmp.r1/v1} and eliminates {@code ThreadLocal} lookup
 * overhead and per-frame GC allocations inside worker threads.
 */
public final class ThreadScratch{

    public final Rect rect1 = new Rect();
    public final Rect rect2 = new Rect();
    public final Vec2 vec1 = new Vec2();
    public final Vec2 vec2 = new Vec2();
    public final IntSet intSet = new IntSet(256);

    public int[] intBuf = new int[256];
    public float[] floatBuf = new float[256];

    public int[] ensureIntBuf(int minCapacity){
        if(intBuf.length < minCapacity){
            int newCap = Math.max(minCapacity, intBuf.length * 2);
            intBuf = new int[newCap];
        }
        return intBuf;
    }

    public float[] ensureFloatBuf(int minCapacity){
        if(floatBuf.length < minCapacity){
            int newCap = Math.max(minCapacity, floatBuf.length * 2);
            floatBuf = new float[newCap];
        }
        return floatBuf;
    }

    /** Clears transient containers on world reset / lifecycle drain (called on main thread after drain). */
    public void clear(){
        rect1.set(0f, 0f, 0f, 0f);
        rect2.set(0f, 0f, 0f, 0f);
        vec1.set(0f, 0f);
        vec2.set(0f, 0f);
        intSet.clear();
        if(intBuf.length > 4096){
            intBuf = new int[256];
        }else{
            Arrays.fill(intBuf, 0);
        }
        if(floatBuf.length > 4096){
            floatBuf = new float[256];
        }else{
            Arrays.fill(floatBuf, 0f);
        }
    }
}
