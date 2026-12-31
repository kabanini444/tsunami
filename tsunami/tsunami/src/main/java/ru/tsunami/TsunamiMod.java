package ru.tsunami;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import java.util.Set;

public class TsunamiMod implements ModInitializer {
    private static final int DAY = 24000;
    private static final int WARNING = 1200;      // 1 минута
    private static final int HALF_WIDTH = 16;     // ширина волны 33 блока
    private static final int SEA_START = 12;      // откуда волна выходит в море
    private static final int[] MAX_INLAND = {0, 10, 25, 50}; // по уровням
    // камень, который обычно ставит игрок (природный камень не ломается)
    private static final Set<String> BUILT_STONE = Set.of(
            "cobblestone", "cobblestone_stairs", "cobblestone_slab", "cobblestone_wall",
            "stone_bricks", "stone_brick_stairs", "stone_brick_slab", "stone_brick_wall",
            "stone_stairs", "stone_slab", "smooth_stone", "smooth_stone_slab");
    private static final Set<String> EARTH = Set.of(
            "dirt", "grass_block", "coarse_dirt", "rooted_dirt", "podzol", "dirt_path", "farmland");
    private static final int SEARCH = 96;         // поиск берега вокруг игрока

    private static final int RECEDE = 12; // на сколько блоков отходит море

    private Block waveWater;
    private Coast warnedCoast;
    private int recededRows;
    private final List<BlockPos> drained = new ArrayList<>();
    private final ArrayDeque<List<BlockPos>> slices = new ArrayDeque<>();

    private long scheduledDay = -1;
    private long waveTime = -1;
    private boolean warned;
    private Wave wave;

    private record Coast(BlockPos shore, Direction toLand, int distance) {}

    private static class Wave {
        Coast coast;
        int step = -SEA_START; // меньше 0 - море, больше 0 - суша
        int timer;
        int level;
    }

