package redero.wathebots.bot;

import dev.doctor4t.wathe.block.DoorPartBlock;
import dev.doctor4t.wathe.block.PanelBlock;
import dev.doctor4t.wathe.block.PrivacyGlassPanelBlock;
import dev.doctor4t.wathe.index.WatheProperties;
import net.minecraft.block.BlockState;
import net.minecraft.entity.Entity;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/**
 * Panel- and privacy-glass-aware line-of-sight helper for WATHE's thin-wall train geometry.
 * <p>
 * Fixes two failure modes of vanilla {@link Entity#canSee(Entity)} near {@code ebony_panel} edges:
 * <ol>
 *   <li><b>False-negative grazing clips:</b> when both players stand near a block edge beside a 1px
 *       {@link PanelBlock} lip, vanilla's single eye-center ray clips the panel edge even though the
 *       target is plainly visible. We fall back to micro-ray-guarded chest/shoulder sample points
 *       (guaranteed to remain on the same open side of any wall).</li>
 *   <li><b>False-positive x-ray leaks:</b> opaque {@link PrivacyGlassPanelBlock} panes inherit
 *       empty camera collision shapes from {@code GlassPanelBlock}, and perpendicular {@link PanelBlock}
 *       corners meet at a 0-width block edge seam. We enforce {@code COLLIDER} checks against panels,
 *       closed doors, and opaque privacy glass, and seal diagonal panel corners along the ray.</li>
 * </ol>
 */
public final class BotSight {
    private static final double MAX_SIGHT_DIST_SQ = 42.0 * 42.0;

    private BotSight() {}

    public static boolean canSee(ServerPlayerEntity observer, Entity target) {
        if (observer == null || target == null) return false;
        if (observer.getWorld() != target.getWorld()) return false;
        if (!(observer.getWorld() instanceof ServerWorld world)) return observer.canSee(target);
        if (observer.squaredDistanceTo(target) > MAX_SIGHT_DIST_SQ) return false;

        Vec3d obsEye = observer.getEyePos();
        Vec3d tgtEye = target.getEyePos();

        // 1. Fast path: straight eye-to-eye optical ray
        if (isOpticalRayClear(world, observer, obsEye, tgtEye)) {
            return true;
        }

        // 2. Compute horizontal perpendicular vector for guarded edge/shoulder checks
        double dx = tgtEye.x - obsEye.x;
        double dz = tgtEye.z - obsEye.z;
        double horiz = Math.hypot(dx, dz);
        Vec3d perp = horiz > 1e-4 ? new Vec3d(-dz / horiz, 0.0, dx / horiz) : new Vec3d(1.0, 0.0, 0.0);

        // Target chest center (guarded so we never probe through a thin floor/wall)
        Vec3d tgtChest = target.getPos().add(0.0, Math.max(0.35, target.getHeight() * 0.62), 0.0);
        boolean chestOk = isOpticalRayClear(world, target, tgtEye, tgtChest);
        if (chestOk && isOpticalRayClear(world, observer, obsEye, tgtChest)) {
            return true;
        }

        // Target left/right shoulder/head edges (±0.20, each guarded by a micro-ray from target's own eye)
        Vec3d tgtLeft = tgtEye.add(perp.multiply(-0.20)).add(0.0, -0.10, 0.0);
        Vec3d tgtRight = tgtEye.add(perp.multiply(0.20)).add(0.0, -0.10, 0.0);
        boolean leftOk = isOpticalRayClear(world, target, tgtEye, tgtLeft);
        if (leftOk && isOpticalRayClear(world, observer, obsEye, tgtLeft)) {
            return true;
        }
        boolean rightOk = isOpticalRayClear(world, target, tgtEye, tgtRight);
        if (rightOk && isOpticalRayClear(world, observer, obsEye, tgtRight)) {
            return true;
        }

        // 3. Guarded observer head-width nudge (±0.16, strictly staying on observer's open side of any panel)
        for (double side : new double[]{-0.16, 0.16}) {
            Vec3d obsShift = obsEye.add(perp.multiply(side));
            if (!isOpticalRayClear(world, observer, obsEye, obsShift)) continue;
            if (isOpticalRayClear(world, observer, obsShift, tgtEye)) return true;
            if (chestOk && isOpticalRayClear(world, observer, obsShift, tgtChest)) return true;
            if (leftOk && isOpticalRayClear(world, observer, obsShift, tgtLeft)) return true;
            if (rightOk && isOpticalRayClear(world, observer, obsShift, tgtRight)) return true;
        }

        return false;
    }

