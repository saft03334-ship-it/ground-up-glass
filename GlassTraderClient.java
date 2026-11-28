package com.example.glasstrader;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.SelectMerchantTradeC2SPacket;
import net.minecraft.registry.Registries;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.MerchantScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.TradeOfferList;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Looping glass trader. The player walks a circuit of recorded stops, forever:
 *   input stop  -> top up emeralds from the input chest
 *   trade stop  -> trade with every glass-selling villager in reach
 *   output stop -> dump glass into the output chest
 *   sweep stop  -> like walk, but villagers that come within reach on the way get traded with
 *                  (each villager once per pass). Use this along long rows of villagers.
 *   walk stop   -> just a waypoint (use these to steer around corners)
 */
public class GlassTraderClient implements ClientModInitializer {

    private enum Phase { OFF, MOVE, OPEN_CHEST, WAIT_CHEST, CHEST_CLICKS, TRADE_NEXT, WAIT_TRADE, TRADING }

    private static final int SCREEN_TIMEOUT = 40;
    private static final int MAX_FAILS = 5;

    private final Deque<Runnable> clicks = new ArrayDeque<>();
    private final List<VillagerEntity> villagers = new ArrayList<>();
    private Config cfg;
    private Phase phase = Phase.OFF;
    private int timer, wait, si, vIdx, tradeIdx, stuck, fails, tradesDone, loops;
    private int moveTicks;
    private Vec3d lastPos;
    private boolean aimed;
    private boolean sweepTrading;
    private final Set<Integer> visited = new HashSet<>();

    @Override
    public void onInitializeClient() {
        cfg = Config.load();
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        registerCommands();
    }

    // ------------------------------------------------------------------ commands

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            var root = ClientCommandManager.literal("glasstrader");

            var add = ClientCommandManager.literal("add");
            for (String type : new String[]{"walk", "sweep", "input", "trade", "output"}) {
                add.then(ClientCommandManager.literal(type).executes(ctx -> addStop(type)));
            }
            root.then(add);

            root.then(ClientCommandManager.literal("undo").executes(ctx -> {
                if (cfg.stops.isEmpty()) return msg("No stops.");
                Config.Stop s = cfg.stops.remove(cfg.stops.size() - 1);
                cfg.save();
                return msg("Removed last stop (" + s.type + "). " + cfg.stops.size() + " left.");
            }));

            root.then(ClientCommandManager.literal("clear").executes(ctx -> {
                cfg.stops.clear();
                cfg.save();
                return msg("All stops cleared.");
            }));

            root.then(ClientCommandManager.literal("list").executes(ctx -> {
                if (cfg.stops.isEmpty()) return msg("No stops yet.");
                for (int i = 0; i < cfg.stops.size(); i++) {
                    Config.Stop s = cfg.stops.get(i);
                    msg((i + 1) + ". " + s.type + String.format(" at %.1f %.1f %.1f", s.x, s.y, s.z)
                        + (isChest(s) ? "  chest " + s.cx + " " + s.cy + " " + s.cz : ""));
                }
                return 1;
            }));

            root.then(ClientCommandManager.literal("emeralds")
                .then(ClientCommandManager.argument("amount", IntegerArgumentType.integer(1, 2304))
                    .executes(ctx -> {
                        cfg.emeraldsPerRound = IntegerArgumentType.getInteger(ctx, "amount");
                        cfg.save();
                        return msg("Emeralds per round: " + cfg.emeraldsPerRound);
                    })));

            root.then(ClientCommandManager.literal("item")
                .then(ClientCommandManager.argument("id", StringArgumentType.string())
                    .executes(ctx -> {
                        String id = StringArgumentType.getString(ctx, "id");
                        Identifier ident = Identifier.tryParse(id);
                        if (ident == null || !Registries.ITEM.containsId(ident)) return msg("Unknown item: " + id);
                        cfg.tradeItem = ident.toString();
                        cfg.save();
                        return msg("Trading for: " + cfg.tradeItem);
                    })));

            root.then(ClientCommandManager.literal("delay")
                .then(ClientCommandManager.argument("ticks", IntegerArgumentType.integer(1, 20))
                    .executes(ctx -> {
                        cfg.tradeDelayTicks = IntegerArgumentType.getInteger(ctx, "ticks");
                        cfg.save();
                        return msg("Trade delay: " + cfg.tradeDelayTicks + " ticks");
                    })));

