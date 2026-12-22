package dev.taesang.pathmaker;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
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
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.TextGizmo;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;

public class PathMaker implements ClientModInitializer {

    /** core = 길 한가운데에서의 비율(%), edge = 가장자리에서의 비율(%). 각각 합이 100 */
    record Mix(Block block, int core, int edge) {}
    record Mood(String label, double width, double wobble, List<Mix> ground,
                List<Block> deco, int decoChance, Block post, int postEvery) {}
    /** ground=true 는 지면 교체, false 는 지면 위에 놓는 장식 */
    record Ghost(BlockPos pos, Block block, boolean ground) {}
    /** 홀로그램에서의 색(실제 블록 색이 아니라 서로 잘 구분되는 색)과 짧은 이름 */
    record Look(int color, String name) {}

    private static final Map<String, Mood> MOODS = new LinkedHashMap<>();
    private static final Map<Block, Look> LOOKS = new HashMap<>();

    private static BlockPos start, end;
    private static String moodId = "forest";
    private static long seed = 1;
    private static int customWidth = 0;  // 0 = 무드 기본 폭
    /** 미리보기 때문에 클라이언트에서만 바꿔 둔 칸 */
    record Fake(BlockPos pos, BlockState before, BlockState after) {}
    private static final List<Fake> fakes = new ArrayList<>();
    private static boolean preview = false;
    private static final Map<BlockPos, Fake> fakeAt = new HashMap<>();

    /** Mixin 용: 미리보기로 바꾼 칸이면 원래 블록, 아니면 null */
    public static BlockState realState(BlockGetter level, BlockPos pos, BlockState shown) {
        // 싱글플레이의 서버 쪽 월드는 건드리지 않음
        if (!preview || level != Minecraft.getInstance().level) return null;
        Fake f = fakeAt.get(pos);
        return f != null && f.after() == shown ? f.before() : null;
    }
    private static boolean visible = false;
    private static List<Ghost> ghosts = List.of();
    private static ClientLevel ghostLevel;
    private static int ticks;
    private static final List<BlockPos> waypoints = new ArrayList<>();
    private static boolean hud = true, labels = true, unloaded = false;
    /** 아직 놓지 않은 블록 수 / 인벤토리 보유 수 */
    record Row(Block block, int need, int have) {}
    private static List<Row> rows = List.of();
    private static final Map<Long, BlockPos> heights = new HashMap<>();

    /** 현대 무드의 연석(테두리) 블록. 여기 있는 무드는 폭이 고정이고 가로등이 양쪽에 섬 */
    private static final Map<String, Block> CURB = new HashMap<>();
    /** period 블록마다 on 블록만큼 다른 블록 */
    record Line(Block block, int period, int on) {}
    private static final Map<String, Line> LINES = new HashMap<>();       // 차선
    private static final Map<String, Line> CURB_LIGHTS = new HashMap<>(); // 연석 매립등
    private static final Map<String, Block> LAMPS = new HashMap<>();
    private static final Set<String> TALL = Set.of("city", "road", "night"); // 2칸 가로등