    /**
     * Optical ray test between {@code from} and {@code to}:
     * blocks on VISUAL obstacles, opaque privacy glass, thin {@link PanelBlock}s, closed doors,
     * and sealed diagonal panel corners.
     */
    public static boolean isOpticalRayClear(ServerWorld world, Entity contextEntity, Vec3d from, Vec3d to) {
        if (from.squaredDistanceTo(to) < 1e-6) return true;

        BlockHitResult visualHit = world.raycast(new RaycastContext(
                from, to, RaycastContext.ShapeType.VISUAL, RaycastContext.FluidHandling.NONE, contextEntity));
        if (visualHit.getType() != HitResult.Type.MISS) {
            return false;
        }

        BlockHitResult colliderHit = world.raycast(new RaycastContext(
                from, to, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, contextEntity));
        if (colliderHit.getType() != HitResult.Type.MISS) {
            BlockState hitState = world.getBlockState(colliderHit.getBlockPos());
            if (isOpaqueBarrierBlock(hitState)) {
                return false;
            }
        }

        // Seal 0-width diagonal corner seams where two perpendicular ebony_panel/wall blocks meet at a block edge
        return !hitsDiagonalPanelCorner(world, from, to);
    }

    private static boolean isOpaqueBarrierBlock(BlockState state) {
        if (state == null || state.isAir()) return false;
        var block = state.getBlock();
        if (block instanceof PanelBlock) return true;
        if (block instanceof PrivacyGlassPanelBlock) {
            return state.contains(WatheProperties.OPAQUE) && state.get(WatheProperties.OPAQUE);
        }
        if (block instanceof DoorPartBlock) {
            return state.contains(DoorPartBlock.OPEN) && !state.get(DoorPartBlock.OPEN);
        }
        return false;
    }

    private static boolean blocksCornerCell(ServerWorld world, BlockPos pos) {
        if (!world.isChunkLoaded(pos)) return false;
        BlockState st = world.getBlockState(pos);
        if (st.isAir()) return false;
        if (isOpaqueBarrierBlock(st)) return true;
        return st.isOpaqueFullCube(world, pos);
    }

    /**
     * Walks the ray in 0.25-block increments and checks diagonal XZ cell transitions: if a ray slips
     * across a shared block vertex whose two orthogonal neighbors are both solid walls or thin panels,
     * treat the 0-width corner seam as opaque.
     */
    private static boolean hitsDiagonalPanelCorner(ServerWorld world, Vec3d from, Vec3d to) {
        double dist = from.distanceTo(to);
        if (dist < 0.35) return false;
        int steps = Math.min(180, (int) Math.ceil(dist / 0.25));
        int prevX = (int) Math.floor(from.x);
        int prevY = (int) Math.floor(from.y);
        int prevZ = (int) Math.floor(from.z);
        BlockPos.Mutable c1 = new BlockPos.Mutable();
        BlockPos.Mutable c2 = new BlockPos.Mutable();

        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            int bx = (int) Math.floor(from.x + (to.x - from.x) * t);
            int by = (int) Math.floor(from.y + (to.y - from.y) * t);
            int bz = (int) Math.floor(from.z + (to.z - from.z) * t);
            if (bx != prevX && bz != prevZ) {
                int checkY = by;
                c1.set(bx, checkY, prevZ);
                c2.set(prevX, checkY, bz);
                if (blocksCornerCell(world, c1) && blocksCornerCell(world, c2)) {
                    return true;
                }
                if (by != prevY) {
                    c1.set(bx, prevY, prevZ);
                    c2.set(prevX, prevY, bz);
                    if (blocksCornerCell(world, c1) && blocksCornerCell(world, c2)) {
                        return true;
                    }
                }
            }
            prevX = bx;
            prevY = by;
            prevZ = bz;
        }
        return false;
    }
}
