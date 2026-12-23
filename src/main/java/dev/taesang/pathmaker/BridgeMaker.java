package dev.taesang.pathmaker;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.TextGizmo;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;

public class BridgeMaker implements ClientModInitializer {

    enum Type { ARCH, SUSPENSION, TIED }
    record Style(String label, Type type, String deck, String slab, String edge, String rail,
                 String post, String postTop, String lamp, String support, String stair,
                 int postEvery, int span) {}

    private static final Map<String, Style> STYLES = new LinkedHashMap<>();
    static {
        STYLES.put("medieval", new Style("중세 돌 아치교", Type.ARCH,
                "cobblestone", "cobblestone_slab", "stone_bricks", "stone_brick_wall",
                "chiseled_stone_bricks", "stone_brick_wall", "lantern",
                "stone_bricks", "stone_brick_stairs", 5, 9));
        STYLES.put("industrial", new Style("근대 벽돌 철교", Type.ARCH,
                "polished_andesite", "polished_andesite_slab", "bricks", "iron_bars",
                "bricks", "brick_wall", "lantern",
                "bricks", "brick_stairs", 6, 11));
        STYLES.put("modern", new Style("현대 현수교", Type.SUSPENSION,
                "polished_deepslate", "polished_deepslate_slab", "white_concrete", "iron_bars",
                "white_concrete", "iron_bars", "lantern",
                "white_concrete", "gray_concrete", 8, 0));
        STYLES.put("future", new Style("미래 타이드 아치교", Type.TIED,
                "smooth_quartz", "smooth_quartz_slab", "quartz_block", "light_blue_stained_glass_pane",
                "quartz_pillar", "light_blue_stained_glass_pane", "sea_lantern",
                "quartz_block", "white_concrete", 6, 0));
    }
    private static final int[] COLORS = {0xFFD23F, 0x3D6BFF, 0xFF5FA2, 0x2EE6D6, 0xFF7A1A,
            0xB04CFF, 0x4CE03A, 0xFF3B3B, 0xFFFFFF, 0xA8FF60};

    private static String styleId = "medieval";
    private static int width = 5;
    private static BlockPos start, end;
    private static ClientLevel world;
    private static Map<BlockPos, BlockState> plan = new LinkedHashMap<>();
    private static final Map<Block, Integer> colors = new HashMap<>();
    private static List<Map.Entry<Block, int[]>> rows = List.of();  // 블록 → {남은 수, 보유}
    private static boolean auto, preview;
    private static String hint = "";
    private static int ticks;

    record Fake(BlockState before, BlockState after) {}
    private static final Map<BlockPos, Fake> fakes = new LinkedHashMap<>();

    /** PathMaker.realState 에서 호출 (미리보기 충돌 방지 Mixin 공유) */
    static BlockState realState(BlockGetter level, BlockPos pos, BlockState shown) {
        if (!preview || level != Minecraft.getInstance().level) return null;
        Fake f = fakes.get(pos);
        return f != null && f.after() == shown ? f.before() : null;
    }

