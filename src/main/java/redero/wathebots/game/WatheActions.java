package redero.wathebots.game;

import dev.doctor4t.wathe.block.SmallDoorBlock;
import dev.doctor4t.wathe.block_entity.DoorBlockEntity;
import dev.doctor4t.wathe.cca.GameWorldComponent;
import dev.doctor4t.wathe.cca.PlayerPsychoComponent;
import dev.doctor4t.wathe.cca.PlayerShopComponent;
import dev.doctor4t.wathe.entity.FirecrackerEntity;
import dev.doctor4t.wathe.entity.PlayerBodyEntity;
import dev.doctor4t.wathe.game.GameConstants;
import dev.doctor4t.wathe.index.WatheEntities;
import dev.doctor4t.wathe.index.WatheItems;
import dev.doctor4t.wathe.index.WatheSounds;
import dev.doctor4t.wathe.index.tag.WatheItemTags;
import dev.doctor4t.wathe.network.GunShootPayload;
import dev.doctor4t.wathe.network.KnifeStabPayload;
import dev.doctor4t.wathe.util.ShopEntry;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.network.PacketCallbacks;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.network.packet.Packet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import redero.wathebots.bot.BotRegistry;

import java.util.function.Predicate;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Triggers real WATHE gameplay actions for fake players by invoking WATHE's
 * official payload receivers with a lightweight {@link ServerPlayNetworking.Context}
 * (Carpet fake players have no inbound socket).
 */
public final class WatheActions {
    private static final double STAB_RANGE = 3.0;
    private static final double GUN_RANGE = 60.0;

    private WatheActions() {}

    /** True if {@code stack} is a weapon, key, or killer/shop contraband item that should stay hidden. */
    public static boolean isContraband(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        return stack.isOf(WatheItems.KNIFE)
                || stack.isIn(WatheItemTags.GUNS)
                || stack.isOf(WatheItems.KEY)
                || stack.isOf(WatheItems.CROWBAR)
                || stack.isOf(WatheItems.LOCKPICK)
                || stack.isOf(WatheItems.GRENADE)
                || stack.isOf(WatheItems.POISON_VIAL)
                || stack.isOf(WatheItems.SCORPION)
                || stack.isOf(WatheItems.BODY_BAG)
                || stack.isOf(WatheItems.FIRECRACKER);
    }

