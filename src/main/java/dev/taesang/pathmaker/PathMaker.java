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
import net.minecraft.core.Direction;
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
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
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
    record Ghost(BlockPos pos, Block block, boolean ground, BlockState state) {
        Ghost(BlockPos pos, Block block, boolean ground) {
            this(pos, block, ground, block.defaultBlockState());
        }
    }
    /** 홀로그램에서의 색(실제 블록 색이 아니라 서로 잘 구분되는 색)과 짧은 이름 */
    record Look(int color, String name) {}
    /** 가로등: 받침 1칸 + 기둥 height칸. arm=true 면 길 쪽으로 팔을 뻗어 랜턴을 매담 */
    record Lamp(Block base, Block pole, int height, Block light, boolean arm) {}
    /** 지면 높이는 처음 찾은 값을 reroll/clear 전까지 고정 */
    record Column(BlockPos pos, boolean water, int ref) {}

    /** 본길(0번)과 갈림길들 */
    static class Route {
        BlockPos from, to;
        final List<BlockPos> mid = new ArrayList<>();
    }

    private static final Map<String, Mood> MOODS = new LinkedHashMap<>();
    private static final Map<Block, Look> LOOKS = new HashMap<>();
    private static final List<Route> routes = new ArrayList<>(List.of(new Route()));
    /** 마지막으로 생성한 실제 중심선 {x, z} (갈림길을 붙일 때 사용) */
    private static List<double[]> centers = new ArrayList<>();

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
        BlockState bridge = BridgeMaker.realState(level, pos, shown);  // 다리 미리보기
        if (bridge != null) return bridge;
        // 싱글플레이의 서버 쪽 월드는 건드리지 않음
        if (!preview || level != Minecraft.getInstance().level) return null;
        Fake f = fakeAt.get(pos);
        return f != null && f.after() == shown ? f.before() : null;
    }
    private static boolean visible = false;
    private static List<Ghost> ghosts = List.of();
    private static ClientLevel ghostLevel;
    private static Ghost looked;
    private static int ticks;
    private static boolean hud = true, labels = true, unloaded = false;
    /** 아직 놓지 않은 블록 수 / 인벤토리 보유 수 */
    record Row(Block block, int need, int have) {}
    private static List<Row> rows = List.of();
    private static final Map<Long, Column> columns = new HashMap<>();
    private static final Map<BlockPos, Block> keptDeco = new HashMap<>();

    /** 현대 무드의 연석(테두리) 블록. 여기 있는 무드는 폭이 고정이고 가로등이 양쪽에 섬 */
    private static final Map<String, Block> CURB = new HashMap<>();
    /** period 블록마다 on 블록만큼 다른 블록 */
    record Line(Block block, int period, int on) {}
    private static final Map<String, Line> LINES = new HashMap<>();       // 차선
    private static final Map<String, Line> BANDS = new HashMap<>();       // 길 전체를 가로지르는 띠
    private static final Map<String, Line> CURB_LIGHTS = new HashMap<>(); // 연석 매립등
    private static final Map<String, Lamp> LAMPS = new HashMap<>();
    private static final Set<String> TALL = Set.of("road"); // 2칸 가로등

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
    private static Mix m(String id, int core, int edge) { return mix(block(id), core, edge); }
    private static List<Block> blocks(String... ids) {
        return Arrays.stream(ids).map(PathMaker::block).toList();
    }
    private static void lamp(String mood, String base, String pole, int height, String light, boolean arm) {
        LAMPS.put(mood, new Lamp(block(base), block(pole), height, block(light), arm));
    }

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
        look(Blocks.LANTERN, 0xFFD050, "랜턴");

        // ── 자연 무드 (리모델링) ──
        mood("forest", new Mood("숲속 오솔길", 2.8, 3.0, List.of(
                m("dirt_path", 100, 15), m("coarse_dirt", 0, 30), m("rooted_dirt", 0, 15),
                m("podzol", 0, 20), m("moss_block", 0, 20)),
                blocks("oak_leaves", "fern", "short_grass", "moss_carpet", "fern"), 24, Blocks.OAK_FENCE, 14));
        mood("village", new Mood("마을 돌길", 3.4, 1.5, List.of(
                m("dirt_path", 100, 10), m("packed_mud", 0, 10), m("cobblestone", 0, 40),
                m("mossy_cobblestone", 0, 20), m("coarse_dirt", 0, 20)),
                blocks("oak_leaves", "dandelion", "poppy", "cornflower"), 14, Blocks.OAK_FENCE, 9));
        mood("cherry", new Mood("벚꽃 정원길", 3.0, 2.5, List.of(
                m("dirt_path", 100, 20), m("packed_mud", 0, 10), m("calcite", 0, 30),
                m("rooted_dirt", 0, 15), m("moss_block", 0, 25)),
                blocks("pink_petals", "pink_petals", "cherry_leaves", "pink_petals"), 40, Blocks.OAK_FENCE, 10));
        mood("desert", new Mood("사막 대상로", 3.4, 2.2, List.of(
                m("smooth_sandstone", 100, 10), m("sandstone", 0, 30), m("cut_sandstone", 0, 35),
                m("packed_mud", 0, 25)),
                blocks("dead_bush", "short_dry_grass"), 12, Blocks.OAK_FENCE, 10));
        mood("snow", new Mood("설원 등불길", 2.8, 2.0, List.of(
                m("dirt_path", 100, 10), m("gravel", 0, 20), m("coarse_dirt", 0, 30),
                m("cobblestone", 0, 40)),
                blocks("snow", "snow", "spruce_leaves"), 18, Blocks.SPRUCE_FENCE, 8));

        String[][] looks = {
                {"gray_concrete_powder", "9A9A9A", "회색가루"}, {"gray_concrete", "B04CFF", "회색콘크"},
                {"cyan_terracotta", "2EE6D6", "청록테라"}, {"white_concrete", "FFFFFF", "흰콘크"},
                {"stone", "FFFFFF", "돌"}, {"stone_bricks", "3D6BFF", "석재벽돌"},
                {"stripped_spruce_wood", "3D6BFF", "벗긴가문비"}, {"deepslate_tiles", "FFFFFF", "심층타일"},
                {"deepslate_bricks", "B04CFF", "심층벽돌"}, {"polished_blackstone", "FF3B3B", "윤흑암"},
                {"polished_andesite", "3D6BFF", "윤안산암"}, {"smooth_stone", "FFD23F", "매끈돌"},
                {"ochre_froglight", "FFD050", "개구리등"}, {"soul_lantern", "00D5C0", "영혼랜턴"},
                {"polished_blackstone_wall", "8060A0", "흑암담"}, {"azalea", "4CE03A", "진달래"},
                {"flowering_azalea", "FF5FA2", "꽃진달래"}, {"podzol", "B04CFF", "회백토"},
                {"calcite", "FFFFFF", "방해석"}, {"cut_sandstone", "FF7A1A", "깎인사암"},
                {"oak_log", "B8864B", "참나무원목"}, {"oak_leaves", "2FA84F", "참나무잎"},
                {"cherry_leaves", "FF80C0", "벚나무잎"}, {"spruce_leaves", "1B8F3A", "가문비잎"},
                {"azalea_leaves", "4CE03A", "진달래잎"}, {"flowering_azalea_leaves", "FF5FA2", "꽃진달래잎"},
                {"cornflower", "3D6BFF", "수레국화"}, {"white_tulip", "FFFFFF", "흰튤립"},
                {"oxeye_daisy", "FFF3A0", "데이지"}, {"short_dry_grass", "E6D58A", "마른풀"},
                {"cherry_fence", "FFB0E0", "벚나무울타리"}, {"birch_fence", "FFF3A0", "자작울타리"},
                {"nether_brick_fence", "B03050", "네더울타리"}, {"iron_bars", "C8C8C8", "철창"},
                {"stripped_cherry_log", "FF80C0", "벗긴벚나무"}, {"stripped_spruce_log", "A06A35", "벗긴가문비원목"}};
        for (String[] l : looks) look(block(l[0]), Integer.parseInt(l[1], 16), l[2]);

        Block andesiteCurb = block("polished_andesite"), darkWall = block("polished_blackstone_wall");
        Block azalea = block("azalea");

        modern("city", "가로수 보도", 5, 0,
                List.of(even("smooth_stone", 100)),
                block("stone_bricks"), blocks("azalea_leaves", "azalea_leaves", "flowering_azalea_leaves"), 16,
                Blocks.OAK_FENCE, 8);
        modern("road", "아스팔트 도로", 7, 0,
                List.of(even("gray_concrete_powder", 60), even("gray_concrete", 30), even("cyan_terracotta", 10)),
                andesiteCurb, List.of(Blocks.SHORT_GRASS), 0, darkWall, 12);
        modern("park", "공원 산책로", 5, 2.0,
                List.of(even("stone", 50), even("andesite", 30), even("gravel", 20)),
                block("stone_bricks"),
                List.of(azalea, block("flowering_azalea"), Blocks.SHORT_GRASS, Blocks.POPPY), 18,
                block("spruce_fence"), 8);
        modern("deck", "우드 데크", 3, 0,
                List.of(even("spruce_planks", 100)),
                block("stripped_spruce_wood"), List.of(azalea, Blocks.FERN), 12, block("spruce_fence"), 7);
        modern("night", "달빛 정원길", 5, 1.5,
                List.of(even("deepslate_tiles", 65), even("deepslate_bricks", 35)),
                block("polished_blackstone"), blocks("flowering_azalea_leaves", "white_tulip", "oxeye_daisy"), 22,
                Blocks.OAK_FENCE, 8);

        LINES.put("road", new Line(block("white_concrete"), 6, 3));
        BANDS.put("city", new Line(block("polished_andesite"), 5, 1));
        CURB_LIGHTS.put("night", new Line(block("ochre_froglight"), 5, 1));

        lamp("forest", "oak_log", "oak_fence", 0, "lantern", false);
        lamp("village", "cobblestone_wall", "spruce_fence", 2, "lantern", true);
        lamp("cherry", "stripped_cherry_log", "cherry_fence", 2, "lantern", true);
        lamp("desert", "cut_sandstone", "birch_fence", 2, "lantern", false);
        lamp("snow", "stripped_spruce_log", "spruce_fence", 2, "lantern", true);
        lamp("city", "polished_andesite", "iron_bars", 2, "lantern", true);
        lamp("night", "polished_blackstone", "nether_brick_fence", 2, "soul_lantern", true);

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> {
            var mood = ClientCommands.literal("mood");
            MOODS.forEach((id, md) -> mood.then(ClientCommands.literal(id).executes(c -> {
                moodId = id;
                c.getSource().sendFeedback(Component.literal("무드: " + md.label()));
                return refresh(c.getSource());
            })));

            dispatcher.register(ClientCommands.literal("pathmaker")
                    .executes(PathMaker::help)
                    .then(point("start", true))
                    .then(point("end", false))
                    .then(addPoint())
                    .then(ClientCommands.literal("branch").executes(c -> addBranch(c.getSource())))
                    .then(ClientCommands.literal("undo").executes(c -> undo(c.getSource())))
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
                        previewOff();
                        seed++;
                        columns.clear();  // 지면 높이를 다시 읽는 건 여기서만
                        keptDeco.clear();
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
            } else if (visible && !preview && mc.level != null && ++ticks % 40 == 0 && unloaded) {
                generate(mc.level);  // 미로드 구간이 있을 때만 다시 생성
            }
            looked = visible && !preview && mc.player != null ? lookedGhost(mc) : null;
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
            fake(level, g.pos(), g.state());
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
        routes.clear();
        routes.add(new Route());
        centers = new ArrayList<>();
        rows = List.of();
        columns.clear();
        keptDeco.clear();
        visible = false;
        ghosts = List.of();
        looked = null;
        unloaded = false;
    }

    private static Route current() {
        return routes.get(routes.size() - 1);
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> point(String name, boolean isStart) {
        return ClientCommands.literal(name)
                .executes(c -> setPoint(c.getSource(), isStart, feet()))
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
                .executes(c -> addWaypoint(c.getSource(), feet()))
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
        if (routes.get(0).from == null || ghostLevel != Minecraft.getInstance().level) {
            src.sendError(Component.literal("먼저 /pathmaker start 로 시작점을 지정하세요."));
            return 0;
        }
        current().mid.add(pos);
        src.sendFeedback(Component.literal(routeName(routes.size() - 1) + "경유점 "
                + current().mid.size() + ": " + pos.toShortString()));
        return refresh(src);
    }

    /** 조준한 곳에서 가장 가까운 기존 길 위에 갈림길 시작 */
    private static int addBranch(FabricClientCommandSource src) {
        if (!visible || ghostLevel != Minecraft.getInstance().level || current().to == null) {
            src.sendError(Component.literal("지금 만들던 길을 /pathmaker end 로 먼저 끝내 주세요."));
            return 0;
        }
        BlockPos here = feet();
        double[] q = {here.getX() + 0.5, here.getZ() + 0.5};
        double[] joint = nearest(centers, q);
        if (joint == null || dist(joint, q) > 6) {
            src.sendError(Component.literal("갈라질 곳(기존 길 위)에 서서 입력하세요."));
            return 0;
        }
        Route r = new Route();
        r.from = new BlockPos((int) Math.floor(joint[0]), (int) Math.round(joint[2]), (int) Math.floor(joint[1]));
        routes.add(r);
        src.sendFeedback(Component.literal("갈림길 " + (routes.size() - 1)
                + " 시작. add 로 경유점, end 로 끝점을 지정하세요."));
        return 1;
    }

    private static int undo(FabricClientCommandSource src) {
        Route r = current();
        if (!r.mid.isEmpty()) {
            BlockPos gone = r.mid.remove(r.mid.size() - 1);
            src.sendFeedback(Component.literal("경유점 삭제: " + gone.toShortString()));
        } else if (routes.size() > 1) {
            routes.remove(routes.size() - 1);
            src.sendFeedback(Component.literal("마지막 갈림길을 삭제했어요."));
        } else {
            src.sendError(Component.literal("지울 경유점이나 갈림길이 없어요."));
            return 0;
        }
        return refresh(src);
    }

    private static String routeName(int i) {
        return i == 0 ? "" : "갈림" + i + " ";
    }

    private static double[] nearest(List<double[]> list, double[] q) {
        double[] best = null;
        for (double[] p : list) if (best == null || dist(p, q) < dist(best, q)) best = p;
        return best;
    }

    /** 시작점 → 경유점 → 끝점을 모두 지나는 곡선 (centripetal Catmull-Rom). joint 가 있으면 거기서 시작 */
    private static List<double[]> centerline(Route route, double[] joint) {
        List<double[]> pts = new ArrayList<>();
        List<BlockPos> raw = new ArrayList<>();
        raw.add(route.from);
        raw.addAll(route.mid);
        raw.add(route.to);
        for (BlockPos b : raw) {
            double[] q = pts.isEmpty() && joint != null ? joint : new double[]{b.getX() + 0.5, b.getZ() + 0.5, b.getY()};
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
                double[] xz = lerp(b1, b2, (t - t1) / (t2 - t1));
                out.add(new double[]{xz[0], xz[1], p1[2] + (p2[2] - p1[2]) * k / steps});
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

    /** 딛고 있는 블록. 흙길/반 블록 위에서도 한 칸 아래로 밀리지 않게 0.2만 내려서 잡음 */
    private static BlockPos feet() {
        var p = Minecraft.getInstance().player;
        return BlockPos.containing(p.getX(), p.getY() - 0.2, p.getZ());
    }

    private static int setPoint(FabricClientCommandSource src, boolean isStart, BlockPos pos) {
        ClientLevel level = Minecraft.getInstance().level;
        if (ghostLevel != level) reset();
        ghostLevel = level;
        if (isStart) routes.get(0).from = pos; else current().to = pos;
        src.sendFeedback(Component.literal((isStart ? "시작점: " : routeName(routes.size() - 1) + "끝점: ")
                + pos.toShortString()));
        return refresh(src);
    }

    private static int refresh(FabricClientCommandSource src) {
        Route main = routes.get(0);
        if (main.from == null || main.to == null) return 1;
        boolean wasPreview = preview;
        previewOff();  // 가짜 블록을 지형으로 착각하지 않도록 먼저 복구
        double len = 0;
        for (Route r : routes) if (r.to != null) len += length(centerline(r, null));
        if (len > 300) {
            visible = false;
            src.sendError(Component.literal("길이는 모두 합쳐 300블록까지예요. 나눠서 만들어 주세요."));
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
        link(src, "갈림길 시작 (기존 길 위에 서서)", "/pathmaker branch");
        link(src, "마지막 경유점/갈림길 삭제", "/pathmaker undo");
        link(src, "재료 화면 표시 켜기/끄기", "/pathmaker hud");
        link(src, "블록 이름표 켜기/끄기", "/pathmaker labels");
        link(src, "무드 선택", "/pathmaker mood ");
        link(src, "길 폭 지정 (1~10, auto)", "/pathmaker width ");
        link(src, "완성 미리보기 켜기/끄기", "/pathmaker preview");
        link(src, "모양과 지면 높이 다시 뽑기", "/pathmaker reroll");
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

    /** 지면으로 칠 수 있는 블록인가 (나무, 풀, 눈, 울타리, 랜턴 등은 제외) */
    private static boolean isGround(ClientLevel level, BlockPos p) {
        BlockState s = level.getBlockState(p);
        if (!s.getFluidState().isEmpty()) return true;
        return !(s.getCollisionShape(level, p).isEmpty() || s.is(Blocks.SNOW)
                || s.is(BlockTags.LEAVES) || s.is(BlockTags.LOGS)
                || s.is(BlockTags.FENCES) || s.is(BlockTags.WALLS)
                || s.is(Blocks.LANTERN) || s.is(block("soul_lantern")) || s.is(Blocks.IRON_BARS));
    }

    /** ref(발밑으로 찍은 점에서 보간한 높이)에 가장 가까운 지면. 지붕/다리 위로 튀지 않음 */
    private static Column surface(ClientLevel level, int x, int z, int ref) {
        if (!level.hasChunk(x >> 4, z >> 4)) {
            unloaded = true;
            return null;
        }
        long key = BlockPos.asLong(x, 0, z);
        Column known = columns.get(key);
        // 점을 옮겨 기준 높이가 크게 달라진 경우가 아니면 고정 (블록이 부서져도 안 내려감)
        if (known != null && Math.abs(known.ref() - ref) <= 3) return known;
        BlockPos found = null;
        for (int i = 0; i <= 20 && found == null; i++) {
            int dy = i % 2 == 0 ? -i / 2 : (i + 1) / 2;  // 0, +1, -1, +2, -2 ...
            BlockPos p = new BlockPos(x, ref + dy, z);
            if (isGround(level, p) && !isGround(level, p.above())) found = p;
        }
        if (found == null) {  // 절벽처럼 차이가 큰 곳은 맨 위 지면
            found = new BlockPos(x, level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1, z);
            while (found.getY() > level.getMinY() && !isGround(level, found)) found = found.below();
        }
        Column column = new Column(found, !level.getBlockState(found).getFluidState().isEmpty(), ref);
        columns.put(key, column);
        return column;
    }

    /** 실제 적용되는 반폭 */
    private static double r2(Mood m) {
        return (customWidth > 0 ? customWidth : m.width()) / 2.0;
    }

    private static void generate(ClientLevel level) {
        Mood m = MOODS.get(moodId);
        unloaded = false;
        // 값: {x, z, 중심에서의 상대 거리 (0=한가운데, 1=가장자리), 길 위 거리, 그 길의 길이}
        Map<Long, double[]> cells = new LinkedHashMap<>();
        List<double[]> posts = new ArrayList<>();  // {x, z, 길 쪽 방향 x, z}
        Map<Long, Double> center = new HashMap<>();  // 중심선이 지나는 칸 → 거리
        List<double[]> built = new ArrayList<>();

        for (int route = 0; route < routes.size(); route++) {
            Route rt = routes.get(route);
            if (rt.to == null) continue;  // 아직 끝점이 없는 갈림길
            double[] joint = route == 0 ? null
                    : nearest(built, new double[]{rt.from.getX() + 0.5, rt.from.getZ() + 0.5});
            List<double[]> line = centerline(rt, joint);
            double len = Math.max(1, length(line));
            // 경유점을 직접 찍었으면 자동 흔들림은 줄여서 의도한 모양을 유지
            double amp = Math.min(m.wobble(), len / 8) * (rt.mid.isEmpty() ? 1 : 0.25);
            int salt = route * 100;
            double nextPost = m.postEvery() / 2.0;
            int side = 1;
            double d = 0;
            int lastX = 0, lastZ = 0;  // 폭 1일 때 대각선 끊김 방지용
            List<double[]> mine = new ArrayList<>();
            for (int i = 0; i < line.size(); i++) {
                double[] here = line.get(i);
                if (i > 0) d += dist(line.get(i - 1), here);
                double[] from = line.get(Math.max(0, i - 1)), to = line.get(Math.min(line.size() - 1, i + 1));
                double span = Math.max(1e-6, dist(from, to));
                double nx = -(to[1] - from[1]) / span, nz = (to[0] - from[0]) / span;
                // 양 끝 6블록에서만 흔들림을 줄여 지정점에 정확히 닿게 함
                double fade = smooth(Math.min(d, len - d) / 6);
                double off = fade * amp * ((noise(d / 8, salt + 11) - 0.5) * 2
                        + (noise(d / 3.5, salt + 12) - 0.5) * 0.7);
                double cx = here[0] + nx * off;
                double cz = here[1] + nz * off;
                mine.add(new double[]{cx, cz, here[2]});
                int ref = (int) Math.round(here[2]);
                // 직접 지정한 폭은 그대로 지키고, 자동일 때만 넓어졌다 좁아졌다 함
                double r = customWidth > 0 ? customWidth / 2.0
                        : CURB.containsKey(moodId) ? m.width() / 2
                        : Math.max(1.05, m.width() / 2 + (noise(d / 5, salt + 13) - 0.5) * 1.1);
                if (customWidth == 1) {
                    // 중심선이 지나는 칸만. 대각선으로 넘어가면 사이 칸을 하나 채움
                    int x = (int) Math.floor(cx), z = (int) Math.floor(cz);
                    if (i > 0 && x != lastX && z != lastZ) {
                        cells.put(BlockPos.asLong(x, 0, lastZ), new double[]{x, lastZ, 0, d, len, ref});
                    }
                    cells.put(BlockPos.asLong(x, 0, z), new double[]{x, z, 0, d, len, ref});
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
                            if (cell == null) cells.put(key, new double[]{x, z, dist / r, d, len, ref});
                            else if (dist / r < cell[2]) {
                                cell[2] = dist / r;
                                cell[3] = d;
                                cell[4] = len;
                                cell[5] = ref;
                            }
                        }
                    }
                }
                // 갈림길의 차선은 본길 안쪽으로 파고들지 않게
                if (LINES.containsKey(moodId) && (route == 0 || d > r + 1)) {
                    center.putIfAbsent(BlockPos.asLong((int) Math.floor(cx), 0, (int) Math.floor(cz)), d);
                }
                if (CURB.containsKey(moodId) && d >= nextPost) {  // 양쪽 대칭, 일정 간격
                    for (int sign : new int[]{1, -1}) {
                        posts.add(new double[]{cx + nx * sign * (r + 0.9), cz + nz * sign * (r + 0.9),
                                -nx * sign, -nz * sign, ref});
                    }
                    nextPost += m.postEvery();
                } else if (!CURB.containsKey(moodId) && m.postEvery() > 0 && d >= nextPost) {
                    posts.add(new double[]{cx + nx * side * (r + 1.3), cz + nz * side * (r + 1.3),
                            -nx * side, -nz * side, ref});
                    side = -side;
                    nextPost += m.postEvery() * (0.8 + 0.4 * rand(posts.size(), 0, 14));
                }
            }
            built.addAll(mine);
        }
        centers = built;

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
            Column column = surface(level, x, z, (int) c[5]);
            if (column == null) continue;
            BlockPos p = column.pos();
            if (column.water()) {  // 물 위는 다리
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
            // 바깥과 맞닿은 칸을 연석으로 → 갈림길 안쪽은 자동으로 트임 (양 끝 면은 제외)
            boolean border4 = !cells.containsKey(BlockPos.asLong(x + 1, 0, z))
                    || !cells.containsKey(BlockPos.asLong(x - 1, 0, z))
                    || !cells.containsKey(BlockPos.asLong(x, 0, z + 1))
                    || !cells.containsKey(BlockPos.asLong(x, 0, z - 1));
            Line stripe = LINES.get(moodId), band = BANDS.get(moodId);
            Double along = center.get(BlockPos.asLong(x, 0, z));
            if (curb != null && r2(m) >= 1.5 && border4 && c[3] > 0.2 && c[3] < c[4] - 0.2) {
                Line light = CURB_LIGHTS.get(moodId);
                pick = light != null && c[3] % light.period() < light.on() ? light.block() : curb;
            } else if (stripe != null && along != null && along % stripe.period() < stripe.on()) {
                pick = stripe.block();
            } else if (band != null && c[3] % band.period() < band.on()) {
                pick = band.block();
            }
            out.add(new Ghost(p, pick, true));
        }
        Set<Long> lampColumns = new HashSet<>();
        for (double[] post : posts) {
            int x = (int) Math.floor(post[0]), z = (int) Math.floor(post[1]);
            if (cells.containsKey(BlockPos.asLong(x, 0, z))) continue;  // 길 한가운데 기둥 방지
            Column column = surface(level, x, z, (int) post[4]);
            // 길보다 3칸 넘게 높거나 낮은 곳에는 세우지 않음
            if (column == null || column.water() || Math.abs(column.pos().getY() - (int) post[4]) > 3) continue;
            BlockPos p = column.pos();
            if (!lampColumns.add(BlockPos.asLong(x, 0, z))) continue;  // 가로등 겹침 방지
            Lamp lamp = LAMPS.get(moodId);
            if (lamp != null) {
                addLamp(out, p, lamp, post[2], post[3]);
                continue;
            }
            int pole = TALL.contains(moodId) ? 2 : 1;
            for (int h = 1; h <= pole; h++) out.add(new Ghost(p.above(h), m.post(), false));
            out.add(new Ghost(p.above(pole + 1), Blocks.LANTERN, false));
        }
        // 장식은 길 바로 바깥의 자연 지면 위에 (흙길 위에는 식물을 심을 수 없음)
        Map<Long, Integer> border = new LinkedHashMap<>();  // 칸 → 기준 높이
        for (double[] c : cells.values()) {
            for (int[] dir : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                long key = BlockPos.asLong((int) c[0] + dir[0], 0, (int) c[1] + dir[1]);
                if (!cells.containsKey(key)) border.put(key, (int) c[5]);
            }
        }
        for (var entry : border.entrySet()) {
            long key = entry.getKey();
            if (lampColumns.contains(key)) continue;
            int x = BlockPos.getX(key), z = BlockPos.getZ(key);
            // 고르게 뿌리지 않고 군데군데 뭉치게, 같은 뭉치는 같은 종류로
            double chance = m.decoChance() * (patch(x, z, 20) < 0.4 ? 2.2 : 0.25);
            if (rand(x, z, 7) * 100 >= chance) continue;
            Column column = surface(level, x, z, entry.getValue());
            if (column == null || column.water()) continue;
            BlockPos at = column.pos().above();
            Block deco = m.deco().get((int) (patch(x, z, 22) * m.deco().size()));
            if (keptDeco.get(at) != deco) {  // 한 번 정해진 장식은 밑을 파도 유지
                BlockState there = level.getBlockState(at);
                if (!there.is(deco) && !(there.canBeReplaced()
                        && deco.defaultBlockState().canSurvive(level, at))) continue;
                keptDeco.put(at, deco);
            }
            out.add(new Ghost(at, deco, false));
        }
        ghosts = out;
    }

    private static void addLamp(List<Ghost> out, BlockPos ground, Lamp lamp, double dx, double dz) {
        out.add(new Ghost(ground.above(), lamp.base(), false));
        int top = 1 + lamp.height();
        if (!lamp.arm()) {
            for (int h = 2; h <= top; h++) out.add(new Ghost(ground.above(h), lamp.pole(), false));
            out.add(new Ghost(ground.above(top + 1), lamp.light(), false));
            return;
        }
        Direction dir = Math.abs(dx) > Math.abs(dz)
                ? (dx > 0 ? Direction.EAST : Direction.WEST)
                : (dz > 0 ? Direction.SOUTH : Direction.NORTH);
        for (int h = 2; h < top; h++) out.add(new Ghost(ground.above(h), lamp.pole(), false));
        BlockPos head = ground.above(top);
        BlockPos arm = head.offset(dir.getStepX(), 0, dir.getStepZ());
        out.add(new Ghost(head, lamp.pole(), false, connect(lamp.pole().defaultBlockState(), dir)));
        out.add(new Ghost(arm, lamp.pole(), false, connect(lamp.pole().defaultBlockState(), dir.getOpposite())));
        BlockState light = lamp.light().defaultBlockState();
        if (light.hasProperty(BlockStateProperties.HANGING)) {
            light = light.setValue(BlockStateProperties.HANGING, true);
        }
        out.add(new Ghost(arm.below(), lamp.light(), false, light));
    }

    /** 미리보기에서 울타리/철창이 이어져 보이게 */
    private static BlockState connect(BlockState state, Direction dir) {
        BooleanProperty side = switch (dir) {
            case EAST -> BlockStateProperties.EAST;
            case WEST -> BlockStateProperties.WEST;
            case SOUTH -> BlockStateProperties.SOUTH;
            default -> BlockStateProperties.NORTH;
        };
        return state.hasProperty(side) ? state.setValue(side, true) : state;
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

    /** 바라보고 있는 홀로그램 칸 (24블록까지, 허공에 뜬 칸 포함), 없으면 null */
    private static Ghost lookedGhost(Minecraft mc) {
        Vec3 eye = mc.player.getEyePosition();
        Vec3 far = eye.add(mc.player.getViewVector(1.0f).scale(24));
        double limit = 24;
        if (mc.player.pick(24, 1.0f, false) instanceof BlockHitResult hit
                && hit.getType() == HitResult.Type.BLOCK) {
            limit = hit.getLocation().distanceTo(eye) + 1.01;  // 벽 너머 칸은 제외
        }
        Ghost best = null;
        for (Ghost g : ghosts) {
            if (mc.level.getBlockState(g.pos()).is(g.block())) continue;
            Optional<Vec3> at = new AABB(g.pos()).clip(eye, far);
            if (at.isPresent() && at.get().distanceTo(eye) < limit) {
                limit = at.get().distanceTo(eye);
                best = g;
            }
        }
        return best;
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

    /** 시작점, 경유점, 끝점, 갈림목에 얇은 기둥과 이름표 */
    private static void drawMarkers() {
        for (int i = 0; i < routes.size(); i++) {
            Route r = routes.get(i);
            marker(r.from, i == 0 ? "시작" : "갈림" + i, i == 0 ? 0x40FF60 : 0xFF40FF);
            for (int k = 0; k < r.mid.size(); k++) {
                marker(r.mid.get(k), routeName(i) + "경유 " + (k + 1), 0xFFE040);
            }
            marker(r.to, routeName(i) + "끝", 0xFF4040);
        }
    }

    private static void marker(BlockPos p, String text, int color) {
        if (p == null) return;
        AABB pole = new AABB(p.getX() + 0.4, p.getY() + 1.05, p.getZ() + 0.4,
                p.getX() + 0.6, p.getY() + 2.6, p.getZ() + 0.6);
        Gizmos.cuboid(pole, GizmoStyle.strokeAndFill(0xFF000000 | color, 2f, 0x90000000 | color));
        Gizmos.billboardText(text, new Vec3(p.getX() + 0.5, p.getY() + 2.9, p.getZ() + 0.5),
                TextGizmo.Style.forColorAndCentered(0xFF000000 | color).withScale(0.5f));
    }

    private static void render() {
        Minecraft mc = Minecraft.getInstance();
        if (preview || mc.player == null || mc.level != ghostLevel) return;
        drawMarkers();  // 끝점을 찍기 전에도 표시
        if (!visible) return;
        BlockPos me = mc.player.blockPosition();
        ItemStack held = mc.player.getMainHandItem();
        // 계획에 있는 블록을 들고 있으면 그 블록 자리만 강조
        boolean focusing = ghosts.stream().anyMatch(g -> matches(g.block(), held));
        for (Ghost g : ghosts) {
            BlockPos p = g.pos();
            double distSq = p.distSqr(me);
            if (distSq > 80 * 80) continue;
            BlockState now = mc.level.getBlockState(p);
            if (now.is(g.block())) continue;  // 완성된 칸은 숨김
            boolean faint = focusing && !matches(g.block(), held);
            Look look = lookOf(g.block());
            boolean empty = now.canBeReplaced();  // 부서진 자리(허공/물)
            AABB box = !g.ground() ? new AABB(p).deflate(0.25)
                    : empty ? new AABB(p).deflate(0.04)
                    : new AABB(p.getX() + 0.04, p.getY() + 1.005, p.getZ() + 0.04,
                               p.getX() + 0.96, p.getY() + 1.04, p.getZ() + 0.96);
            int stroke = g == looked ? 0xFFFFFFFF : (faint ? 0x40000000 : 0xFF000000) | look.color();
            int fill = (faint ? 0x10000000 : 0x70000000) | look.color();
            Gizmos.cuboid(box, GizmoStyle.strokeAndFill(stroke, g == looked ? 4f : 1.5f, fill));
            // 가까운 칸(6블록)에는 이름표
            if (labels && !faint && distSq <= 6 * 6) {
                Gizmos.billboardText(look.name(),
                        new Vec3(p.getX() + 0.5, p.getY() + (g.ground() && !empty ? 1.25 : 0.9), p.getZ() + 0.5),
                        TextGizmo.Style.forColorAndCentered(0xFF000000 | look.color()).withScale(0.3f));
            }
        }
    }
}