            root.then(ClientCommandManager.literal("sprint")
                .then(ClientCommandManager.argument("on", BoolArgumentType.bool())
                    .executes(ctx -> {
                        cfg.sprint = BoolArgumentType.getBool(ctx, "on");
                        cfg.save();
                        return msg("Sprint: " + cfg.sprint);
                    })));

            root.then(ClientCommandManager.literal("start").executes(ctx -> start()));
            root.then(ClientCommandManager.literal("stop").executes(ctx -> {
                stop(MinecraftClient.getInstance().player, "stopped by command");
                return 1;
            }));
            root.then(ClientCommandManager.literal("status").executes(ctx -> msg(
                "phase=" + phase + ", stop=" + (si + 1) + "/" + cfg.stops.size() + ", loops=" + loops
                    + ", trades=" + tradesDone + ", emeralds/round=" + cfg.emeraldsPerRound
                    + ", item=" + cfg.tradeItem)));

            dispatcher.register(root);
        });
    }

    private int addStop(String type) {
        MinecraftClient mc = MinecraftClient.getInstance();
        ClientPlayerEntity p = mc.player;
        if (p == null) return 0;
        Config.Stop s = new Config.Stop();
        s.type = type;
        s.x = p.getX();
        s.y = p.getY();
        s.z = p.getZ();
        if (type.equals("input") || type.equals("output")) {
            BlockPos pos = targetedBlock(mc);
            if (pos == null) return msg("Look at the " + type + " chest while running this.");
            if (!p.canInteractWithBlockAt(pos, 0.0)) return msg("That chest is out of reach from here. Stand closer.");
            s.cx = pos.getX();
            s.cy = pos.getY();
            s.cz = pos.getZ();
        }
        cfg.stops.add(s);
        cfg.save();
        String extra = "";
        if (type.equals("trade")) {
            long n = mc.world.getEntitiesByClass(VillagerEntity.class, p.getBoundingBox().expand(8.0),
                v -> v.isAlive() && !v.isBaby() && p.canInteractWithEntity(v, 0.0)).size();
            extra = " (" + n + " villagers in reach)";
        }
        return msg("Stop " + cfg.stops.size() + " added: " + type + extra);
    }

    private int start() {
        MinecraftClient mc = MinecraftClient.getInstance();
        ClientPlayerEntity p = mc.player;
        if (p == null) return 0;
        boolean in = false, out = false;
        for (Config.Stop s : cfg.stops) {
            in |= s.type.equals("input");
            out |= s.type.equals("output");
        }
        if (!in || !out) return msg("Circuit needs at least one input stop and one output stop. Use /glasstrader add ...");
        // start from the stop nearest to where the player is standing
        double best = Double.MAX_VALUE;
        for (int i = 0; i < cfg.stops.size(); i++) {
            Config.Stop s = cfg.stops.get(i);
            double d = p.getPos().squaredDistanceTo(s.x, s.y, s.z);
            if (d < best) { best = d; si = i; }
        }
        clicks.clear();
        fails = 0;
        tradesDone = 0;
        loops = 0;
        wait = 0;
        aimed = false;
        sweepTrading = false;
        visited.clear();
        beginMove();
        return msg("Started at stop " + (si + 1) + ". /glasstrader stop to halt.");
    }

    private int msg(String text) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player != null) mc.player.sendMessage(Text.literal("[GlassTrader] " + text), false);
        return 1;
    }

    private BlockPos targetedBlock(MinecraftClient mc) {
        if (mc.crosshairTarget instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
            return hit.getBlockPos();
        }
        return null;
    }

    private boolean isChest(Config.Stop s) {
        return s.type.equals("input") || s.type.equals("output");
    }

    // ------------------------------------------------------------------ state machine

    private void go(Phase next) {
        phase = next;
        timer = 0;
    }

    private void releaseKeys(MinecraftClient mc) {
        mc.options.forwardKey.setPressed(false);
        mc.options.sprintKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
    }

    private void stop(ClientPlayerEntity p, String reason) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (phase == Phase.OFF) return;
        phase = Phase.OFF;
        clicks.clear();
        releaseKeys(mc);
        if (p != null) {
            p.closeHandledScreen();
            p.sendMessage(Text.literal("[GlassTrader] Stopped: " + reason + " (loops: " + loops
                + ", trades: " + tradesDone + ")"), false);
        }
    }

    private void beginMove() {
        releaseKeys(MinecraftClient.getInstance());
        moveTicks = 0;
        lastPos = null;
        go(Phase.MOVE);
    }

    /** Finish the current stop and head for the next one (wrapping around = one full loop). */
    private void advance() {
        clicks.clear();
        aimed = false;
        sweepTrading = false;
        boolean prevSweep = cfg.stops.get(si).type.equals("sweep");
        si++;
        if (si >= cfg.stops.size()) {
            si = 0;
            loops++;
            visited.clear();
        }
        // a new sweep pass starts: every villager is eligible again
        if (!prevSweep && cfg.stops.get(si).type.equals("sweep")) visited.clear();
        beginMove();
    }

    /** Called when a trade run is over: sweep -> keep walking, trade stop -> next stop. */
    private void finishTrading() {
        if (sweepTrading) {
            sweepTrading = false;
            moveTicks = 0;
            lastPos = null;
            go(Phase.MOVE);
        } else {
            advance();
        }
    }

    private void recoverChest(ClientPlayerEntity p, String why) {
        p.closeHandledScreen();
        clicks.clear();
        aimed = false;
        if (++fails >= MAX_FAILS) {
            stop(p, why + " (too many failures in a row)");
            return;
        }
        wait = 20;
        go(Phase.OPEN_CHEST);
    }

    private void tick(MinecraftClient mc) {
        if (phase == Phase.OFF) return;
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null || mc.interactionManager == null) {
            phase = Phase.OFF;
            return;
        }
        if (cfg.stops.isEmpty() || si >= cfg.stops.size()) {
            stop(p, "no stops");
            return;
        }
        if (wait > 0) {
            wait--;
            return;
        }
        timer++;
        Config.Stop stop = cfg.stops.get(si);

        switch (phase) {
            case MOVE -> doMove(mc, p, stop);
            case OPEN_CHEST -> {
                if (mc.currentScreen != null) return;
                if (stop.type.equals("input") && p.getInventory().getEmptySlot() == -1 && count(p, glass()) > 0) {
                    stop(p, "inventory full of glass - output chest probably full");
                    return;
                }
                BlockPos pos = new BlockPos(stop.cx, stop.cy, stop.cz);
                if (!p.canInteractWithBlockAt(pos, 0.0)) {
                    stop(p, "chest out of reach at stop " + (si + 1) + " - re-record it closer");
                    return;
                }
                if (!aim(p, Vec3d.ofCenter(pos))) return;
                BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false);
                mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
                go(Phase.WAIT_CHEST);
            }
            case WAIT_CHEST -> {
                if (p.currentScreenHandler instanceof GenericContainerScreenHandler h && h != p.playerScreenHandler) {
                    fails = 0;
                    if (stop.type.equals("input")) queueTakeEmeralds(mc, p, h);
                    else queueDeposit(mc, p, h);
                    go(Phase.CHEST_CLICKS);
                } else if (timer > SCREEN_TIMEOUT) {
                    recoverChest(p, "chest did not open");
                }
            }
            case CHEST_CLICKS -> {
                runClicks();
                if (clicks.isEmpty()) {
                    p.closeHandledScreen();
                    wait = 3;
                    advance();
                }
            }
            case TRADE_NEXT -> {
                if (mc.currentScreen != null) return;
                if (vIdx >= villagers.size() || count(p, Items.EMERALD) == 0) {
                    finishTrading();
                    return;
                }
                VillagerEntity v = villagers.get(vIdx);
                if (!v.isAlive() || !p.canInteractWithEntity(v, 0.0)) {
                    vIdx++;
                    return;
                }
                if (!aim(p, v.getPos().add(0, v.getHeight() * 0.6, 0))) return;
                vIdx++;
                visited.add(v.getId());
                mc.interactionManager.interactEntity(p, v, Hand.MAIN_HAND);
                go(Phase.WAIT_TRADE);
            }
            case WAIT_TRADE -> {
                if (p.currentScreenHandler instanceof MerchantScreenHandler m) {
                    int idx = findGlassOffer(m.getRecipes());
                    if (idx < 0) {
                        p.closeHandledScreen();
                        wait = 2;
                        go(Phase.TRADE_NEXT);
                    } else {
                        tradeIdx = idx;
                        stuck = 0;
                        go(Phase.TRADING);
                    }
                } else if (timer > SCREEN_TIMEOUT) {
                    p.closeHandledScreen();
                    wait = 2;
                    go(Phase.TRADE_NEXT);
                }
            }
            case TRADING -> doTrading(mc, p);
            default -> { }
        }
    }

    // ------------------------------------------------------------------ movement

    private void doMove(MinecraftClient mc, ClientPlayerEntity p, Config.Stop s) {
        if (mc.currentScreen != null) {          // someone opened a menu - pause movement
            releaseKeys(mc);
            return;
        }
        // sweep: trade with anybody newly in reach before continuing down the row
        if (s.type.equals("sweep") && count(p, Items.EMERALD) > 0 && hasRoom(p)) {
            List<VillagerEntity> near = mc.world.getEntitiesByClass(VillagerEntity.class,
                p.getBoundingBox().expand(8.0),
                v -> v.isAlive() && !v.isBaby() && !visited.contains(v.getId()) && p.canInteractWithEntity(v, 0.0));
            if (!near.isEmpty()) {
                releaseKeys(mc);
                villagers.clear();
                villagers.addAll(near);
                villagers.sort(Comparator.comparingInt(VillagerEntity::getId));
                vIdx = 0;
                sweepTrading = true;
                aimed = false;
                wait = 2;
                go(Phase.TRADE_NEXT);
                return;
            }
        }

        double dx = s.x - p.getX(), dz = s.z - p.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);

        if (dist < cfg.arriveRadius) {
            releaseKeys(mc);
            wait = Math.max(1, cfg.settleTicks);
            aimed = false;
            startAction(mc, p, s);
            return;
        }

        p.setYaw((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
        p.setPitch(5.0f);
        mc.options.forwardKey.setPressed(true);
        mc.options.sprintKey.setPressed(cfg.sprint);
        mc.options.jumpKey.setPressed(p.horizontalCollision && p.isOnGround());

        // stuck detection: must make at least 0.3 blocks of progress every 2 seconds
        moveTicks++;
        if (moveTicks % 40 == 0) {
            if (lastPos != null && lastPos.distanceTo(p.getPos()) < 0.3) {
                stop(p, "stuck on the way to stop " + (si + 1) + " - add a walk stop to steer around the obstacle");
                return;
            }
            lastPos = p.getPos();
        }
    }

    private void startAction(MinecraftClient mc, ClientPlayerEntity p, Config.Stop s) {
        switch (s.type) {
            case "input" -> go(Phase.OPEN_CHEST);
            case "output" -> {
                if (count(p, glass()) == 0) advance();
                else go(Phase.OPEN_CHEST);
            }
            case "trade" -> {
                villagers.clear();
                villagers.addAll(mc.world.getEntitiesByClass(VillagerEntity.class, p.getBoundingBox().expand(8.0),
                    v -> v.isAlive() && !v.isBaby() && p.canInteractWithEntity(v, 0.0)));
                villagers.sort(Comparator.comparingInt(VillagerEntity::getId));
                vIdx = 0;
                sweepTrading = false;
                go(Phase.TRADE_NEXT);
            }
            default -> advance();
        }
    }

    /** Turns the camera toward a point. Returns true once the camera has been aimed for 2 ticks. */
    private boolean aim(ClientPlayerEntity p, Vec3d target) {
        Vec3d e = p.getEyePos();
        double dx = target.x - e.x, dy = target.y - e.y, dz = target.z - e.z;
        double h = Math.sqrt(dx * dx + dz * dz);
        p.setYaw((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
        p.setPitch((float) -Math.toDegrees(Math.atan2(dy, h)));
        if (!aimed) {
            aimed = true;
            wait = 2;       // let the rotation packet reach the server before interacting
            return false;
        }
        aimed = false;
        return true;
    }

    // ------------------------------------------------------------------ trading

    private void doTrading(MinecraftClient mc, ClientPlayerEntity p) {
        if (!(p.currentScreenHandler instanceof MerchantScreenHandler m)) {
            wait = 2;
            go(Phase.TRADE_NEXT);
            return;
        }
        TradeOfferList offers = m.getRecipes();
        if (tradeIdx >= offers.size()) {
            p.closeHandledScreen();
            wait = 2;
            go(Phase.TRADE_NEXT);
            return;
        }
        TradeOffer o = offers.get(tradeIdx);

        if (!hasRoom(p)) {                       // full of glass: finish this stop, the output stop empties us
            p.closeHandledScreen();
            wait = 2;
            finishTrading();
            return;
        }
        if (o.isDisabled() || count(p, Items.EMERALD) < o.getDisplayedFirstBuyItem().getCount()) {
            p.closeHandledScreen();
            wait = 2;
            go(Phase.TRADE_NEXT);
            return;
        }

        if (m.getSlot(2).hasStack()) {
            mc.interactionManager.clickSlot(m.syncId, 2, 0, SlotActionType.QUICK_MOVE, p);
            tradesDone++;
            stuck = 0;
            wait = Math.max(1, cfg.tradeDelayTicks);
        } else {
            m.setRecipeIndex(tradeIdx);
            m.switchTo(tradeIdx);
            mc.getNetworkHandler().sendPacket(new SelectMerchantTradeC2SPacket(tradeIdx));
            wait = 1;
            if (++stuck > 15) {
                p.closeHandledScreen();
                wait = 2;
                go(Phase.TRADE_NEXT);
            }
        }
    }

    /** First usable offer: emeralds only (no second item) -> configured item, not sold out. */
    private int findGlassOffer(TradeOfferList offers) {
        Item want = glass();
        for (int i = 0; i < offers.size(); i++) {
            TradeOffer o = offers.get(i);
            if (o.isDisabled()) continue;
            if (!o.getSellItem().isOf(want)) continue;
            if (!o.getDisplayedFirstBuyItem().isOf(Items.EMERALD)) continue;
            if (!o.getDisplayedSecondBuyItem().isEmpty()) continue;
            return i;
        }
        return -1;
    }

    // ------------------------------------------------------------------ chest handling

    /** Tops the inventory up to cfg.emeraldsPerRound emeralds (exact amount, not whole stacks). */
    private void queueTakeEmeralds(MinecraftClient mc, ClientPlayerEntity p, GenericContainerScreenHandler h) {
        int need = cfg.emeraldsPerRound - count(p, Items.EMERALD);
        int chestSize = h.getRows() * 9;
        for (int i = 0; i < chestSize && need > 0; i++) {
            final int slot = i;
            ItemStack s = h.getSlot(i).getStack();
            if (!s.isOf(Items.EMERALD)) continue;
            int have = s.getCount();
            if (have <= need) {
                clicks.add(() -> click(mc, p, h, slot, 0, SlotActionType.QUICK_MOVE));
                need -= have;
            } else {
                final int n = need;
                clicks.add(() -> {
                    Slot empty = null;
                    for (int k = chestSize; k < h.slots.size(); k++) {
                        if (!h.getSlot(k).hasStack()) { empty = h.getSlot(k); break; }
                    }
                    if (empty == null) return;
                    click(mc, p, h, slot, 0, SlotActionType.PICKUP);          // cursor = whole stack
                    final int e = h.slots.indexOf(empty);
                    clicks.addFirst(() -> click(mc, p, h, slot, 0, SlotActionType.PICKUP)); // put rest back
                    for (int k = 0; k < n; k++) {
                        clicks.addFirst(() -> click(mc, p, h, e, 1, SlotActionType.PICKUP)); // place 1 emerald
                    }
                });
                need = 0;
            }
        }
    }

    private void queueDeposit(MinecraftClient mc, ClientPlayerEntity p, GenericContainerScreenHandler h) {
        int chestSize = h.getRows() * 9;
        Item g = glass();
        for (int i = chestSize; i < h.slots.size(); i++) {
            if (h.getSlot(i).getStack().isOf(g)) {
                final int slot = i;
                clicks.add(() -> click(mc, p, h, slot, 0, SlotActionType.QUICK_MOVE));
            }
        }
    }

    private void click(MinecraftClient mc, ClientPlayerEntity p, ScreenHandler h, int slot, int button, SlotActionType type) {
        mc.interactionManager.clickSlot(h.syncId, slot, button, type, p);
    }

    private void runClicks() {
        for (int i = 0; i < Math.max(1, cfg.clicksPerTick) && !clicks.isEmpty(); i++) {
            clicks.poll().run();
        }
    }

    // ------------------------------------------------------------------ helpers

    private Item glass() {
        Identifier id = Identifier.tryParse(cfg.tradeItem);
        return id == null ? Items.GLASS : Registries.ITEM.get(id);
    }

    private int count(ClientPlayerEntity p, Item item) {
        int total = 0;
        int size = Math.min(36, p.getInventory().size());
        for (int i = 0; i < size; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isOf(item)) total += s.getCount();
        }
        return total;
    }

    private boolean hasRoom(ClientPlayerEntity p) {
        if (p.getInventory().getEmptySlot() != -1) return true;
        Item g = glass();
        int size = Math.min(36, p.getInventory().size());
        for (int i = 0; i < size; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isOf(g) && s.getCount() < s.getMaxCount()) return true;
        }
        return false;
    }
}