    private static Block block(String id) {
        return BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(id));
    }

    private static BlockState state(String id) {
        return block(id).defaultBlockState();
    }

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> {
            var mood = ClientCommands.literal("mood");
            STYLES.forEach((id, s) -> mood.then(ClientCommands.literal(id).executes(c -> {
                styleId = id;
                c.getSource().sendFeedback(Component.literal("무드: " + s.label()));
                return rebuild(c.getSource());
            })));
            dispatcher.register(ClientCommands.literal("bridge")
                    .executes(c -> say(c.getSource(), "/bridge start → end, mood <medieval|industrial|modern|future>, "
                            + "width <3~9>, preview, auto, materials, reload, clear"))
                    .then(ClientCommands.literal("start").executes(c -> point(c.getSource(), true)))
                    .then(ClientCommands.literal("end").executes(c -> point(c.getSource(), false)))
                    .then(mood)
                    .then(ClientCommands.literal("width")
                            .then(ClientCommands.argument("n", IntegerArgumentType.integer(3, 9)).executes(c -> {
                                width = IntegerArgumentType.getInteger(c, "n") | 1;  // 홀수로
                                say(c.getSource(), "폭(난간 포함): " + width);
                                return rebuild(c.getSource());
                            })))
                    .then(ClientCommands.literal("reload").executes(c -> rebuild(c.getSource())))
                    .then(ClientCommands.literal("preview").executes(c -> {
                        if (preview) {
                            previewOff();
                            return say(c.getSource(), "미리보기를 껐어요.");
                        }
                        if (plan.isEmpty()) return say(c.getSource(), "먼저 start 와 end 를 지정하세요.");
                        previewOn();
                        return say(c.getSource(), "완성 미리보기예요. 클릭하면 꺼져요.");
                    }))
                    .then(ClientCommands.literal("auto").executes(c -> {
                        if (plan.isEmpty()) return say(c.getSource(), "먼저 start 와 end 를 지정하세요.");
                        previewOff();
                        auto = !auto;
                        hint = "";
                        return say(c.getSource(), "자동 설치 " + (auto ? "켜짐" : "꺼짐"));
                    }))
                    .then(ClientCommands.literal("materials").executes(c -> {
                        Map<Block, Integer> total = new LinkedHashMap<>();
                        plan.values().forEach(s -> total.merge(s.getBlock(), 1, Integer::sum));
                        total.forEach((b, n) -> c.getSource().sendFeedback(b.getName().copy().append(" × " + n)));
                        return 1;
                    }))
                    .then(ClientCommands.literal("clear").executes(c -> {
                        reset();
                        return say(c.getSource(), "다리 설계를 지웠어요.");
                    })));
        });

        ClientTickEvents.START_CLIENT_TICK.register(mc -> {
            if (preview && (mc.options.keyAttack.isDown() || mc.options.keyUse.isDown())) previewOff();
        });
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (world != null && mc.level != world) {
                reset();
                world = null;
                return;
            }
            if (world == null || mc.player == null) return;
            ticks++;
            if (auto && !preview && mc.gui.screen() == null && ticks % 4 == 0) placeOne(mc);
            if (!preview && ticks % 10 == 0) count(mc);
        });
        LevelRenderEvents.BEFORE_GIZMOS.register(context -> render());
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("pathmaker", "bridge"), BridgeMaker::drawHud);
    }

    private static int say(FabricClientCommandSource src, String text) {
        src.sendFeedback(Component.literal(text));
        return 1;
    }

    private static void reset() {
        previewOff();
        start = end = null;
        plan = new LinkedHashMap<>();
        rows = List.of();
        auto = false;
        hint = "";
    }

    /** 지점은 발밑 좌표로만 */
    private static int point(FabricClientCommandSource src, boolean isStart) {
        Minecraft mc = Minecraft.getInstance();
        if (world != mc.level) reset();
        world = mc.level;
        previewOff();
        BlockPos p = BlockPos.containing(mc.player.getX(), mc.player.getY() - 0.2, mc.player.getZ());
        if (isStart) start = p; else end = p;
        auto = false;
        plan = new LinkedHashMap<>();  // 새 위치는 이전 설계와 무관
        say(src, (isStart ? "시작점: " : "끝점: ") + p.toShortString());
        return rebuild(src);
    }

    private static int rebuild(FabricClientCommandSource src) {
        if (start == null || end == null || world != Minecraft.getInstance().level) return 1;
        previewOff();
        double dx = end.getX() - start.getX(), dz = end.getZ() - start.getZ(), len = Math.hypot(dx, dz);
        String error = null;
        if (len < 4 || len > 128) error = "다리 길이는 4~128블록이어야 해요.";
        else if (Math.abs(end.getY() - start.getY()) / len > 0.45) error = "경사가 너무 가파라요. 더 길게 잡아주세요.";
        else {
            for (int i = 0; i <= (int) len; i += 8) {
                if (!world.hasChunk((int) (start.getX() + dx * i / len) >> 4,
                        (int) (start.getZ() + dz * i / len) >> 4)) error = "먼 구간이 로드되지 않았어요. 가까이 가서 /bridge reload";
            }
            if (!world.hasChunk(end.getX() >> 4, end.getZ() >> 4)) error = "끝점이 로드되지 않았어요.";
        }
        if (error != null) {
            plan = new LinkedHashMap<>();
            rows = List.of();
            auto = false;
            src.sendError(Component.literal(error));
            return 0;
        }
        design();
        return say(src, STYLES.get(styleId).label() + " 설계 " + plan.size() + "칸");
    }

    /** 다리 위의 한 칸: along = 시작점에서의 거리, full = 온전한 블록 높이인지, y = 바닥 블록 높이 */
    record Cell(int x, int z, double along, boolean edge, boolean full, int y, int top) {}

    private static void design() {
        Style st = STYLES.get(styleId);
        Set<BlockPos> old = new HashSet<>(plan.keySet());  // 이미 놓은 다리를 지형으로 착각하지 않게
        Map<BlockPos, BlockState> out = new LinkedHashMap<>();
        double dx = end.getX() - start.getX(), dz = end.getZ() - start.getZ(), len = Math.hypot(dx, dz);
        double ux = dx / len, uz = dz / len;  // x 나 z 가 같으면 한쪽이 0 → 완전 직선
        double half = width / 2 + (dx == 0 || dz == 0 ? 0.01 : 0.35);
        double rise = end.getY() - start.getY();
        double camber = styleId.equals("medieval") ? Math.min(2, len / 10) : 0;
        if ((Math.abs(rise) + camber * 3.2) / len > 0.5) camber = 0;

        List<Cell> cells = new ArrayList<>();
        int reach = width + 1;
        for (int x = Math.min(start.getX(), end.getX()) - reach; x <= Math.max(start.getX(), end.getX()) + reach; x++) {
            for (int z = Math.min(start.getZ(), end.getZ()) - reach; z <= Math.max(start.getZ(), end.getZ()) + reach; z++) {
                double px = x - start.getX(), pz = z - start.getZ();
                double along = px * ux + pz * uz, lat = pz * ux - px * uz;
                if (along < -0.3 || along > len + 0.3 || Math.abs(lat) > half) continue;
                boolean edge = false;
                for (Direction d : Direction.Plane.HORIZONTAL) {
                    if (Math.abs((pz + d.getStepZ()) * ux - (px + d.getStepX()) * uz) > half) edge = true;
                }
                double t = Math.max(0, Math.min(1, along / len));
                double h = Math.round((start.getY() + rise * t + camber * Math.sin(Math.PI * t)) * 2) / 2.0;
                boolean full = h == Math.floor(h);
                int y = full ? (int) h : (int) Math.floor(h) + 1;
                cells.add(new Cell(x, z, along, edge, full, y, (int) Math.ceil(h)));
            }
        }
        cells.sort(Comparator.comparingDouble(Cell::along));

        // 1) 바닥
        for (Cell c : cells) {
            BlockPos p = new BlockPos(c.x(), c.edge() ? c.top() : c.y(), c.z());
            BlockState s = state(c.edge() ? st.edge() : c.full() ? st.deck() : st.slab());
            int k = (int) Math.round(c.along());
            if (c.edge() && st.type() == Type.TIED && k % 4 == 2) s = state("sea_lantern");
            double lat = (c.z() - start.getZ()) * ux - (c.x() - start.getX()) * uz;
            if (!c.edge() && c.full() && st.type() == Type.SUSPENSION && Math.abs(lat) < 0.5 && k % 4 < 2) {
                s = state("white_concrete");  // 중앙 차선
            }
            out.put(p, s);
        }

        // 2) 난간: 일정 간격의 기둥 + 랜턴, 사이는 낮은 난간
        for (Cell c : cells) {
            if (!c.edge()) continue;
            int k = (int) Math.round(c.along());
            BlockPos p = new BlockPos(c.x(), c.top() + 1, c.z());
            boolean post = k % st.postEvery() == 0 || k >= (int) Math.round(len);
            if (!post) {
                out.putIfAbsent(p, state(st.rail()));
                continue;
            }
            out.putIfAbsent(p, state(st.post()));
            if (st.type() == Type.TIED) {
                out.putIfAbsent(p.above(), state(st.lamp()));
            } else {
                out.putIfAbsent(p.above(), state(st.postTop()));
                out.putIfAbsent(p.above(2), state(st.lamp()));
            }
        }

        // 3) 구조물
        if (st.type() == Type.ARCH) arches(out, cells, st, len, ux, uz, old);
        else cables(out, cells, st, len, old);

        connect(out);
        plan = out;
        colors.clear();
        out.values().forEach(s -> colors.putIfAbsent(s.getBlock(), COLORS[colors.size() % COLORS.length]));
        count(Minecraft.getInstance());
    }

    private static void arches(Map<BlockPos, BlockState> out, List<Cell> cells, Style st,
                               double len, double ux, double uz, Set<BlockPos> old) {
        int n = (int) Math.max(1, Math.round(len / st.span()));
        double span = len / n;
        int depth = (int) Math.min(4, Math.max(1, span / 2 - 1));
        Direction forward = Math.abs(ux) >= Math.abs(uz)
                ? (ux > 0 ? Direction.EAST : Direction.WEST)
                : (uz > 0 ? Direction.SOUTH : Direction.NORTH);
        for (Cell c : cells) {
            int deck = c.edge() ? c.top() : c.y();
            long k = Math.round(c.along() / span);
            if (k > 0 && k < n && Math.abs(c.along() - k * span) < 0.75) {  // 교각
                pillar(out, c.x(), deck - 1, c.z(), st.support(), old);
                continue;
            }
            if (!c.edge()) continue;
            double u = Math.max(0, c.along()) % span;
            int drop = (int) Math.round(depth * (1 - Math.sin(Math.PI * u / span)));
            for (int i = 1; i <= drop; i++) {
                BlockState s = state(st.support());
                if (i == drop) {  // 아치 아랫면은 거꾸로 놓은 계단으로 둥글게
                    s = state(st.stair())
                            .setValue(BlockStateProperties.HALF, Half.TOP)
                            .setValue(BlockStateProperties.HORIZONTAL_FACING,
                                    u < span / 2 ? forward.getOpposite() : forward);
                }
                out.putIfAbsent(new BlockPos(c.x(), deck - i, c.z()), s);
            }
        }
    }

    /** 현수교(주탑 + 포물선 주케이블)와 타이드 아치(상부 아치). stair 칸은 케이블 재료 */
    private static void cables(Map<BlockPos, BlockState> out, List<Cell> cells, Style st,
                               double len, Set<BlockPos> old) {
        boolean tied = st.type() == Type.TIED;
        int height = (int) Math.max(5, Math.min(10, len / 5));
        double t1 = Math.round(len * 0.2), t2 = Math.round(len * 0.8);
        double arc = Math.max(3, Math.min(8, len / 4));
        for (Cell c : cells) {
            int a = (int) Math.round(c.along());
            boolean tower = !tied && (a == (int) t1 || a == (int) t2);
            if (tower) {
                pillar(out, c.x(), (c.edge() ? c.top() : c.y()) - 1, c.z(), st.support(), old);
                if (c.edge()) {
                    for (int h = 1; h <= height; h++) out.put(new BlockPos(c.x(), c.top() + h, c.z()), state(st.support()));
                }
                out.put(new BlockPos(c.x(), c.top() + height + 1, c.z()), state(st.support()));  // 가로보
                continue;
            }
            if (!c.edge()) continue;
            int now = cableY(tied, c.along(), len, t1, t2, height, arc);
            int prev = cableY(tied, c.along() - 1, len, t1, t2, height, arc);
            // 이전 칸 높이까지 세로로 이어서 블록끼리 면이 닿게
            for (int y = Math.min(now, prev); y <= Math.max(now, prev); y++) {
                out.putIfAbsent(new BlockPos(c.x(), c.top() + y, c.z()), state(st.stair()));
            }
            if (a % (tied ? 4 : 3) == 0) {
                for (int y = 2; y < Math.min(now, prev); y++) {
                    out.putIfAbsent(new BlockPos(c.x(), c.top() + y, c.z()), state(st.rail()));
                }
            }
        }
    }

    /** 바닥에서 케이블까지의 높이 */
    private static int cableY(boolean tied, double a, double len, double t1, double t2, int height, double arc) {
        a = Math.max(0, Math.min(len, a));
        double h;
        if (tied) h = 1 + arc * Math.sin(Math.PI * a / len);
        else if (a < t1) h = 1 + height * a / t1;
        else if (a > t2) h = 1 + height * (len - a) / (len - t2);
        else {
            double r = (a - (t1 + t2) / 2) / ((t2 - t1) / 2);
            h = 2 + (height - 1) * r * r;
        }
        return (int) Math.round(h);
    }

    /** 지면에 닿을 때까지 아래로 (최대 32칸) */
    private static void pillar(Map<BlockPos, BlockState> out, int x, int y, int z, String id, Set<BlockPos> old) {
        for (int i = 0; i < 32; i++) {
            BlockPos p = new BlockPos(x, y - i, z);
            BlockState s = world.getBlockState(p);
            if (!old.contains(p) && s.getFluidState().isEmpty() && !s.getCollisionShape(world, p).isEmpty()
                    && !s.is(BlockTags.LEAVES)) break;
            out.putIfAbsent(p, state(id));
        }
    }

    /** 미리보기에서 철창/유리판이 이어져 보이게 */
    private static void connect(Map<BlockPos, BlockState> out) {
        Map<Direction, BooleanProperty> sides = Map.of(
                Direction.NORTH, BlockStateProperties.NORTH, Direction.SOUTH, BlockStateProperties.SOUTH,
                Direction.EAST, BlockStateProperties.EAST, Direction.WEST, BlockStateProperties.WEST);
        out.replaceAll((pos, s) -> {
            if (!s.hasProperty(BlockStateProperties.NORTH)) return s;
            for (var side : sides.entrySet()) {
                if (out.containsKey(pos.relative(side.getKey()))) s = s.setValue(side.getValue(), true);
            }
            return s;
        });
    }

    // ───────── 자동 설치 ─────────

    private static void placeOne(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (mc.gameMode == null || player.containerMenu != player.inventoryMenu) return;
        Vec3 eye = player.getEyePosition();
        List<BlockPos> near = new ArrayList<>();
        for (BlockPos p : plan.keySet()) {
            if (eye.distanceToSqr(Vec3.atCenterOf(p)) <= 4.3 * 4.3 && world.getBlockState(p).canBeReplaced()
                    && !player.getBoundingBox().intersects(new AABB(p))) near.add(p);
        }
        near.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY)
                .thenComparingDouble(p -> eye.distanceToSqr(Vec3.atCenterOf(p))));
        hint = "";
        var inventory = player.getInventory();
        for (BlockPos pos : near) {
            BlockState want = plan.get(pos);
            int slot = -1;
            for (int i = 0; i < 36 && slot < 0; i++) {
                if (inventory.getItem(i).is(want.getBlock().asItem())) slot = i;
            }
            if (slot < 0) continue;  // 가진 만큼만 설치
            for (Direction dir : Direction.values()) {
                BlockPos n = pos.relative(dir);
                BlockState support = world.getBlockState(n);
                // 빈 칸, 상자처럼 열리는 블록에는 대고 놓지 않음
                if (support.canBeReplaced() || support.hasBlockEntity() || support.is(Blocks.CRAFTING_TABLE)
                        || support.is(BlockTags.DOORS) || support.is(BlockTags.TRAPDOORS)
                        || support.is(BlockTags.FENCE_GATES)) continue;
                Direction face = dir.getOpposite();
                Vec3 hit = Vec3.atCenterOf(n).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
                if (dir.getAxis().isHorizontal()) {
                    boolean top = want.hasProperty(BlockStateProperties.HALF)
                            && want.getValue(BlockStateProperties.HALF) == Half.TOP;
                    hit = hit.add(0, top ? 0.25 : -0.25, 0);
                }
                if (slot >= 9) {  // 가방 → 손에 든 칸으로 교체하고 다음 차례에 설치
                    mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, slot,
                            inventory.getSelectedSlot(), ContainerInput.SWAP, player);
                    return;
                }
                inventory.setSelectedSlot(slot);
                BlockHitResult result = new BlockHitResult(hit, face, n, false);
                BlockPlaceContext ctx = new BlockPlaceContext(player, InteractionHand.MAIN_HAND,
                        player.getMainHandItem(), result);
                if (!ctx.canPlace() || !ctx.getClickedPos().equals(pos)) continue;
                BlockState would = want.getBlock().getStateForPlacement(ctx);
                if (would == null) continue;
                // 실제로 놓일 모양이 설계와 같을 때만 설치 (시점을 속이지 않음)
                if (!same(want, would, BlockStateProperties.HORIZONTAL_FACING)) {
                    hint = "계단: " + korean(want.getValue(BlockStateProperties.HORIZONTAL_FACING)) + "쪽을 보세요";
                    continue;
                }
                if (!same(want, would, BlockStateProperties.HALF) || !same(want, would, BlockStateProperties.SLAB_TYPE)
                        || !same(want, would, BlockStateProperties.AXIS)) continue;
                if (mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, result).consumesAction()) {
                    player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
                    return;
                }
            }
        }
    }

    private static <T extends Comparable<T>> boolean same(BlockState a, BlockState b, Property<T> property) {
        return !a.hasProperty(property) || a.getValue(property).equals(b.getValue(property));
    }

    private static String korean(Direction d) {
        return switch (d) {
            case EAST -> "동";
            case WEST -> "서";
            case SOUTH -> "남";
            default -> "북";
        };
    }

    // ───────── 미리보기 / 표시 ─────────

    private static void previewOn() {
        preview = true;
        auto = false;
        plan.forEach((pos, after) -> {
            if (!world.hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) return;
            BlockState before = world.getBlockState(pos);
            if (before.is(after.getBlock()) || before.hasBlockEntity()) return;
            world.setBlock(pos, after, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            fakes.put(pos, new Fake(before, after));
        });
    }

    private static void previewOff() {
        ClientLevel level = Minecraft.getInstance().level;
        if (level != null && level == world) {
            fakes.forEach((pos, f) -> {
                if (level.getBlockState(pos) == f.after()) {
                    level.setBlock(pos, f.before(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                }
            });
        }
        fakes.clear();
        preview = false;
    }

    private static void count(Minecraft mc) {
        Map<Block, int[]> need = new LinkedHashMap<>();
        plan.forEach((pos, s) -> {
            if (!mc.level.getBlockState(pos).is(s.getBlock())) {
                need.computeIfAbsent(s.getBlock(), b -> new int[2])[0]++;
            }
        });
        var inventory = mc.player.getInventory();
        need.forEach((b, n) -> {
            for (int i = 0; i < inventory.getContainerSize(); i++) {
                ItemStack stack = inventory.getItem(i);
                if (stack.is(b.asItem())) n[1] += stack.getCount();
            }
        });
        rows = new ArrayList<>(need.entrySet());
        rows.sort((a, b) -> b.getValue()[0] - a.getValue()[0]);
    }

    private static void render() {
        Minecraft mc = Minecraft.getInstance();
        if (preview || mc.player == null || world == null || mc.level != world) return;
        marker(start, "다리 시작", 0x40FF60);
        marker(end, "다리 끝", 0xFF4040);
        BlockPos me = mc.player.blockPosition();
        plan.forEach((pos, want) -> {
            if (pos.distSqr(me) > 40 * 40 || world.getBlockState(pos).is(want.getBlock())) return;
            AABB box = new AABB(pos).deflate(0.05);
            if (want.hasProperty(BlockStateProperties.SLAB_TYPE)) box = box.setMaxY(pos.getY() + 0.5);
            else if (!want.isSolidRender()) box = new AABB(pos).deflate(0.25);
            int color = colors.get(want.getBlock());
            Gizmos.cuboid(box, GizmoStyle.strokeAndFill(0xFF000000 | color, 1.5f, 0x50000000 | color));
        });
    }

    private static void marker(BlockPos p, String text, int color) {
        if (p == null) return;
        Gizmos.cuboid(new AABB(p.getX() + 0.4, p.getY() + 1.05, p.getZ() + 0.4,
                        p.getX() + 0.6, p.getY() + 2.6, p.getZ() + 0.6),
                GizmoStyle.strokeAndFill(0xFF000000 | color, 2f, 0x90000000 | color));
        Gizmos.billboardText(text, new Vec3(p.getX() + 0.5, p.getY() + 2.9, p.getZ() + 0.5),
                TextGizmo.Style.forColorAndCentered(0xFF000000 | color).withScale(0.5f));
    }

    /** 길 모드 재료창(오른쪽)과 겹치지 않게 왼쪽에 표시 */
    private static void drawHud(GuiGraphicsExtractor g) {
        Minecraft mc = Minecraft.getInstance();
        if (plan.isEmpty() || mc.player == null || mc.level != world) return;
        if (preview) {
            g.text(mc.font, "다리 미리보기 (클릭하면 종료)", 4, 4, 0xFFFFE080, true);
            return;
        }
        int y = 4;
        g.fill(2, 2, 150, 28 + Math.max(1, rows.size()) * 18, 0x90000000);
        g.text(mc.font, "다리 (보유/필요) " + (auto ? "[자동]" : ""), 6, y, 0xFFFFE080, true);
        g.text(mc.font, hint, 6, y += 11, 0xFFFF9090, true);
        y += 12;
        if (rows.isEmpty()) g.text(mc.font, "완성!", 6, y, 0xFF80FF80, true);
        for (var row : rows) {
            int need = row.getValue()[0], have = row.getValue()[1];
            g.fill(4, y, 8, y + 16, 0xFF000000 | colors.get(row.getKey()));
            g.item(new ItemStack(row.getKey()), 11, y);
            g.text(mc.font, have + "/" + need, 31, y + 4, have >= need ? 0xFF80FF80 : 0xFFFFFFFF, true);
            y += 18;
        }
    }
}