    @Override
    public void onInitialize() {
        ResourceKey<Block> key = ResourceKey.create(Registries.BLOCK,
                Identifier.fromNamespaceAndPath("tsunami", "wave_water"));
        waveWater = Registry.register(BuiltInRegistries.BLOCK, key, new WaveBlock(
                BlockBehaviour.Properties.of().setId(key).noCollision().noOcclusion()
                        .replaceable().noLootTable().strength(100.0F)));
        // при выходе вернуть море и убрать волну
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> cleanup(server.overworld()));
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            scheduledDay = -1;
            waveTime = -1;
            wave = null;
            warnedCoast = null;
            drained.clear();
            slices.clear();
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) ->
        {
            // /tsunami_otliv - полная проверка: море отходит, через минуту волна
            dispatcher.register(Commands.literal("tsunami_otliv").executes(context -> {
                waveTime = context.getSource().getServer().overworld().getGameTime() + WARNING;
                warned = false;
                return 1;
            }));
            // /tsunami1, /tsunami2, /tsunami3 - проверка нужного уровня
            for (int i = 1; i <= 3; i++) {
                int waveLevel = i;
                dispatcher.register(Commands.literal("tsunami" + i).executes(context -> {
                    start(context.getSource().getServer(), waveLevel);
                    return 1;
                }));
            }
        });
    }

    private void tick(MinecraftServer server) {
        ServerLevel level = server.overworld();
        long time = level.getGameTime();
        long day = time / DAY;

        if (day != scheduledDay) {
            scheduledDay = day;
            waveTime = day * DAY + WARNING + level.getRandom().nextInt(DAY - WARNING);
            warned = false;
            warnedCoast = null;
        }

        if (time % 20 == 0) {
            for (ServerPlayer player : level.players()) {
                player.sendOverlayMessage(Component.literal("День " + (day + 1)));
            }
        }

        if (!warned && time >= waveTime - WARNING && time < waveTime) {
            warned = true;
            warnedCoast = nearestCoast(level);
            recededRows = 0;
            if (warnedCoast != null) say(server, "Море отступает... До волны 1 минута!");
        }

        // море отходит постепенно, по ряду в 2 секунды
        if (warnedCoast != null && wave == null && recededRows < RECEDE && time % 40 == 0) {
            drainRow(level, warnedCoast, ++recededRows);
        }

        if (time == waveTime) {
            start(server, (int) Math.min(day + 1, 3));
        }

        if (time % 20 == 0) {
            for (ServerPlayer player : level.players()) {
                pressure(level, player);
            }
        }

        if (wave != null && ++wave.timer >= 4) {
            wave.timer = 0;
            move(level);
        }
    }

    private void say(MinecraftServer server, String text) {
        server.getPlayerList().broadcastSystemMessage(Component.literal(text), false);
    }

    private void start(MinecraftServer server, int waveLevel) {
        ServerLevel level = server.overworld();
        removeWave(level);
        Coast best = warnedCoast != null ? warnedCoast : nearestCoast(level);
        warnedCoast = null;
        if (best == null) {
            say(server, "Цунами прошло стороной: рядом нет моря.");
            return;
        }
        wave = new Wave();
        wave.coast = best;
        wave.level = waveLevel;
        say(server, "ЦУНАМИ! Уровень " + waveLevel);
    }

    private Coast nearestCoast(ServerLevel level) {
        Coast best = null;
        for (ServerPlayer player : level.players()) {
            for (Direction toSea : Direction.Plane.HORIZONTAL) {
                Coast coast = findCoast(level, player.blockPosition(), toSea);
                if (coast != null && (best == null || coast.distance() < best.distance())) {
                    best = coast;
                }
            }
        }
        return best;
    }

    private void drainRow(ServerLevel level, Coast coast, int row) {
        Direction side = coast.toLand().getClockWise();
        for (int w = -HALF_WIDTH; w <= HALF_WIDTH; w++) {
            for (int y = 0; y < 4; y++) {
                BlockPos pos = coast.shore().relative(coast.toLand(), -row).relative(side, w).below(y);
                if (level.isLoaded(pos) && level.getBlockState(pos).is(Blocks.WATER)) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    drained.add(pos);
                }
            }
        }
    }

    private void removeSlice(ServerLevel level) {
        List<BlockPos> slice = slices.poll();
        if (slice == null) return;
        for (BlockPos pos : slice) {
            if (level.getBlockState(pos).is(waveWater)) {
                level.removeBlock(pos, false);
                // на месте ушедшей воды в ямках остаются лужи
                for (int y = 0; y < 3; y++) puddle(level, pos.below(y));
            }
        }
    }

    private void removeWave(ServerLevel level) {
        while (!slices.isEmpty()) removeSlice(level);
    }

    private void restoreSea(ServerLevel level) {
        for (BlockPos pos : drained) {
            if (level.getBlockState(pos).isAir()) level.setBlockAndUpdate(pos, Blocks.WATER.defaultBlockState());
        }
        drained.clear();
    }

    private void cleanup(ServerLevel level) {
        removeWave(level);
        restoreSea(level);
        warnedCoast = null;
        wave = null;
    }

    // ставит воду волны в свободный блок
    private void placeWater(ServerLevel level, BlockPos pos, int layers, List<BlockPos> slice) {
        BlockState state = level.getBlockState(pos);
        boolean free = state.isAir() || (state.canBeReplaced() && state.getFluidState().isEmpty());
        if (!free) return;
        level.setBlock(pos, waveWater.defaultBlockState().setValue(WaveBlock.LAYERS, layers), Block.UPDATE_CLIENTS);
        level.scheduleTick(pos, waveWater, 100);
        slice.add(pos.immutable());
    }

    // Идём от игрока в сторону toSea, пока не найдём 8 блоков воды подряд
    private Coast findCoast(ServerLevel level, BlockPos from, Direction toSea) {
        BlockPos start = new BlockPos(from.getX(), level.getSeaLevel() - 1, from.getZ());
        int water = 0;
        for (int i = 0; i <= SEARCH; i++) {
            BlockPos pos = start.relative(toSea, i);
            if (!level.isLoaded(pos)) return null;
            water = level.getFluidState(pos).is(FluidTags.WATER) ? water + 1 : 0;
            if (water == 8) {
                int shore = i - 8; // последний блок суши
                return new Coast(start.relative(toSea, Math.max(shore, 0)), toSea.getOpposite(), Math.max(shore, 0));
            }
        }
        return null;
    }

    private static int height(int waveLevel, int inland) {
        if (waveLevel == 1) {
            if (inland < 4) return 4;
            if (inland < 6) return 3;
            if (inland < 8) return 2;
            return inland < 10 ? 1 : 0;
        }
        if (inland < 4) return waveLevel == 2 ? 8 : 16;
        int top = waveLevel == 2 ? 7 : 15;
        return Math.max(top - (inland - 4) / 3, 0);
    }

    private static String id(BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
    }

    private static boolean isWooden(BlockState state) {
        return state.is(BlockTags.PLANKS) || state.is(BlockTags.WOODEN_STAIRS)
                || state.is(BlockTags.WOODEN_SLABS) || state.is(BlockTags.WOODEN_FENCES)
                || state.is(BlockTags.WOODEN_DOORS);
    }

    // y - высота блока внутри волны, 0 - самый низ
    private static boolean waveBreaks(BlockState state, int waveLevel, int y) {
        if (state.is(BlockTags.LEAVES)) return true;
        String id = id(state);
        if (waveLevel >= 2 && (EARTH.contains(id) || id.contains("glass"))) return true;
        if (waveLevel >= 3) {
            if (state.is(BlockTags.LOGS) || isWooden(state)) return true;
            return y < 4 && BUILT_STONE.contains(id);
        }
        return false;
    }

    private static boolean pressureBreaks(BlockState state, int atm) {
        String id = id(state);
        if (atm >= 2 && (state.is(BlockTags.LEAVES) || isWooden(state))) return true;
        if (atm >= 3 && (state.is(BlockTags.LOGS) || id.contains("glass"))) return true;
        return atm >= 4 && BUILT_STONE.contains(id);
    }

    // сколько блоков воды подряд над точкой (включая саму точку)
    private static int waterAbove(ServerLevel level, BlockPos pos) {
        int depth = 0;
        while (depth < 80 && level.getFluidState(pos.above(depth)).is(FluidTags.WATER)) depth++;
        return depth;
    }

    private void pressure(ServerLevel level, ServerPlayer player) {
        // 10 блоков = 1 атмосфера = полсердца в секунду
        int atm = waterAbove(level, BlockPos.containing(player.getX(), player.getEyeY(), player.getZ())) / 10;
        if (atm > 0) {
            player.hurtServer(level, level.damageSources().drown(), atm);
        }

        // постройки рядом с игроком, на глубине от 20 блоков
        BlockPos center = player.blockPosition();
        if (center.getY() > level.getSeaLevel() - 12) return;
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-8, -6, -8), center.offset(8, 6, 8))) {
            BlockState state = level.getBlockState(pos);
            if (!pressureBreaks(state, 4)) continue;
            int depth = waterAbove(level, pos.above());
            for (Direction side : Direction.Plane.HORIZONTAL) {
                depth = Math.max(depth, waterAbove(level, pos.relative(side)));
            }
            if (pressureBreaks(state, depth / 10)) {
                level.removeBlock(pos.immutable(), false);
            }
        }
    }

    // лужа остаётся только в ямке, закрытой со всех сторон
    private void puddle(ServerLevel level, BlockPos pos) {
        if (!level.getBlockState(pos).isAir() || !level.getBlockState(pos.below()).isSolid()) return;
        for (Direction side : Direction.Plane.HORIZONTAL) {
            if (!level.getBlockState(pos.relative(side)).isSolid()) return;
        }
        level.setBlockAndUpdate(pos, Blocks.WATER.defaultBlockState());
    }

    private void move(ServerLevel level) {
        Direction forward = wave.coast.toLand();
        Direction side = forward.getClockWise();
        int height = height(wave.level, Math.max(wave.step, 0));
        BlockPos front = wave.coast.shore().relative(forward, wave.step).above();

        List<BlockPos> slice = new ArrayList<>();
        for (int w = -HALF_WIDTH; w <= HALF_WIDTH; w++) {
            BlockPos column = front.relative(side, w);
            // неровный гребень: верхний слой от 1 до 5, движется вместе с волной
            int crest = 1 + Math.floorMod(w / 2 + wave.step, 5);
            if (!level.isLoaded(column)) continue;
            for (int y = 0; y < height; y++) {
                BlockPos pos = column.above(y);
                // в море волна ничего не ломает
                if (wave.step > 0 && waveBreaks(level.getBlockState(pos), wave.level, y)) {
                    level.removeBlock(pos, false);
                }
                placeWater(level, pos, y == height - 1 ? crest : 5, slice);
            }
            // пена на гребне
            if (height > 0 && w % 3 == 0) {
                level.sendParticles(ParticleTypes.CLOUD,
                        column.getX() + 0.5, column.getY() + height, column.getZ() + 0.5,
                        3, 0.5, 0.2, 0.5, 0.02);
            }
        }

        for (ServerPlayer player : level.players()) {
            BlockPos p = player.blockPosition();
            int ahead = (p.getX() - front.getX()) * forward.getStepX() + (p.getZ() - front.getZ()) * forward.getStepZ();
            int across = (p.getX() - front.getX()) * side.getStepX() + (p.getZ() - front.getZ()) * side.getStepZ();
            int up = p.getY() - front.getY();
            if (Math.abs(ahead) <= 1 && Math.abs(across) <= HALF_WIDTH && up >= -2 && up < height) {
                player.push(forward.getStepX() * 0.6, 0.15, forward.getStepZ() * 0.6);
                player.connection.send(new ClientboundSetEntityMotionPacket(player));
            }
        }

        slices.add(slice);
        while (slices.size() > 3) removeSlice(level); // толщина волны 3 блока

        if (++wave.step > MAX_INLAND[wave.level]) {
            removeWave(level);
            restoreSea(level);
            wave = null;
        }
    }
}