    /** 버전마다 Blocks 상수 이름이 달라질 수 있어 ID 로 가져옴 */
    private static Block block(String id) {
        return BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(id));
    }

    private static void modern(String id, String label, double width, double wobble, List<Mix> ground,
                               Block curb, List<Block> deco, int chance, Block post, int every) {
        CURB.put(id, curb);
        mood(id, new Mood(label, width, wobble, ground, deco, chance, post, every));
    }

    /** 현대 무드 바닥: 어디서나 같은 비율 */
    private static Mix even(String id, int weight) { return mix(block(id), weight, weight); }

    static void mood(String id, Mood m) { MOODS.put(id, m); }
    static Mix mix(Block b, int core, int edge) { return new Mix(b, core, edge); }
    static void look(Block b, int color, String name) { LOOKS.put(b, new Look(color, name)); }
    private static Look lookOf(Block b) {
        Look l = LOOKS.get(b);
        return l != null ? l : new Look(0xFFFFFF, b.getName().getString());
    }

    @Override
    public void onInitializeClient() {
        look(Blocks.DIRT_PATH, 0xFFD23F, "흙길");
        look(Blocks.COARSE_DIRT, 0xFF7A1A, "거친흙");
        look(Blocks.ROOTED_DIRT, 0xFF5FA2, "뿌리흙");
        look(Blocks.PACKED_MUD, 0xB04CFF, "다진진흙");
        look(Blocks.GRAVEL, 0xFF3B3B, "자갈");
        look(Blocks.COBBLESTONE, 0x3D6BFF, "조약돌");
        look(Blocks.MOSSY_COBBLESTONE, 0x00D5C0, "이끼조약돌");
        look(Blocks.CRACKED_STONE_BRICKS, 0x3D6BFF, "금간벽돌");
        look(Blocks.ANDESITE, 0xFFFFFF, "안산암");
        look(Blocks.MOSS_BLOCK, 0x4CE03A, "이끼");
        look(Blocks.SANDSTONE, 0xFFF3A0, "사암");
        look(Blocks.SMOOTH_SANDSTONE, 0x2EE6D6, "매끈사암");
        look(Blocks.SPRUCE_PLANKS, 0x8B5A2B, "가문비판자");
        look(Blocks.FERN, 0x1B8F3A, "고사리");
        look(Blocks.SHORT_GRASS, 0xA8FF60, "풀");
        look(Blocks.MOSS_CARPET, 0x9BE8A0, "이끼카펫");
        look(Blocks.DANDELION, 0xFFFF00, "민들레");
        look(Blocks.POPPY, 0xFF2060, "양귀비");
        look(Blocks.PINK_PETALS, 0xFFB0E0, "분홍꽃잎");
        look(Blocks.DEAD_BUSH, 0xC08040, "마른덤불");
        look(Blocks.SNOW, 0xE8F4FF, "눈");
        look(Blocks.OAK_FENCE, 0xB8864B, "참나무울타리");
        look(Blocks.SPRUCE_FENCE, 0x8B5A2B, "가문비울타리");
        look(Blocks.COBBLESTONE_WALL, 0x9A9A9A, "조약돌담");
        look(Blocks.SANDSTONE_WALL, 0xE6D58A, "사암담");
        look(Blocks.LANTERN, 0xFFD050, "랜턴");

        mood("forest", new Mood("숲속 오솔길", 2.4, 3.0, List.of(
                mix(Blocks.DIRT_PATH, 100, 25), mix(Blocks.COARSE_DIRT, 0, 30), mix(Blocks.ROOTED_DIRT, 0, 20), mix(Blocks.MOSS_BLOCK, 0, 25)),
                List.of(Blocks.FERN, Blocks.SHORT_GRASS, Blocks.MOSS_CARPET), 18, Blocks.OAK_FENCE, 0));
        mood("village", new Mood("아늑한 마을길", 3.2, 1.5, List.of(
                mix(Blocks.DIRT_PATH, 100, 35), mix(Blocks.GRAVEL, 0, 30), mix(Blocks.COBBLESTONE, 0, 35)),
                List.of(Blocks.SHORT_GRASS, Blocks.DANDELION, Blocks.POPPY), 9, Blocks.OAK_FENCE, 9));
        mood("cherry", new Mood("벚꽃 산책로", 2.8, 2.5, List.of(
                mix(Blocks.DIRT_PATH, 100, 40), mix(Blocks.PACKED_MUD, 0, 30), mix(Blocks.COARSE_DIRT, 0, 30)),
                List.of(Blocks.PINK_PETALS, Blocks.PINK_PETALS, Blocks.SHORT_GRASS), 35, Blocks.OAK_FENCE, 11));
        mood("ruins", new Mood("이끼 낀 폐허길", 3.0, 2.0, List.of(
                mix(Blocks.CRACKED_STONE_BRICKS, 40, 10), mix(Blocks.ANDESITE, 30, 15),
                mix(Blocks.GRAVEL, 20, 15), mix(Blocks.MOSSY_COBBLESTONE, 10, 30),
                mix(Blocks.MOSS_BLOCK, 0, 30)),
                List.of(Blocks.MOSS_CARPET, Blocks.SHORT_GRASS), 16, Blocks.COBBLESTONE_WALL, 7));
        mood("desert", new Mood("사막 교역로", 3.0, 2.2, List.of(
                mix(Blocks.SMOOTH_SANDSTONE, 100, 15), mix(Blocks.SANDSTONE, 0, 55), mix(Blocks.PACKED_MUD, 0, 30)),
                List.of(Blocks.DEAD_BUSH), 6, Blocks.SANDSTONE_WALL, 12));
        mood("snow", new Mood("설원의 밤길", 2.6, 2.0, List.of(
                mix(Blocks.DIRT_PATH, 100, 25), mix(Blocks.GRAVEL, 0, 30), mix(Blocks.COARSE_DIRT, 0, 45)),
                List.of(Blocks.SNOW), 14, Blocks.SPRUCE_FENCE, 8));

        String[][] looks = {
                {"light_gray_concrete", "FFFFFF", "연회색콘크"}, {"light_gray_concrete_powder", "FFD23F", "연회색가루"},
                {"polished_andesite", "3D6BFF", "윤안산암"}, {"gray_concrete_powder", "9A9A9A", "회색가루"},
                {"gray_concrete", "B04CFF", "회색콘크"}, {"cyan_terracotta", "2EE6D6", "청록테라"},
                {"white_concrete", "FFFFFF", "흰콘크"}, {"stone", "FFFFFF", "돌"}, {"andesite", "FFD23F", "안산암"},
                {"gravel", "FF3B3B", "자갈"}, {"stone_bricks", "3D6BFF", "석재벽돌"},
                {"mossy_stone_bricks", "4CE03A", "이끼벽돌"}, {"spruce_planks", "FF7A1A", "가문비판자"},
                {"stripped_spruce_wood", "3D6BFF", "벗긴가문비"}, {"deepslate_tiles", "FFFFFF", "심층타일"},
                {"polished_deepslate", "FF5FA2", "윤심층암"}, {"polished_blackstone", "FF3B3B", "윤흑암"},
                {"ochre_froglight", "FFD050", "개구리등"}, {"soul_lantern", "00D5C0", "영혼랜턴"},
                {"andesite_wall", "C8C8C8", "안산암담"}, {"polished_blackstone_wall", "8060A0", "흑암담"},
                {"azalea", "4CE03A", "진달래"}, {"flowering_azalea", "FF5FA2", "꽃진달래"}};
        for (String[] l : looks) look(block(l[0]), Integer.parseInt(l[1], 16), l[2]);

        Block andesiteCurb = block("polished_andesite"), darkWall = block("polished_blackstone_wall");
        Block azalea = block("azalea");
        List<Block> none = List.of(Blocks.SHORT_GRASS);  // 확률 0 이면 안 놓임

        modern("city", "도심 보도", 5, 0,
                List.of(even("light_gray_concrete", 85), even("light_gray_concrete_powder", 15)),
                andesiteCurb, none, 0, block("andesite_wall"), 8);
        modern("road", "아스팔트 도로", 7, 0,
                List.of(even("gray_concrete_powder", 60), even("gray_concrete", 30), even("cyan_terracotta", 10)),
                andesiteCurb, none, 0, darkWall, 12);
        modern("park", "공원 산책로", 5, 2.0,
                List.of(even("stone", 50), even("andesite", 30), even("gravel", 20)),
                block("stone_bricks"),
                List.of(azalea, block("flowering_azalea"), Blocks.SHORT_GRASS, Blocks.POPPY), 18,
                block("spruce_fence"), 8);
        modern("deck", "우드 데크", 3, 0,
                List.of(even("spruce_planks", 100)),
                block("stripped_spruce_wood"), List.of(azalea, Blocks.FERN), 12, block("spruce_fence"), 7);
        modern("night", "야간 산책로", 5, 1.0,
                List.of(even("deepslate_tiles", 80), even("polished_deepslate", 20)),
                block("polished_blackstone"), none, 0, darkWall, 8);

        LINES.put("road", new Line(block("white_concrete"), 6, 3));
        CURB_LIGHTS.put("night", new Line(block("ochre_froglight"), 6, 1));
        LAMPS.put("night", block("soul_lantern"));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> {
            var mood = ClientCommands.literal("mood");
            MOODS.forEach((id, m) -> mood.then(ClientCommands.literal(id).executes(c -> {
                moodId = id;
                c.getSource().sendFeedback(Component.literal("무드: " + m.label()));
                return refresh(c.getSource());
            })));

            dispatcher.register(ClientCommands.literal("pathmaker")
                    .executes(PathMaker::help)
                    .then(point("start", true))
                    .then(point("end", false))
                    .then(addPoint())
                    .then(ClientCommands.literal("undo").executes(c -> {
                        if (waypoints.isEmpty()) {
                            c.getSource().sendError(Component.literal("지울 경유점이 없어요."));
                            return 0;
                        }
                        BlockPos gone = waypoints.remove(waypoints.size() - 1);
                        c.getSource().sendFeedback(Component.literal("경유점 삭제: " + gone.toShortString()));
                        return refresh(c.getSource());
                    }))
                    .then(ClientCommands.literal("hud").executes(c -> {
                        hud = !hud;
                        c.getSource().sendFeedback(Component.literal("재료 오버레이 " + (hud ? "켜짐" : "꺼짐")));
                        return 1;
                    }))
                    .then(ClientCommands.literal("labels").executes(c -> {
                        labels = !labels;
                        c.getSource().sendFeedback(Component.literal("블록 이름표 " + (labels ? "켜짐" : "꺼짐")));
                        return 1;
                    }))
                    .then(mood)
                    .then(widthCommand())
                    .then(ClientCommands.literal("preview").executes(c -> {
                        if (preview) {
                            previewOff();
                            c.getSource().sendFeedback(Component.literal("미리보기를 껐어요."));
                            return 1;
                        }
                        if (!visible || Minecraft.getInstance().level != ghostLevel) {
                            c.getSource().sendError(Component.literal("먼저 시작점과 끝점을 지정하세요."));
                            return 0;
                        }
                        generate(ghostLevel);
                        previewOn(ghostLevel);
                        c.getSource().sendFeedback(Component.literal("완성 미리보기예요. 클릭하면 꺼져요."));
                        return 1;
                    }))
                    .then(ClientCommands.literal("reroll").executes(c -> {
                        seed++;
                        return refresh(c.getSource());
                    }))
                    .then(ClientCommands.literal("materials").executes(PathMaker::materials))
                    .then(ClientCommands.literal("clear").executes(c -> {
                        reset();
                        c.getSource().sendFeedback(Component.literal("홀로그램을 지웠어요."));
                        return 1;
                    })));
        });

        ClientTickEvents.START_CLIENT_TICK.register(mc -> {
            if (preview && (mc.options.keyAttack.isDown() || mc.options.keyUse.isDown())) previewOff();
        });

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (ghostLevel != null && mc.level != ghostLevel) {  // 차원 이동/접속 종료
                reset();
                ghostLevel = null;
            } else if (visible && !preview && mc.level != null && ++ticks % 40 == 0) {
                generate(mc.level);  // 새로 로드된 청크 반영
            }
            if (visible && !preview && mc.player != null && ticks % 10 == 0) count(mc);
        });

        LevelRenderEvents.BEFORE_GIZMOS.register(context -> render());
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("pathmaker", "materials"),
                graphics -> drawHud(graphics));
    }

    private static void previewOn(ClientLevel level) {
        preview = true;
        for (Ghost g : ghosts) {
            if (g.ground()) {  // 길 위의 풀, 꽃, 얇은 눈은 치운 모습으로
                for (int up = 1; up <= 2; up++) {
                    BlockState s = level.getBlockState(g.pos().above(up));
                    if (s.isAir() || !s.getFluidState().isEmpty()
                            || !(s.canBeReplaced() || s.is(BlockTags.FLOWERS))) break;
                    fake(level, g.pos().above(up), Blocks.AIR.defaultBlockState());
                }
            }
            fake(level, g.pos(), g.block().defaultBlockState());
        }
    }

    private static void fake(ClientLevel level, BlockPos pos, BlockState after) {
        if (!level.hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) return;
        BlockState before = level.getBlockState(pos);
        // 상자, 표지판 같은 블록은 내용이 사라져 보일 수 있어 건드리지 않음
        if (before.is(after.getBlock()) || before.hasBlockEntity()) return;
        level.setBlock(pos, after, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        Fake f = new Fake(pos, before, after);
        fakes.add(f);
        fakeAt.put(pos, f);
    }

    private static void previewOff() {
        ClientLevel level = Minecraft.getInstance().level;
        if (level != null && level == ghostLevel) {
            for (int i = fakes.size() - 1; i >= 0; i--) {
                Fake f = fakes.get(i);
                // 그 사이 서버가 바꾼 칸은 그대로 둠
                if (level.getBlockState(f.pos()) == f.after()) {
                    level.setBlock(f.pos(), f.before(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                }
            }
        }
        fakes.clear();
        fakeAt.clear();
        preview = false;
    }

    private static void reset() {
        previewOff();
        start = end = null;
        waypoints.clear();
        rows = List.of();
        heights.clear();
        visible = false;
        ghosts = List.of();
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> point(String name, boolean isStart) {
        return ClientCommands.literal(name)
                .executes(c -> setPoint(c.getSource(), isStart, aimed()))
                .then(ClientCommands.argument("x", IntegerArgumentType.integer())
                        .then(ClientCommands.argument("y", IntegerArgumentType.integer())
                                .then(ClientCommands.argument("z", IntegerArgumentType.integer())
                                        .executes(c -> setPoint(c.getSource(), isStart, new BlockPos(
                                                IntegerArgumentType.getInteger(c, "x"),
                                                IntegerArgumentType.getInteger(c, "y"),
                                                IntegerArgumentType.getInteger(c, "z")))))));
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> addPoint() {
        return ClientCommands.literal("add")
                .executes(c -> addWaypoint(c.getSource(), aimed()))
                .then(ClientCommands.argument("x", IntegerArgumentType.integer())
                        .then(ClientCommands.argument("y", IntegerArgumentType.integer())
                                .then(ClientCommands.argument("z", IntegerArgumentType.integer())
                                        .executes(c -> addWaypoint(c.getSource(), new BlockPos(
                                                IntegerArgumentType.getInteger(c, "x"),
                                                IntegerArgumentType.getInteger(c, "y"),
                                                IntegerArgumentType.getInteger(c, "z")))))));
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> widthCommand() {
        return ClientCommands.literal("width")
                .executes(c -> {
                    c.getSource().sendFeedback(Component.literal("현재 폭: "
                            + (customWidth == 0 ? "자동 (무드 기본)" : customWidth + "블록")
                            + "  /pathmaker width <1~10 | auto>"));
                    return 1;
                })
                .then(ClientCommands.literal("auto").executes(c -> setWidth(c.getSource(), 0)))
                .then(ClientCommands.argument("blocks", IntegerArgumentType.integer(1, 10))
                        .executes(c -> setWidth(c.getSource(), IntegerArgumentType.getInteger(c, "blocks"))));
    }

    private static int setWidth(FabricClientCommandSource src, int width) {
        customWidth = width;
        src.sendFeedback(Component.literal("길 폭: " + (width == 0 ? "자동" : width + "블록")));
        return refresh(src);
    }

    private static int addWaypoint(FabricClientCommandSource src, BlockPos pos) {
        if (start == null || ghostLevel != Minecraft.getInstance().level) {
            src.sendError(Component.literal("먼저 /pathmaker start 로 시작점을 지정하세요."));
            return 0;
        }
        waypoints.add(pos);
        src.sendFeedback(Component.literal("경유점 " + waypoints.size() + ": " + pos.toShortString()));
        return refresh(src);
    }

    /** 시작점 → 경유점 → 끝점을 모두 지나는 곡선 (centripetal Catmull-Rom), 촘촘한 점 목록 */
    private static List<double[]> centerline() {
        List<double[]> pts = new ArrayList<>();
        List<BlockPos> raw = new ArrayList<>();
        raw.add(start);
        raw.addAll(waypoints);
        raw.add(end);
        for (BlockPos b : raw) {
            double[] q = {b.getX() + 0.5, b.getZ() + 0.5};
            if (pts.isEmpty() || dist(pts.get(pts.size() - 1), q) >= 1) pts.add(q);
        }
        if (pts.size() < 2) return pts;
        List<double[]> out = new ArrayList<>();
        out.add(pts.get(0));
        int n = pts.size();
        for (int i = 0; i < n - 1; i++) {
            double[] p1 = pts.get(i), p2 = pts.get(i + 1);
            double[] p0 = i > 0 ? pts.get(i - 1) : new double[]{2 * p1[0] - p2[0], 2 * p1[1] - p2[1]};
            double[] p3 = i + 2 < n ? pts.get(i + 2) : new double[]{2 * p2[0] - p1[0], 2 * p2[1] - p1[1]};
            double t1 = Math.sqrt(dist(p0, p1));
            double t2 = t1 + Math.sqrt(dist(p1, p2));
            double t3 = t2 + Math.sqrt(dist(p2, p3));
            int steps = (int) (dist(p1, p2) * 4) + 1;
            for (int k = 1; k <= steps; k++) {
                double t = t1 + (t2 - t1) * k / steps;
                double[] a1 = lerp(p0, p1, t / t1);
                double[] a2 = lerp(p1, p2, (t - t1) / (t2 - t1));
                double[] a3 = lerp(p2, p3, (t - t2) / (t3 - t2));
                double[] b1 = lerp(a1, a2, t / t2);
                double[] b2 = lerp(a2, a3, (t - t1) / (t3 - t1));
                out.add(lerp(b1, b2, (t - t1) / (t2 - t1)));
            }
        }
        return out;
    }

    private static double dist(double[] a, double[] b) {
        return Math.hypot(b[0] - a[0], b[1] - a[1]);
    }

    private static double[] lerp(double[] a, double[] b, double t) {
        return new double[]{a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t};
    }

    private static double length(List<double[]> line) {
        double sum = 0;
        for (int i = 1; i < line.size(); i++) sum += dist(line.get(i - 1), line.get(i));
        return sum;
    }

    /** 조준 중인 블록, 없으면 발밑 */
    private static BlockPos aimed() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
            return hit.getBlockPos();
        }
        return mc.player.blockPosition().below();
    }

    private static int setPoint(FabricClientCommandSource src, boolean isStart, BlockPos pos) {
        ClientLevel level = Minecraft.getInstance().level;
        if (ghostLevel != level) reset();
        ghostLevel = level;
        if (isStart) start = pos; else end = pos;
        src.sendFeedback(Component.literal((isStart ? "시작점: " : "끝점: ") + pos.toShortString()));
        return refresh(src);
    }

    private static int refresh(FabricClientCommandSource src) {
        if (start == null || end == null) return 1;
        boolean wasPreview = preview;
        previewOff();  // 가짜 블록을 지형으로 착각하지 않도록 먼저 복구
        double len = length(centerline());
        if (len > 300) {
            visible = false;
            src.sendError(Component.literal("길이는 300블록까지예요. 나눠서 만들어 주세요."));
            return 0;
        }
        visible = true;
        generate(Minecraft.getInstance().level);
        if (wasPreview) previewOn(Minecraft.getInstance().level);
        src.sendFeedback(Component.literal(MOODS.get(moodId).label() + " 홀로그램 " + ghosts.size() + "칸"));
        return 1;
    }

    private static int help(CommandContext<FabricClientCommandSource> c) {
        var src = c.getSource();
        src.sendFeedback(Component.literal("§ePathMaker§r (클릭하면 채팅창에 입력돼요)"));
        link(src, "시작점 지정", "/pathmaker start");
        link(src, "끝점 지정", "/pathmaker end");
        link(src, "경유점 추가 (곡선)", "/pathmaker add");
        link(src, "마지막 경유점 삭제", "/pathmaker undo");
        link(src, "재료 화면 표시 켜기/끄기", "/pathmaker hud");
        link(src, "블록 이름표 켜기/끄기", "/pathmaker labels");
        link(src, "무드 선택", "/pathmaker mood ");
        link(src, "길 폭 지정 (1~10, auto)", "/pathmaker width ");
        link(src, "완성 미리보기 켜기/끄기", "/pathmaker preview");
        link(src, "모양 다시 뽑기", "/pathmaker reroll");
        link(src, "필요한 재료", "/pathmaker materials");
        link(src, "지우기", "/pathmaker clear");
        src.sendFeedback(Component.literal("§7팁: 블록을 손에 들면 그 블록 자리만 강조돼요."));
        return 1;
    }

    private static void link(FabricClientCommandSource src, String label, String cmd) {
        src.sendFeedback(Component.literal("§b▶ " + label + "§7  " + cmd)
                .withStyle(s -> s.withClickEvent(new ClickEvent.SuggestCommand(cmd))));
    }

    private static int materials(CommandContext<FabricClientCommandSource> c) {
        if (ghosts.isEmpty()) {
            c.getSource().sendError(Component.literal("먼저 시작점과 끝점을 지정하세요."));
            return 0;
        }
        Map<Block, Integer> count = new LinkedHashMap<>();
        ghosts.forEach(g -> count.merge(g.block(), 1, Integer::sum));
        c.getSource().sendFeedback(Component.literal("§e필요한 블록§r"));
        count.forEach((b, n) -> c.getSource().sendFeedback(b.getName().copy().append(" × " + n)));
        return 1;
    }

    /** 좌표마다 고정된 난수 (0~1) */
    private static double rand(int x, int z, int salt) {
        long h = seed * 341873128712L + x * 132897987541L + z * 42317861L + salt * 911382323L;
        h = (h ^ (h >>> 30)) * 0xbf58476d1ce4e5b9L;
        h = (h ^ (h >>> 27)) * 0x94d049bb133111ebL;
        h ^= h >>> 31;
        return (h >>> 11) * 0x1.0p-53;
    }

    private static double smooth(double f) {
        f = Math.max(0, Math.min(1, f));
        return f * f * (3 - 2 * f);
    }

    /** 반복 주기가 없는 부드러운 1차원 노이즈 (0~1) */
    private static double noise(double s, int salt) {
        int i = (int) Math.floor(s);
        double a = rand(i, 0, salt), b = rand(i + 1, 0, salt);
        return a + (b - a) * smooth(s - i);
    }

    /** 불규칙한 2~3블록 얼룩. 같은 얼룩 안의 칸은 같은 값(0~1)을 가짐 */
    private static double patch(int x, int z, int salt) {
        int gx = (int) Math.floor(x / 2.5), gz = (int) Math.floor(z / 2.5);
        double best = Double.MAX_VALUE, value = 0;
        for (int i = gx - 1; i <= gx + 1; i++) {
            for (int j = gz - 1; j <= gz + 1; j++) {
                double d = Math.hypot((i + rand(i, j, salt)) * 2.5 - x - 0.5,
                        (j + rand(i, j, salt + 40)) * 2.5 - z - 0.5);
                if (d < best) {
                    best = d;
                    value = rand(i, j, salt + 80);
                }
            }
        }
        return value;
    }

    private static BlockPos surface(ClientLevel level, int x, int z) {
        if (!level.hasChunk(x >> 4, z >> 4)) return null;
        long key = BlockPos.asLong(x, 0, z);
        BlockPos known = heights.get(key);
        // 땅을 파서 저장해 둔 지면이 사라졌으면 다시 찾음
        if (known != null && !level.getBlockState(known).getCollisionShape(level, known).isEmpty()) return known;
        BlockPos p = new BlockPos(x, level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1, z);
        // 나뭇잎, 통나무, 풀, 쌓인 눈은 지나쳐 실제 지면까지 내려감
        while (p.getY() > level.getMinY()) {
            BlockState s = level.getBlockState(p);
            boolean skip = s.is(BlockTags.LEAVES) || s.is(BlockTags.LOGS)
                    || (s.getFluidState().isEmpty()
                        && (s.getCollisionShape(level, p).isEmpty() || s.is(Blocks.SNOW)));
            if (!skip) break;
            p = p.below();
        }
        heights.put(key, p);
        return p;
    }

    /** 실제 적용되는 반폭 */
    private static double r2(Mood m) {
        return (customWidth > 0 ? customWidth : m.width()) / 2.0;
    }

    private static void generate(ClientLevel level) {
        Mood m = MOODS.get(moodId);
        unloaded = false;
        List<double[]> line = centerline();
        double len = Math.max(1, length(line));
        // 경유점을 직접 찍었으면 자동 흔들림은 줄여서 의도한 모양을 유지
        double amp = Math.min(m.wobble(), len / 8) * (waypoints.isEmpty() ? 1 : 0.25);

        // 값: {x, z, 중심에서의 상대 거리 (0=한가운데, 1=가장자리)}
        Map<Long, double[]> cells = new LinkedHashMap<>();
        List<double[]> posts = new ArrayList<>();
        double nextPost = m.postEvery() / 2.0;
        int side = 1;
        double d = 0;
        Map<Long, Double> center = new HashMap<>();  // 중심선이 지나는 칸 → 거리
        int lastX = 0, lastZ = 0;  // 폭 1일 때 대각선 끊김 방지용
        for (int i = 0; i < line.size(); i++) {
            double[] here = line.get(i);
            if (i > 0) d += dist(line.get(i - 1), here);
            double[] from = line.get(Math.max(0, i - 1)), to = line.get(Math.min(line.size() - 1, i + 1));
            double span = Math.max(1e-6, dist(from, to));
            double nx = -(to[1] - from[1]) / span, nz = (to[0] - from[0]) / span;
            // 양 끝 6블록에서만 흔들림을 줄여 지정점에 정확히 닿게 함
            double fade = smooth(Math.min(d, len - d) / 6);
            double off = fade * amp * ((noise(d / 8, 11) - 0.5) * 2 + (noise(d / 3.5, 12) - 0.5) * 0.7);
            double cx = here[0] + nx * off;
            double cz = here[1] + nz * off;
            // 직접 지정한 폭은 그대로 지키고, 자동일 때만 넓어졌다 좁아졌다 함
            double r = customWidth > 0 ? customWidth / 2.0
                    : CURB.containsKey(moodId) ? m.width() / 2
                    : Math.max(1.05, m.width() / 2 + (noise(d / 5, 13) - 0.5) * 1.1);
            if (customWidth == 1) {
                // 중심선이 지나는 칸만. 대각선으로 넘어가면 사이 칸을 하나 채움
                int x = (int) Math.floor(cx), z = (int) Math.floor(cz);
                if (i > 0 && x != lastX && z != lastZ) {
                    cells.put(BlockPos.asLong(x, 0, lastZ), new double[]{x, lastZ, 0, d});
                }
                cells.put(BlockPos.asLong(x, 0, z), new double[]{x, z, 0, d});
                lastX = x;
                lastZ = z;
            } else {
                // 짝수 폭은 중심을 반 칸 옮겨야 칸 수가 맞음
                double shift = customWidth > 0 && customWidth % 2 == 0 ? 0.5 : 0;
                double mx = cx + nx * shift, mz = cz + nz * shift;
                for (int x = (int) Math.floor(mx - r - 1); x <= mx + r + 1; x++) {
                    for (int z = (int) Math.floor(mz - r - 1); z <= mz + r + 1; z++) {
                        double dist = Math.hypot(x + 0.5 - mx, z + 0.5 - mz);
                        // 자동 폭일 때만 가장자리를 살짝 들쭉날쭉하게
                        double jitter = customWidth > 0 || CURB.containsKey(moodId) ? 0 : (rand(x, z, 3) - 0.5) * 0.6;
                        if (dist + jitter > r) continue;
                        long key = BlockPos.asLong(x, 0, z);
                        double[] cell = cells.get(key);
                        if (cell == null) cells.put(key, new double[]{x, z, dist / r, d});
                        else if (dist / r < cell[2]) {
                            cell[2] = dist / r;
                            cell[3] = d;
                        }
                    }
                }
            }
            if (LINES.containsKey(moodId)) {
                center.putIfAbsent(BlockPos.asLong((int) Math.floor(cx), 0, (int) Math.floor(cz)), d);
            }
            if (CURB.containsKey(moodId) && d >= nextPost) {  // 양쪽 대칭, 일정 간격
                for (int sign : new int[]{1, -1}) {
                    posts.add(new double[]{cx + nx * sign * (r + 0.9), cz + nz * sign * (r + 0.9)});
                }
                nextPost += m.postEvery();
            } else if (!CURB.containsKey(moodId) && m.postEvery() > 0 && d >= nextPost) {
                posts.add(new double[]{cx + nx * side * (r + 1.3), cz + nz * side * (r + 1.3)});
                side = -side;
                nextPost += m.postEvery() * (0.8 + 0.4 * rand(posts.size(), 0, 14));
            }
        }

        // 혼자 튀어나온 칸 정리 (상하좌우 이웃이 2칸 미만)
        List<Long> spurs = new ArrayList<>();
        cells.forEach((key, c) -> {
            int x = (int) c[0], z = (int) c[1], n = 0;
            if (cells.containsKey(BlockPos.asLong(x + 1, 0, z))) n++;
            if (cells.containsKey(BlockPos.asLong(x - 1, 0, z))) n++;
            if (cells.containsKey(BlockPos.asLong(x, 0, z + 1))) n++;
            if (cells.containsKey(BlockPos.asLong(x, 0, z - 1))) n++;
            if (n < 2) spurs.add(key);
        });
        if (customWidth == 0) spurs.forEach(cells::remove);

        List<Ghost> out = new ArrayList<>();
        for (double[] c : cells.values()) {
            int x = (int) c[0], z = (int) c[1];
            BlockPos p = surface(level, x, z);
            if (p == null) { unloaded = true; continue; }
            if (!level.getBlockState(p).getFluidState().isEmpty()) {  // 물 위는 다리
                out.add(new Ghost(p.above(), Blocks.SPRUCE_PLANKS, true));
                continue;
            }
            // 한가운데는 밟혀서 다져진 재료, 가장자리는 자연이 섞인 재료
            // ruins 는 원래대로 전체가 섞이고, 나머지는 중심부(35% 이내)가 길 블록만
            double k = CURB.containsKey(moodId) ? 0
                    : moodId.equals("ruins") ? smooth((c[2] - 0.25) / 0.7)
                    : smooth((c[2] - 0.35) / 0.6);
            // 대부분은 얼룩 단위, 15%만 칸 단위로 흩뿌림
            double roll = (rand(x, z, 4) < 0.15 ? rand(x, z, 6) : patch(x, z, 5)) * 100;
            Block pick = m.ground().get(0).block();
            for (Mix mx : m.ground()) {
                roll -= mx.core() * (1 - k) + mx.edge() * k;
                if (roll < 0) {
                    pick = mx.block();
                    break;
                }
            }
            Block curb = CURB.get(moodId);
            // 바깥과 맞닿은 칸을 연석으로 → 대각선에서도 끊기지 않음 (양 끝 면은 제외)
            boolean border4 = !cells.containsKey(BlockPos.asLong(x + 1, 0, z))
                    || !cells.containsKey(BlockPos.asLong(x - 1, 0, z))
                    || !cells.containsKey(BlockPos.asLong(x, 0, z + 1))
                    || !cells.containsKey(BlockPos.asLong(x, 0, z - 1));
            Line stripe = LINES.get(moodId);
            Double along = center.get(BlockPos.asLong(x, 0, z));
            if (curb != null && r2(m) >= 1.5 && border4 && c[3] > 0.2 && c[3] < len - 0.2) {
                Line light = CURB_LIGHTS.get(moodId);
                pick = light != null && c[3] % light.period() < light.on() ? light.block() : curb;
            } else if (stripe != null && along != null && along % stripe.period() < stripe.on()) {
                pick = stripe.block();
            }
            out.add(new Ghost(p, pick, true));
        }
        // 장식은 길 바로 바깥의 자연 지면 위에 (흙길 위에는 식물을 심을 수 없음)
        Set<Long> border = new LinkedHashSet<>();
        for (double[] c : cells.values()) {
            for (int[] dir : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                long key = BlockPos.asLong((int) c[0] + dir[0], 0, (int) c[1] + dir[1]);
                if (!cells.containsKey(key)) border.add(key);
            }
        }
        for (long key : border) {
            int x = BlockPos.getX(key), z = BlockPos.getZ(key);
            // 고르게 뿌리지 않고 군데군데 뭉치게, 같은 뭉치는 같은 종류로
            double chance = m.decoChance() * (patch(x, z, 20) < 0.4 ? 2.2 : 0.25);
            if (rand(x, z, 7) * 100 >= chance) continue;
            BlockPos p = surface(level, x, z);
            if (p == null || !level.getBlockState(p).getFluidState().isEmpty()) continue;
            Block deco = m.deco().get((int) (patch(x, z, 22) * m.deco().size()));
            BlockState there = level.getBlockState(p.above());
            // 이미 놓았거나, 놓을 수 있는 자리만
            if (!there.is(deco) && !(there.canBeReplaced()
                    && deco.defaultBlockState().canSurvive(level, p.above()))) continue;
            out.add(new Ghost(p.above(), deco, false));
        }
        for (double[] post : posts) {
            int x = (int) Math.floor(post[0]), z = (int) Math.floor(post[1]);
            if (cells.containsKey(BlockPos.asLong(x, 0, z))) continue;  // 길 한가운데 기둥 방지
            BlockPos p = surface(level, x, z);
            if (p == null || !level.getBlockState(p).getFluidState().isEmpty()) continue;
            int pole = TALL.contains(moodId) ? 2 : 1;
            for (int h = 1; h <= pole; h++) out.add(new Ghost(p.above(h), m.post(), false));
            out.add(new Ghost(p.above(pole + 1), LAMPS.getOrDefault(moodId, Blocks.LANTERN), false));
        }
        ghosts = out;
    }

    /** 남은 블록 수와 인벤토리 보유량 집계 (흙길은 흙/잔디로 셈) */
    private static void count(Minecraft mc) {
        Map<Block, Integer> need = new LinkedHashMap<>();
        for (Ghost g : ghosts) {
            if (!mc.level.getBlockState(g.pos()).is(g.block())) need.merge(g.block(), 1, Integer::sum);
        }
        List<Row> list = new ArrayList<>();
        need.forEach((block, n) -> {
            Item item = block.asItem();
            int have = 0;
            for (int i = 0; i < mc.player.getInventory().getContainerSize(); i++) {
                ItemStack stack = mc.player.getInventory().getItem(i);
                if (stack.is(item) || (block == Blocks.DIRT_PATH
                        && (stack.is(Items.DIRT) || stack.is(Items.GRASS_BLOCK)))) have += stack.getCount();
            }
            list.add(new Row(block, n, have));
        });
        list.sort((a, b) -> b.need() - a.need());
        rows = list;
    }

    /** 직접 만들어야 하는 블록의 재료 안내 */
    private static String recipe(Block b) {
        if (b == Blocks.DIRT_PATH) return "흙 + 삽";
        if (b == Blocks.COARSE_DIRT) return "흙2+자갈2 → 4개";
        if (b == Blocks.PACKED_MUD) return "진흙+밀";
        if (b == Blocks.MOSSY_COBBLESTONE) return "조약돌+덩굴/이끼";
        if (b == Blocks.CRACKED_STONE_BRICKS) return "석재 벽돌 굽기";
        if (b == Blocks.ANDESITE) return "섬록암+조약돌 → 2개";
        if (b == Blocks.SMOOTH_SANDSTONE) return "사암 굽기";
        if (b == Blocks.SANDSTONE) return "모래 4";
        if (b == Blocks.LANTERN) return "횃불+철 조각8";
        if (b == Blocks.OAK_FENCE || b == Blocks.SPRUCE_FENCE) return "판자4+막대2 → 3개";
        return "";
    }

    /** 손에 든 것으로 이 블록을 만들 수 있는가 */
    private static boolean matches(Block b, ItemStack held) {
        if (held.isEmpty()) return false;
        if (b == Blocks.DIRT_PATH && (held.is(ItemTags.SHOVELS)
                || held.is(Items.DIRT) || held.is(Items.GRASS_BLOCK))) return true;
        return held.is(b.asItem());
    }

    /** 바라보고 있는 홀로그램 칸 (24블록까지), 없거나 완성된 칸이면 null */
    private static Ghost lookedGhost(Minecraft mc) {
        if (!(mc.player.pick(24, 1.0f, true) instanceof BlockHitResult hit)
                || hit.getType() != HitResult.Type.BLOCK) return null;
        BlockPos at = hit.getBlockPos();
        for (BlockPos p : new BlockPos[]{at, at.above(), at.relative(hit.getDirection())}) {
            for (Ghost g : ghosts) {
                if (g.pos().equals(p) && !mc.level.getBlockState(p).is(g.block())) return g;
            }
        }
        return null;
    }

    private static void drawHud(GuiGraphicsExtractor g) {
        Minecraft mc = Minecraft.getInstance();
        if (!visible || mc.player == null || mc.level != ghostLevel) return;

        if (preview) {
            String text = "완성 미리보기 (클릭하면 종료)";
            g.text(mc.font, text, (g.guiWidth() - mc.font.width(text)) / 2, 4, 0xFFFFE080, true);
            return;
        }

        // 조준점 아래: 지금 보는 칸에 놓을 블록을 실제 아이콘으로
        Ghost looked = lookedGhost(mc);
        if (looked != null) {
            int cx = g.guiWidth() / 2, cy = g.guiHeight() / 2 + 12;
            g.item(new ItemStack(looked.block()), cx - 8, cy);
            String name = looked.block().getName().getString();
            g.text(mc.font, name, cx - mc.font.width(name) / 2, cy + 18,
                    0xFF000000 | lookOf(looked.block()).color(), true);
        }

        if (!hud) return;
        int width = 180, x = g.guiWidth() - width - 4, y = 4;
        int height = 16 + Math.max(1, rows.size()) * 20 + (unloaded ? 11 : 0);
        g.fill(x, y, x + width, y + height, 0x90000000);
        g.text(mc.font, "남은 재료 (보유/필요)", x + 4, y + 4, 0xFFFFE080, true);
        y += 16;
        if (rows.isEmpty()) g.text(mc.font, "완성!", x + 4, y + 4, 0xFF80FF80, true);
        ItemStack held = mc.player.getMainHandItem();
        for (Row r : rows) {
            // 색 막대 = 홀로그램 색 (범례)
            g.fill(x + 3, y, x + 8, y + 17, 0xFF000000 | lookOf(r.block()).color());
            if (matches(r.block(), held)) g.fill(x + 9, y - 1, x + width - 2, y + 18, 0x40FFFFFF);
            g.item(new ItemStack(r.block()), x + 11, y);
            int color = r.have() >= r.need() ? 0xFF80FF80 : 0xFFFFFFFF;
            String head = r.have() + "/" + r.need() + " ";
            g.text(mc.font, r.block().getName(), x + 31, y, color, true);
            g.text(mc.font, head + recipe(r.block()), x + 31, y + 9, color, true);
            y += 20;
        }
        if (unloaded) g.text(mc.font, "일부 구간 미로드 (가까이 가면 반영)", x + 4, y, 0xFFFF9090, true);
    }

    private static void render() {
        Minecraft mc = Minecraft.getInstance();
        if (!visible || preview || mc.player == null || mc.level != ghostLevel) return;
        BlockPos me = mc.player.blockPosition();
        ItemStack held = mc.player.getMainHandItem();
        // 계획에 있는 블록을 들고 있으면 그 블록 자리만 강조
        boolean focusing = ghosts.stream().anyMatch(g -> matches(g.block(), held));
        Ghost looked = lookedGhost(mc);
        for (Ghost g : ghosts) {
            BlockPos p = g.pos();
            double distSq = p.distSqr(me);
            if (distSq > 80 * 80) continue;
            if (mc.level.getBlockState(p).is(g.block())) continue;  // 완성된 칸은 숨김
            boolean faint = focusing && !matches(g.block(), held);
            Look look = lookOf(g.block());
            AABB box = g.ground()
                    ? new AABB(p.getX() + 0.04, p.getY() + 1.005, p.getZ() + 0.04,
                               p.getX() + 0.96, p.getY() + 1.04, p.getZ() + 0.96)
                    : new AABB(p).deflate(0.25);
            int stroke = g.equals(looked) ? 0xFFFFFFFF : (faint ? 0x40000000 : 0xFF000000) | look.color();
            int fill = (faint ? 0x10000000 : 0x70000000) | look.color();
            Gizmos.cuboid(box, GizmoStyle.strokeAndFill(stroke, g.equals(looked) ? 4f : 1.5f, fill));
            // 가까운 칸(6블록)에는 이름표
            if (labels && !faint && distSq <= 6 * 6) {
                Gizmos.billboardText(look.name(),
                        new Vec3(p.getX() + 0.5, p.getY() + (g.ground() ? 1.25 : 0.9), p.getZ() + 0.5),
                        TextGizmo.Style.forColorAndCentered(0xFF000000 | look.color()).withScale(0.3f));
            }
        }
    }
}