    /**
     * Item 5.1: ensure the bot's hands are empty by selecting an empty hotbar slot,
     * stowing offhand contraband/items, and moving hotbar contraband into main inventory (9..35)
     * when the hotbar has no empty slots.
     */
    /** True while WATHE's Psycho Mode is actively running on {@code player}. */
    public static boolean isPsychoActive(ServerPlayerEntity player) {
        if (player == null) return false;
        try {
            return PlayerPsychoComponent.KEY.get(player).getPsychoTicks() > 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    public static int enforceEmptyHand(ServerPlayerEntity bot, boolean isKiller) {
        // Psycho Mode locks the bat in hand — never unequip or stow the bat while psycho is active!
        if (isPsychoActive(bot)) {
            int batSlot = equipFromInventory(bot, s -> s.isOf(WatheItems.BAT));
            return batSlot >= 0 ? batSlot : bot.getInventory().selectedSlot;
        }
        PlayerInventory inv = bot.getInventory();

        // 1. Clear offhand contraband (or any offhand item for killers) into main inventory 9..35
        if (!inv.offHand.isEmpty()) {
            ItemStack off = inv.offHand.get(0);
            if (!off.isEmpty() && (isKiller || isContraband(off))) {
                int dst = findEmptyMainSlot(inv);
                if (dst >= 0) {
                    inv.setStack(dst, off.copy());
                    inv.offHand.set(0, ItemStack.EMPTY);
                }
            }
        }

        // 2. For killers, stow all killer contraband out of hotbar 0..8 into main inventory 9..35
        if (isKiller) {
            for (int slot = 0; slot < 9; slot++) {
                ItemStack stack = inv.getStack(slot);
                if (!stack.isEmpty() && isContraband(stack)) {
                    int dst = findEmptyMainSlot(inv);
                    if (dst >= 0) {
                        inv.setStack(dst, stack.copy());
                        inv.setStack(slot, ItemStack.EMPTY);
                    }
                }
            }
        }

        // 3. Select first empty hotbar slot 0..8
        for (int slot = 0; slot < 9; slot++) {
            if (inv.getStack(slot).isEmpty()) {
                inv.selectedSlot = slot;
                return slot;
            }
        }

        // 4. Hotbar full: stow any contraband from hotbar 0..8 into main inventory 9..35 and select that freed slot
        for (int slot = 0; slot < 9; slot++) {
            ItemStack stack = inv.getStack(slot);
            if (!stack.isEmpty() && isContraband(stack)) {
                int dst = findEmptyMainSlot(inv);
                if (dst >= 0) {
                    inv.setStack(dst, stack.copy());
                    inv.setStack(slot, ItemStack.EMPTY);
                    inv.selectedSlot = slot;
                    return slot;
                }
            }
        }

        // 5. Fallback: select any non-contraband hotbar slot
        return selectHotbarSlot(bot, stack -> !isContraband(stack));
    }

    private static int findEmptyMainSlot(PlayerInventory inv) {
        for (int slot = 9; slot < 36; slot++) {
            if (inv.getStack(slot).isEmpty()) return slot;
        }
        return -1;
    }

    /** Select the first empty hotbar slot (0..8), stowing contraband if needed. */
    public static int selectEmptyHand(ServerPlayerEntity bot) {
        return enforceEmptyHand(bot, false);
    }

    /** Select the first hotbar slot matching {@code predicate}, or -1 if absent. */
    public static int selectHotbarSlot(ServerPlayerEntity bot, Predicate<ItemStack> predicate) {
        PlayerInventory inv = bot.getInventory();
        for (int slot = 0; slot < 9; slot++) {
            ItemStack stack = inv.getStack(slot);
            if (!stack.isEmpty() && predicate.test(stack)) {
                inv.selectedSlot = slot;
                return slot;
            }
        }
        return -1;
    }

    /**
     * Equip an item matching {@code predicate} from anywhere in the inventory: checks hotbar 0..8 first,
     * then swaps from main inventory 9..35 into an empty (or non-contraband) hotbar slot.
     */
    public static int equipFromInventory(ServerPlayerEntity bot, Predicate<ItemStack> predicate) {
        int hotbar = selectHotbarSlot(bot, predicate);
        if (hotbar >= 0) return hotbar;
        PlayerInventory inv = bot.getInventory();
        for (int src = 9; src < 36; src++) {
            ItemStack stack = inv.getStack(src);
            if (!stack.isEmpty() && predicate.test(stack)) {
                int targetSlot = -1;
                for (int h = 0; h < 9; h++) {
                    if (inv.getStack(h).isEmpty()) {
                        targetSlot = h;
                        break;
                    }
                }
                if (targetSlot < 0) {
                    for (int h = 0; h < 9; h++) {
                        if (!isContraband(inv.getStack(h))) {
                            targetSlot = h;
                            break;
                        }
                    }
                }
                if (targetSlot < 0) targetSlot = 0;
                ItemStack prev = inv.getStack(targetSlot);
                inv.setStack(targetSlot, stack.copy());
                inv.setStack(src, prev.copy());
                inv.selectedSlot = targetSlot;
                return targetSlot;
            }
        }
        return -1;
    }

    public static boolean hasItem(ServerPlayerEntity bot, Predicate<ItemStack> predicate) {
        PlayerInventory inv = bot.getInventory();
        for (int slot = 0; slot < inv.size(); slot++) {
            ItemStack stack = inv.getStack(slot);
            if (!stack.isEmpty() && predicate.test(stack)) return true;
        }
        return false;
    }

    /**
     * Begin raising the knife just like a real player holding right-click on {@link WatheItems#KNIFE}:
     * equips the knife, calls {@link ServerPlayerEntity#setCurrentHand(Hand)} (which syncs WATHE's
     * {@code UseAction.SPEAR} raised-arm animation to all watching clients), and broadcasts
     * {@link WatheSounds#ITEM_KNIFE_PREPARE}.
     */
    public static boolean beginKnifePrepare(ServerPlayerEntity killer) {
        if (killer == null || !killer.isAlive() || killer.isSpectator()) return false;
        GameWorldComponent game = GameWorldComponent.KEY.get(killer.getWorld());
        if (!game.isRunning() || !game.canUseKillerFeatures(killer)) return false;
        if (killer.getItemCooldownManager().isCoolingDown(WatheItems.KNIFE)) return false;
        if (equipFromInventory(killer, stack -> stack.isOf(WatheItems.KNIFE)) < 0) return false;

        if (!killer.isUsingItem() || !killer.getActiveItem().isOf(WatheItems.KNIFE)) {
            killer.setCurrentHand(Hand.MAIN_HAND);
            killer.getServerWorld().playSound(null, killer.getX(), killer.getY(), killer.getZ(),
                    WatheSounds.ITEM_KNIFE_PREPARE, SoundCategory.PLAYERS, 1.0f, 1.0f);
            BotRegistry.broadcastNoise(killer.getServerWorld(), killer.getPos(), 9.0,
                    killer.getUuid(), "knife_prepare", 0.45f);
        }
        return true;
    }

    /** Lower a raised knife animation cleanly (e.g. before holstering or transitioning into a stab). */
    public static void cancelKnifePrepare(ServerPlayerEntity killer) {
        if (killer != null && killer.isUsingItem() && killer.getActiveItem().isOf(WatheItems.KNIFE)) {
            killer.clearActiveItem();
        }
    }

    /**
     * Stab a target through WATHE's official {@link KnifeStabPayload.Receiver}.
     * Enforces held knife and cooldown here because the receiver itself only checks range.
     */
    public static boolean tryStab(ServerPlayerEntity killer, ServerPlayerEntity target) {
        if (!killer.isAlive() || killer.isSpectator() || !target.isAlive() || target.isSpectator()) {
            return false;
        }
        // Only killers in an active round with clear LOS may stab (never civilians or through walls)
        GameWorldComponent game = GameWorldComponent.KEY.get(killer.getWorld());
        if (!game.isRunning() || !game.canUseKillerFeatures(killer)) {
            return false;
        }
        if (killer.distanceTo(target) > STAB_RANGE) return false;
        if (!redero.wathebots.bot.BotSight.canSee(killer, target)) return false;
        if (killer.getItemCooldownManager().isCoolingDown(WatheItems.KNIFE)) return false;
        if (equipFromInventory(killer, stack -> stack.isOf(WatheItems.KNIFE)) < 0) return false;

        // Release raised-knife UseAction.SPEAR pose right before striking so the stab swing plays cleanly
        cancelKnifePrepare(killer);
        new KnifeStabPayload.Receiver().receive(
                new KnifeStabPayload(target.getId()),
                new BotContext(killer));
        killer.swingHand(Hand.MAIN_HAND, true);
        // Broadcast stab sound world-wide so nearby players/witnesses reliably hear it
        killer.getServerWorld().playSound(null, target.getX(), target.getY(), target.getZ(),
                WatheSounds.ITEM_KNIFE_STAB, SoundCategory.PLAYERS, 1.0f, 1.0f);
        BotRegistry.broadcastNoise(killer.getServerWorld(), target.getPos(), 12.0,
                killer.getUuid(), "knife", 0.65f);
        var killerRole = GameWorldComponent.KEY.get(killer.getWorld()).getRole(killer);
        var victimRole = GameWorldComponent.KEY.get(target.getWorld()).getRole(target);
        LOGGER.info("[wathebots] {} ({}) stabbed {} ({})",
                killer.getName().getString(), killerRole == null ? "?" : killerRole.identifier().getPath(),
                target.getName().getString(), victimRole == null ? "?" : victimRole.identifier().getPath());
        return true;
    }

    /**
     * Shoot a target through WATHE's official {@link GunShootPayload.Receiver}.
     */
    public static boolean tryShoot(ServerPlayerEntity shooter, ServerPlayerEntity target) {
        if (!shooter.isAlive() || shooter.isSpectator() || !target.isAlive() || target.isSpectator()) {
            return false;
        }
        GameWorldComponent game = GameWorldComponent.KEY.get(shooter.getWorld());
        if (!game.isRunning()) return false;
        if (shooter.distanceTo(target) >= GUN_RANGE) return false;
        if (!redero.wathebots.bot.BotSight.canSee(shooter, target)) return false;
        if (equipFromInventory(shooter, stack -> stack.isIn(WatheItemTags.GUNS)) < 0) return false;
        ItemStack gun = shooter.getMainHandStack();
        if (shooter.getItemCooldownManager().isCoolingDown(gun.getItem())) return false;

        // Detect non-murderer revolver hit before payload resolves so we guarantee the penalty drop
        boolean shotNonKillerWithRevolver = gun.isOf(WatheItems.REVOLVER)
                && !game.canUseKillerFeatures(target)
                && !shooter.isCreative();

        new GunShootPayload.Receiver().receive(
                new GunShootPayload(target.getId()),
                new BotContext(shooter));
        if (shotNonKillerWithRevolver) {
            BotRegistry reg = BotRegistry.get();
            var ctrl = reg != null ? reg.byUuid(shooter.getUuid()) : null;
            if (ctrl != null) {
                ctrl.scheduleRevolverDropVerify();
            }
        }
        BotRegistry.broadcastNoise(shooter.getServerWorld(), shooter.getPos(), 32.0,
                shooter.getUuid(), "gunshot", 1.0f);
        var shooterRole = game.getRole(shooter);
        var victimRole = game.getRole(target);
        LOGGER.info("[wathebots] {} ({}) shot at {} ({})",
                shooter.getName().getString(), shooterRole == null ? "?" : shooterRole.identifier().getPath(),
                target.getName().getString(), victimRole == null ? "?" : victimRole.identifier().getPath());
        return true;
    }

    /**
     * Deterministic fallback matching WATHE's 4-tick revolver drop penalty when a bot shoots
     * a non-murderer and still retains a {@link WatheItems#REVOLVER} after WATHE's scheduler fires.
     */
    public static boolean dropRevolverPenalty(ServerPlayerEntity bot) {
        if (bot == null || !bot.isAlive() || bot.isSpectator() || bot.isCreative()) return false;
        PlayerInventory inv = bot.getInventory();
        int gunSlot = -1;
        ItemStack selected = inv.getStack(inv.selectedSlot);
        if (!selected.isEmpty() && selected.isOf(WatheItems.REVOLVER)) {
            gunSlot = inv.selectedSlot;
        } else {
            for (int i = 0; i < inv.size(); i++) {
                ItemStack st = inv.getStack(i);
                if (!st.isEmpty() && st.isOf(WatheItems.REVOLVER)) {
                    gunSlot = i;
                    break;
                }
            }
        }
        if (gunSlot < 0) return false;
        ItemStack stack = inv.getStack(gunSlot);
        stack.decrement(1);
        if (stack.isEmpty()) {
            inv.setStack(gunSlot, ItemStack.EMPTY);
        }
        net.minecraft.entity.ItemEntity dropped = bot.dropItem(WatheItems.REVOLVER.getDefaultStack(), false, false);
        if (dropped != null) {
            dropped.setPickupDelay(10);
            dropped.setThrower(bot);
        }
        try {
            dev.doctor4t.wathe.cca.PlayerMoodComponent.KEY.get(bot).setMood(0.0f);
        } catch (Exception ignored) {}
        bot.currentScreenHandler.sendContentUpdates();
        enforceEmptyHand(bot, false);
        LOGGER.info("[wathebots] {} dropped revolver after shooting non-killer (guaranteed fallback)",
                bot.getName().getString());
        return true;
    }

    /**
     * Intentionally fire a missed shot (sound, muzzle flash, cooldown, no hit)
     * using target id {@code -1}.
     */
    public static boolean tryShootMiss(ServerPlayerEntity shooter, String intendedName) {
        if (!shooter.isAlive() || shooter.isSpectator()) return false;
        if (equipFromInventory(shooter, stack -> stack.isIn(WatheItemTags.GUNS)) < 0) return false;
        ItemStack gun = shooter.getMainHandStack();
        if (shooter.getItemCooldownManager().isCoolingDown(gun.getItem())) return false;

        new GunShootPayload.Receiver().receive(
                new GunShootPayload(-1),
                new BotContext(shooter));
        BotRegistry.broadcastNoise(shooter.getServerWorld(), shooter.getPos(), 32.0,
                shooter.getUuid(), "gunshot", 0.9f);
        LOGGER.info("[wathebots] {} missed a shot at {}", shooter.getName().getString(), intendedName);
        return true;
    }

    /**
     * Swing the {@link WatheItems#BAT} during Psycho Mode to kill {@code target} through
     * WATHE's {@code PlayerEntityMixin} attack hook (requires full attack cooldown).
     */
    public static boolean tryBatHit(ServerPlayerEntity killer, ServerPlayerEntity target) {
        if (!killer.isAlive() || killer.isSpectator() || !target.isAlive() || target.isSpectator()) {
            return false;
        }
        if (!GameWorldComponent.KEY.get(killer.getWorld()).isRunning()) return false;
        if (!isPsychoActive(killer)) return false;
        if (killer.distanceTo(target) > 3.2) return false;
        if (!redero.wathebots.bot.BotSight.canSee(killer, target)) return false;
        if (equipFromInventory(killer, s -> s.isOf(WatheItems.BAT)) < 0) return false;
        if (killer.getAttackCooldownProgress(0.5f) < 0.95f) return false;

        killer.attack(target);
        killer.swingHand(Hand.MAIN_HAND);
        killer.resetLastAttackedTicks();
        BotRegistry.broadcastNoise(killer.getServerWorld(), target.getPos(), 16.0,
                killer.getUuid(), "bat", 0.90f);
        LOGGER.info("[wathebots] {} (PSYCHO) struck {} with bat",
                killer.getName().getString(), target.getName().getString());
        return true;
    }

    /**
     * Pry a door permanently open using a {@link WatheItems#CROWBAR}, matching WATHE's
     * {@code CrowbarItem.useOnBlock} ({@link DoorBlockEntity#blast()} + {@code ITEM_CROWBAR_PRY}).
     */
    public static boolean tryCrowbarDoor(ServerPlayerEntity killer, BlockPos doorPos) {
        if (!killer.isAlive() || killer.isSpectator()) return false;
        GameWorldComponent game = GameWorldComponent.KEY.get(killer.getWorld());
        if (!game.isRunning() || !game.canUseKillerFeatures(killer)) return false;
        if (killer.getItemCooldownManager().isCoolingDown(WatheItems.CROWBAR)) return false;
        if (killer.squaredDistanceTo(doorPos.toCenterPos()) > 3.2 * 3.2) return false;

        var world = killer.getServerWorld();
        if (!redero.wathebots.bot.movement.NavTargets.hasClearBlockSight(world, killer, doorPos)) return false;
        BlockState state = world.getBlockState(doorPos);
        BlockPos lower = (state.getBlock() instanceof SmallDoorBlock
                && state.get(SmallDoorBlock.HALF) == DoubleBlockHalf.UPPER)
                ? doorPos.down() : doorPos;
        if (!(world.getBlockEntity(lower) instanceof DoorBlockEntity doorBe)) return false;
        if (doorBe.isBlasted()) return false;
        if (equipFromInventory(killer, s -> s.isOf(WatheItems.CROWBAR)) < 0) return false;

        doorBe.blast();
        world.playSound(null, lower.getX() + 0.5, lower.getY() + 1.0, lower.getZ() + 0.5,
                WatheSounds.ITEM_CROWBAR_PRY, SoundCategory.BLOCKS, 1.0f, 1.0f);
        killer.swingHand(Hand.MAIN_HAND);
        killer.getItemCooldownManager().set(
                WatheItems.CROWBAR, GameConstants.ITEM_COOLDOWNS.getOrDefault(WatheItems.CROWBAR, 200));
        BotRegistry.broadcastNoise(world, lower.toCenterPos(), 22.0,
                killer.getUuid(), "crowbar", 0.85f);
        LOGGER.info("[wathebots] {} pried open door with crowbar at {}", killer.getName().getString(), lower);
        return true;
    }

    /**
     * Drop a {@link WatheItems#FIRECRACKER} at the killer's feet as a noise distraction.
     */
    public static boolean tryUseFirecracker(ServerPlayerEntity killer) {
        if (!killer.isAlive() || killer.isSpectator()) return false;
        GameWorldComponent game = GameWorldComponent.KEY.get(killer.getWorld());
        if (!game.isRunning() || !game.canUseKillerFeatures(killer)) return false;
        if (killer.getItemCooldownManager().isCoolingDown(WatheItems.FIRECRACKER)) return false;
        if (equipFromInventory(killer, s -> s.isOf(WatheItems.FIRECRACKER)) < 0) return false;
        var world = killer.getServerWorld();
        FirecrackerEntity fc = WatheEntities.FIRECRACKER.create(world);
        if (fc == null) return false;
        fc.setPosition(killer.getX(), killer.getY(), killer.getZ());
        fc.setYaw(killer.getHeadYaw());
        world.spawnEntity(fc);
        if (!killer.isCreative()) killer.getMainHandStack().decrement(1);
        killer.swingHand(Hand.MAIN_HAND);
        BotRegistry.broadcastNoise(world, killer.getPos(), 26.0,
                killer.getUuid(), "firecracker", 0.95f);
        LOGGER.info("[wathebots] {} dropped a firecracker at {}", killer.getName().getString(), killer.getBlockPos());
        return true;
    }

    /**
     * Bag a {@link PlayerBodyEntity} with a {@link WatheItems#BODY_BAG} to hide evidence.
     */
    public static boolean tryBagBody(ServerPlayerEntity killer, PlayerBodyEntity body) {
        if (!killer.isAlive() || killer.isSpectator() || body == null || body.isRemoved()) return false;
        GameWorldComponent game = GameWorldComponent.KEY.get(killer.getWorld());
        if (!game.isRunning() || !game.canUseKillerFeatures(killer)) return false;
        if (killer.getItemCooldownManager().isCoolingDown(WatheItems.BODY_BAG)) return false;
        if (killer.squaredDistanceTo(body) > 3.2 * 3.2) return false;
        if (!redero.wathebots.bot.BotSight.canSee(killer, body)) return false;
        if (equipFromInventory(killer, s -> s.isOf(WatheItems.BODY_BAG)) < 0) return false;
        var world = killer.getServerWorld();
        body.discard();
        world.playSound(null, body.getX(), body.getY() + 0.1f, body.getZ(),
                SoundEvents.ITEM_BUNDLE_INSERT, SoundCategory.PLAYERS, 0.5f,
                1.0f + world.random.nextFloat() * 0.1f - 0.05f);
        if (!killer.isCreative()) {
            killer.getMainHandStack().decrement(1);
            killer.getItemCooldownManager().set(
                    WatheItems.BODY_BAG, GameConstants.ITEM_COOLDOWNS.getOrDefault(WatheItems.BODY_BAG, 200));
        }
        killer.swingHand(Hand.MAIN_HAND);
        LOGGER.info("[wathebots] {} bagged a body at {}", killer.getName().getString(), body.getBlockPos());
        return true;
    }

    /**
     * Poison a {@link dev.doctor4t.wathe.block_entity.BeveragePlateBlockEntity} food platter
     * or drink tray with a {@link WatheItems#POISON_VIAL}.
     */
    public static boolean tryPoisonTray(ServerPlayerEntity killer, BlockPos trayPos) {
        if (!killer.isAlive() || killer.isSpectator()) return false;
        GameWorldComponent game = GameWorldComponent.KEY.get(killer.getWorld());
        if (!game.isRunning() || !game.canUseKillerFeatures(killer)) return false;
        if (killer.getItemCooldownManager().isCoolingDown(WatheItems.POISON_VIAL)) return false;
        if (killer.squaredDistanceTo(trayPos.toCenterPos()) > 3.2 * 3.2) return false;
        var world = killer.getServerWorld();
        if (!redero.wathebots.bot.movement.NavTargets.hasClearBlockSight(world, killer, trayPos)) return false;
        if (!(world.getBlockEntity(trayPos) instanceof dev.doctor4t.wathe.block_entity.BeveragePlateBlockEntity plate)) {
            return false;
        }
        if (plate.getPoisoner() != null || plate.getStoredItems().isEmpty()) return false;
        if (equipFromInventory(killer, s -> s.isOf(WatheItems.POISON_VIAL)) < 0) return false;

        plate.setPoisoner(killer.getUuidAsString());
        if (!killer.isCreative()) killer.getMainHandStack().decrement(1);
        killer.playSoundToPlayer(SoundEvents.BLOCK_BREWING_STAND_BREW, SoundCategory.BLOCKS, 0.5f, 1.0f);
        killer.swingHand(Hand.MAIN_HAND);
        LOGGER.info("[wathebots] {} poisoned tray at {}", killer.getName().getString(), trayPos);
        return true;
    }

    /**
     * Plant a {@link WatheItems#SCORPION} inside an unoccupied {@link dev.doctor4t.wathe.block.TrimmedBedBlock}.
     */
    public static boolean tryPlaceScorpion(ServerPlayerEntity killer, BlockPos bedPos) {
        if (!killer.isAlive() || killer.isSpectator()) return false;
        GameWorldComponent game = GameWorldComponent.KEY.get(killer.getWorld());
        if (!game.isRunning() || !game.canUseKillerFeatures(killer)) return false;
        if (killer.getItemCooldownManager().isCoolingDown(WatheItems.SCORPION)) return false;
        if (killer.squaredDistanceTo(bedPos.toCenterPos()) > 3.2 * 3.2) return false;
        var world = killer.getServerWorld();
        if (!redero.wathebots.bot.movement.NavTargets.hasClearBlockSight(world, killer, bedPos)) return false;
        var st = world.getBlockState(bedPos);
        if (!(st.getBlock() instanceof dev.doctor4t.wathe.block.TrimmedBedBlock)) return false;
        if (st.get(dev.doctor4t.wathe.block.TrimmedBedBlock.OCCUPIED)) return false;
        BlockPos headPos = st.get(dev.doctor4t.wathe.block.TrimmedBedBlock.PART) == net.minecraft.block.enums.BedPart.HEAD
                ? bedPos : bedPos.offset(st.get(dev.doctor4t.wathe.block.TrimmedBedBlock.FACING));
        if (!(world.getBlockEntity(headPos) instanceof dev.doctor4t.wathe.block_entity.TrimmedBedBlockEntity bedBe)) {
            return false;
        }
        if (bedBe.hasScorpion()) return false;
        if (equipFromInventory(killer, s -> s.isOf(WatheItems.SCORPION)) < 0) return false;

        bedBe.setHasScorpion(true, killer.getUuid());
        if (!killer.isCreative()) killer.getMainHandStack().decrement(1);
        killer.swingHand(Hand.MAIN_HAND);
        LOGGER.info("[wathebots] {} planted scorpion in bed at {}", killer.getName().getString(), headPos);
        return true;
    }

    public static int shopIndexOf(Item item) {
        for (int i = 0; i < GameConstants.SHOP_ENTRIES.size(); i++) {
            ShopEntry entry = GameConstants.SHOP_ENTRIES.get(i);
            if (entry.stack().isOf(item)) return i;
        }
        return -1;
    }

    public static boolean tryBuy(ServerPlayerEntity bot, Item item) {
        if (!bot.isAlive() || bot.isSpectator()) return false;
        GameWorldComponent game = GameWorldComponent.KEY.get(bot.getWorld());
        if (!game.isRunning() || !game.canUseKillerFeatures(bot)) return false;
        int idx = shopIndexOf(item);
        if (idx < 0) return false;
        PlayerShopComponent shop = PlayerShopComponent.KEY.get(bot);
        ShopEntry entry = GameConstants.SHOP_ENTRIES.get(idx);
        if (shop.balance < entry.price()) return false;
        if (bot.getItemCooldownManager().isCoolingDown(item)) return false;
        int before = shop.balance;
        shop.tryBuy(idx);
        boolean bought = shop.balance < before;
        if (bought) {
            if (item == WatheItems.PSYCHO_MODE || isPsychoActive(bot)) {
                equipFromInventory(bot, s -> s.isOf(WatheItems.BAT));
            } else {
                boolean isKiller = GameWorldComponent.KEY.get(bot.getWorld()).canUseKillerFeatures(bot);
                enforceEmptyHand(bot, isKiller);
            }
        }
        return bought;
    }

    /** Minimal {@link ServerPlayNetworking.Context} backed by a fake player. */
    private static final class BotContext implements ServerPlayNetworking.Context {
        private static final PacketSender NO_OP_SENDER = new PacketSender() {
            @Override
            public Packet<?> createPacket(CustomPayload payload) {
                return null;
            }

            @Override
            public void sendPacket(Packet<?> packet, PacketCallbacks callbacks) {}

            @Override
            public void disconnect(Text reason) {}
        };

        private final ServerPlayerEntity player;
        private final MinecraftServer server;

        BotContext(ServerPlayerEntity player) {
            this.player = player;
            this.server = player.getServer();
        }

        @Override
        public MinecraftServer server() {
            return server;
        }

        @Override
        public ServerPlayerEntity player() {
            return player;
        }

        @Override
        public PacketSender responseSender() {
            return NO_OP_SENDER;
        }
    }
}
